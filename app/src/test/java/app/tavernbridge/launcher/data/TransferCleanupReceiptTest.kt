package app.tavernbridge.launcher.data

import org.junit.Assert.*
import org.junit.Test

class TransferCleanupReceiptTest {
    private val first = "00112233-4455-4677-8899-aabbccddeeff"
    private val next = "10112233-4455-4677-8899-aabbccddeeff"
    private val file = "SillyTavern-Import-$first.zip"
    private val created = TransferCleanupReceipt(1, file)
    private val day = 86_400_000L

    @Test fun onlyACompletedPreviewFromAnEarlierProcessCanBeCleanedImmediately() {
        val reviewed = created.forReader(first, true)
        assertEquals(reviewed, TransferCleanupReceipt.parse(reviewed.encode()))
        assertTrue(reviewed.abandoned(2, next))
        assertFalse(reviewed.abandoned(day + 2, first))
        val outstanding = reviewed.forReader(first, false)
        assertFalse(outstanding.abandoned(2, next))
        assertFalse(created.abandoned(2, next))
        assertTrue(created.abandoned(day + 1, next))
        assertTrue(outstanding.abandoned(day + 1, next))
    }

    @Test fun unknownReceiptsAndArbitraryNamesCannotAuthorizeRemoval() {
        for (value in listOf("1|my-backup.zip|reviewed|$first", "1|$file|other|$first",
                "1|$file|reviewed|bad", "1|SillyTavern-File-$first.tmp|reviewed|$first", "-1|$file", "1",
                "1|$file|reviewed|$first|extra"))
            assertNull(TransferCleanupReceipt.parse(value))
        assertEquals(created, TransferCleanupReceipt.parse(created.encode()))
    }
}
