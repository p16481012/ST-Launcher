package app.tavernbridge.launcher.model

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class CommandPermissionHintTest {
    @Test fun dismissalAndFirstDenialAreNotPermanentAndAnObservedDenialSurvivesRestart() {
        assertFalse(preferCommandPermissionSettings(false, false, false, false)) // dismissed
        assertFalse(preferCommandPermissionSettings(false, false, true, false)) // first denial
        assertTrue(preferCommandPermissionSettings(false, true, false, false)) // subsequently fixed
        assertTrue(preferCommandPermissionSettings(false, false, false, true)) // recreated process
        assertFalse(preferCommandPermissionSettings(false, null, false, false)) // unknown
        assertFalse(preferCommandPermissionSettings(true, false, false, true))
        assertFalse(preferCommandPermissionSettings(false, false, true, true)) // OS can show it again
    }

    @Test fun externalGrantDropsPersistentAndVisibleDenialEvenDuringInstalledWork() {
        var saved = preferCommandPermissionSettings(false, before = true, after = false, confirmedBefore = false)
        var granted = false
        fun restored() = LauncherUiState(previousInstallationKnown = true, isWorking = true,
            commandPermissionDenied = saved, commandPermissionNeedsSettings = saved)
        val ui = MutableStateFlow(restored())
        val before = ui.value
        var writes = 0
        fun onResume() = ui.forgetGrantedCommandDenial({ granted }) { saved = false; writes++ }
        onResume()
        assertTrue(saved)
        assertSame(before, ui.value)
        granted = true // settings or adb: no permission-result callback to the launcher
        onResume()
        assertEquals(before.copy(commandPermissionDenied = false, commandPermissionNeedsSettings = false), ui.value)
        onResume()
        assertEquals(1, writes)
        granted = false // OS reset/revocation after the grant
        val recreated = MutableStateFlow(restored())
        recreated.forgetGrantedCommandDenial({ granted }) { fail("No denial remains to clear") }
        assertFalse(recreated.value.commandPermissionDenied)
        assertFalse(preferCommandPermissionSettings(false, false, false, recreated.value.commandPermissionNeedsSettings))
    }

    @Test fun grantWhileLauncherWasClosedClearsColdStartAndDoesNotAdvanceOnboarding() {
        val before = LauncherUiState(previousInstallationKnown = false, isWorking = false,
            commandPermissionDenied = true, commandPermissionNeedsSettings = true,
            termuxSetup = TermuxSetupState(TermuxSetupStatus.PERMISSION_REQUIRED))
        val ui = MutableStateFlow(before)
        var saved = true
        ui.forgetGrantedCommandDenial({ true }) { saved = false }
        assertFalse(saved)
        assertEquals(before.copy(commandPermissionDenied = false, commandPermissionNeedsSettings = false), ui.value)
    }

    @Test fun aGrantAfterAnOrdinaryDenialClearsItsTransientMessageToo() {
        val ui = MutableStateFlow(LauncherUiState(commandPermissionDenied = true))
        ui.forgetGrantedCommandDenial({ true }) {}
        assertFalse(ui.value.commandPermissionDenied)
        ui.forgetGrantedCommandDenial({ error("A clean resume must not even query permission") }) { fail() }
    }
}
