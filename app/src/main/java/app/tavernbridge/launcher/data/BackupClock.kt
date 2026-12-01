package app.tavernbridge.launcher.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings

/** Wall time determines calendar scheduling. Only after a confirmed previous outcome
 * can a backwards jump re-anchor the duplicate guard. Never dispatch in that invocation. */
internal object BackupClock {
    const val COOLDOWN = 5L * 86_400_000L
    private const val FENCE_ORIGINAL = "clock_original_at"
    private const val FENCE_ELAPSED = "clock_reset_elapsed"
    private const val FENCE_BOOT = "clock_reset_boot"
    private const val CLOCK_CODE = "AUTO_CLOCK_CHANGED"

    fun isFuture(handoff: Long, publication: Long, now: Long) = maxOf(handoff, publication) > now

    fun terminal(output: String, now: Long, futureHandoff: Boolean): Boolean {
        if (JobPolicy.delivered(output, now, futureHandoff) != null) return true
        val status = output.lineSequence().filter { it.startsWith("auto_status=") || it.startsWith("auto_skip=") }
            .singleOrNull()?.substringAfter('=') ?: return false
        return status in setOf("server", "busy", "expired", "missing_or_changed") ||
            status.matches(Regex("failure_[1-9][0-9]{0,2}"))
    }

    fun fenceActive(now: Long, before: Long, elapsed: Long, startElapsed: Long, sameBoot: Boolean): Boolean =
        JobPolicy.recentPublication(before, now) ||
            (sameBoot && startElapsed >= 0 && elapsed >= startElapsed && elapsed - startElapsed < COOLDOWN)

    private fun boot(c: Context): Int = try {
        Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: SecurityException) { -1 } // Wall-clock guards still apply if this OEM hides the counter.

    fun clearFence(edit: SharedPreferences.Editor): SharedPreferences.Editor =
        edit.remove(FENCE_ORIGINAL).remove(FENCE_ELAPSED).remove(FENCE_BOOT)

    fun fenceActive(c: Context, s: BackupJobState, now: Long): Boolean {
        if (!s.prefs.contains(FENCE_ORIGINAL)) return false
        val currentBoot = boot(c)
        return fenceActive(now, s.prefs.getLong(FENCE_ORIGINAL, 0), SystemClock.elapsedRealtime(),
            s.prefs.getLong(FENCE_ELAPSED, -1), currentBoot >= 0 && currentBoot == s.prefs.getInt(FENCE_BOOT, -1))
    }

    /** Called under receiptGate, after normal pending-receipt recovery. The remote read must
     * be for the saved UUID; no human-facing date or unrelated receipt can authorize a reset. */
    suspend fun skipIfChanged(c: Context, s: BackupJobState, now: Long,
                              readStatus: suspend (String) -> String?): Boolean {
        val handoff = s.prefs.getLong("handoff_at", 0)
        val publication = s.prefs.getLong("last_publication", 0)
        if (!isFuture(handoff, publication, now)) return false
        val id = s.prefs.getString("handoff_id", null)
        val confirmed = !s.prefs.contains("pending") && id != null &&
            readStatus(id)?.let { terminal(it, now, handoff > now) } == true
        val detail = if (confirmed) "휴대폰 시각이 과거로 바뀌어 중복 백업을 막기 위해 5일 기다려요."
            else "휴대폰 시각이 과거로 바뀌었어요. 지난 백업 결과를 확인할 때까지 새 백업을 만들지 않아요. 날짜와 시간을 확인해 주세요."
        s.record(AutoResult(now, "not_ready", detail, CLOCK_CODE))
        if (confirmed) {
            val edit = s.prefs.edit().putLong(FENCE_ORIGINAL, maxOf(handoff, publication))
                .putLong(FENCE_ELAPSED, SystemClock.elapsedRealtime()).putInt(FENCE_BOOT, boot(c))
            if (handoff > now) edit.putLong("handoff_at", now)
            if (publication > now) edit.putLong("last_publication", now)
            check(edit.commit())
        }
        return true
    }
}
