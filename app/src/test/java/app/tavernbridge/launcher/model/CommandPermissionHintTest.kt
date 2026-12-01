package app.tavernbridge.launcher.model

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
}
