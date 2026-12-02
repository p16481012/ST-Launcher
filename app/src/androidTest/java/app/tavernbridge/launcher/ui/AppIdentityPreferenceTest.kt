package app.tavernbridge.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.tavernbridge.launcher.identity.AppIdentity
import app.tavernbridge.launcher.model.AppTheme
import app.tavernbridge.launcher.model.DisplayPreferences
import app.tavernbridge.launcher.ui.theme.SillyTavernLauncherTheme
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AppIdentityPreferenceTest {
    @get:Rule val ui = createComposeRule()
    private val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

    private fun show(read: () -> AppIdentity, refresh: () -> Boolean = { true }, save: (AppIdentity) -> Boolean) {
        ui.setContent {
            SillyTavernLauncherTheme(AppTheme.LIGHT, DisplayPreferences(reducedMotion = true)) {
                Column { AppIdentityPreference(read, refresh, save) }
            }
        }
    }

    private fun open() {
        ui.onNodeWithText("앱 아이콘").performClick()
        ui.waitUntil(5_000) {
            ui.onAllNodes(radio and isEnabled()).fetchSemanticsNodes().size == 4
        }
    }

    @Test fun fourChoicesAreOrderedAndReopeningReadsTheSavedSelection() {
        val value = AtomicReference(AppIdentity.DEFAULT)
        show(value::get) { value.set(it); true }
        open()
        val options = ui.onAllNodes(radio)
        listOf("클래식", "기본", "메모장", "캘린더").forEachIndexed { i, label ->
            options[i].assertTextContains(label)
        }
        options[1].assertIsSelected()
        options[2].assertIsNotSelected().performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(radio).fetchSemanticsNodes().isEmpty() }
        assertEquals(AppIdentity.MEMO, value.get())
        ui.onNode(hasText("앱 아이콘") and hasText("메모장")).assertHasClickAction()
        open()
        ui.onNode(radio and hasText("메모장")).assertIsSelected()
    }

    @Test fun failedChangePreservesTheSelectionAndCanBeRetried() {
        val value = AtomicReference(AppIdentity.CLASSIC)
        var attempts = 0
        show(value::get) {
            attempts += 1
            (attempts > 1).also { saved -> if (saved) value.set(it) }
        }
        open()
        ui.onNode(radio and hasText("캘린더")).performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("앱 아이콘을 바꾸지 못했어요.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(radio and hasText("클래식")).assertIsSelected()
        ui.onNode(radio and hasText("캘린더")).performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(radio).fetchSemanticsNodes().isEmpty() }
        assertEquals(AppIdentity.CALENDAR, value.get())
    }

    @Test fun partialRefreshKeepsNewIdentityAndRetriesOnlyTheSurfaces() {
        val value = AtomicReference(AppIdentity.DEFAULT)
        val saves = AtomicInteger()
        val repaints = AtomicInteger()
        show(value::get, refresh = {
            when (repaints.incrementAndGet()) {
                1 -> false
                2 -> throw IllegalStateException("Widget host not ready")
                else -> true
            }
        }) { saves.incrementAndGet(); value.set(it); true }
        open()
        ui.onNode(radio and hasText("메모장")).performScrollTo().performClick()
        val retry = hasText("표시 다시 적용") and hasClickAction()
        ui.waitUntil(5_000) { ui.onAllNodes(retry).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(hasText("앱 아이콘") and hasText("메모장")).assertExists()
        ui.onNodeWithText("선택은 저장했어요.", substring = true).assertExists()
        ui.onNode(retry).performClick()
        ui.waitUntil(5_000) { repaints.get() == 2 && ui.onAllNodes(retry).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(retry).performClick()
        ui.waitUntil(5_000) { repaints.get() == 3 && ui.onAllNodes(retry).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, saves.get())
        assertEquals(AppIdentity.MEMO, value.get())
    }
}
