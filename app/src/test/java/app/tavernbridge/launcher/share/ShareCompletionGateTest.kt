package app.tavernbridge.launcher.share

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ShareCompletionGateTest {
    @Test fun browserNeedsAFreshResponseForTheSameCompletedShare() = runBlocking {
        val done = CardScreenState(step = ShareStep.DONE, serverRunning = true, results = listOf(ShareResult("이름","a.png")))
        var pings = 0; var opens = 0; var down = 0
        suspend fun tap(s: CardScreenState, reachable: Boolean, current: Boolean = true) =
            s.openSharedConversation({ pings++; reachable }, { current }, { down++ }, { opens++ })
        tap(done, false); tap(done, true, false); tap(done, true)
        tap(done.copy(serverRunning = false), true); tap(done.copy(step = ShareStep.READY), true)
        tap(done.copy(results = listOf(ShareResult("이름", issue = "건너뜀"))), true)
        assertEquals(listOf(3,1,1), listOf(pings,opens,down))
    }
}
