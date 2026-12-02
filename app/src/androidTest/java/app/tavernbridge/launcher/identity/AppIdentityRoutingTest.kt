package app.tavernbridge.launcher.identity

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.TypedValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.tavernbridge.launcher.MainActivity
import app.tavernbridge.launcher.R
import app.tavernbridge.launcher.share.ShareImportActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppIdentityRoutingTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Suppress("DEPRECATION")
    private fun resolve(intent: Intent) = context.packageManager.queryIntentActivities(intent.setPackage(context.packageName), 0)

    // ActivityInfo can expose the terminal resource id (e.g. the intact classic artwork)
    // rather than the alias id referenced by the manifest.
    private fun canonicalIcon(resource: Int): Int = TypedValue().also {
        context.resources.getValue(resource, it, true)
    }.resourceId

    @Suppress("DEPRECATION")
    @Test fun switchingAllAppearancesKeepsOneHomeAndOneShareForSingleAndMultipleImages() {
        val original = AppIdentityManager.current(context)
        try {
            for (id in AppIdentity.entries) {
                assertTrue(AppIdentityManager.select(context, id))
                assertTrue(AppIdentityManager.select(context, id)) // repeat with no component writes
                assertEquals(id, AppIdentityManager.readCurrent(context)) // uncached, as after process death
                val pm = context.packageManager
                val home = resolve(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)).single()
                assertEquals(IdentityAlias(id, false).className, home.activityInfo.name)
                assertEquals(HomeIdentityEntryActivity::class.java.name, home.activityInfo.targetActivity)
                assertEquals(canonicalIcon(id.iconRes), canonicalIcon(home.activityInfo.icon))
                assertEquals(if (id.discreet) id.title else context.getString(R.string.app_name), home.loadLabel(pm).toString())
                for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
                    val share = resolve(Intent(action).addCategory(Intent.CATEGORY_DEFAULT).setType("image/png")).single()
                    assertEquals(IdentityAlias(id, true).className, share.activityInfo.name)
                    assertEquals(ShareImportActivity::class.java.name, share.activityInfo.targetActivity)
                    assertEquals(canonicalIcon(id.iconRes), canonicalIcon(share.activityInfo.icon))
                    assertEquals(if (id.discreet) id.title else context.getString(R.string.share_card_app_name), share.loadLabel(pm).toString())
                    assertTrue(resolve(Intent(action).setType("text/plain")).isEmpty())
                }
                // Old explicit intents (notifications, widgets, shortcuts, and share senders) still work.
                for (target in listOf(MainActivity::class.java, ShareImportActivity::class.java)) {
                    assertTrue(pm.getActivityInfo(ComponentName(context, target), 0).enabled)
                }
            }
        } finally {
            assertTrue(AppIdentityManager.select(context, original))
        }
    }

    @Test fun coldReadRepairsALeftoverSecondShareWithoutChangingTheWorkingHome() {
        val original = AppIdentityManager.current(context)
        try {
            assertTrue(AppIdentityManager.select(context, AppIdentity.CALENDAR))
            val staleShare = ComponentName(context.packageName, IdentityAlias(AppIdentity.DEFAULT, true).className)
            context.packageManager.setComponentEnabledSetting(staleShare, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
            assertEquals(AppIdentity.CALENDAR, AppIdentityManager.readCurrent(context))
            val share = resolve(Intent(Intent.ACTION_SEND).setType("image/png")).single()
            assertEquals(IdentityAlias(AppIdentity.CALENDAR, true).className, share.activityInfo.name)
        } finally {
            assertTrue(AppIdentityManager.select(context, original))
        }
    }

    @Test fun changingTheActiveHomeAliasDoesNotCloseOrReplaceTheRealAppTask() {
        val ins = InstrumentationRegistry.getInstrumentation()
        fun resumedMain(): MainActivity? {
            var result: MainActivity? = null
            ins.runOnMainSync {
                result = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull()
            }
            return result
        }
        val original = AppIdentityManager.current(context)
        var opened: MainActivity? = null
        try {
            val launch = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (opened == null && SystemClock.elapsedRealtime() < deadline) {
                opened = resumedMain()
                if (opened == null) SystemClock.sleep(50)
            }
            val main = requireNotNull(opened) { "Home icon did not bring MainActivity to the foreground" }
            val tasks = context.getSystemService(ActivityManager::class.java)
            val appTask = tasks.appTasks.first { it.taskInfo.baseIntent.component == ComponentName(context, MainActivity::class.java) }
            assertTrue(AppIdentityManager.select(context, if (original == AppIdentity.MEMO) AppIdentity.CALENDAR else AppIdentity.MEMO))
            ins.waitForIdleSync()
            assertEquals(ComponentName(context, MainActivity::class.java), appTask.taskInfo.baseIntent.component)
            assertSame(main, resumedMain())
        } finally {
            ins.runOnMainSync { opened?.finishAndRemoveTask() }
            assertTrue(AppIdentityManager.select(context, original))
        }
    }
}
