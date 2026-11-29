package app.tavernbridge.launcher.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.tavernbridge.launcher.model.*
import app.tavernbridge.launcher.ui.theme.SillyTavernLauncherTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class EncryptedRestoreConsentTest {
    @get:Rule val ui = createComposeRule()
    private val restore = EncryptedBackupState("id", EncryptedBackupMode.RESTORE, EncryptedBackupPhase.RESTORE_CONFIRM)

    @Test fun installedConsentNamesTheSharedPlaintextAndCanBeRefusedWithoutSharing() {
        val shared = mutableListOf<AuthenticatedRestoreRoute>()
        var closed = 0
        val state = mutableStateOf(LauncherUiState(isWorking = true,
            environment = EnvironmentStatus(sillyTavernInstalled = true, processRunning = true)))
        ui.setContent { SillyTavernLauncherTheme(AppTheme.LIGHT, DisplayPreferences(reducedMotion = true)) {
            EncryptedBackupDialog(restore, state.value, { closed++ }, { fail("Unexpected decryption") }, { shared.add(it) })
        } }
        ui.onNodeWithText("공유 Download에 암호화되지 않은 임시 ZIP", substring = true).assertExists()
        ui.onNodeWithText("평문 ZIP 전달·검토").assertIsNotEnabled()
        ui.onNodeWithText("전달하지 않고 닫기").performClick()
        ui.runOnIdle { assertEquals(1, closed); assertTrue(shared.isEmpty()) }
        ui.runOnIdle { state.value = state.value.copy(isWorking = false) }
        ui.onNodeWithText("평문 ZIP 전달·검토").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf(AuthenticatedRestoreRoute.REVIEW), shared) }
    }

    @Test fun emptyInstallAndTemporaryCheckCannotDispatchAnInstalledReplacement() {
        val current = mutableStateOf(restore.copy(phase = EncryptedBackupPhase.CHECK_RESTORE))
        val shared = mutableListOf<AuthenticatedRestoreRoute>()
        ui.setContent { SillyTavernLauncherTheme(AppTheme.LIGHT, DisplayPreferences(reducedMotion = true)) {
            EncryptedBackupDialog(current.value, LauncherUiState(isWorking = false), {}, { fail("Unexpected decryption") }, { shared.add(it) })
        } }
        ui.onNodeWithText("평문 ZIP 전달·새로 복원").assertIsNotEnabled()
        ui.onNodeWithText("전달하지 않고 닫기").assertIsEnabled()
        ui.runOnIdle { current.value = restore.copy(error = "다시 시도해 주세요.") }
        ui.onNodeWithText("인증한 파일은 앱 안에 있어요.", substring = true).assertExists()
        ui.onNodeWithText("평문 ZIP 전달·새로 복원").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf(AuthenticatedRestoreRoute.EMPTY_INSTALL), shared) }
    }
}
