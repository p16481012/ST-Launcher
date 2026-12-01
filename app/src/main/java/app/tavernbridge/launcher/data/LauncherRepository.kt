package app.tavernbridge.launcher.data

import android.content.Context
import app.tavernbridge.launcher.model.ChatDamage
import app.tavernbridge.launcher.model.ChatScanPage
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.ClipData
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.provider.DocumentsContract
import android.os.PowerManager
import android.util.Base64
import android.webkit.MimeTypeMap
import app.tavernbridge.launcher.BuildConfig
import app.tavernbridge.launcher.model.BackgroundStatus
import app.tavernbridge.launcher.model.BrowserOption
import app.tavernbridge.launcher.model.EnvironmentStatus
import app.tavernbridge.launcher.model.BackupArchive
import app.tavernbridge.launcher.model.SafetyInventoryItem
import app.tavernbridge.launcher.model.SafetyInventoryPage
import app.tavernbridge.launcher.model.NodePackageInfo
import app.tavernbridge.launcher.model.BackupCategory
import app.tavernbridge.launcher.model.BackupRequest
import app.tavernbridge.launcher.model.BackupRequestCodec
import app.tavernbridge.launcher.model.OperationCancellationControl
import app.tavernbridge.launcher.model.UserOperationCancelled
import app.tavernbridge.launcher.model.operationCheckpoint
import app.tavernbridge.launcher.model.operationCancellationControl
import app.tavernbridge.launcher.model.withoutOperationCancellation
import app.tavernbridge.launcher.model.CustomBackupFolder
import app.tavernbridge.launcher.model.backupFolderLabel
import app.tavernbridge.launcher.model.DiagnosticItem
import app.tavernbridge.launcher.model.storageDiagnosticItem
import app.tavernbridge.launcher.model.safeForDisplay
import app.tavernbridge.launcher.model.DiagnosticReport
import app.tavernbridge.launcher.model.DiagnosticStatus
import app.tavernbridge.launcher.model.SillyBranch
import app.tavernbridge.launcher.model.WorkProgress
import app.tavernbridge.launcher.model.LocalProgressJournal
import app.tavernbridge.launcher.model.UpdatePreflight
import app.tavernbridge.launcher.model.UpdateRecord
import app.tavernbridge.launcher.model.TavernFileEntry
import app.tavernbridge.launcher.model.TavernFilePreview
import app.tavernbridge.launcher.model.ExistingInstallation
import app.tavernbridge.launcher.model.InstallationImportMode
import app.tavernbridge.launcher.model.TavernTextFile
import app.tavernbridge.launcher.model.TermuxSetupState
import app.tavernbridge.launcher.model.TermuxSetupStatus
import app.tavernbridge.launcher.termux.TermuxCommandExecutor
import app.tavernbridge.launcher.termux.TermuxCommandResult
import app.tavernbridge.launcher.termux.TermuxContract
import app.tavernbridge.launcher.termux.TermuxResultBus
import app.tavernbridge.launcher.termux.LauncherErrorCode
import app.tavernbridge.launcher.termux.awaitTermuxCommandResult
import app.tavernbridge.launcher.security.redactSensitiveText
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class LauncherRepository(private val context: Context) {
    private val executor = TermuxCommandExecutor(context)
    private val preferences = context.getSharedPreferences("launcher_preferences", Context.MODE_PRIVATE)
    private val importStaging = SharedImportStaging(context)
    internal val dataLibrary by lazy { DataLibraryAccess(context, ::cardUsers) { args, timeout -> runManager(args, timeout) } }
    private val backupRequestStore = BackupRequestStore(context)
    @Volatile private var localOperationProgress: WorkProgress? = null
    private val setupUpdates = kotlinx.coroutines.flow.MutableStateFlow(TermuxSetupState())
    private var termuxSetup: TermuxSetupState
        get() = setupUpdates.value
        set(value) { setupUpdates.value = value }
    @Volatile internal var inspectedAtElapsed: Long? = null
        private set
    private val managerDeploymentLock = Mutex()
    private var managerDeployed = false
    private val bundledManagerAssets by lazy {
        managerAssetNames.associateWith { name -> context.assets.open(name).bufferedReader().use { it.readText() } }
    }

    companion object {
        private const val SYSTEM_URL_HANDLER = "@android-system"
    }

    fun configuredPort(): Int = preferences.getInt("server_port", 8000).coerceIn(1024, 65535)

    // The launch command supplies ST_PORT. Port-only edits must never rewrite SillyTavern's config.yaml.
    suspend fun saveConfiguredPort(port: Int) {
        require(port in 1024..65535)
        withContext(Dispatchers.IO) {
            check(preferences.edit().putInt("server_port", port).commit()) { "서버 포트를 저장하지 못했습니다." }
        }
    }

    fun autoBackupBeforeUpdate(): Boolean = preferences.getBoolean("auto_backup_before_update", true)
    fun autoOpenBrowser(): Boolean = preferences.getBoolean("auto_open_browser", false)
    fun saveAutoOpenBrowser(enabled: Boolean) { preferences.edit().putBoolean("auto_open_browser", enabled).apply() }

    fun saveAutoBackupBeforeUpdate(enabled: Boolean) {
        preferences.edit().putBoolean("auto_backup_before_update", enabled).apply()
    }

    fun wakeLockEnabled(): Boolean = preferences.getBoolean("termux_wake_lock_enabled", false)

    fun saveWakeLockEnabled(enabled: Boolean) {
        preferences.edit().putBoolean("termux_wake_lock_enabled", enabled).apply()
    }

    fun backgroundStatus(serverRunning: Boolean = false): BackgroundStatus {
        return BackgroundStatus(
            termuxBatteryUnrestricted = termuxBatteryExemption(),
            wakeLockEnabled = wakeLockEnabled(),
            wakeLockActive = wakeLockEnabled() && serverRunning,
            manufacturer = android.os.Build.MANUFACTURER.orEmpty(),
        )
    }

    private fun termuxBatteryExemption(): Boolean? = try {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(TermuxContract.PACKAGE)
    } catch (_: SecurityException) {
        null
    }

    suspend fun setTermuxWakeLock(enabled: Boolean): TermuxCommandResult =
        runManager("wake-lock-${if (enabled) "on" else "off"}", timeoutMillis = 30_000)

    fun hasRunCommandPermission(): Boolean = executor.hasRunCommandPermission()

    fun baseStatus(): EnvironmentStatus {
        val powerManager = context.getSystemService(PowerManager::class.java)
        return EnvironmentStatus(
            termuxInstalled = executor.isTermuxInstalled(),
            commandPermissionGranted = hasRunCommandPermission(),
            termuxBatteryUnrestricted = powerManager?.isIgnoringBatteryOptimizations(TermuxContract.PACKAGE) == true,
            port = configuredPort(),
        )
    }

    fun termuxSetupState(): TermuxSetupState = termuxSetup

    /** Presentation hint only: never grants access or substitutes for a current inspection. */
    fun hasKnownInstallation(): Boolean = preferences.getBoolean("known_st_installation", false)

    /** Preserve a legacy successful-installation UI hint before an error replaces its saved result. */
    fun rememberKnownInstallation() {
        preferences.edit().putBoolean("known_st_installation", true).apply()
    }

    /** Android prerequisites are checked now; the normal doctor response proves command access. */
    fun prepareTermuxEnvironmentCheck(): TermuxSetupState {
        try {
            termuxSetup = setupPrerequisites() ?: TermuxSetupState(TermuxSetupStatus.CHECKING)
            return termuxSetup
        } catch (error: Exception) {
            recordEnvironmentCheckFailure(error)
            throw error
        }
    }

    suspend fun inspect(onProgress: ((WorkProgress) -> Unit)? = null, progressOperation: String = "refresh"): EnvironmentStatus {
        try {
            requireManagerAccess("doctor")
            val progress = onProgress?.let { LocalProgressJournal(progressOperation, it) }
            progress?.phase("환경 확인", "Android 권한, 서버 응답, Termux 설치 상태를 차례로 확인합니다.", 3)
            val base = baseStatus()
            progress?.completedItem("Android 권한·설정 확인")
            progress?.item("서버 응답 확인", "설정된 로컬 서버의 HTTP 응답을 기다립니다.")
            val serverReachable = pingServer(base.port)
            progress?.completedItem("서버 응답 확인")
            if (!base.termuxInstalled || !base.commandPermissionGranted) {
                progress?.completedItem("Termux 미설치 또는 명령 권한 없음 확인 · 명령 검사 생략")
                termuxSetup = TermuxSetupProbe.prerequisites(base.termuxInstalled, base.commandPermissionGranted)!!
                throw IllegalStateException("[TERMUX_SETUP_REQUIRED]\n${termuxSetup.detail}")
            }

            progress?.item("Termux 환경 검사", "명령 응답을 기다립니다. 설치 폴더·실행 상태·도구를 확인합니다.")
            val result = runManager("doctor", timeoutMillis = 20_000)
            val status = DoctorOutputParser.parseVerified(result).copy(
                serverReachable = serverReachable,
                termuxBatteryUnrestricted = base.termuxBatteryUnrestricted,
            )
            progress?.completedItem("Termux 설치·프로세스·도구 검사")
            if (!status.operationActive && !status.recoveryPending) importStaging.cleanAbandoned()
            inspectedAtElapsed = android.os.SystemClock.elapsedRealtime()
            return status
        } catch (error: Exception) {
            inspectedAtElapsed = null
            recordEnvironmentCheckFailure(error)
            throw error
        }
    }

    suspend fun connectManager(progressOperation: String = "connect-manager"): TermuxCommandResult {
        val progress = LocalProgressJournal(progressOperation, { localOperationProgress = it })
        progress.phase("런처 연결 준비", "관리 스크립트 묶음을 준비하고 있습니다.")
        try {
            progress.completedItem("관리 스크립트 묶음 준비")
            progress.phase("Termux 연결 확인", "관리 스크립트를 전달하고 Termux 환경 검사 응답을 기다립니다.")
            return runManager("doctor", 30_000)
                .also { if (it.isSuccess) progress.completedItem("관리 스크립트 전달·연결 확인") }
        } finally { localOperationProgress = null }
    }

    suspend fun install(branch: SillyBranch): TermuxCommandResult =
        runManager("install ${shellQuote(branch.value)}", timeoutMillis = 30 * 60_000L)

    suspend fun start(): TermuxCommandResult {
        val prepared = runManager("prepare-persistent-start", timeoutMillis = 15 * 60_000L)
        if (!prepared.isSuccess || prepared.stdout.lineSequence().any { it == "already_running=1" }) {
            return prepared
        }
        operationCheckpoint()
        val requestId = currentCoroutineContext()[OperationCancellationControl]?.requestId.orEmpty()
        val command = "ST_PORT=${configuredPort()} ST_LAUNCHER_VERSION=${shellQuote(BuildConfig.VERSION_NAME)} ST_OPERATION_REQUEST_ID=${shellQuote(requestId)} ${shellQuote(TermuxContract.MANAGER_PATH)} server-task"
        requireVerifiedTermuxSetup()
        executor.executeLongRunningBash(
            command = command,
            label = "SillyTavern 서버",
            description = "서버가 실행되는 동안 Termux 작업을 유지합니다.",
        )
        return runManager("finish-persistent-start", timeoutMillis = 15 * 60_000L)
    }

    suspend fun stop(): TermuxCommandResult =
        runManager("stop", timeoutMillis = 30_000)

    suspend fun restart(): TermuxCommandResult {
        val stopped = stop()
        return if (stopped.isSuccess) start() else stopped
    }

    suspend fun cancelOperation(operationId: String, requestId: String): TermuxCommandResult =
        // Cancellation/control reads run outside the user's business-operation context.
        runExistingManager("cancel ${shellQuote(operationId)} ${shellQuote(requestId)}", timeoutMillis = 30_000L)

    suspend fun update(keepRunning: Boolean, allowModifiedFiles: Boolean): TermuxCommandResult {
        val result = runManager(
            "update ${if (keepRunning) 1 else 0} ${if (allowModifiedFiles) 1 else 0}",
            timeoutMillis = 45 * 60_000L,
        )
        if (!result.isSuccess || !keepRunning) return result
        try {
            return followCommittedUpdate(result) {
                val stopped = stop()
                if (!stopped.isSuccess) return@followCommittedUpdate stopped
                if (wakeLockEnabled()) setTermuxWakeLock(true).let { if (!it.isSuccess) return@followCommittedUpdate it }
                start()
            }
        } catch (cancelled: UserOperationCancelled) {
            // The update is already committed. Stop only its temporary/start
            // server; do not turn a committed update into a failed update.
            val control = currentCoroutineContext()[OperationCancellationControl]
            val stopConfirmed = try {
                withoutOperationCancellation {
                    val acknowledged = control == null || cancelOperation("", control.requestId).isSuccess
                    acknowledged && stop().isSuccess
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { false }
            return result.copy(stdout = result.stdout + "\nfollowup_cancelled=1\nfollowup_stopped=${if (stopConfirmed) 1 else 0}\n")
        }
    }

    suspend fun checkUpdate(): UpdatePreflight {
        val result = runManager("update-preflight", timeoutMillis = 3 * 60_000L)
        if (!result.isSuccess) throw IllegalStateException(result.readableError())
        check(!result.stdoutTruncated) { "업데이트 검사 결과가 통신 중 잘렸습니다. 안전 검사를 다시 실행해 주세요." }
        return UpdatePreflightParser.parse(result.stdout)
    }

    suspend fun lastUpdateRecord(): UpdateRecord? {
        val result = runManager("last-update-record", timeoutMillis = 30_000)
        if (!result.isSuccess) throw IllegalStateException(result.readableError())
        return UpdateRecordParser.parse(result.stdout)
    }

    suspend fun nodePackageInfo(): NodePackageInfo {
        val result = runManager("node-package-info", timeoutMillis = 30_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "Node.js 패키지 정보가 잘렸습니다." }
        val fields = result.stdout.lineSequence().filter { '=' in it }.groupBy({ it.substringBefore('=') }, { it.substringAfter('=') })
        check(fields["package_name"] == listOf("nodejs-lts")) { "Node.js 패키지를 확인하지 못했습니다." }
        fun read(key: String): String {
            val encoded = fields[key]?.singleOrNull() ?: error("Node.js 패키지 정보가 올바르지 않습니다.")
            check(encoded.length <= 512)
            return String(java.util.Base64.getDecoder().decode(encoded), Charsets.UTF_8).also { value ->
                check(value.length <= 128 && value.none(Char::isISOControl))
            }
        }
        return NodePackageInfo(read("installed_version_b64"), read("candidate_version_b64"))
    }

    suspend fun switchBranch(branch: SillyBranch, allowModifiedFiles: Boolean = false): TermuxCommandResult =
        runManager(
            "switch-branch ${shellQuote(branch.value)} ${if (allowModifiedFiles) 1 else 0}",
            timeoutMillis = 15 * 60_000L,
        )

    suspend fun resetInstallation(): TermuxCommandResult =
        runManager("reset-installation", timeoutMillis = 30 * 60_000L)

    suspend fun inspectResetImpact(): app.tavernbridge.launcher.model.ResetImpact {
        val result = runManager("reset-summary", 30_000)
        check(result.isSuccess && !result.stdoutTruncated) { "설치 폴더의 항목 수를 확인하지 못했어요." }
        val values = result.stdout.lineSequence().associate { it.substringBefore('=') to it.substringAfter('=') }
        fun count(key: String) = requireNotNull(values[key]?.toIntOrNull()?.takeIf { it >= 0 })
        // A shallow count of regular launcher-named ZIPs. Never inspect/hash each
        // archive for this explanatory screen; unavailable storage stays unknown.
        val backups = values["backup_files"]?.toIntOrNull()?.takeIf { it >= 0 }
        return app.tavernbridge.launcher.model.ResetImpact(count("characters"), count("chats"), count("extensions"), backups)
    }

    fun savedBackupRequest(): BackupRequest? = backupRequestStore.load()

    suspend fun createBackup(
        categories: Set<BackupCategory>,
        includeSecrets: Boolean,
        customFolders: Set<String>,
        parentOperation: String = "",
    ): TermuxCommandResult = createBackup(BackupRequest(UUID.randomUUID().toString(), categories,
        includeSecrets, customFolders, parentOperation))

    suspend fun createBackup(request: BackupRequest): TermuxCommandResult {
        require(BackupRequestCodec.decode(BackupRequestCodec.encode(request)) == request) {
            "백업 선택 정보가 올바르지 않습니다. 백업 항목을 다시 선택해 주세요."
        }
        // Commit before dispatch so process death cannot lose the selected scope.
        backupRequestStore.save(request)
        val kinds = request.categories.joinToString(",") { it.key }
        val folders = request.customFolders.joinToString(",")
        return runManager(
            "backup-select ${shellQuote(kinds)} ${if (request.includeSecrets) 1 else 0} ${shellQuote(folders)}",
            timeoutMillis = 30 * 60_000L,
            backupRequestId = request.id,
        )
    }

    /** The short Android worker has already inspected/deployed the manager. The
     * Termux session owns the long job. Returning here is NOT a successful ZIP. */
    internal suspend fun dispatchAutomaticBackup(request: BackupRequest, deadlineSeconds: Long) {
        require(BackupRequestCodec.decode(BackupRequestCodec.encode(request)) == request && request.parentOperation.isEmpty())
        require(deadlineSeconds > 0)
        requireManagerAccess("backup-auto-job")
        val kinds = request.categories.joinToString(",") { it.key }
        val folders = request.customFolders.joinToString(",")
        val command = "ST_PORT=${configuredPort()} ST_LAUNCHER_VERSION=${shellQuote(BuildConfig.VERSION_NAME)} ST_BACKUP_REQUEST_ID=${shellQuote(request.id)} " +
            "${shellQuote(TermuxContract.MANAGER_PATH)} backup-auto-job $deadlineSeconds ${shellQuote(kinds)} ${if (request.includeSecrets) 1 else 0} ${shellQuote(folders)}"
        executor.executeLongRunningBash(checkedTermuxCommand(command), "자동 백업", "선택한 범위의 ZIP을 만들어요.")
    }

    internal suspend fun automaticReceipt(id: String): TermuxCommandResult {
        require(UUID.fromString(id).toString() == id)
        return runManager("auto-backup-status $id", 30_000L)
    }

    suspend fun listBackups(): List<BackupArchive> = readBackupCatalog(false).archives

    suspend fun readBackupCatalog(withSafetyCount: Boolean): BackupCatalogResult {
        val result = runManager(if (withSafetyCount) "list-backups overview" else "list-backups", timeoutMillis = 2 * 60_000L)
        if (!result.isSuccess) throw IllegalStateException(result.readableError())
        check(!result.stdoutTruncated) { "백업 목록이 통신 중 잘렸습니다. Download 폴더에서 백업을 확인해 주세요." }
        return BackupCatalogResult(BackupOutputParser.parse(result.stdout), BackupOutputParser.safetyCopies(result.stdout), BackupOutputParser.trashItems(result.stdout))
    }

    suspend fun listExtensions(cursor: Int = 0): app.tavernbridge.launcher.model.ExtensionInventory {
        require(cursor in 0..2000)
        val result = runManager("extensions-list $cursor", 60_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "확장 목록 응답이 잘렸습니다. 다시 확인해 주세요." }
        return ExtensionOutputParser.parse(result.stdout)
    }

    suspend fun previousVersions(): app.tavernbridge.launcher.model.PreviousVersionPage {
        val result = runManager("previous-versions", 60_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "버전 목록 응답이 잘렸습니다." }
        return PreviousVersionParser.versions(result.stdout.lineSequence().filter {
            it.startsWith("version\t") || it.substringBefore('=') in setOf("version_inventory", "current_commit", "installation_revision", "branch")
        }.joinToString("\n"))
    }

    suspend fun versionSnapshots(): app.tavernbridge.launcher.model.VersionSnapshotPage {
        val result = runManager("version-snapshots", 60_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "버전 백업 목록 응답이 잘렸습니다." }
        return PreviousVersionParser.snapshots(result.stdout.lineSequence().filter {
            it.startsWith("snapshot\t") || it.substringBefore('=') in setOf("version_snapshots", "snapshots_truncated")
        }.joinToString("\n"))
    }

    suspend fun changeVersion(
        target: app.tavernbridge.launcher.model.PreviousVersion,
        page: app.tavernbridge.launcher.model.PreviousVersionPage,
        snapshot: app.tavernbridge.launcher.model.VersionSnapshot?,
    ): TermuxCommandResult {
        require(target in page.versions && target.commit.matches(Regex("[a-f0-9]{40}")))
        require(page.currentCommit.matches(Regex("[a-f0-9]{40}")) && page.installationRevision.matches(Regex("[a-f0-9]{64}")))
        require(snapshot == null || (snapshot.commit == target.commit && snapshot.revision.matches(Regex("[a-f0-9]{64}"))))
        val mode = if (snapshot == null) "keep-current" else "snapshot"
        return runManager("change-version ${shellQuote(target.commit)} ${shellQuote(page.currentCommit)} ${shellQuote(page.installationRevision)} $mode ${shellQuote(snapshot?.filename.orEmpty())} ${shellQuote(snapshot?.revision.orEmpty())}", 45 * 60_000L)
    }

    suspend fun changeExtension(item: app.tavernbridge.launcher.model.ManagedExtension, action: app.tavernbridge.launcher.model.ExtensionAction): TermuxCommandResult {
        require(item.id.length <= 8192 && item.revision.matches(Regex("[a-f0-9]{64}")))
        return runManager("extension-${action.argument} ${shellQuote(item.id)} ${shellQuote(item.revision)}", 15 * 60_000L)
    }

    suspend fun recoverExtension(): TermuxCommandResult = runManager("extension-recover", 60_000)

    suspend fun readServerConfig(): app.tavernbridge.launcher.model.ServerConfig = withContext(Dispatchers.IO) {
        val result = runManager("server-config-read", 30_000)
        check(result.isSuccess && !result.stdoutTruncated) { result.readableError() }
        app.tavernbridge.launcher.model.ServerConfig.parse(result.stdout)
    }

    suspend fun serverConfigUsage(): app.tavernbridge.launcher.model.ChatCopyUsage? = withContext(Dispatchers.IO) {
        val result = runManager("server-config-usage", 30_000)
        val response = result.stdout.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        if (!result.isSuccess || result.stdoutTruncated || response["complete"] != "1") return@withContext null
        val count = response["count"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return@withContext null
        val bytes = response["bytes"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return@withContext null
        val users = result.stdout.lineSequence().filter { it.startsWith("user\t") }.map {
            val fields = it.split('\t'); require(fields.size == 4 && fields[1].length <= 344)
            val name = String(Base64.decode(fields[1],Base64.DEFAULT),Charsets.UTF_8)
            require(name.isNotBlank() && !name.any(Char::isISOControl))
            Triple(name,fields[2].toLong().also { n -> require(n >= 0) },fields[3].toLong().also { n -> require(n >= 0) })
        }.take(100).toList()
        app.tavernbridge.launcher.model.ChatCopyUsage(count,bytes,users)
    }

    suspend fun writeServerConfig(revision:String, values:Map<app.tavernbridge.launcher.model.ServerSetting,String>): TermuxCommandResult {
        require(revision.matches(Regex("[0-9a-f]{64}")) && values.isNotEmpty() && values.all { it.key.accepts(it.value) })
        val data = values.entries.joinToString(",") { it.key.key + "=" + it.value }
        val encoded = Base64.encodeToString(data.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return runManager("server-config-write $revision ${shellQuote(encoded)}", 60_000)
    }

    suspend fun saveLanSecurity(change: app.tavernbridge.launcher.model.LanSecurityChange): TermuxCommandResult = withContext(Dispatchers.IO) {
        try {
            requireManagerAccess("save-lan-security")
            ensureManagerDeployed()
            val payload = LanSecurityPayload.encode(change)
            OneShotSecretInput.start(payload).use { secret ->
                runManager("save-lan-security ${secret.port} ${secret.token}", 60_000)
            }
        } finally { change.close() }
    }

    suspend fun inspectStorageUsage(): Pair<TermuxCommandResult, app.tavernbridge.launcher.model.StorageUsageReport> {
        val result = runManager("storage-usage", 60_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "저장 공간 응답이 잘렸습니다. 다시 확인해 주세요." }
        val report = result.stdout.lineSequence().filter {
            it.startsWith("storage\t") || it.substringBefore('=') in setOf("storage_usage", "elapsed_ms", "scanned_entries", "total_bytes", "complete")
        }.joinToString("\n")
        return result to StorageUsageParser.parse(report)
    }

    suspend fun deleteBackupsChecked(backups: List<BackupArchive>, keepArchive: Pair<String,String>? = null): TermuxCommandResult {
        require(backups.size in 1..200 && backups.map { it.fileName }.distinct().size == backups.size)
        val json = org.json.JSONArray()
        backups.forEach {
            require(app.tavernbridge.launcher.model.BackupRetentionPolicy.validFileName(it.fileName) && it.revision.matches(Regex("[a-f0-9]{64}"))) {
                "백업 식별 정보를 확인할 수 없습니다. 목록을 새로고침해 주세요."
            }
            json.put(org.json.JSONObject().put("name", it.fileName).put("revision", it.revision))
        }
        val encoded = Base64.encodeToString(json.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val guard = keepArchive?.let { (name,rev) ->
            require(app.tavernbridge.launcher.model.BackupRetentionPolicy.validFileName(name) && rev.matches(Regex("[a-f0-9]{64}")) && backups.none { it.fileName == name })
            val bytes=org.json.JSONObject().put("name",name).put("revision",rev).toString().toByteArray(Charsets.UTF_8)
            " " + shellQuote(Base64.encodeToString(bytes,Base64.NO_WRAP))
        }.orEmpty()
        return runManager("delete-backups-checked ${shellQuote(encoded)}$guard", 2 * 60_000L)
    }

    suspend fun listSafetyInventory(cursor: Int = 0): SafetyInventoryPage {
        require(cursor >= 0)
        val result = runManager("safety-list $cursor", timeoutMillis = 60_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "보관 목록이 통신 중 잘렸습니다. 다시 열어 주세요." }
        return SafetyInventoryParser.parse(result.stdout)
    }

    suspend fun changeSafetyItem(action: String, item: SafetyInventoryItem): TermuxCommandResult {
        require(action in setOf("export", "delete", "restore"))
        require(item.revision.matches(Regex("[a-f0-9]{64}")))
        require(item.id.length <= 8192 && item.id.matches(Regex("[A-Za-z0-9+/]+={0,2}")))
        return runManager("safety-$action ${shellQuote(item.id)} ${shellQuote(item.revision)}", 10 * 60_000L).also {
            if (it.isSuccess && action in setOf("restore", "delete")) removeTrashReceipt(item.trashId)
        }
    }

    suspend fun listUserBackupFolders(): List<CustomBackupFolder> {
        val result = runManager("list-user-folders", timeoutMillis = 30_000)
        if (!result.isSuccess) throw IllegalStateException(result.readableError())
        check(!result.stdoutTruncated) { "사용자 폴더 목록이 통신 중 잘렸습니다. 폴더를 정리한 뒤 다시 확인해 주세요." }
        return result.stdout.lineSequence().mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size != 2 || fields[0] != "folder") return@mapNotNull null
            runCatching {
                val key = String(Base64.decode(fields[1], Base64.DEFAULT))
                CustomBackupFolder(key, backupFolderLabel(key))
            }.getOrNull()
        }.sortedBy { it.label }.toList()
    }

    suspend fun listSillyTavernFiles(relativePath: String): List<TavernFileEntry> {
        val encoded = Base64.encodeToString(relativePath.toByteArray(), Base64.NO_WRAP)
        val entries = mutableListOf<TavernFileEntry>()
        var cursor = 0
        var revision: String? = null
        do {
            val arguments = "list-st-files ${shellQuote(encoded)} $cursor"
            val result = if (cursor == 0) runManager(arguments, 30_000) else runExistingManager(arguments, 30_000)
            if (!result.isSuccess) throw IllegalStateException(result.readableError())
            check(!result.stdoutTruncated) { "폴더 목록이 통신 중 잘렸습니다. 다시 열어 주세요." }
            val lines = result.stdout.lines()
            val pageRevision = lines.firstOrNull { it.startsWith("listing_revision=") }?.substringAfter('=')
            check(pageRevision != null && pageRevision.matches(Regex("[0-9a-f]{64}"))) { "폴더 목록 검증 정보를 읽지 못했습니다." }
            check(revision == null || revision == pageRevision) { "목록을 읽는 동안 폴더가 변경되었습니다. 새로고침해 주세요." }
            revision = pageRevision
            for (line in lines.filter { it.startsWith("entry\t") }) {
                val fields = line.split('\t')
                check(fields.size == 8 && fields[7].matches(Regex("[a-f0-9]{64}"))) { "폴더 목록 응답이 올바르지 않습니다." }
                entries += TavernFileEntry(
                    relativePath = String(Base64.decode(fields[2], Base64.DEFAULT), Charsets.UTF_8),
                    name = String(Base64.decode(fields[3], Base64.DEFAULT), Charsets.UTF_8),
                    isDirectory = fields[1] == "D",
                    sizeBytes = fields[4].toLong(),
                    modifiedAt = fields[5],
                    sensitive = fields[6] == "1",
                    revision = fields[7],
                )
            }
            val next = lines.firstOrNull { it.startsWith("next_cursor=") }?.substringAfter('=')
                ?: error("폴더 목록의 다음 페이지 정보를 읽지 못했습니다.")
            if (next.isEmpty()) break
            val nextCursor = next.toIntOrNull() ?: error("폴더 목록 페이지가 올바르지 않습니다.")
            check(nextCursor > cursor && nextCursor <= 500_000) { "폴더 항목이 너무 많습니다. 하위 폴더를 선택해 주세요." }
            cursor = nextCursor
        } while (true)
        return entries.sortedWith(compareByDescending<TavernFileEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    suspend fun inspectExistingInstallation(path: String): ExistingInstallation {
        val trimmed = path.trim()
        val absolute = if (trimmed.startsWith("~/")) TermuxContract.HOME_PATH + trimmed.removePrefix("~") else trimmed
        require(absolute.startsWith('/') && absolute.none { it.isISOControl() }) { "설치 폴더의 전체 경로를 입력해 주세요." }
        val progress = LocalProgressJournal("inspect-install", { localOperationProgress = it })
        progress.phase("기존 설치 검사", "폴더 구조·Git 정보·용량을 확인합니다. 이 단계에서는 원본을 변경하지 않습니다.")
        progress.item(absolute, "Termux 검사 응답을 기다립니다. 파일이 많으면 폴더 용량 계산에 시간이 걸릴 수 있습니다.")
        try {
            val result = runManager("inspect-install ${shellQuote(encodeFileArgument(absolute))}", 5 * 60_000L)
            if (!result.isSuccess) throw IllegalStateException(result.readableError())
            return FileManagementProtocol.installation(result.stdout).also {
                progress.completedItem("설치 구조·버전·폴더 용량 확인")
            }
        } finally { localOperationProgress = null }
    }

    /** Resolve the selected local folder directly: no duplicate SAF staging tree is created. */
    suspend fun stageInstallationFolder(uri: Uri): ExistingInstallation {
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri)) { "설치 폴더를 선택해 주세요." }
        return inspectExistingInstallation(localFolderPathForTree(uri.authority, DocumentsContract.getTreeDocumentId(uri),
            Environment.getExternalStorageDirectory().absolutePath))
    }

    suspend fun importExistingInstallation(path: String, mode: InstallationImportMode, replaceExisting: Boolean): TermuxCommandResult =
        runManager("import-install ${shellQuote(encodeFileArgument(path))} ${mode.argument} ${if (replaceExisting) "replace" else "empty"}", 45 * 60_000L)

    // Cancelling the selection must never delete the selected original installation.
    @Suppress("UNUSED_PARAMETER")
    suspend fun discardInstallationImport(sourcePath: String) = Unit

    suspend fun readSillyTavernTextFile(relativePath: String): TavernTextFile {
        val result = runManager("read-st-file ${shellQuote(encodeFileArgument(relativePath))}", 30_000)
        if (!result.isSuccess) throw IllegalStateException(result.readableError())
        check(!result.stdoutTruncated) { "파일 내용이 통신 중 잘렸습니다. 다시 열거나 외부 폴더에서 확인해 주세요." }
        return FileManagementProtocol.textFile(relativePath, result.stdout)
    }

    suspend fun saveSillyTavernTextFile(file: TavernTextFile, content: String): TermuxCommandResult = withContext(Dispatchers.IO) {
        require(file.revision.matches(Regex("[0-9a-f]{64}"))) { "파일을 다시 열어 주세요." }
        requireManagerAccess("write-st-file")
        ensureManagerDeployed() // A first-time deployment must not consume the one-shot transfer's deadline.
        val bytes = content.toByteArray(Charsets.UTF_8)
        OneShotSecretInput.forFile(bytes).use { source ->
            runExistingManager(privateFileWriteCommand(file.relativePath, file.revision, source, bytes.size), 30_000)
        }
    }

    suspend fun createSillyTavernFolder(parent: String, name: String): TermuxCommandResult =
        runManager("mkdir-st ${shellQuote(encodeFileArgument(fileChildPath(parent, name)))}", 30_000)

    suspend fun createSillyTavernFile(parent: String, name: String): TermuxCommandResult =
        runManager("create-st-file ${shellQuote(encodeFileArgument(fileChildPath(parent, name)))}", 30_000)

    suspend fun renameSillyTavernEntry(relativePath: String, newName: String): TermuxCommandResult =
        runManager("rename-st ${shellQuote(encodeFileArgument(relativePath))} ${shellQuote(encodeFileArgument(fileChildPath(relativePath.substringBeforeLast('/', ""), newName)))}", 30_000)

    fun trashReceipts(): List<String> = app.tavernbridge.launcher.model.TrashUndoGroup.parse(
        preferences.getString("last_trashed_group", null) ?: preferences.getString("last_trashed_entry", "").orEmpty())
    fun lastTrashedEntryId(): String = trashReceipts().lastOrNull().orEmpty()
    suspend fun readTrashPage(cursor: String): app.tavernbridge.launcher.model.TavernTrashPage {
        require(cursor.isEmpty() || app.tavernbridge.launcher.model.tavernTrashId.matches(cursor))
        val result = runManager("list-st-trash ${shellQuote(cursor)}", 30_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "휴지통 목록 응답이 잘렸습니다. 다시 열어 주세요." }
        return FileManagementProtocol.trashPage(result.stdout, cursor)
    }
    private fun storeTrashReceipts(ids: List<String>) {
        preferences.edit().remove("last_trashed_entry").putString("last_trashed_group", ids.joinToString("\n")).commit()
    }
    private fun removeTrashReceipt(id: String) {
        val ids = trashReceipts()
        if (id in ids) storeTrashReceipts(ids - id)
    }

    suspend fun trashSillyTavernEntry(relativePath: String, revision: String = "", appendUndo: Boolean = false): TermuxCommandResult {
        require(revision.isEmpty() || revision.matches(Regex("[a-f0-9]{64}")))
        val result = runManager("delete-st ${shellQuote(encodeFileArgument(relativePath))} ${shellQuote(revision)}", 30_000)
        if (result.isSuccess) {
            val id = result.stdout.lineSequence().firstOrNull { it.startsWith("trash_id=") }?.substringAfter('=')
            if (id != null && id.matches(Regex("[0-9]+-[a-f0-9-]{36}"))) {
                storeTrashReceipts(app.tavernbridge.launcher.model.TrashUndoGroup.success(trashReceipts(), id, appendUndo))
            }
        }
        return result
    }

    suspend fun restoreSillyTavernEntry(trashId: String): TermuxCommandResult {
        require(app.tavernbridge.launcher.model.tavernTrashId.matches(trashId))
        val result = runManager("restore-st-trash ${shellQuote(trashId)}", 30_000)
        if (result.isSuccess) removeTrashReceipt(trashId)
        return result
    }

    suspend fun previewSillyTavernFile(relativePath: String): TavernFilePreview {
        val result = runManager("preview-st-file ${shellQuote(encodeFileArgument(relativePath))}", 30_000)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "미리보기 응답이 잘렸습니다. 파일은 변경하지 않았습니다." }
        return FilePreviewParser.parse(relativePath, result.stdout)
    }

    suspend fun importSillyTavernFile(parent: String, uri: Uri): TermuxCommandResult {
        val destination = fileChildPath(parent, importStaging.displayNameCancellable(uri))
        val transfer = stageTransfer(uri, backup = false)
        // On timeout/process death the manager may still be reading; idle cleanup handles those later.
        return dispatchStagedTransfer(transfer, "import-st-file ${shellQuote(encodeFileArgument(destination))} ${shellQuote(transfer.name)}", 15 * 60_000L)
    }

    internal suspend fun cardUsers(): List<String> {
        val result=runManager("list-users",30_000)
        check(result.isSuccess && !result.stdoutTruncated) { result.readableError() }
        return result.stdout.lineSequence().map { it.split('\t') }.filter { it.size==3 && it[0]=="user" && it[2]=="1" }
            .map { String(java.util.Base64.getDecoder().decode(it[1]), Charsets.UTF_8) }.toList()
    }

    internal suspend fun cardPlan(user: String, names: List<String>): List<Pair<Boolean,String>> {
        require(names.size in 1..20)
        val args=(listOf(user)+names).joinToString(" ") { shellQuote(encodeFileArgument(it)) }
        val result=runManager("character-plan $args",30_000)
        check(result.isSuccess && !result.stdoutTruncated) { result.readableError() }
        return result.stdout.lineSequence().map { it.split('\t') }.filter { it.size==3 && it[0]=="plan" }
            .map { (it[1]=="1") to String(java.util.Base64.getDecoder().decode(it[2]),Charsets.UTF_8) }
            .toList().also { check(it.size==names.size) { "저장할 이름을 확인하지 못했어요." } }
    }

    internal suspend fun importSharedCard(user: String, card: app.tavernbridge.launcher.share.SharedCard, rename: Boolean): String {
        require(card.hash.matches(Regex("[a-f0-9]{64}")))
        val transfer=importStaging.stageCard(card.file)
        val args=listOf(encodeFileArgument(user),transfer.name,encodeFileArgument(card.label),card.hash,if(rename)"rename" else "skip")
            .joinToString(" ") { shellQuote(it) }
        val result=dispatchStagedTransfer(transfer,"import-character $args",120_000)
        check(result.isSuccess && !result.stdoutTruncated) { result.readableError() }
        val saved=result.stdout.lineSequence().single { it.startsWith("card_file=") }.substringAfter('=')
        return String(java.util.Base64.getDecoder().decode(saved),Charsets.UTF_8)
    }

    suspend fun importSillyTavernFolder(parent: String, uri: Uri): TermuxCommandResult {
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri)) { "가져올 폴더를 선택해 주세요." }
        val source = localFolderPathForTree(uri.authority, DocumentsContract.getTreeDocumentId(uri),
            Environment.getExternalStorageDirectory().absolutePath)
        val destination = fileChildPath(parent, source.substringAfterLast('/'))
        // Copy directly in Termux; no intermediate ZIP or duplicate shared-storage staging tree.
        return runManager(
            "import-st-folder ${shellQuote(encodeFileArgument(destination))} ${shellQuote(encodeFileArgument(source))}",
            45 * 60_000L,
        )
    }

    fun openSillyTavernDirectory(): Boolean = DirectoryAppLauncher(context).openRecommended()

    fun openSillyTavernFile(relativePath: String): Boolean {
        if (relativePath.startsWith('/') || relativePath.split('/').any { it == ".." }) return false
        val absolutePath = "${TermuxContract.HOME_PATH}/SillyTavern/$relativePath"
        val uri = Uri.Builder()
            .scheme("content")
            .authority("${TermuxContract.PACKAGE}.files")
            .path(absolutePath)
            .build()
        val extension = relativePath.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            clipData = ClipData.newRawUri(relativePath.substringAfterLast('/'), uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(view, "파일을 열 앱 선택").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
    }

    suspend fun backupStorageReady(verifySharedRead: Boolean = false): Boolean {
        val result = runManager("backup-storage-status", timeoutMillis = 30_000)
        if (!result.isSuccess) throw IllegalStateException(result.readableError())
        val ready = result.stdout.lineSequence().any { it == "backup_storage_ready=1" }
        // Legacy Android has no app-owned MediaStore Downloads API. Keep existing
        // backup access available; diagnosis explicitly states this check's limit.
        if (ready && verifySharedRead && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) verifySharedStorageRead()
        return ready
    }

    private suspend fun verifySharedStorageRead() {
        importStaging.withReadProbe { probe ->
            val result = runManager("verify-shared-read ${shellQuote(probe.transfer.name)} ${shellQuote(probe.token)}", 30_000)
            if (!result.isSuccess) throw IllegalStateException(result.readableError())
            check(!result.stdoutTruncated) { "[SHARED_STORAGE_READ_FAILED]\n저장소 읽기 검사 응답이 잘렸습니다. 다시 확인해 주세요." }
            SharedStorageProbe.requireReadable(result.stdout)
        }
    }

    suspend fun restoreBackup(fileName: String): TermuxCommandResult =
        runManager("restore ${shellQuote(fileName)}", timeoutMillis = 45 * 60_000L)

    suspend fun selectiveRestoreItems(fileName: String, cursor: Int = 0): app.tavernbridge.launcher.model.SelectiveRestorePage {
        require(app.tavernbridge.launcher.model.BackupRetentionPolicy.validFileName(fileName) && cursor in 0..100000)
        val result = runManager("restore-selection-list ${shellQuote(fileName)} $cursor", 2 * 60_000L)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "선택 복원 목록이 잘렸습니다. 다시 확인해 주세요." }
        return SelectiveRestoreParser.parse(result.stdout.lineSequence().filter {
            it.startsWith("restore_item\t") || it.substringBefore('=') in setOf("selection_format", "archive_revision", "installation_revision", "next_cursor", "candidate_count")
        }.joinToString("\n"))
    }

    suspend fun restoreSelected(fileName: String, page: app.tavernbridge.launcher.model.SelectiveRestorePage,
        choices: List<app.tavernbridge.launcher.model.SelectiveRestoreChoice>): TermuxCommandResult {
        require(app.tavernbridge.launcher.model.BackupRetentionPolicy.validFileName(fileName))
        require(page.archiveRevision.matches(Regex("[a-f0-9]{64}")) && page.installationRevision.matches(Regex("[a-f0-9]{64}")))
        val encoded = SelectiveRestoreParser.encodeChoices(choices)
        return runManager("restore-selected ${shellQuote(fileName)} ${page.archiveRevision} ${page.installationRevision} ${shellQuote(encoded)}", 45 * 60_000L)
    }

    suspend fun importBackup(uri: Uri): TermuxCommandResult {
        val transfer = stageTransfer(uri, backup = true)
        return dispatchStagedTransfer(transfer, "import-backup ${shellQuote(transfer.name)}", 45 * 60_000L)
    }

    internal suspend fun stagePcZip(uri: Uri, operation: String = "import-preview") =
        stageTransfer(uri, backup = true, progressOperation = operation)
    internal suspend fun importIntoEmptyInstallation(file: SharedImportStaging.Transfer) =
        dispatchStagedTransfer(file, "import-backup ${shellQuote(file.name)} '' empty-install-only", 45 * 60_000L)
    internal suspend fun pcZipName(uri: Uri) = importStaging.displayNameCancellable(uri).filterNot { it.isISOControl() }.take(180)
    internal fun discardPcZip(file: SharedImportStaging.Transfer) = importStaging.remove(file)

    private fun pcZipMapping(values: Map<String, String>): String {
        val json = org.json.JSONObject()
        for ((key, value) in values) json.put(key, value)
        return Base64.encodeToString(json.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    internal suspend fun previewPcZip(file: SharedImportStaging.Transfer, map: Map<String, String>?, impact: Boolean = false,
        archiveRevision: String? = null, includeAvatars: Boolean = true, plaintext: Boolean = false):
        Pair<PcZipPreview, TermuxCommandResult> {
        val mappingArg = map?.let { " " + shellQuote(pcZipMapping(it)) } ?: if (impact || archiveRevision != null) " ''" else ""
        val flag = (if (impact) " replace-impact" else if (archiveRevision != null) " merge-preview" else "") +
            (archiveRevision?.let { " " + shellQuote(it) } ?: "")
        require(includeAvatars || archiveRevision != null)
        val options = if (includeAvatars) "" else " skip-avatars"
        if (plaintext) importStaging.markPlainReader(file, finished = false)
        val result = runManager("import-preview ${shellQuote(file.name)}$mappingArg$flag$options", 45 * 60_000L)
        check(result.isSuccess) { result.readableError() }
        check(!result.stdoutTruncated) { "ZIP 미리보기 응답이 잘렸어요. 아무 파일도 바꾸지 않았어요." }
        val parsed = parsePcZipPreview(result.stdout)
        check(parsed.avatarsIncluded == includeAvatars) { "페르소나 그림 선택을 확인하지 못했어요. ZIP을 다시 확인해 주세요." }
        if (plaintext) importStaging.markPlainReader(file, finished = true)
        return parsed to result
    }

    internal suspend fun applyPcZip(file: SharedImportStaging.Transfer, preview: PcZipPreview, replace: Boolean): TermuxCommandResult {
        val args = if (replace) "import-backup ${shellQuote(file.name)} ${shellQuote(preview.archive)}" else {
            require(preview.canAdd)
            "import-merge ${shellQuote(file.name)} ${shellQuote(preview.archive)} ${shellQuote(preview.installation)} ${shellQuote(pcZipMapping(preview.profiles))}" +
                if (preview.avatarsIncluded) "" else " skip-avatars"
        }
        if (preview.fromEncrypted) importStaging.markPlainReader(file, finished = false)
        return dispatchStagedTransfer(file, args, 90 * 60_000L)
    }

    private suspend fun dispatchStagedTransfer(transfer: SharedImportStaging.Transfer, arguments: String, timeout: Long): TermuxCommandResult {
        try {
            operationCheckpoint()
            return runManager(arguments, timeout).also { importStaging.remove(transfer) }
        } catch (cancelled: UserOperationCancelled) {
            // Only thrown before dispatch or after a terminal 130 callback. A timeout/lost
            // callback deliberately leaves this staging file for idle cleanup.
            importStaging.remove(transfer)
            throw cancelled
        }
    }

    suspend fun repair(): TermuxCommandResult =
        runManager("repair", timeoutMillis = 30 * 60_000L)

    suspend fun repairAfterRuntimeSyncConsent(): TermuxCommandResult =
        runManager("repair --sync-runtime-libraries", timeoutMillis = 60 * 60_000L)

    suspend fun logs(): TermuxCommandResult =
        cleanServerLog(runExistingManager("server-logs 500", timeoutMillis = 20_000))

    suspend fun previousServerLogs(): TermuxCommandResult =
        cleanServerLog(runExistingManager("previous-server-logs 800", timeoutMillis = 20_000))

    private fun cleanServerLog(result: TermuxCommandResult) = result.copy(
        stdout = redactSensitiveText(WorkProgressParser.cleanTerminalText(result.stdout), maxLength = null))

    suspend fun operationHistory(): TermuxCommandResult =
        runExistingManager("history 300", timeoutMillis = 20_000)

    suspend fun diagnose(allowTermuxChecks: Boolean = true): DiagnosticReport {
        // A local-only settings report must neither poll nor publish into a Termux operation.
        val progress = LocalProgressJournal("diagnose", { if (allowTermuxChecks) localOperationProgress = it })
        progress.phase("Android 설정 검사", "Termux 설치·명령 권한·배터리 설정을 확인합니다.", 3)
        return try {
            val report = diagnoseWithProgress(progress, allowTermuxChecks)
            val installation = withContext(Dispatchers.IO) {
                runCatching { TermuxInstallationInspector(context).inspect() }.getOrNull()
            }
            val storageNotice = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) listOf(DiagnosticItem(
                id = "shared_read_probe",
                title = "공유 파일 실제 읽기 검사",
                value = "이 Android 버전에서는 지원하지 않음",
                status = DiagnosticStatus.INFO,
                detail = "Android 9 이하는 폴더 접근 상태만 확인합니다. 런처가 만든 파일을 Termux가 실제로 읽는 검사는 Android 10 이상에서 지원합니다.",
                recommendation = "파일 접근 문제가 있으면 Android 설정에서 Termux 저장소 권한과 termux-setup-storage 연결을 확인해 주세요.",
            )) else emptyList()
            report.copy(
                items = (report.items + installation?.diagnosticItems().orEmpty() + storageNotice).map { it.safeForDisplay() },
                copyOnlyDetails = report.copyOnlyDetails + (installation?.copyOnlyDetails() ?: emptyMap()),
            )
        } finally { if (allowTermuxChecks) localOperationProgress = null }
    }

    private suspend fun diagnoseWithProgress(progress: LocalProgressJournal, allowTermuxChecks: Boolean): DiagnosticReport {
        val items = mutableListOf<DiagnosticItem>()
        val termuxInstalled = executor.isTermuxInstalled()
        progress.completedItem("Termux 설치 확인")
        val permissionGranted = executor.hasRunCommandPermission()
        progress.completedItem("외부 명령 실행 권한 확인")
        items += DiagnosticItem(
            id = "launcher_version",
            title = "런처 버전",
            value = BuildConfig.VERSION_NAME,
            status = DiagnosticStatus.INFO,
        )
        items += DiagnosticItem(
            id = "termux",
            title = "Termux 설치",
            value = if (termuxInstalled) "설치됨" else "설치되지 않음",
            status = if (termuxInstalled) DiagnosticStatus.OK else DiagnosticStatus.ERROR,
            recommendation = if (termuxInstalled) "" else "F-Droid판 Termux를 설치하고 한 번 실행해 주세요.",
        )
        items += DiagnosticItem(
            id = "command_permission",
            title = "외부 명령 권한",
            value = if (permissionGranted) "허용됨" else "허용 필요",
            detail = if (permissionGranted) "런처가 Termux 관리 명령을 실행할 수 있습니다."
            else "Android 설정에서 Termux 환경 명령 실행 권한을 허용해 주세요.",
            status = if (permissionGranted) DiagnosticStatus.OK else DiagnosticStatus.ERROR,
            recommendation = if (permissionGranted) "" else "런처 앱 정보 → 권한 → 추가 권한에서 Termux 명령 실행을 허용해 주세요.",
        )

        if (termuxInstalled) {
            val excluded = termuxBatteryExemption()
            items += DiagnosticItem(
                id = "battery",
                title = "Termux 배터리 최적화",
                value = when (excluded) { true -> "제외됨"; false -> "최적화 대상"; null -> "확인할 수 없음" },
                detail = when (excluded) {
                    true -> "화면이 꺼진 뒤에도 서버가 유지될 가능성이 높습니다."
                    false -> "장시간 백그라운드 실행이 중단될 수 있습니다."
                    null -> "기기에서 배터리 최적화 예외 상태를 읽지 못했습니다."
                },
                status = when (excluded) { true -> DiagnosticStatus.OK; false -> DiagnosticStatus.WARNING; null -> DiagnosticStatus.INFO },
                recommendation = if (excluded == false) "Termux 배터리 설정을 ‘제한 없음’으로 바꾸고 제조사 절전 목록에서도 제외해 주세요." else "",
            )
            progress.completedItem("Termux 배터리 최적화 설정 확인")
        } else {
            progress.completedItem("Termux 미설치 확인 · 배터리 검사 생략")
        }

        if (!allowTermuxChecks || !termuxInstalled || !permissionGranted) {
            items += DiagnosticItem("termux_checks_skipped", "Termux 내부 검사", "실행하지 않음",
                when {
                    !termuxInstalled -> "Termux가 설치되어 있지 않아 Android 항목만 확인했어요."
                    !permissionGranted -> "외부 명령 권한이 없어 Android 항목만 확인했어요."
                    else -> "Termux 연결을 확인하기 전이라 Android 항목만 확인했어요."
                }, DiagnosticStatus.INFO, recommendation = "처음 설정에서 Termux 연결을 마친 뒤 다시 진단해 주세요.")
            return diagnosticReport(items)
        }

        // Long-running probes publish their own measured state; do not cover it with a local waiting card.
        localOperationProgress = null
        val result = runManager("diagnose", timeoutMillis = 120_000)
        if (!result.isSuccess) {
            items += DiagnosticItem(
                id = "diagnose_command",
                title = "Termux 환경 검사",
                value = "검사 실패",
                detail = result.readableError().take(500),
                status = DiagnosticStatus.ERROR,
            )
            return diagnosticReport(items)
        }

        val values = result.stdout.lineSequence().mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()
        fun value(key: String) = values[key].orEmpty()
        fun enabled(key: String) = value(key) == "1"
        fun decoded(key: String): String = try {
            String(Base64.decode(value(key), Base64.DEFAULT))
        } catch (_: Exception) {
            ""
        }
        fun toolItem(id: String, title: String, version: String) = DiagnosticItem(
            id = id,
            title = title,
            value = version.ifBlank { "설치되지 않음" },
            status = if (version.isBlank()) DiagnosticStatus.ERROR else DiagnosticStatus.OK,
        )

        val recovery = DoctorOutputParser.parse(result.stdout)
        if (recovery.recoveryPending) {
            items += DiagnosticItem(
                id = "restore_recovery",
                title = "중단된 복원",
                value = "기존 데이터 복구 필요",
                detail = recovery.recoveryMessage,
                status = DiagnosticStatus.ERROR,
                recommendation = "서버를 종료한 뒤 홈 또는 관리 화면의 점검·복구를 실행해 주세요. 자동 복구가 거부되면 보호사본을 지우지 말고 진단 내용을 확인해 주세요.",
            )
        }
        items += storageDiagnosticItem("termux_storage", "Termux 저장 공간", value("termux_free_bytes"))
        items += if (enabled("downloads_ready")) {
            storageDiagnosticItem("download_storage", "휴대폰 Download 백업 폴더", value("downloads_free_bytes"))
        } else {
            DiagnosticItem(
                "download_storage",
                "휴대폰 Download 백업 폴더",
                "아직 사용하지 않음",
                "백업 파일을 ‘내 파일 → Download’에 저장하려면 Termux에서 termux-setup-storage를 한 번 실행하세요. Android 저장공간을 연결하는 Termux 공식 명령이며, 백업 기능을 사용하지 않는다면 지금 설정하지 않아도 됩니다.",
                DiagnosticStatus.INFO,
                recommendation = "백업을 사용하려면 Termux에서 termux-setup-storage를 한 번 실행해 주세요.",
            )
        }
        items += DiagnosticItem(
            "github", "GitHub 연결", if (enabled("github_reachable")) "정상" else "연결 실패",
            status = if (enabled("github_reachable")) DiagnosticStatus.OK else DiagnosticStatus.ERROR,
            recommendation = if (enabled("github_reachable")) "" else "Wi-Fi 또는 모바일 데이터와 DNS/VPN 설정을 확인한 뒤 다시 진단해 주세요.",
        )
        val termuxRepositoryConfigured = enabled("termux_repo_configured") || value("termux_repo").isNotBlank()
        val termuxRepositoryReachable = enabled("termux_repo_reachable")
        items += DiagnosticItem(
            "termux_repo",
            "Termux 저장소",
            value = when {
                termuxRepositoryReachable -> "정상"
                termuxRepositoryConfigured -> "설정됨 · 응답 확인 필요"
                else -> "설정되지 않음"
            },
            detail = value("termux_repo").replace(context.filesDir.parent.orEmpty(), "~"),
            status = when {
                termuxRepositoryReachable -> DiagnosticStatus.OK
                termuxRepositoryConfigured -> DiagnosticStatus.WARNING
                else -> DiagnosticStatus.ERROR
            },
            recommendation = when {
                termuxRepositoryReachable -> ""
                termuxRepositoryConfigured -> "현재 미러는 설정되어 있습니다. Termux에서 pkg update가 정상 동작한다면 설정을 유지하고 네트워크 연결 후 다시 진단해 주세요."
                else -> "Termux에서 termux-change-repo로 사용 가능한 미러를 선택한 뒤 다시 진단해 주세요."
            },
        )
        items += toolItem("git", "Git", value("git_version"))
        items += toolItem("node", "Node.js", value("node_version"))
        items += toolItem("npm", "npm", value("npm_version"))
        items += DiagnosticItem(
            "node_requirement",
            "SillyTavern Node 요구 버전",
            value("node_required").ifBlank { "확인할 수 없음" },
            detail = "현재 설치: ${value("node_version").ifBlank { "없음" }}",
            status = when {
                value("node_required").isBlank() -> DiagnosticStatus.WARNING
                enabled("node_compatible") -> DiagnosticStatus.OK
                else -> DiagnosticStatus.ERROR
            },
        )
        items += DiagnosticItem(
            "st_folder", "SillyTavern 폴더", if (enabled("st_folder_ready")) "정상" else "설치 불완전",
            detail = "~/SillyTavern · ${value("st_branch").ifBlank { "브랜치 알 수 없음" }} · ${value("st_version").ifBlank { "버전 알 수 없음" }}",
            status = if (enabled("st_folder_ready")) DiagnosticStatus.OK else DiagnosticStatus.ERROR,
        )
        items += DiagnosticItem(
            "dependencies", "Node 패키지", if (enabled("dependencies_ready")) "정상" else "점검·복구 필요",
            status = if (enabled("dependencies_ready")) DiagnosticStatus.OK else DiagnosticStatus.WARNING,
            recommendation = if (enabled("dependencies_ready")) "" else "서버를 종료한 뒤 관리 → 설치 → 설치 점검·복구를 실행해 주세요.",
        )
        val dirtyCount = value("dirty_count").toIntOrNull() ?: 0
        val dirtyFiles = decoded("dirty_files_b64").lineSequence().map { it.trim() }.filter { it.isNotBlank() }.joinToString("\n")
        items += DiagnosticItem(
            "git_changes", "수정된 설치 파일", if (dirtyCount == 0) "없음" else "${dirtyCount}개",
            detail = dirtyFiles,
            status = if (dirtyCount == 0) DiagnosticStatus.OK else DiagnosticStatus.WARNING,
            recommendation = if (dirtyCount == 0) "" else "업데이트 전에 변경 내용을 확인하고, 필요하면 별도 백업 후 진행해 주세요.",
        )
        val reachable = enabled("server_reachable")
        val listening = enabled("port_listening")
        items += DiagnosticItem(
            "port", "서버 포트 ${configuredPort()}",
            when {
                reachable -> "SillyTavern 응답 중"
                listening -> "다른 프로세스가 사용 중"
                else -> "사용 가능"
            },
            status = when {
                reachable -> DiagnosticStatus.OK
                listening -> DiagnosticStatus.WARNING
                else -> DiagnosticStatus.INFO
            },
            recommendation = if (listening && !reachable) "설정에서 다른 포트를 선택하거나 해당 포트를 사용하는 프로세스를 종료해 주세요." else "",
        )
        val processCount = value("node_process_count").toIntOrNull() ?: 0
        items += DiagnosticItem(
            "node_process", "실행 중인 Node 서버", if (processCount > 0) "${processCount}개" else "없음",
            status = if (processCount > 0) DiagnosticStatus.OK else DiagnosticStatus.INFO,
        )
        val lastError = redactSecrets(decoded("last_error_b64"))
        val lastOperation = value("last_operation")
        val lastOperationErrorCode = value("last_error_code")
        items += DiagnosticItem(
            "last_operation",
            "최근 런처 작업",
            lastOperation.ifBlank { "기록 없음" },
            detail = if (lastOperationErrorCode.isBlank()) "오류 코드 없음" else "오류 코드 $lastOperationErrorCode",
            status = if (lastOperationErrorCode.isBlank()) DiagnosticStatus.INFO else DiagnosticStatus.WARNING,
            recommendation = LauncherErrorCode.recommendation(lastOperationErrorCode),
        )
        items += DiagnosticItem(
            "last_error", "최근 서버 오류", if (lastError.isBlank()) "발견되지 않음" else "확인 필요",
            detail = lastError,
            status = if (lastError.isBlank()) DiagnosticStatus.OK else DiagnosticStatus.WARNING,
            recommendation = if (lastError.isBlank()) "" else "서버 로그의 같은 시각을 확인하고, 오류 코드와 함께 진단 내용을 복사해 주세요.",
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            progress.phase("공유 파일 읽기 검사", "런처가 만든 작은 검사 파일을 Termux가 실제로 읽을 수 있는지 확인합니다.")
            items += try {
                verifySharedStorageRead()
                DiagnosticItem(
                    id = "shared_read_probe", title = "공유 파일 실제 읽기 검사", value = "정상",
                    detail = "런처가 만든 작은 Download 검사 파일을 Termux에서 읽고 내용 일치를 확인했습니다.",
                    status = DiagnosticStatus.OK,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticItem(
                    id = "shared_read_probe", title = "공유 파일 실제 읽기 검사", value = "접근 확인 필요",
                    detail = redactSecrets(error.message.orEmpty()).take(1_000),
                    status = DiagnosticStatus.WARNING,
                    recommendation = "Android 설정에서 Termux 파일 접근 권한과 저장소 연결을 확인해 주세요. 이 결과는 Termux가 직접 만든 기존 백업의 사용 가능 여부와는 별개입니다.",
                )
            }
        }
        progress.phase("진단 보고서 정리", "완료된 검사 결과를 진단 항목으로 정리합니다.", items.size.toLong())
        items.forEach { item ->
            val status = when (item.status) {
                DiagnosticStatus.OK -> "정상"
                DiagnosticStatus.WARNING -> "확인 필요"
                DiagnosticStatus.ERROR -> "오류 확인"
                DiagnosticStatus.INFO -> "정보 확인"
            }
            // Only the known item title/status is logged, never diagnostic values or credentials.
            progress.completedItem("${item.title} · $status")
        }
        val report = diagnosticReport(items, value("manager_version"))
        val chat = if (result.stdoutTruncated) null else runCatching { ChatScanPage.parse(result.stdout) }.getOrNull()
        return if (chat != null) report.withChat(chat) else if (enabled("chat_scan_pending"))
            report.copy(items = report.items + DiagnosticItem("chat_integrity", "채팅 파일", "점검·복구 후 검사해 주세요", status = DiagnosticStatus.INFO))
        else if (enabled("st_folder_ready") || enabled("chat_scan_unavailable"))
            report.copy(items = report.items + DiagnosticItem("chat_integrity", "채팅 파일", "검사하지 못했어요", status = DiagnosticStatus.INFO))
        else report
    }

    suspend fun chatScan(cursor: String): TermuxCommandResult = runManager(
        "chat-scan ${shellQuote(encodeFileArgument(cursor))}", 65_000)

    suspend fun repairChat(row: ChatDamage, mode: String): TermuxCommandResult {
        require(mode in setOf("restore-backup", "trim-tail", "rescue-copy", "candidate-copy"))
        val args = listOf(encodeFileArgument(row.path), row.revision, mode, encodeFileArgument(row.backup), row.backupRevision)
        return runManager("chat-repair " + args.joinToString(" ") { shellQuote(it) }, 180_000)
    }

    suspend fun undoChat(id: String): TermuxCommandResult {
        require(id.matches(Regex("[0-9]{1,16}-[a-f0-9-]{36}")))
        return runManager("chat-undo ${shellQuote(id)}", 180_000)
    }

    fun openServerLogTerminal() {
        requireVerifiedTermuxSetup()
        val serverLog = "${TermuxContract.HOME_PATH}/.st-launcher/logs/server.log"
        val legacyServerLog = "${TermuxContract.HOME_PATH}/.st-launcher/logs/sillytavern.log"
        val accessLog = "${TermuxContract.HOME_PATH}/SillyTavern/access.log"
        val command = buildString {
            append("mkdir -p ${shellQuote("${TermuxContract.HOME_PATH}/.st-launcher/logs")}")
            append(" && touch ${shellQuote(serverLog)} ${shellQuote(legacyServerLog)} ${shellQuote(accessLog)}")
            append("; printf '\\n실리태번 서버 로그를 실시간으로 표시합니다. 종료: Ctrl+C\\n\\n'")
            append("; tail -n 100 -F ${shellQuote(serverLog)} ${shellQuote(legacyServerLog)} ${shellQuote(accessLog)}")
        }
        executor.executeForegroundBash(
            command = command,
            label = "SillyTavern 서버 로그",
            description = "서버와 모델 API 출력을 실시간으로 표시합니다.",
        )
    }

    suspend fun readProgress(backendOnly: Boolean = false): WorkProgress? {
        if (!backendOnly) localOperationProgress?.let { return it }
        val command = buildString {
            append("if test -x ${shellQuote(TermuxContract.MANAGER_PATH)}; then ${shellQuote(TermuxContract.MANAGER_PATH)} progress; else cat ${shellQuote(TermuxContract.PROGRESS_PATH)} 2>/dev/null; fi || true")
            append("; printf '\\n'; cat ${shellQuote("${TermuxContract.HOME_PATH}/.st-launcher/run/progress-heartbeat.env")} 2>/dev/null || true")
            append("; printf '\\n'; sed 's/^/server_/' ${shellQuote("${TermuxContract.HOME_PATH}/.st-launcher/run/server-log-context.env")} 2>/dev/null || true")
            append("; printf '\\n__ST_LAUNCHER_SERVER_LOG__\\n'")
            append("; tail -c 20000 ${shellQuote("${TermuxContract.HOME_PATH}/.st-launcher/logs/server.log")} 2>/dev/null || true")
            append("; printf '\\n__ST_LAUNCHER_LOG__\\n'")
            append("; test -f ${shellQuote("${TermuxContract.HOME_PATH}/.st-launcher/logs/operation.log")}")
            append(" && tail -c 20000 ${shellQuote("${TermuxContract.HOME_PATH}/.st-launcher/logs/operation.log")} || true")
        }
        val result = runBash(
            command = command,
            label = "진행 상태 확인",
            description = "현재 작업의 진행 단계를 확인합니다.",
            timeoutMillis = 5_000,
        )
        if (!result.isSuccess || result.stdout.isBlank()) return null
        if (result.stdoutTruncated) return null
        return WorkProgressParser.parse(result.stdout)
    }

    fun openTermux(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(TermuxContract.PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }

    fun openTermuxDownload() {
        openUrl("https://f-droid.org/packages/com.termux/")
    }

    fun openLauncherPermissionSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openBatteryOptimizationSettings() {
        startSettingsIntent(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            fallbackPackage = TermuxContract.PACKAGE,
        )
    }

    fun openDeviceBatterySettings() {
        startSettingsIntent(
            Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL").apply {
                data = Uri.parse("package:${TermuxContract.PACKAGE}")
            },
            fallbackPackage = TermuxContract.PACKAGE,
        )
    }

    fun openTermuxAppSettings() {
        openAppSettings(TermuxContract.PACKAGE)
    }

    fun openDeviceStorageSettings() {
        context.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun openLauncherAppSettings() {
        openAppSettings(context.packageName)
    }

    fun openTermuxNotificationSettings() {
        openNotificationSettings(TermuxContract.PACKAGE)
    }

    fun openDownloadsFolder(): Boolean {
        val downloads = DocumentsContract.buildRootUri(
            "com.android.providers.downloads.documents",
            "downloads",
        )
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, downloads)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(picker)
            true
        }.getOrElse {
            picker.removeExtra(DocumentsContract.EXTRA_INITIAL_URI)
            runCatching {
                context.startActivity(picker)
                true
            }.getOrDefault(false)
        }
    }

    fun browserOptions(port: Int): List<BrowserOption> {
        val intent = browserIntent(port)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }
        val handlers = matches
            .mapNotNull { match ->
                val packageName = match.activityInfo?.packageName.orEmpty()
                if (packageName.isBlank()) null else BrowserOption(
                    packageName = packageName,
                    label = match.loadLabel(context.packageManager).toString().ifBlank { packageName },
                )
            }
            .distinctBy(BrowserOption::packageName)
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
        return listOf(
            BrowserOption(
                packageName = SYSTEM_URL_HANDLER,
                label = "Android 기본 열기",
            ),
        ) + handlers
    }

    fun preferredBrowser(port: Int): BrowserOption? {
        val savedPackage = preferences.getString("preferred_browser_package", null) ?: return null
        return browserOptions(port).firstOrNull { it.packageName == savedPackage }
            ?: run {
                preferences.edit().remove("preferred_browser_package").apply()
                null
            }
    }

    fun clearPreferredBrowser() {
        preferences.edit().remove("preferred_browser_package").apply()
    }

    fun savePreferredBrowser(port: Int, packageName: String): Boolean {
        if (browserOptions(port).none { it.packageName == packageName }) return false
        preferences.edit().putString("preferred_browser_package", packageName).apply()
        return true
    }

    fun openBrowser(port: Int, packageName: String? = null, rememberChoice: Boolean = false): Boolean {
        val intent = browserIntent(port).apply {
            if (!packageName.isNullOrBlank() && packageName != SYSTEM_URL_HANDLER) {
                setPackage(packageName)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            if (rememberChoice && !packageName.isNullOrBlank()) {
                preferences.edit().putString("preferred_browser_package", packageName).apply()
            }
            true
        }.getOrDefault(false)
    }

    fun setupCommand(): String = createTermuxSetupCommand()

    fun storageSetupCommand(): String = "termux-setup-storage"

    private fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun browserIntent(port: Int) = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("http://127.0.0.1:$port"),
    )

    private fun openNotificationSettings(packageName: String) {
        startSettingsIntent(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            },
            fallbackPackage = packageName,
        )
    }

    private fun openAppSettings(packageName: String) {
        startSettingsIntent(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            },
        )
    }

    private fun startSettingsIntent(intent: Intent, fallbackPackage: String? = null) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (missing: ActivityNotFoundException) {
            if (fallbackPackage != null) openAppSettings(fallbackPackage) else throw missing
        }
    }

    private suspend fun runManager(arguments: String, timeoutMillis: Long, backupRequestId: String = ""): TermuxCommandResult {
        try {
            requireManagerAccess(arguments)
            ensureManagerDeployed()
            return runManagedCommand(arguments, timeoutMillis, backupRequestId = backupRequestId).also {
                if (it.exitCode == 126 || it.exitCode == 127) managerDeploymentLock.withLock { managerDeployed = false }
            }
        } catch (error: Exception) {
            if (arguments == "doctor") recordEnvironmentCheckFailure(error)
            throw error
        }
    }

    private suspend fun runExistingManager(arguments: String, timeoutMillis: Long): TermuxCommandResult {
        return runManagedCommand(arguments, timeoutMillis)
    }

    private suspend fun runManagedCommand(arguments: String, timeoutMillis: Long, bootstrap: String = "", backupRequestId: String = ""): TermuxCommandResult {
        // Gate before beginDispatch: a setup failure must not look like a live operation.
        requireManagerAccess(arguments)
        val checkingEnvironment = arguments == "doctor"
        if (checkingEnvironment) termuxSetup = TermuxSetupState(TermuxSetupStatus.CHECKING)
        try {
            val operation = arguments.substringBefore(' ')
            val control = currentCoroutineContext().operationCancellationControl()
            control?.beginDispatch(operation)
            val requestId = control?.requestId.orEmpty()
            val command = "${bootstrap}ST_PORT=${configuredPort()} ST_LAUNCHER_VERSION=${shellQuote(BuildConfig.VERSION_NAME)} ST_BACKUP_REQUEST_ID=${shellQuote(backupRequestId)} ST_OPERATION_REQUEST_ID=${shellQuote(requestId)} ${shellQuote(TermuxContract.MANAGER_PATH)} $arguments"
            val result = runRawBash(
                command = command,
                label = "실리태번 관리",
                description = operation,
                timeoutMillis = timeoutMillis,
            )
            // A callback is the terminal acknowledgement. A timeout leaves the
            // dispatch recorded so cancellation/reconnection can still target it.
            control?.finishDispatch()
            if (result.exitCode == 130) throw UserOperationCancelled()
            if (checkingEnvironment) {
                val status = DoctorOutputParser.parseVerified(result)
                // Android permission can change while the callback is in flight.
                requireManagerAccess("doctor")
                preferences.edit().putBoolean("known_st_installation", status.sillyTavernInstalled).apply()
                termuxSetup = TermuxSetupState(TermuxSetupStatus.READY, "Termux 환경 검사와 기존 설치 상태를 확인했습니다.")
            }
            if (result.isSuccess && operation in setOf("doctor", "backup-storage-status", "verify-shared-read", "list-backups", "list-user-folders", "last-update-record", "safety-list")) {
                control?.checkpoint()
            }
            return result
        } catch (error: Exception) {
            if (checkingEnvironment) recordEnvironmentCheckFailure(error)
            throw error
        }
    }

    private suspend fun ensureManagerDeployed() = managerDeploymentLock.withLock {
        if (managerDeployed) return@withLock
        operationCheckpoint()
        val deployment = createManagerDeployment(TermuxContract.MANAGER_PATH.substringBeforeLast('/'),
            bundledManagerAssets, UUID.randomUUID().toString())
        val probe = runRawBash(deployment.probe, "관리 도구 확인", "관리 스크립트 무결성 확인", 30_000)
        check(probe.isSuccess) { probe.readableError() }
        if (probe.stdout.lineSequence().none { it == "assets_ready=1" }) {
            val transfer = ManagerDeploymentState()
            try {
                for ((index, command) in deployment.commands.withIndex()) {
                    operationCheckpoint()
                    transfer.dispatching()
                    val result = runRawBash(command, "관리 도구 준비", "관리 스크립트 전송", 30_000)
                    transfer.acknowledged(createsStaging = index == 0, succeeded = result.isSuccess,
                        removesStaging = index == deployment.commands.lastIndex)
                    check(result.isSuccess) { result.readableError() }
                }
                val verified = runRawBash(deployment.probe, "관리 도구 확인", "전송 결과 검증", 30_000)
                check(verified.isSuccess && verified.stdout.lineSequence().any { it == "assets_ready=1" }) {
                    "관리 스크립트 전송 결과를 확인하지 못했습니다. 다시 시도해 주세요."
                }
            } finally {
                if (transfer.canCleanStaging) withContext(NonCancellable) {
                    // Preserve the original failure/cancellation; a cleanup callback is optional.
                    // Never reach this while a chunk/install command may still be writing.
                    runCatching {
                        withTimeoutOrNull(5_000) {
                            runRawBash(deployment.cleanup, "관리 도구 정리", "완료된 전송 임시 파일 정리",
                                4_000, loginShell = false)
                        }
                    }
                }
            }
        }
        managerDeployed = true
    }

    private suspend fun stageTransfer(uri: Uri, backup: Boolean, progressOperation: String = if (backup) "import-backup" else "import-st-file"): SharedImportStaging.Transfer {
        operationCheckpoint()
        // Fail before copying gigabytes if Android's per-file access rules block Termux.
        verifySharedStorageRead()
        val started = System.currentTimeMillis()
        var activity = started
        var previousBytes = -1L
        var lastHistoryAt = 0L
        var lastHistoryBytes = -1L
        val history = ArrayDeque<String>()
        val clock = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
        fun amount(bytes: Long): String = if (bytes < 0) "전체 용량 확인 중" else
            if (bytes < 1_048_576L) "$bytes B" else String.format(Locale.KOREA, "%.1f MiB", bytes / 1_048_576.0)
        try {
            return importStaging.copy(uri, backup) { progress ->
                val now = System.currentTimeMillis()
                if (progress.bytes != previousBytes || progress.finished) activity = now
                previousBytes = progress.bytes
                if ((now - lastHistoryAt >= 2_000L && progress.bytes != lastHistoryBytes) || progress.finished) {
                    val name = redactSensitiveText(progress.name.filterNot {
                        it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
                    }, maxLength = 512)
                    history.addLast("[${clock.format(Date(now))}] ${if (progress.finished) "전달 파일 준비 완료" else "파일 복사"} · $name · ${amount(progress.bytes)} / ${amount(progress.total)}")
                    while (history.size > 8) history.removeFirst()
                    lastHistoryAt = now
                    lastHistoryBytes = progress.bytes
                }
                localOperationProgress = WorkProgress(
                    percent = 0,
                    phase = "가져올 파일 복사",
                    detail = "선택한 원본은 그대로 두고 Termux에 전달할 임시 파일을 복사합니다.",
                    operation = progressOperation,
                    progressMode = if (progress.total > 0) "bytes" else "indeterminate",
                    completedBytes = progress.bytes,
                    totalBytes = progress.total.coerceAtLeast(0),
                    completedFiles = if (progress.finished) 1 else 0,
                    totalFiles = 1,
                    currentItem = progress.name,
                    phaseStartedAtMillis = started,
                    operationStartedAtMillis = started,
                    heartbeatAtMillis = now,
                    activityAtMillis = activity,
                    logText = history.joinToString("\n"),
                )
            }
        } finally {
            localOperationProgress = null
        }
    }

    private suspend fun runBash(
        command: String,
        label: String,
        description: String,
        timeoutMillis: Long,
    ): TermuxCommandResult {
        ensureTermuxSetup()
        return runRawBash(command, label, description, timeoutMillis)
    }

    private fun setupPrerequisites(): TermuxSetupState? = TermuxSetupProbe.prerequisites(
        installed = executor.isTermuxInstalled(),
        permissionGranted = executor.hasRunCommandPermission(),
    )

    private fun ensureTermuxSetup() = requireVerifiedTermuxSetup()

    private suspend fun requireManagerAccess(arguments: String) {
        // Wait for the existing doctor (never launch a new one), then recheck Android privileges
        // and the live result. Loss of permission or absence must never be treated as ready.
        while (true) {
            val installed = executor.isTermuxInstalled()
            val granted = executor.hasRunCommandPermission()
            val blocked = TermuxCommandAccess.blockedState(arguments, termuxSetup, installed, granted) ?: return
            if (!installed || !granted) termuxSetup = blocked
            else if (TermuxCommandAccess.waitsForInventory(arguments, blocked)) {
                TermuxCommandAccess.awaitInventoryCheck(arguments, setupUpdates)
                continue
            }
            // Never replace a newer verified result with a stale blocked snapshot.
            throw IllegalStateException("[TERMUX_SETUP_REQUIRED]\n" + blocked.detail.ifBlank { "Termux 연결을 먼저 확인해 주세요." })
        }
    }

    private fun recordEnvironmentCheckFailure(error: Exception) {
        if (TermuxCommandAccess.keepsVerifiedResponse(termuxSetup, error)) return
        val classified = if (error is CancellationException)
            TermuxSetupState(TermuxSetupStatus.UNVERIFIED) else TermuxSetupProbe.failure(error.message)
        termuxSetup = classified.copy(detail = redactSensitiveText(error.message.orEmpty(), maxLength = 3_000)
            .ifBlank { classified.detail })
        runCatching { setupPrerequisites() }.getOrNull()?.let { termuxSetup = it }
    }

    private fun requireVerifiedTermuxSetup() {
        setupPrerequisites()?.let { termuxSetup = it }
        check(termuxSetup.verified) {
            "[TERMUX_SETUP_REQUIRED]\n" + termuxSetup.detail.ifBlank { "Termux 연결을 먼저 확인해 주세요." }
        }
    }

    /** Callers enforce fresh Android prerequisites; doctor itself establishes readiness. */
    private suspend fun runRawBash(
        command: String,
        label: String,
        description: String,
        timeoutMillis: Long,
        callbackId: String = UUID.randomUUID().toString(),
        loginShell: Boolean = true,
    ): TermuxCommandResult {
        val result = awaitTermuxCommandResult(callbackId, timeoutMillis, TermuxResultBus.results) {
            executor.executeBash(callbackId, checkedTermuxCommand(command), label, description, loginShell)
        }
        if (!result.isSuccess && TermuxSetupProbe.externalAppsDisabled(result.stderr + "\n" + result.errorMessage)) {
            termuxSetup = TermuxSetupProbe.failure(result.stderr + "\n" + result.errorMessage)
        }
        return result
    }

    internal suspend fun pingServer(port: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            val connection = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
            connection.connectTimeout = 1_000
            connection.readTimeout = 1_000
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.useCaches = false
            try {
                connection.connect()
                connection.responseCode in 200..499
            } finally { connection.disconnect() }
        } catch (_: Exception) {
            false
        }
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private fun nowText(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date())

    private fun diagnosticReport(
        items: List<DiagnosticItem>,
        managerVersion: String = "",
    ): DiagnosticReport = DiagnosticReport(
        checkedAt = nowText(),
        items = items,
        copyOnlyDetails = linkedMapOf(
            "빌드 코드" to BuildConfig.VERSION_CODE.toString(),
            "관리 스크립트" to managerVersion.ifBlank { "확인할 수 없음" },
        ),
    )

    private fun redactSecrets(text: String): String = redactSensitiveText(text)
}
