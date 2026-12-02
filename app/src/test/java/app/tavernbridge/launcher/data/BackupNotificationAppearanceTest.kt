package app.tavernbridge.launcher.data

import app.tavernbridge.launcher.identity.AppIdentity
import org.junit.Assert.*
import org.junit.Test

class BackupNotificationAppearanceTest {
    private val sample = BackupNotificationAppearance.Copy("자동 백업 실패", "Termux · SillyTavern · 개인 파일 이름")

    @Test fun discreetChoicesKeepBackupAndFailureDetailsOutOfNotificationContentAndChannels() {
        for (identity in listOf(AppIdentity.MEMO, AppIdentity.CALENDAR)) {
            for (channel in listOf(BackupJobs.DUE, BackupJobs.AUTO, BackupJobs.FAILURE)) {
                val copy = BackupNotificationAppearance.forPosting(identity, channel, sample)
                assertEquals(identity.title, copy.title)
                val visible = copy.body + BackupNotificationAppearance.channelLabel(channel, true)
                for (secret in listOf("Termux", "SillyTavern", "백업", "개인 파일")) assertFalse(visible.contains(secret))
            }
        }
    }

    @Test fun switchingAwayAndBackPreservesOnlyValidMeasuredPercentages() {
        val progress = BackupNotificationAppearance.Copy("자동 백업 중", "42% · Termux에서 진행 중이에요.")
        val neutral = BackupNotificationAppearance.forPosting(AppIdentity.MEMO, BackupJobs.AUTO, progress)
        assertTrue(neutral.body.startsWith("42%"))
        assertEquals(progress, BackupNotificationAppearance.original(BackupJobs.AUTO, neutral.body, null))
        for (invalid in listOf("-3%", "202%", "숫자 없음")) {
            val copy = BackupNotificationAppearance.forPosting(AppIdentity.CALENDAR, BackupJobs.AUTO, sample.copy(body = invalid))
            assertFalse(copy.body.contains('%'))
        }
    }

    @Test fun brandedChoicesKeepTheOriginalMessage() {
        for (identity in listOf(AppIdentity.DEFAULT, AppIdentity.CLASSIC)) {
            assertEquals(sample, BackupNotificationAppearance.forPosting(identity, BackupJobs.FAILURE, sample))
        }
    }
}
