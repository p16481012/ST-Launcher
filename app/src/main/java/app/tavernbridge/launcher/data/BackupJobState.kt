package app.tavernbridge.launcher.data

import android.content.Context
import app.tavernbridge.launcher.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal data class AutoResult(val time: Long, val kind: String, val detail: String, val code: String = "", val size: Long = 0) {
    val label get() = when(kind) {
        "ok" -> "성공"
        "server" -> "건너뜀 · 서버 켜짐"
        "busy" -> "건너뜀 · 다른 작업 중"
        "not_ready" -> "건너뜀 · $detail"
        else -> "실패 · $detail"
    }
}

internal object JobPolicy {
    val revision = Regex("[a-f0-9]{64}")
    fun receipt(output: String): Pair<String, String>? {
        val raw = output.lineSequence().filter { it.startsWith("backup_receipt=") }.singleOrNull()?.substringAfter('=') ?: return null
        val name = raw.substringBefore('|')
        val rev = raw.substringAfter('|', "")
        return if (BackupRetentionPolicy.validFileName(name) && revision.matches(rev)) name to rev else null
    }
    data class Delivered(val receipt: Pair<String,String>, val atMillis: Long, val size: Long)
    fun delivered(output: String, now: Long, clockRolledBackSinceClaim: Boolean = false): Delivered? {
        val r = receipt(output) ?: return null
        fun single(key: String) = output.lineSequence().filter { it.startsWith("$key=") }.singleOrNull()?.substringAfter('=')?.toLongOrNull()
        val sec = single("completed_at")?.takeIf {
            it in 1..99_999_999_999L && (it <= now / 1000 || clockRolledBackSinceClaim)
        } ?: return null
        val bytes = single("size")?.takeIf { it > 0 } ?: return null
        return Delivered(r,sec * 1000L,bytes)
    }
    // 7-day work has a 2-day flex. A redelivery in the same window must not
    // duplicate a recent ZIP; an older recovered receipt is not this week's backup.
    fun recentPublication(at: Long, now: Long) = at > 0 && now >= at && now - at < BackupClock.COOLDOWN
    const val HANDOFF_TTL = 5 * 60_000L
    const val OBSERVE_LIMIT = 24 * 3_600_000L
    fun claimAllowed(lastHandoff: Long, now: Long) = lastHandoff <= now && !recentPublication(lastHandoff, now)
    /** Persist the recovery worker before sending the only mutating command.
     * A DB/scheduler error, stopped job or changed user preference cannot
     * accidentally start ZIP creation. The observer never calls this. */
    suspend fun handoff(observe: suspend () -> Unit, enabled: () -> Boolean,
                        abandon: suspend () -> Unit, dispatch: suspend () -> Unit) {
        observe()
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (enabled()) dispatch() else abandon()
    }
    // Absence of a receipt is never a reason to send a second backup command.
    // Unknown includes the brief interval between Android delivery and the shell claim.
    fun observed(status: String, age: Long): Pair<String,String>? = when (status) {
        "server", "busy" -> status to ""
        "expired" -> "failed" to "AUTO_HANDOFF_EXPIRED"
        "unconfirmed", "missing_or_changed" -> "failed" to "AUTO_UNCONFIRMED"
        "unknown" -> if (age < HANDOFF_TTL + 5*60_000) null else "failed" to "AUTO_HANDOFF_EXPIRED"
        "running", "unavailable", "" -> if (age < OBSERVE_LIMIT) null else "failed" to "AUTO_UNCONFIRMED"
        else -> if (status.matches(Regex("failure_[1-9][0-9]{0,2}"))) {
            "failed" to when (status.removePrefix("failure_")) {
                "58" -> "BACKUP_NO_SPACE"; "60" -> "BACKUP_SOURCE_CHANGED"; "130" -> "OPERATION_CANCELLED"
                else -> "BACKUP_CREATE_FAILED"
            }
        } else "failed" to "AUTO_UNCONFIRMED"
    }
    fun failureDetail(code: String) = when (code) {
        "AUTO_BACKGROUND_DENIED" -> "Android가 백그라운드에서 Termux 작업 시작을 막았어요. 런처에서 지금 백업을 눌러 주세요."
        "AUTO_HANDOFF_EXPIRED" -> "Android가 작업 전달을 미뤄 이번 백업을 시작하지 않았어요."
        "BACKUP_NO_SPACE" -> "저장 공간이 부족해요."
        "BACKUP_SOURCE_CHANGED" -> "백업하는 동안 원본 파일이 바뀌었어요."
        "BACKUP_CREATE_FAILED" -> "ZIP을 만들지 못했어요. 작업 기록에서 원인을 확인해 주세요."
        "OPERATION_CANCELLED" -> "백업이 중단됐어요."
        "AUTO_NOT_STARTED" -> "Termux 연결을 확인하지 못해 백업을 시작하지 않았어요."
        else -> "자동 백업의 저장 결과를 확인하지 못했어요. Download 폴더와 작업 기록을 확인해 주세요."
    }
    fun failureNotice(detail: String) = detail.trimEnd().trimEnd('.', '!', '?') + ". 눌러서 확인해 주세요."
    fun backgroundDenied(error: Throwable) = generateSequence(error) { it.cause }
        .take(8).any { it.javaClass.simpleName in setOf("ForegroundServiceStartNotAllowedException", "BackgroundServiceStartNotAllowedException") ||
            it is IllegalStateException && listOf("not allowed to start service", "startforegroundservice() not allowed", "background execution not allowed").any { needle -> it.message?.contains(needle,true) == true } }
    fun freshRequest(full: Boolean, includeSecrets: Boolean) = BackupRequest(java.util.UUID.randomUUID().toString(),
        setOf(if (full) BackupCategory.FULL else BackupCategory.USER_DATA),includeSecrets,emptySet())
    fun prune(backups: List<BackupArchive>, receipts: Map<String,String>, notes: Map<String,BackupAnnotation>, keep: Int): List<BackupArchive> {
        if (keep !in listOf(2,4,8)) return emptyList()
        return backups.filter { archive -> revision.matches(archive.revision) && receipts[archive.fileName] == archive.revision &&
            notes[archive.fileName]?.let { it.trusted && !it.pinned && it.createdRevision.isEmpty() } == true }
            .sortedByDescending { it.fileName }.drop(keep)
    }
    fun repeatedSkips(rows: List<AutoResult>): Boolean = rows.takeWhile { it.kind == "server" }.let {
        it.size >= 2 && it.first().time - it.last().time >= 5L * 86_400_000
    }
    fun reminderKey(r: BackupReminderState, now: Long, installed: Boolean): String? =
        r.notice(now,installed)?.let { "${r.interval.name}:${it.lastBackupAtMillis}:${r.snoozedUntilMillis}" }
}

internal class BackupJobState(context: Context) {
    val prefs = context.getSharedPreferences("backup_jobs", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("enabled",false)
    val phone get() = prefs.getBoolean("phone",true)
    val failNotice get() = prefs.getBoolean("failure_notice",false)
    val keep get() = prefs.getInt("keep",4).takeIf { it in listOf(2,4,8) } ?: 4
    val full get() = prefs.getBoolean("full",false)
    fun receipts(): Map<String,String> = prefs.all.filterKeys { it.startsWith("auto:") }
        .mapNotNull { (key,value) -> (value as? String)?.let { key.removePrefix("auto:") to it } }.toMap()
    fun history(): List<AutoResult> = runCatching {
        val rows = JSONArray(prefs.getString("history","[]"))
        (0 until minOf(rows.length(),10)).map { rows.getJSONObject(it).let { o ->
            AutoResult(o.getLong("time"),o.getString("kind"),o.getString("detail"),o.optString("code"),o.optLong("size"))
        } }
    }.getOrDefault(emptyList())
    val lastFailure get() = prefs.getLong("failure_time",0L).takeIf { it > 0 }?.let { AutoResult(it, "failed",
        prefs.getString("failure_detail","").orEmpty(),prefs.getString("failure_code","").orEmpty()) }
    fun record(row: AutoResult, receipt: Pair<String,String>? = null, clearPending: Boolean = false, publishedRequest: String? = null) {
        val rows = JSONArray()
        // Normally the newest observation goes first (also after a user clock adjustment).
        // Only a recovered publication can predate outcomes we have already observed.
        val observations = listOf(row) + history()
        val ordered = if (receipt == null) observations else observations.sortedByDescending { it.time }
        ordered.take(10).forEach { rows.put(JSONObject().put("time",it.time).put("kind",it.kind)
            .put("detail",it.detail).put("code",it.code).put("size",it.size)) }
        val edit = prefs.edit().putString("history",rows.toString())
        if (receipt != null) {
            edit.putString("auto:" + receipt.first, receipt.second)
            if (publishedRequest != null) edit.putString("prune_after", "$publishedRequest|${receipt.first}|${receipt.second}")
        }
        if (clearPending) edit.remove("pending")
        if (row.kind == "failed") edit.putLong("failure_time",row.time).putString("failure_detail",row.detail).putString("failure_code",row.code)
        if (row.kind == "ok") {
            edit.putLong("last_publication",maxOf(row.time,prefs.getLong("last_publication",0L)))
            if (row.time >= prefs.getLong("failure_time",0L)) edit.remove("failure_time").remove("failure_detail").remove("failure_code")
        }
        check(edit.commit())
    }
    companion object { val annotationGate = Mutex(); val receiptGate = Mutex() }
}

