package app.tavernbridge.launcher.data

import app.tavernbridge.launcher.model.TermuxSetupState
import app.tavernbridge.launcher.model.UserOperationCancelled
import app.tavernbridge.launcher.model.TermuxSetupStatus
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Only the exact environment inspection may establish access instead of requiring cached access. */
internal object TermuxCommandAccess {
    // Never queue writes: a write attempted without a verified connection must be rejected.
    private val inventoryReads = setOf("list-users", "library-list", "library-history",
        "library-usage", "library-card-usage", "library-preview", "list-backups")

    fun waitsForInventory(arguments: String, observed: TermuxSetupState): Boolean =
        observed.status == TermuxSetupStatus.CHECKING && arguments.substringBefore(' ') in inventoryReads

    suspend fun awaitInventoryCheck(arguments: String, setup: StateFlow<TermuxSetupState>) {
        if (!waitsForInventory(arguments, setup.value)) return
        if (withTimeoutOrNull(35_000L) { setup.first { it.status != TermuxSetupStatus.CHECKING } } == null)
            throw IllegalStateException("환경 확인이 아직 끝나지 않았어요. 잠시 뒤 목록을 다시 확인해 주세요.")
    }

    /** Cancelling after a verified terminal response does not undo that live connection proof. */
    fun keepsVerifiedResponse(current: TermuxSetupState, error: Exception): Boolean =
        current.verified && error is UserOperationCancelled

    fun blockedState(
        arguments: String,
        current: TermuxSetupState,
        installed: Boolean,
        permissionGranted: Boolean,
    ): TermuxSetupState? = TermuxSetupProbe.prerequisites(installed, permissionGranted)
        ?: current.takeUnless { arguments == "doctor" || it.verified }
}
