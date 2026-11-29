package app.tavernbridge.launcher.model

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException

class AuthenticatedRestoreTest {
    private val installed = EnvironmentStatus(managerConnected = true, sillyTavernInstalled = true, processRunning = true)

    @Test fun freshInstallStateCannotChangeConsentedOperation() {
        val absent = installed.copy(sillyTavernInstalled = false, processRunning = false)
        assertNotNull(encryptedRestoreHold(installed, AuthenticatedRestoreRoute.EMPTY_INSTALL))
        assertNotNull(encryptedRestoreHold(absent, AuthenticatedRestoreRoute.REVIEW))
        assertNull(encryptedRestoreHold(installed, AuthenticatedRestoreRoute.REVIEW)) // Running server is fine for inspection.
        assertNull(encryptedRestoreHold(absent, AuthenticatedRestoreRoute.EMPTY_INSTALL))
        assertNotNull(encryptedRestoreHold(absent.copy(processRunning = true), AuthenticatedRestoreRoute.EMPTY_INSTALL))
        for (blocked in listOf(installed.copy(managerConnected = false), installed.copy(operationActive = true),
            installed.copy(recoveryPending = true))) assertNotNull(encryptedRestoreHold(blocked, AuthenticatedRestoreRoute.REVIEW))
    }

    @Test fun refusalDoesNotConsumeThePrivateFileAndLateCleanupCannotRemoveNextOwner() {
        val removed = mutableListOf<Any>()
        val lease = AuthenticatedZipLease<Any> { removed.add(it) }
        val first = Any()
        val second = Any()
        lease.accept(first)
        assertNotNull(encryptedRestoreHold(installed.copy(operationActive = true), AuthenticatedRestoreRoute.REVIEW))
        assertSame(first, lease.current)
        assertTrue(removed.isEmpty())
        lease.discard(first)
        lease.accept(second)
        lease.discard(first)
        assertSame(second, lease.current)
        lease.discard()
        lease.discard()
        assertNull(lease.current)
        assertEquals(listOf(first, second), removed)
    }

    @Test fun failuresAreRetryableOnlyBeforeWriteAndCancelNeverReoffersPlaintext() = runBlocking {
        suspend fun exercise(route: AuthenticatedRestoreRoute, outcome: String): List<String> {
            val events = mutableListOf<String>()
            fun step(name: String) {
                events += name
                if (outcome == name) throw IllegalStateException(name)
                if (outcome == "cancel-$name") throw CancellationException(name)
            }
            try {
                handoffAuthenticatedZip(route, stage = { step("stage"); "shared" },
                    review = { assertEquals("shared", it); step("review") },
                    install = { assertEquals("shared", it); step("install") },
                    releasePrivate = { step("release") }, retryable = { step("retry") })
            } catch (_: IllegalStateException) { /* Includes CancellationException. */ }
            return events
        }
        val review = AuthenticatedRestoreRoute.REVIEW
        val empty = AuthenticatedRestoreRoute.EMPTY_INSTALL
        assertEquals(listOf("stage", "retry"), exercise(review, "stage"))
        assertEquals(listOf("stage", "review", "retry"), exercise(review, "review"))
        assertEquals(listOf("stage", "review", "release"), exercise(review, "cancel-review"))
        assertEquals(listOf("stage", "release"), exercise(review, "cancel-stage"))
        assertEquals(listOf("stage", "review", "release"), exercise(review, "success"))
        assertEquals(listOf("stage", "release", "install"), exercise(empty, "install"))
    }
}
