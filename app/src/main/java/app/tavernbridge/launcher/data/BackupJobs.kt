package app.tavernbridge.launcher.data

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import app.tavernbridge.launcher.MainActivity
import app.tavernbridge.launcher.R
import app.tavernbridge.launcher.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

internal object BackupJobs {
    const val OPEN = "app.tavernbridge.launcher.OPEN_BACKUPS"
    const val DUE = "backup-due"
    const val AUTO = "backup-activity"
    const val FAILURE = "backup-failure"
    const val REMINDER_ID = 2131
    private const val AUTO_WORK = "auto-backup"
    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        listOf(Triple(DUE,"백업 시기 알림",NotificationManager.IMPORTANCE_DEFAULT),
            Triple(AUTO,"자동 백업 진행",NotificationManager.IMPORTANCE_LOW),
            Triple(FAILURE,"자동 백업 실패",NotificationManager.IMPORTANCE_DEFAULT)).forEach { (id,label,level) ->
            nm.createNotificationChannel(NotificationChannel(id,label,level))
        }
    }
    fun allowed(c: Context, channel: String): Boolean {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return false
        return (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(c,Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            nm.areNotificationsEnabled() && nm.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
    }
    fun builder(c: Context, id: String, title: String, body: String): NotificationCompat.Builder {
        channels(c)
        val intent = Intent(c,MainActivity::class.java).setAction(OPEN).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(c,id).setSmallIcon(R.drawable.ic_launcher_tile).setContentTitle(title).setContentText(body)
            .setContentIntent(PendingIntent.getActivity(c,2161,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true).setOnlyAlertOnce(true)
    }
    @Suppress("MissingPermission")
    fun notify(c: Context, id: Int, channel: String, title: String, body: String): Boolean {
        channels(c)
        if (!allowed(c,channel)) return false
        val nm = c.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching {
            val b = builder(c,channel,title,body)
            // Android may delay the next status check. A stale progress sample
            // must not leave an apparently running job on the phone indefinitely.
            if (channel == AUTO) b.setTimeoutAfter(15 * 60_000L)
            nm.notify(id,b.build())
        }.isSuccess
    }
    data class Checked(val request: BackupRequest, val done: JobPolicy.Delivered?, val status: String)

    /** Foreground and worker may collect the same callback. Only the owner of the
     * pending UUID writes history; never execute, prune or change user choices here. */
    suspend fun recoverPublished(c: Context, repo: LauncherRepository, requested: BackupRequest? = null): Checked? =
        withContext(Dispatchers.IO) { BackupJobState.receiptGate.withLock {
            val s = BackupJobState(c)
            val pending = BackupRequestCodec.decode(s.prefs.getString("pending",null))
            val request = requested ?: pending ?: return@withLock null
            val result = repo.automaticReceipt(request.id)
            check(result.isSuccess && !result.stdoutTruncated)
            val now = System.currentTimeMillis()
            val clockRolledBack = pending?.id == request.id && s.prefs.getString("handoff_id",null) == request.id &&
                s.prefs.getLong("handoff_at",0L) > now
            val done = JobPolicy.delivered(result.stdout,now,clockRolledBack)
            if (done != null && pending?.id == request.id) {
                // First persist the reminder, then acknowledge the pending UUID.
                // Repeating the former after a process death is idempotent.
                BackupReminderStore(c).recordSuccessful(request,minOf(now,done.atMillis),now)
                s.record(AutoResult(done.atMillis,"ok",done.receipt.first,size=done.size),done.receipt,true,request.id)
                if (s.lastFailure == null) c.getSystemService(NotificationManager::class.java)?.cancel(2133)
            }
            val status = result.stdout.lineSequence().firstOrNull { it.startsWith("auto_status=") || it.startsWith("auto_skip=") }
                ?.substringAfter('=').orEmpty()
            Checked(request,done,status)
        } }

    fun reconcile(c: Context, update: Boolean = false) {
        val wm = WorkManager.getInstance(c)
        val store = BackupJobState(c)
        // A process can die after writing the claim but before enqueuing its observer.
        // Resume receipt checks only; never dispatch from app startup or the observer.
        BackupRequestCodec.decode(store.prefs.getString("pending",null))?.let {
            if (store.prefs.getString("handoff_id",null) == it.id) observe(c,it.id)
        }
        if (store.enabled) {
            val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(7,TimeUnit.DAYS,2,TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresDeviceIdle(true).setRequiresStorageNotLow(true).build()).build()
            wm.enqueueUniquePeriodicWork(AUTO_WORK,if (update) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,request)
        } else wm.cancelUniqueWork(AUTO_WORK)
        if (BackupReminderStore(c).load().enabled && store.phone) {
            wm.enqueueUniquePeriodicWork("backup-reminder",ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<BackupDueWorker>(6,TimeUnit.HOURS).build())
        } else {
            wm.cancelUniqueWork("backup-reminder")
            c.getSystemService(NotificationManager::class.java)?.cancel(REMINDER_ID)
            store.prefs.edit().remove("due_token").apply()
        }
    }

    fun observe(c: Context, id: String): Operation {
        val task = OneTimeWorkRequestBuilder<AutoBackupReceiptWorker>()
            .setInputData(workDataOf("id" to id)).setInitialDelay(1,TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR,2,TimeUnit.MINUTES).build()
        return WorkManager.getInstance(c).enqueueUniqueWork("auto-result-$id",ExistingWorkPolicy.KEEP,task)
    }

    fun record(c: Context, s: BackupJobState, kind: String, detail: String, code: String = "", clear: Boolean = false) {
        s.record(AutoResult(System.currentTimeMillis(),kind,detail,code),clearPending=clear)
        if (kind=="failed" && s.failNotice) notify(c,2133,FAILURE,"자동 백업을 하지 못했어요",JobPolicy.failureNotice(detail))
    }
}

class BackupDueWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c,p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val c = applicationContext
        val s = BackupJobState(c)
        val repo = LauncherRepository(c)
        val key = JobPolicy.reminderKey(BackupReminderStore(c).load(),System.currentTimeMillis(),repo.hasKnownInstallation() && repo.baseStatus().termuxInstalled)
        deliver(c,s,key)
        Result.success()
    }
    companion object {
    internal fun deliver(c: Context,s: BackupJobState,key: String?) {
        if (key == null || !s.phone) {
            c.getSystemService(NotificationManager::class.java)?.cancel(BackupJobs.REMINDER_ID)
            s.prefs.edit().remove("due_token").apply()
        } else if (key != s.prefs.getString("due_token",null) && BackupJobs.notify(c,BackupJobs.REMINDER_ID,BackupJobs.DUE,
            "백업할 때가 됐어요","눌러서 마지막 백업을 확인해 주세요.")) s.prefs.edit().putString("due_token",key).apply()
    }
    }
}

class AutoBackupWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c,p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val c = applicationContext
        val s = BackupJobState(c)
        if (!s.enabled) return@withContext Result.success()
        val repo = LauncherRepository(c)
        fun record(kind: String, detail: String, code: String = "") = BackupJobs.record(c,s,kind,detail,code)
        var mine: BackupRequest? = null
        var attempted = false
        suspend fun failBeforeStart(code: String) = BackupJobState.receiptGate.withLock {
            val owner = mine?.id
            val current = BackupRequestCodec.decode(s.prefs.getString("pending",null))?.id
            if (owner == null || owner == current) BackupJobs.record(c,s,"failed",JobPolicy.failureDetail(code),code,clear=owner!=null)
        }
        try {
            val base = repo.baseStatus()
            if (!base.termuxInstalled || !base.commandPermissionGranted || !repo.hasKnownInstallation()) {
                record("not_ready","Termux 연결 확인 필요"); return@withContext Result.success()
            }
            if (base.termuxBatteryUnrestricted != true) {
                record("not_ready","Termux 배터리 제한","BATTERY"); return@withContext Result.success()
            }
            // No launcher FGS (including for progress). All potentially long compression
            // belongs to the official Termux RUN_COMMAND session, never to this worker.
            val finished = withTimeoutOrNull(150_000) {
                val env = repo.inspect()
                val checked = BackupJobs.recoverPublished(c,repo)
                val now = System.currentTimeMillis()
                val clockChanged = BackupJobState.receiptGate.withLock {
                    BackupClock.skipIfChanged(c,s,now) { id ->
                        try {
                            repo.automaticReceipt(id).takeIf { it.isSuccess && !it.stdoutTruncated }?.stdout
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    }
                }
                if (clockChanged) {
                    if (checked != null && checked.done == null && s.prefs.getString("handoff_id",null) == checked.request.id)
                        BackupJobs.observe(c,checked.request.id)
                    return@withTimeoutOrNull true
                }
                if (JobPolicy.recentPublication(s.prefs.getLong("last_publication",0L),now)) return@withTimeoutOrNull true
                if (env.operationActive || env.recoveryPending) { record("busy",""); return@withTimeoutOrNull true }
                if (checked != null && checked.done == null && s.prefs.getString("handoff_id",null) == checked.request.id) {
                    BackupJobs.observe(c,checked.request.id)
                    // Reconcile this claim first. A late result may have published a ZIP.
                    return@withTimeoutOrNull true
                }
                if (checked?.status == "unconfirmed" || checked != null && checked.done == null && checked.status.isEmpty()) {
                    BackupJobs.record(c,s,"failed",JobPolicy.failureDetail("AUTO_UNCONFIRMED"),"AUTO_UNCONFIRMED",true)
                    return@withTimeoutOrNull true
                }
                if (env.processRunning || env.serverReachable) { record("server",""); return@withTimeoutOrNull true }
                if (checked?.status == "unavailable" || !env.sillyTavernInstalled || !repo.backupStorageReady()) {
                    record("not_ready","백업 저장공간이나 설치 상태 확인 필요"); return@withTimeoutOrNull true
                }
                val request = JobPolicy.freshRequest(s.full,ThemePreferences(c).loadDisplay().includeSecretsByDefault)
                val claimed = BackupJobState.receiptGate.withLock {
                    if (!s.enabled || s.prefs.contains("pending") || BackupClock.fenceActive(c,s,now) ||
                        JobPolicy.recentPublication(s.prefs.getLong("last_publication",0L),now) ||
                        !JobPolicy.claimAllowed(s.prefs.getLong("handoff_at",0L),now)) false
                    else {
                        check(BackupClock.clearFence(s.prefs.edit()).putString("pending",BackupRequestCodec.encode(request))
                            .putString("handoff_id",request.id).putLong("handoff_at",now).commit())
                        true
                    }
                }
                if (claimed) {
                    mine = request
                    // Persist the read-only successor before we hand off. An accepted
                    // startService is not proof that a single byte has been archived.
                    JobPolicy.handoff(observe={ BackupJobs.observe(c,request.id).result.get(15,TimeUnit.SECONDS) },
                        enabled={ s.enabled },abandon={
                        BackupJobState.receiptGate.withLock {
                            if (BackupRequestCodec.decode(s.prefs.getString("pending",null))?.id == request.id)
                                check(s.prefs.edit().remove("pending").remove("handoff_at").remove("handoff_id").commit())
                        }
                    },dispatch={ attempted = true; repo.dispatchAutomaticBackup(request,(now + JobPolicy.HANDOFF_TTL)/1000L) })
                }
                true
            }
            if (finished == null && !attempted) failBeforeStart("AUTO_NOT_STARTED")
        } catch (e: CancellationException) { throw e } catch (error: Exception) {
            val code = when {
                JobPolicy.backgroundDenied(error) -> "AUTO_BACKGROUND_DENIED"
                !attempted -> "AUTO_NOT_STARTED"
                else -> "AUTO_UNCONFIRMED"
            }
            // startService denial is synchronous: no command was accepted. Otherwise
            // leave the UUID to its observer; never redispatch to guess the outcome.
            if (!attempted || code == "AUTO_BACKGROUND_DENIED") {
                failBeforeStart(code)
            } else Log.w("AutoBackup","Scheduled check of an unconfirmed handoff")
        }
        Result.success()
    }
}

