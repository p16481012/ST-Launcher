package app.tavernbridge.launcher.automation

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.*
import androidx.work.testing.*
import app.tavernbridge.launcher.data.*
import app.tavernbridge.launcher.model.BackupRequestCodec
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BackupWorkerSmokeTest {
    @Test fun backwardClockKeepsUnresolvedClaimsAndSkipsTheConfirmedResetWindow() = kotlinx.coroutines.runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val privateName = "auto-clock-test-" + java.util.UUID.randomUUID()
        val c = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(privateName,mode)
        }
        val state = BackupJobState(c)
        val id = JobPolicy.freshRequest(false,false)
        val now = 20L * 86_400_000L
        val future = now + 2L * BackupClock.COOLDOWN
        val encoded = BackupRequestCodec.encode(id)
        try {
            check(state.prefs.edit().putString("pending",encoded).putString("handoff_id",id.id)
                .putLong("handoff_at",future).putLong("last_publication",future).commit())
            assertTrue(BackupClock.skipIfChanged(c,state,now) { error("Never consume an outstanding claim") })
            assertEquals(encoded,state.prefs.getString("pending",null))
            assertEquals("AUTO_CLOCK_CHANGED",state.history().first().code)
            assertTrue(state.history().first().label.startsWith("건너뜀"))
            assertEquals(future,state.prefs.getLong("handoff_at",0))
            check(state.prefs.edit().remove("pending").commit())
            for (unknown in listOf(null,"auto_status=unknown","auto_status=running")) {
                assertTrue(BackupClock.skipIfChanged(c,state,now) { assertEquals(id.id,it); unknown })
                assertEquals(future,state.prefs.getLong("handoff_at",0))
            }
            assertTrue(BackupClock.skipIfChanged(c,state,now) { assertEquals(id.id,it); "auto_skip=expired" })
            assertEquals(now,state.prefs.getLong("handoff_at",0))
            assertEquals(now,state.prefs.getLong("last_publication",0))
            assertFalse(state.prefs.contains("pending"))
            assertFalse(JobPolicy.claimAllowed(state.prefs.getLong("handoff_at",0), now + 1))
            assertTrue(BackupClock.fenceActive(c,state,future + 1))
            assertFalse(BackupClock.skipIfChanged(c,state,now) { error("No extra Termux read in normal operation") })
        } finally {
            app.deleteSharedPreferences(privateName)
        }
        Unit
    }
    @Test fun grantedPhoneReminderPostsOnceAndIsRetractedAfterBackup() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val s=BackupJobState(c)
        val manager=requireNotNull(c.getSystemService(android.app.NotificationManager::class.java))
        // Unprepared devices skip without changing prefs or consuming a real reminder.
        assumeTrue("시스템 알림 권한이 필요해요", android.os.Build.VERSION.SDK_INT < 33 ||
            c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        assumeTrue("앱과 백업 알림 채널이 켜져 있어야 해요", manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(BackupJobs.DUE)?.importance != android.app.NotificationManager.IMPORTANCE_NONE)
        assumeTrue("기존 백업 알림을 보존해요", manager.activeNotifications.none { it.id == BackupJobs.REMINDER_ID })
        assertTrue(BackupJobs.allowed(c,BackupJobs.DUE))
        val phone = if (s.prefs.contains("phone")) s.phone else null
        val dueToken = s.prefs.getString("due_token",null)
        fun posted(expected: Boolean): Boolean {
            val until=android.os.SystemClock.elapsedRealtime()+3000
            do {
                val present=manager.activeNotifications.any { it.id==BackupJobs.REMINDER_ID && it.notification.contentIntent!=null }
                if(present==expected) return true
                android.os.SystemClock.sleep(40)
            } while(android.os.SystemClock.elapsedRealtime()<until)
            return false
        }
        try {
            check(s.prefs.edit().putBoolean("phone",true).remove("due_token").commit())
            val token="weekly-test-key"
            BackupDueWorker.deliver(c,s,token)
            assertTrue(posted(true))
            assertEquals(token,s.prefs.getString("due_token",null))
            manager.cancel(BackupJobs.REMINDER_ID)
            assertTrue(posted(false))
            BackupDueWorker.deliver(c,s,token)
            assertTrue(posted(false))
            BackupDueWorker.deliver(c,s,"after-snooze")
            assertTrue(posted(true))
            BackupDueWorker.deliver(c,s,null)
            assertTrue(posted(false))
        } finally {
            try { manager.cancel(BackupJobs.REMINDER_ID) } finally {
                val restore = s.prefs.edit().putString("due_token",dueToken)
                if (phone == null) restore.remove("phone") else restore.putBoolean("phone",phone)
                check(restore.commit())
            }
        }
    }
    @Test fun constrainedWorkerMakesNoZipWhenTermuxIsNotReady() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val state = BackupJobState(c)
        val original = state.prefs.all.toMap()
        try {
            state.prefs.edit().clear().putBoolean("enabled",true).commit()
            WorkManagerTestInitHelper.initializeTestWorkManager(c,Configuration.Builder()
                .setExecutor(SynchronousExecutor()).build())
            val wm = WorkManager.getInstance(c)
            val task = OneTimeWorkRequestBuilder<AutoBackupWorker>().setConstraints(Constraints.Builder()
                .setRequiresCharging(true).setRequiresDeviceIdle(true).setRequiresStorageNotLow(true).build()).build()
            wm.enqueue(task).result.get(10,TimeUnit.SECONDS)
            assertTrue(state.history().isEmpty())
            WorkManagerTestInitHelper.getTestDriver(c)!!.setAllConstraintsMet(task.id)
            val deadline = android.os.SystemClock.elapsedRealtime()+10000
            while (wm.getWorkInfoById(task.id).get()!!.state != WorkInfo.State.SUCCEEDED &&
                android.os.SystemClock.elapsedRealtime()<deadline) Thread.sleep(30)
            assertEquals(WorkInfo.State.SUCCEEDED,wm.getWorkInfoById(task.id).get()!!.state)
            assertEquals("not_ready",state.history().first().kind)
            assertTrue(state.receipts().isEmpty())
            // A delayed read-only observer from before a process restart must
            // never consume, retry, or report success for another UUID.
            val current = JobPolicy.freshRequest(full=false,includeSecrets=false)
            val obsolete = JobPolicy.freshRequest(full=true,includeSecrets=true)
            val encoded = app.tavernbridge.launcher.model.BackupRequestCodec.encode(current)
            state.prefs.edit().putString("pending",encoded).putString("handoff_id",current.id).commit()
            val before = state.history()
            val observer = TestListenableWorkerBuilder<AutoBackupReceiptWorker>(c)
                .setInputData(workDataOf("id" to obsolete.id)).build()
            kotlinx.coroutines.runBlocking { assertEquals(ListenableWorker.Result.success(),observer.doWork()) }
            assertEquals(encoded,state.prefs.getString("pending",null))
            assertEquals(before,state.history())
            assertTrue(state.receipts().isEmpty())
            repeat(12) { state.record(AutoResult(it.toLong(),"server","")) }
            assertEquals(10,state.history().size)
            assertEquals(11L,state.history().first().time)
        } finally {
            val edit=state.prefs.edit().clear()
            original.forEach { (k,v) -> when(v) { is String -> edit.putString(k,v); is Boolean -> edit.putBoolean(k,v)
                is Long -> edit.putLong(k,v); is Int -> edit.putInt(k,v); else -> Unit } }
            edit.commit()
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }
}

