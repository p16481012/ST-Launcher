package app.tavernbridge.launcher.identity

import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tavernbridge.launcher.R
import app.tavernbridge.launcher.entry.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EntrySurfaceAppearanceTest {
    @Test fun widgetAndShortcutsKeepAllThreeActionsAndUseTheSelectedIdentity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            for (identity in AppIdentity.entries) {
                val views = LauncherWidgetProvider.widgetViews(context, 41, identity)
                    .apply(context, FrameLayout(context))
                val expected = if (identity.discreet) identity.title else context.getString(R.string.app_name)
                assertEquals(expected, views.findViewById<TextView>(R.id.widget_title).text.toString())
                assertNotNull(views.findViewById<ImageView>(R.id.widget_icon).drawable)
                for ((id, action) in listOf(R.id.widget_start to LauncherEntryAction.START,
                    R.id.widget_stop to LauncherEntryAction.STOP, R.id.widget_open to LauncherEntryAction.OPEN)) {
                    assertEquals(action.label(context, identity), views.findViewById<TextView>(id).text.toString())
                    val shortcut = LauncherShortcutInstaller(context).shortcut(action, identity)
                    assertEquals("st-launcher-${action.name.lowercase()}", shortcut.id)
                    assertEquals(action, LauncherEntryIntents.requestedAction(shortcut.intent))
                    if (identity.discreet) assertTrue(shortcut.shortLabel.toString().startsWith(expected))
                }
            }
        }
    }
}
