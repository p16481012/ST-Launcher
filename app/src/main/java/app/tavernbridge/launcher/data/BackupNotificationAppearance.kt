package app.tavernbridge.launcher.data

import app.tavernbridge.launcher.identity.AppIdentity

/** Do not attach original (possibly sensitive) text to a discreet notification, even in extras. */
internal object BackupNotificationAppearance {
    data class Copy(val title: String, val body: String)

    fun channelLabel(channel: String, discreet: Boolean): String = when (channel) {
        BackupJobs.DUE -> if (discreet) "정기 알림" else "백업 시기 알림"
        BackupJobs.AUTO -> if (discreet) "작업 진행" else "자동 백업 진행"
        BackupJobs.FAILURE -> if (discreet) "작업 결과" else "자동 백업 실패"
        else -> error("Unknown backup notification channel")
    }

    private fun percent(body: String): Int? =
        Regex("""^(\d{1,3})%""").find(body)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..100 }

    fun forPosting(identity: AppIdentity, channel: String, original: Copy): Copy {
        if (!identity.discreet) return original
        val body = when (channel) {
            BackupJobs.DUE -> "정기 확인 시기예요. 눌러서 확인해 주세요."
            BackupJobs.AUTO -> percent(original.body)?.let { "$it% · 작업을 진행하고 있어요." } ?: "작업을 진행하고 있어요."
            BackupJobs.FAILURE -> "작업을 마치지 못했어요. 눌러서 확인해 주세요."
            else -> error("Unknown backup notification channel")
        }
        return Copy(identity.title, body)
    }

    /** Reconstruct public wording when leaving discreet mode; do not store private text in System UI. */
    fun original(channel: String, oldBody: String, failure: String?): Copy = when (channel) {
        BackupJobs.DUE -> Copy("백업할 때가 됐어요", "눌러서 마지막 백업을 확인해 주세요.")
        BackupJobs.AUTO -> Copy("자동 백업 중", percent(oldBody)?.let { "$it% · Termux에서 진행 중이에요." } ?: "Termux에서 진행 중이에요.")
        BackupJobs.FAILURE -> Copy("자동 백업을 하지 못했어요", failure?.let(JobPolicy::failureNotice) ?: "눌러서 확인해 주세요.")
        else -> error("Unknown backup notification channel")
    }
}
