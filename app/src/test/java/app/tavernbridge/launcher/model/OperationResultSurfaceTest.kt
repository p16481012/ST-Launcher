package app.tavernbridge.launcher.model

import org.junit.Assert.*
import org.junit.Test

class OperationResultSurfaceTest {
    @Test fun acceptedModalWorkExposesTheResultWithoutMovingTheUsersScreen() {
        val cases = listOf(
            LauncherUiState(selectiveRestore = SelectiveRestoreUiState("backup.zip")),
            LauncherUiState(previousVersions = PreviousVersionUiState()),
            LauncherUiState(extensionManagerOpen = true, extensionLoading = true),
            LauncherUiState(safetyInventory = SafetyInventoryUiState(open = true)),
            LauncherUiState(backupCleanupPreview = BackupRetentionPreview(emptyList(), 0, 0, 0)),
        )
        cases.forEach { initial ->
            val before = initial.copy(section = MainSection.SETUP)
            val after = before.closeOperationDialogsForResult()
            assertEquals(before.section, after.section)
            assertNull(after.selectiveRestore)
            assertNull(after.previousVersions)
            assertFalse(after.extensionManagerOpen)
            assertFalse(after.extensionLoading)
            assertFalse(after.safetyInventory.open)
            assertNull(after.backupCleanupPreview)
            assertEquals(before.environment, after.environment)
            assertEquals(before.lastOperationResult, after.lastOperationResult)
            assertEquals(before.backups, after.backups)
            assertEquals(MainSection.SETUP, before.section)
        }
    }

    @Test fun ordinaryOperationsDoNotUnexpectedlyChangeTheirScreen() {
        val before = LauncherUiState(section = MainSection.SETTINGS)
        assertSame(before, before.closeOperationDialogsForResult())
    }

    @Test fun safetyWorkOpenedFromBackupsReturnsToThatVisit() {
        val backups = LauncherUiState().reselectRoot(MainSection.BACKUPS)
        val after = backups.visit(MainSection.BACKUPS, safetyOpen = true).closeOperationDialogsForResult()
        assertFalse(after.safetyInventory.open)
        assertEquals(MainSection.BACKUPS, after.section)
        assertEquals(backups.navigation.entryId, after.navigation.entryId)
        assertEquals(backups.navigation.previous, after.navigation.previous)
    }

    @Test fun safetyWorkOpenedElsewhereGetsANewBackupVisitAndKeepsItsOrigin() {
        val settings = LauncherUiState().reselectRoot(MainSection.SETTINGS)
        val safety = settings.visit(MainSection.BACKUPS, safetyOpen = true)
        val after = safety.closeOperationDialogsForResult()
        assertFalse(after.safetyInventory.open)
        assertEquals(MainSection.BACKUPS, after.section)
        assertEquals(safety.navigation.nextId, after.navigation.entryId)
        assertTrue(after.navigation.nextId > after.navigation.entryId)
        assertEquals(safety.navigation.previous, after.navigation.previous)
        assertEquals(settings.navigation.entryId, after.previousScreen().navigation.entryId)
        assertEquals(MainSection.SETTINGS, after.previousScreen().section)
    }
}
