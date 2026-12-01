package app.tavernbridge.launcher.data

import app.tavernbridge.launcher.model.TermuxSetupState
import app.tavernbridge.launcher.model.TermuxSetupStatus
import app.tavernbridge.launcher.model.UserOperationCancelled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TermuxCommandAccessTest {
    @Test fun inventoryWaitsForDoctorButWritesNeverWaitOrBypassAFailedCheck() = runBlocking {
        val checking = TermuxSetupState(TermuxSetupStatus.CHECKING)
        val states = MutableStateFlow(checking)
        suspend fun gate(args: String, granted: Boolean = true): TermuxSetupState? {
            TermuxCommandAccess.awaitInventoryCheck(args, states)
            return TermuxCommandAccess.blockedState(args, states.value, true, granted)
        }
        val read = async(start = CoroutineStart.UNDISPATCHED) { gate("library-list x cards") }
        val backup = async(start = CoroutineStart.UNDISPATCHED) { gate("list-backups overview", false) }
        assertFalse(read.isCompleted); assertFalse(backup.isCompleted)
        assertEquals(checking, gate("library-trash x"))
        assertEquals(checking, gate("library-undo x"))
        states.value = TermuxSetupState(TermuxSetupStatus.READY)
        assertNull(read.await()); assertEquals(TermuxSetupStatus.PERMISSION_REQUIRED, backup.await()?.status)
        states.value = checking
        val failed = async(start = CoroutineStart.UNDISPATCHED) { gate("list-users") }
        states.value = TermuxSetupState(TermuxSetupStatus.EXTERNAL_APPS_DISABLED)
        assertEquals(TermuxSetupStatus.EXTERNAL_APPS_DISABLED, failed.await()?.status)
    }

    @Test fun cancellationAfterVerifiedDoctorResponseKeepsAccessToCancelQueuedOperations() {
        val ready = TermuxSetupState(TermuxSetupStatus.READY)
        assertTrue(TermuxCommandAccess.keepsVerifiedResponse(ready, UserOperationCancelled()))
        assertNull(TermuxCommandAccess.blockedState("cancel", ready, true, true))
    }

    @Test fun cancellationBeforeDoctorResponseAndOtherFailuresNeverKeepUnprovenAccess() {
        for (status in TermuxSetupStatus.entries.filter { it != TermuxSetupStatus.READY }) {
            assertFalse(TermuxCommandAccess.keepsVerifiedResponse(TermuxSetupState(status), UserOperationCancelled()))
        }
        val ready = TermuxSetupState(TermuxSetupStatus.READY)
        assertFalse(TermuxCommandAccess.keepsVerifiedResponse(ready, IllegalStateException("timeout")))
        assertFalse(TermuxCommandAccess.keepsVerifiedResponse(ready, CancellationException("scope cancelled")))
    }

    @Test fun exactDoctorCanEstablishAccessWithoutAnyAuxiliaryProbeResult() {
        TermuxSetupStatus.entries.forEach { cached ->
            assertNull(TermuxCommandAccess.blockedState("doctor", TermuxSetupState(cached), true, true))
        }
    }

    @Test fun cachedExternalDenialDoesNotBlockRetryAfterUserCorrectsTheSetting() {
        val denied = TermuxSetupState(TermuxSetupStatus.EXTERNAL_APPS_DISABLED)
        assertNull(TermuxCommandAccess.blockedState("doctor", denied, true, true))
        assertEquals(denied, TermuxCommandAccess.blockedState("install release", denied, true, true))
    }

    @Test fun everyCommandIncludingDoctorRequiresFreshAndroidPrerequisites() {
        val ready = TermuxSetupState(TermuxSetupStatus.READY)
        for (arguments in listOf("doctor", "install release", "start", "reset-installation", "restore backup.zip")) {
            assertEquals(TermuxSetupStatus.TERMUX_MISSING,
                TermuxCommandAccess.blockedState(arguments, ready, false, true)?.status)
            assertEquals(TermuxSetupStatus.PERMISSION_REQUIRED,
                TermuxCommandAccess.blockedState(arguments, ready, true, false)?.status)
        }
    }

    @Test fun onlyExactDoctorGetsTheReadinessExemption() {
        val unverified = TermuxSetupState(TermuxSetupStatus.UNVERIFIED)
        for (arguments in listOf("doctor ", " doctor", "doctor install", "doctor; install release",
            "doctor\nreset-installation", "diagnose", "progress", "cancel", "install release", "reset-installation")) {
            assertNotNull(TermuxCommandAccess.blockedState(arguments, unverified, true, true))
        }
    }

    @Test fun verifiedAccessAllowsNormalCommandsWithoutAnotherProbe() {
        val ready = TermuxSetupState(TermuxSetupStatus.READY)
        for (arguments in listOf("start", "stop", "progress", "backup", "cancel", "install release")) {
            assertNull(TermuxCommandAccess.blockedState(arguments, ready, true, true))
        }
    }
}
