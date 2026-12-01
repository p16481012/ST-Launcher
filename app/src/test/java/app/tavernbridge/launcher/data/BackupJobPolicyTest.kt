package app.tavernbridge.launcher.data

import app.tavernbridge.launcher.model.*
import org.junit.Assert.*
import org.junit.Test

class BackupJobPolicyTest {
    private val rev = "a".repeat(64)
    private fun a(i: Int) = BackupArchive("SillyTavern-Launcher-20261125-00000$i.zip",10,"",setOf(BackupCategory.USER_DATA),emptySet(),false,"",revision=rev)
    @Test fun retentionNeedsExactPrivateReceiptAndPreservesManualAndFixed() {
        val rows = (1..7).map(::a)
        val receipts = rows.filterNot { it==a(2) }.associate { it.fileName to if(it==a(3)) "b".repeat(64) else rev }
        val notes = rows.associate { it.fileName to BackupAnnotation(pinned=it==a(1),createdRevision=if(it==a(4)) rev else "") }
        assertEquals(listOf(a(5)),JobPolicy.prune(rows,receipts,notes,2))
        assertTrue(JobPolicy.prune(rows,receipts,emptyMap(),2).isEmpty())
        assertNull(JobPolicy.receipt("backup_receipt=../test|$rev"))
        assertNull(JobPolicy.receipt("backup_receipt=${a(1).fileName}|short"))
    }
    @Test fun regularReminderHasOneKeyPerDueDateAndSnoozingClearsIt() {
        val day=86400000L
        val r=BackupReminderState(lastBackupAtMillis=day,interval=BackupInterval.WEEKLY)
        assertNull(JobPolicy.reminderKey(r,7*day,true))
        val key=JobPolicy.reminderKey(r,8*day,true)
        assertNotNull(key)
        assertEquals(key,JobPolicy.reminderKey(r,9*day,true))
        assertNull(JobPolicy.reminderKey(r.snooze(8*day),8*day,true))
        assertNull(JobPolicy.reminderKey(r,8*day,false))
        assertNull(JobPolicy.reminderKey(r.copy(enabled=false),8*day,true))
    }
    @Test fun recoveryUsesOriginalPublicationTimeNotObservationTime() {
        val receipt="backup_receipt=${a(1).fileName}|$rev\nsize=100\ncompleted_at=90"
        val now=8*86400000L
        val event=requireNotNull(JobPolicy.delivered(receipt,now))
        assertEquals(90000L,event.atMillis)
        assertFalse(JobPolicy.recentPublication(event.atMillis,now))
        assertTrue(JobPolicy.recentPublication(event.atMillis,100000L))
        assertNull(JobPolicy.delivered(receipt.substringBefore("completed_at="),now))
        assertNull(JobPolicy.delivered(receipt,89999L))
        assertNull(JobPolicy.delivered(receipt.replace("size=100","size=0"),now))
    }
    @Test fun newPublicationUsesCurrentScopeAndNeverReusesPreviousConsentOrId() {
        val old = JobPolicy.freshRequest(full=true,includeSecrets=true)
        val next = JobPolicy.freshRequest(full=false,includeSecrets=false)
        assertNotEquals(old.id,next.id)
        assertEquals(setOf(BackupCategory.USER_DATA),next.categories)
        assertFalse(next.includeSecrets)
    }
    @Test fun backwardClockNeedsPositivePreviousOutcomeAndANewCooldown() {
        val now = 30L * 86_400_000L
        val oldWall = now + 100L * 86_400_000L
        assertTrue(BackupClock.isFuture(oldWall,0L,now))
        assertTrue(BackupClock.isFuture(0L,oldWall,now))
        assertFalse(BackupClock.isFuture(now,now,now))
        val valid = "backup_receipt=${a(1).fileName}|$rev\nsize=512\ncompleted_at=${oldWall/1000}"
        assertNull(JobPolicy.delivered(valid,now))
        assertEquals(oldWall,JobPolicy.delivered(valid,now,true)?.atMillis)
        assertTrue(BackupClock.terminal(valid,now,true))
        for (result in listOf("", "auto_status=unknown","auto_status=running","auto_status=unavailable",
            "auto_skip=unconfirmed","auto_status=server\nauto_status=unknown",valid.replace("size=512","size=0"))) {
            assertFalse(result,BackupClock.terminal(result,now,true))
        }
        assertTrue(BackupClock.terminal("auto_skip=server",now,true))
        assertTrue(BackupClock.terminal("auto_status=failure_58",now,true))
        // Immediately correcting the wall clock again is not permission for a second dispatch.
        assertTrue(BackupClock.fenceActive(now + 6L * 86_400_000,oldWall,450_000,400_000,true))
        assertTrue(BackupClock.fenceActive(oldWall + 6000,oldWall,100,400_000,false))
        assertFalse(BackupClock.fenceActive(now + BackupClock.COOLDOWN,oldWall,400_000 + BackupClock.COOLDOWN,400_000,true))
    }
    @Test fun serverSkipNoticeDoesNotCountRepeatedAttemptsInOneDay() {
        val first=AutoResult(1,"server","")
        assertFalse(JobPolicy.repeatedSkips(listOf(first.copy(time=6000),first)))
        assertTrue(JobPolicy.repeatedSkips(listOf(first.copy(time=7*86400000L),first)))
        assertFalse(JobPolicy.repeatedSkips(listOf(first.copy(time=7*86400000L),first.copy(kind="ok"),first)))
    }
    @Test fun backgroundDeliveryIsNotAPublicationAndTheSameWindowCannotDispatchAgain() {
        val now = 2_000_000_000L
        assertTrue(JobPolicy.claimAllowed(0,now))
        assertFalse(JobPolicy.claimAllowed(now,now+100))
        assertTrue(JobPolicy.claimAllowed(now,now+7L*86_400_000))
        for (pending in listOf("running","unknown","unavailable","")) {
            assertNull(JobPolicy.observed(pending,5_000))
            assertNull(JobPolicy.delivered("auto_status=$pending",now))
        }
        assertEquals("failed" to "AUTO_HANDOFF_EXPIRED", JobPolicy.observed("unknown",JobPolicy.OBSERVE_LIMIT))
        assertEquals("failed" to "AUTO_UNCONFIRMED", JobPolicy.observed("unconfirmed",5_000))
        assertEquals("busy" to "",JobPolicy.observed("busy",0))
        assertEquals("server" to "",JobPolicy.observed("server",0))
        assertEquals("failed" to "BACKUP_NO_SPACE",JobPolicy.observed("failure_58",0))
        assertEquals("failed" to "AUTO_HANDOFF_EXPIRED",JobPolicy.observed("expired",0))
    }
    @Test fun deniedBackgroundStartAndNotificationCopyDoNotBlameTermux() {
        assertTrue(JobPolicy.backgroundDenied(IllegalStateException("Not allowed to start service Intent: app is in background")))
        assertTrue(JobPolicy.backgroundDenied(RuntimeException(IllegalStateException("startForegroundService() not allowed"))))
        assertFalse(JobPolicy.backgroundDenied(IllegalStateException("file absent")))
        assertFalse(JobPolicy.failureNotice(JobPolicy.failureDetail("AUTO_BACKGROUND_DENIED")).contains(".."))
    }
    @Test fun backgroundHandoffSchedulesAReadOnlySuccessorBeforeWritingAndStopsOnFailure() = kotlinx.coroutines.runBlocking {
        val events = mutableListOf<String>()
        suspend fun attempt(enabled:Boolean, schedulingFails:Boolean=false) {
            JobPolicy.handoff({ events += "receipt"; if(schedulingFails) error("scheduler unavailable") },
                { enabled }, {events += "skip"}, { events += "send" })
        }
        attempt(true)
        assertEquals(listOf("receipt","send"),events)
        events.clear(); attempt(false)
        assertEquals(listOf("receipt","skip"),events)
        events.clear()
        try { attempt(true,true); fail("should not dispatch without receipt check") } catch (_: IllegalStateException) {}
        assertEquals(listOf("receipt"),events)
    }
}

