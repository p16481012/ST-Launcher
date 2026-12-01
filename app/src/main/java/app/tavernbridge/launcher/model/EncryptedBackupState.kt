package app.tavernbridge.launcher.model

enum class EncryptedBackupMode { EXPORT, RESTORE }
enum class EncryptedBackupPhase { PICK_SOURCE, SOURCE_OPEN, CHECK_SOURCE, PASSWORD, PICK_DESTINATION, DESTINATION_OPEN, RUNNING, RESTORE_CONFIRM, CHECK_RESTORE, ERROR }
data class EncryptedBackupState(
    val id: String,
    val mode: EncryptedBackupMode,
    val phase: EncryptedBackupPhase = EncryptedBackupPhase.PICK_SOURCE,
    val bytes: Long = 0,
    val total: Long = 0,
    val error: String = "",
)

/** Authentication alone never authorizes sharing or replacement. Recheck the exact route
 * shown on the consent button before staging any plaintext outside the app. */
internal enum class AuthenticatedRestoreRoute { REVIEW, EMPTY_INSTALL }
internal fun authenticatedRestoreRoute(installed: Boolean) =
    if (installed) AuthenticatedRestoreRoute.REVIEW else AuthenticatedRestoreRoute.EMPTY_INSTALL

internal fun encryptedRestoreHold(environment: EnvironmentStatus, consent: AuthenticatedRestoreRoute): String? = when {
    !environment.managerConnected -> "Termux 연결을 다시 확인해 주세요."
    environment.operationActive || environment.recoveryPending -> "진행 중인 작업이나 이전 작업 복구를 마친 뒤 다시 시도해 주세요."
    authenticatedRestoreRoute(environment.sillyTavernInstalled) != consent -> "설치 상태가 달라졌어요. 아래 작업을 다시 확인해 주세요."
    consent == AuthenticatedRestoreRoute.EMPTY_INSTALL && environment.processRunning -> "복원할 서버가 실행 중이에요. 서버가 종료된 뒤 다시 시도해 주세요."
    else -> null
}

/** Main-thread owner of the authenticated private ZIP. Late completions cannot dispose a new session. */
internal class AuthenticatedZipLease<T : Any>(private val remove: (T) -> Unit) {
    var current: T? = null
        private set
    fun accept(value: T) { discard(); current = value }
    fun discard(expected: T? = current) {
        if (expected == null || expected !== current) return
        current = null
        remove(expected)
    }
}

/** Both consumers own cleanup of their shared transfer, including a lost Termux callback.
 * Only failures BEFORE a mutating handoff may be offered as retries. */
internal suspend fun <S, R> handoffAuthenticatedZip(route: AuthenticatedRestoreRoute,
    stage: suspend () -> S, review: suspend (S) -> R, install: suspend (S) -> R,
    releasePrivate: () -> Unit, retryable: (Exception) -> Unit): R {
    val shared = try { stage() }
    catch (cancel: kotlinx.coroutines.CancellationException) { releasePrivate(); throw cancel }
    catch (error: Exception) { retryable(error); throw error }
    if (route == AuthenticatedRestoreRoute.EMPTY_INSTALL) {
        releasePrivate()
        return install(shared)
    }
    return try { review(shared).also { releasePrivate() } }
    catch (cancel: kotlinx.coroutines.CancellationException) { releasePrivate(); throw cancel }
    catch (error: Exception) { retryable(error); throw error }
}
