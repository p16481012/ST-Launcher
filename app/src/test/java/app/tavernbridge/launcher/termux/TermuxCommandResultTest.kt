package app.tavernbridge.launcher.termux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxCommandResultTest {
    @Test fun offlinePackageInstallKeepsCauseAndSuggestsCheckingNetworkWithoutAssumingOffline() {
        val miss = TermuxCommandResult("", "", "E: Unable to locate package git", 15, -1, "")
        assertTrue(miss.readableError().startsWith("[TERMUX_TOOL_INSTALL_FAILED]\n인터넷 연결"))
        assertTrue(miss.readableError().contains("Unable to locate package git"))
        assertFalse(miss.copy(stderr = "No space left on device").readableError().contains("인터넷 연결"))
    }
    @Test fun committedMergeCleanupAndBlockedMutationHaveDifferentOutcomes() {
        val pending = mapOf("cleanup_pending" to "1", "pc_cleanup_reason" to "process_unverified")
        assertTrue(committedPcMergeMessage(2, pending).contains("합치기는 완료됐고"))
        assertTrue(committedPcMergeMessage(2, pending).contains("파일 쓰기를 끝냈는지"))
        assertFalse(committedPcMergeMessage(2,emptyMap()).contains("정리"))
        val detail = LauncherErrorCode.withoutProtocolLines("error_code=RESTORE_ROLLBACK_REQUIRED\npc_cleanup_reason=writer_active")
        assertTrue(detail.contains("아직 실행 중"))
        assertEquals("",LauncherErrorCode.withoutProtocolLines("pc_cleanup_reason=unexpected"))
    }
    @Test fun partialExtensionFailureRetainsCodeReceiptAndCompletionCount() {
        val failure = TermuxCommandResult("id", "", "원본이 바뀌었어요.\nerror_code=EXTENSION_CHANGED", 75, -1, "")
        val batch = failure.inFailedExtensionBatch(1, 4, "대상\n확장")
        assertTrue(batch.stableErrorCode == "EXTENSION_CHANGED")
        assertTrue(batch.readableError().startsWith("[EXTENSION_CHANGED]\n확장 1/4개 완료 · 대상 확장\n"))
        assertTrue(batch.readableError().endsWith("원본이 바뀌었어요."))
        val cancelled = failure.copy(stderr = "", exitCode = 130).inFailedExtensionBatch(2, 4, "다음 확장")
        assertTrue(cancelled.exitCode == 130 && cancelled.stableErrorCode == "OPERATION_CANCELLED")
        assertTrue(cancelled.readableError().contains("2/4개 완료"))
    }
    @Test fun onlyAnOptedInForegroundHttpReadyStartMayOpenABrowser() {
        val ready = TermuxCommandResult("start", "started=1\npid=42\n", "", 0, -1, "")
        assertTrue(ready.shouldAutoOpenAfterStart(true, true, false))
        assertFalse(ready.shouldAutoOpenAfterStart(false, true, false))
        assertFalse(ready.shouldAutoOpenAfterStart(true, false, false))
        assertFalse(ready.shouldAutoOpenAfterStart(true, true, true))
        for (other in listOf(ready.copy(exitCode = 5), ready.copy(errorCode = 1),
            ready.copy(stdout = "already_running=1"), ready.copy(stdout = "started=1\npending=1"),
            ready.copy(stdout = ""), ready.copy(stdoutOriginalLength = 5000))) {
            assertFalse(other.shouldAutoOpenAfterStart(true, true, false))
        }
    }

    @Test fun nodeLibraryRepairRequiresTheManagersExactExitAndProtocol() {
        val detail = """CANNOT LINK EXECUTABLE "node": library "libicui18n.so.79" not found"""
        val result = TermuxCommandResult("fixture", "", detail + "\nerror_code=NODE_LINKER_FAILED", 71, -1, "")
        assertTrue(result.isRepairLinkerFailure)
        assertTrue(result.readableError().contains(detail))
        assertFalse(result.copy(stderr = detail).isRepairLinkerFailure)
        assertFalse(result.copy(exitCode = 62, stderr = detail + "\nerror_code=NODE_RUNTIME_FAILED").isRepairLinkerFailure)
        assertFalse(result.copy(exitCode = 62).isRepairLinkerFailure)
        assertFalse(result.copy(errorCode = 1).isRepairLinkerFailure)
    }

    @Test
    fun forcedTerminationHasAnActionableButNonSpeculativeDiagnostic() {
        val result = TermuxCommandResult("test", "", "Process completed (signal 9)", 137, -1, "")
        assertTrue(result.readableError().startsWith("[PROCESS_KILLED]"))
        val hint = LauncherErrorCode.recommendation(result.stableErrorCode)
        assertTrue(hint.contains("원인일 수"))
        assertTrue(hint.contains("확정할 수 없습니다"))
        assertTrue(result.copy(exitCode = 130).readableError().startsWith("[OPERATION_CANCELLED]"))
        assertTrue(result.copy(stderr = "error_code=UPDATE_PACKAGES_FAILED").readableError().startsWith("[UPDATE_PACKAGES_FAILED]"))
    }

    @Test
    fun `package upgrade and runtime failures retain distinct actionable codes`() {
        mapOf(61 to "TERMUX_PACKAGE_UPGRADE_FAILED", 62 to "NODE_RUNTIME_FAILED", 63 to "NPM_RUNTIME_FAILED")
            .forEach { (exitCode, code) ->
                val result = TermuxCommandResult("test", "", "pkg upgrade 후 다시 확인해 주세요.\n원본 실행 오류", exitCode, -1, "")
                assertFalse(result.isSuccess)
                assertTrue(result.readableError().startsWith("[$code]"))
                assertTrue(result.readableError().contains("원본 실행 오류"))
            }
    }

    @Test
    fun `backup failures preserve actionable codes instead of network failure`() {
        mapOf(58 to "BACKUP_NO_SPACE", 59 to "BACKUP_CREATE_FAILED", 60 to "BACKUP_SOURCE_CHANGED")
            .forEach { (exitCode, code) ->
                val result = TermuxCommandResult("test", "", "백업 작업의 원본 오류입니다.", exitCode, -1, "")
                assertFalse(result.isSuccess)
                assertTrue(result.readableError().startsWith("[$code]"))
                assertTrue(result.readableError().contains("원본 오류"))
                assertFalse(result.readableError().contains("NETWORK_FETCH_FAILED"))
            }
    }

    @Test
    fun `runtime validation and interrupted restore retain actionable error codes`() {
        mapOf(25 to "RESTORE_ROLLBACK_REQUIRED", 56 to "NODE_VERSION_UNSUPPORTED", 57 to "NODE_VERSION_CHECK_FAILED")
            .forEach { (exitCode, code) ->
                val result = TermuxCommandResult("test", "", "원본과 보호사본은 유지했습니다.", exitCode, -1, "")
                assertFalse(result.isSuccess)
                assertTrue(result.readableError().startsWith("[$code]"))
                assertTrue(result.readableError().contains("보호사본"))
            }
    }

    @Test
    fun `safety backup failures never masquerade as branch or command errors`() {
        mapOf(35 to "SAFETY_BACKUP_NO_SPACE", 36 to "SAFETY_BACKUP_FAILED", 37 to "SAFETY_BACKUP_SOURCE_CHANGED")
            .forEach { (exitCode, code) ->
                val result = TermuxCommandResult("test", "", "안전 백업에 실패했습니다.", exitCode, -1, "")
                assertTrue(result.readableError().startsWith("[$code]"))
            }
    }

    @Test
    fun `truncated protocol output is distinguishable from complete or legacy output`() {
        val result = TermuxCommandResult("test", "tail", "", 0, -1, "")
        assertFalse(result.stdoutTruncated)
        assertFalse(result.copy(stdoutOriginalLength = 4).stdoutTruncated)
        assertTrue(result.copy(stdoutOriginalLength = 100_000).stdoutTruncated)
    }

    @Test
    fun `file conflict and installation overlap retain typed errors`() {
        val result = TermuxCommandResult("test", "", "", 42, -1, "")
        assertTrue(result.readableError().startsWith("[FILE_EDIT_CONFLICT]"))
        assertTrue(result.copy(exitCode = 51).readableError().startsWith("[INSTALL_IMPORT_OVERLAP]"))
    }

    @Test
    fun `android result ok minus one and shell exit zero is success`() {
        val result = TermuxCommandResult(
            callbackId = "test",
            stdout = "ok",
            stderr = "",
            exitCode = 0,
            errorCode = -1,
            errorMessage = "",
        )

        assertTrue(result.isSuccess)
    }

    @Test
    fun `shell failures include stable support code`() {
        val result = TermuxCommandResult(
            callbackId = "test",
            stdout = "",
            stderr = "저장 공간이 부족합니다.",
            exitCode = 30,
            errorCode = -1,
            errorMessage = "",
        )

        assertFalse(result.isSuccess)
        assertTrue(result.readableError().startsWith("[INSUFFICIENT_STORAGE]"))
    }

    @Test
    fun `missing result bundle is not success`() {
        val result = TermuxCommandResult(
            callbackId = "test",
            stdout = "",
            stderr = "",
            exitCode = -1,
            errorCode = 0,
            errorMessage = "Termux 실행 결과 Bundle을 읽지 못했습니다.",
        )

        assertFalse(result.isSuccess)
        assertTrue(result.readableError().contains("Bundle"))
    }

    @Test
    fun `manager error code overrides numeric fallback and is hidden from detail`() {
        val result = TermuxCommandResult(
            callbackId = "test",
            stdout = "",
            stderr = "복원 공간이 부족합니다.\nerror_code=RESTORE_NO_SPACE",
            exitCode = 29,
            errorCode = -1,
            errorMessage = "",
        )

        assertTrue(result.readableError().startsWith("[RESTORE_NO_SPACE]"))
        assertFalse(result.readableError().contains("error_code="))
    }
}
