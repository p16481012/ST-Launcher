package app.tavernbridge.launcher.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import app.tavernbridge.launcher.LauncherViewModel
import app.tavernbridge.launcher.model.*
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReviewBottomInsetTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun checkChrome(setup: Boolean) {
        lateinit var vm: LauncherViewModel
        ui.activityRule.scenario.onActivity {
            WindowCompat.setDecorFitsSystemWindows(it.window, false)
            vm = ViewModelProvider(it)[LauncherViewModel::class.java]
        }
        val shown = mutableStateOf(LauncherUiState(section = if (setup) MainSection.SETUP else MainSection.LOGS,
            previousInstallationKnown = !setup, environmentChecked = true, isWorking = true,
            workingLabel = "진행 확인", workingStartedAtMillis = System.currentTimeMillis() - 10_000,
            environment = EnvironmentStatus(termuxInstalled = true, commandPermissionGranted = true,
                managerConnected = true, sillyTavernInstalled = !setup)))
        ui.setContent { LauncherScreen(shown.value, vm) }
        val fold = hasContentDescription("진행창 접기")
        ui.waitUntil(8_000) { ui.onAllNodes(fold).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(fold).performClick()
        fun assertAboveSystem(node: SemanticsNodeInteraction) {
            val bounds = node.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            ui.runOnIdle {
                val decor = ui.activity.window.decorView
                val bars = requireNotNull(ViewCompat.getRootWindowInsets(decor)).getInsets(WindowInsetsCompat.Type.navigationBars())
                assertTrue("Overlaps system navigation: $bounds / $bars", bounds.bottom <= decor.height - bars.bottom + 1 &&
                    bounds.left >= bars.left - 1 && bounds.right <= decor.width - bars.right + 1)
            }
        }
        val expand = ui.onNodeWithContentDescription("진행창 펼치기")
        assertAboveSystem(expand)
        expand.performTouchInput { click() }
        ui.onNode(fold).assertIsDisplayed()
        ui.runOnIdle { shown.value = shown.value.copy(isWorking = false, message = "안전 여백 확인") }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("안전 여백 확인").fetchSemanticsNodes().isNotEmpty() }
        assertAboveSystem(ui.onNodeWithText("안전 여백 확인"))
    }
    @Test fun setupTaskAndNoticeStayClearOfSystemNavigation() = checkChrome(true)
    @Test fun installedTaskAndNoticeStayClearOfSystemNavigation() = checkChrome(false)
}
