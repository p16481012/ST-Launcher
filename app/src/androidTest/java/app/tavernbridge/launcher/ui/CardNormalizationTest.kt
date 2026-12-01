package app.tavernbridge.launcher.ui

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tavernbridge.launcher.share.CARD_WITHOUT_METADATA
import app.tavernbridge.launcher.share.MAX_CARD_BYTES
import app.tavernbridge.launcher.share.fixtureCardJson
import app.tavernbridge.launcher.share.normalizeCardImage
import app.tavernbridge.launcher.share.readPngCard
import app.tavernbridge.launcher.share.realExifCard
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CardNormalizationTest {
    private fun temporaryDirectory(test: (File) -> Unit) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "card-normalization-test-" + UUID.randomUUID())
        check(dir.mkdir())
        try { test(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun jpegAndWebpBecomeFullResolutionPngWithAllMetadataAndCorrectOrientation() = temporaryDirectory { dir ->
        for (format in listOf("JPEG", "WebP")) {
            val original = realExifCard(format, "Alice", orientation = 6)
            // Neither the MIME type nor the extension should decide what is decoded.
            val source = File(dir, "wrong-extension-$format.png").apply { writeBytes(original) }
            val card = runBlocking { normalizeCardImage(source, dir) }
            assertEquals(format, card.sourceFormat)
            assertNotEquals(source, card.file)
            assertArrayEquals(original, source.readBytes())
            assertEquals("Alice" to "Writer", readPngCard(card.file))
            val bitmap = BitmapFactory.decodeFile(card.file.path)!!
            try {
                assertEquals(16, bitmap.width)
                assertEquals(32, bitmap.height)
                val top = bitmap.getPixel(8, 4)
                val bottom = bitmap.getPixel(8, 28)
                assertTrue(Color.red(top) > Color.blue(top))
                assertTrue(Color.blue(bottom) > Color.red(bottom))
            } finally { bitmap.recycle() }
            val chunks = pngChunks(card.file)
            assertFalse("Original photo metadata must not leak", chunks.any { it.first in setOf("eXIf", "iTXt", "zTXt") })
            val text = chunks.single { it.first == "tEXt" }.second
            val split = text.indexOf(0.toByte())
            assertEquals("chara", String(text, 0, split, Charsets.US_ASCII))
            val fullSettings = Base64.getDecoder().decode(text.copyOfRange(split + 1, text.size))
            assertArrayEquals(fixtureCardJson("Alice"), fullSettings)
            val native = runBlocking { normalizeCardImage(card.file, dir) }
            assertEquals("PNG", native.sourceFormat)
            assertSame(card.file, native.file)
        }
    }

    @Test fun ordinaryPhotosUnsupportedAndOversizeInputsNeverProduceACard() = temporaryDirectory { dir ->
        val withCard = realExifCard("JPEG")
        // Remove just our APP1 segment to leave the original, fully decodable JPEG.
        val segmentBytes = ((withCard[4].toInt() and 255) shl 8) or (withCard[5].toInt() and 255)
        val source = File(dir, "photo.jpg")
        source.writeBytes(withCard.copyOfRange(0, 2) + withCard.copyOfRange(4 + segmentBytes, withCard.size))
        fun errorMessage(): String? = runCatching { runBlocking { normalizeCardImage(source, dir) } }
            .exceptionOrNull()?.message
        assertEquals(CARD_WITHOUT_METADATA, errorMessage())
        source.writeText("An ordinary text file")
        assertTrue(errorMessage().orEmpty().contains("PNG·JPG·WebP"))
        RandomAccessFile(source, "rw").use { it.setLength(MAX_CARD_BYTES + 1L) }
        assertTrue(errorMessage().orEmpty().contains("20 MiB"))
        assertEquals(listOf(source.name), dir.list()?.toList())
    }

    @Test fun hugeDeclaredJpegIsRejectedWithoutPixelAllocationOrChangingSource() = temporaryDirectory { dir ->
        val bytes = realExifCard("JPEG")
        var marker = 2
        while (marker + 9 < bytes.size) {
            check(bytes[marker] == 0xff.toByte())
            val type = bytes[marker + 1].toInt() and 255
            if (type in listOf(0xc0, 0xc1, 0xc2)) break
            check(type != 0xda)
            val length = ((bytes[marker + 2].toInt() and 255) shl 8) or (bytes[marker + 3].toInt() and 255)
            marker += 2 + length
        }
        // 24,576 x 24,576 declared pixels for a ~1 KB compressed file.
        bytes[marker + 5] = 0x60; bytes[marker + 6] = 0
        bytes[marker + 7] = 0x60; bytes[marker + 8] = 0
        val source = File(dir, "large.jpg").apply { writeBytes(bytes) }
        val failure = runCatching { runBlocking { normalizeCardImage(source, dir) } }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IllegalArgumentException)
        assertEquals(listOf(source.name), dir.list()?.toList())
        assertArrayEquals(bytes, source.readBytes())
    }

    @Test fun truncatedJpegIsRejectedButDataAfterTheRealEndMarkerIsAllowed() = temporaryDirectory { dir ->
        val jpeg = realExifCard("JPEG")
        val source = File(dir, "portrait.jpg").apply { writeBytes(jpeg.copyOf(jpeg.size - 2)) }
        val failure = runCatching { runBlocking { normalizeCardImage(source, dir) } }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IllegalArgumentException)
        assertEquals(listOf(source.name), dir.list()?.toList())
        source.writeBytes(jpeg + "harmless trailing data".toByteArray())
        val normalized = runBlocking { normalizeCardImage(source, dir) }
        assertEquals("Alice" to "Writer", readPngCard(normalized.file))
    }

    private fun pngChunks(file: File): List<Pair<String, ByteArray>> =
        DataInputStream(file.inputStream()).use { input ->
            input.readLong()
            buildList {
                do {
                    val size = input.readInt()
                    val kind = String(ByteArray(4).also { input.readFully(it) }, Charsets.US_ASCII)
                    add(kind to ByteArray(size).also { input.readFully(it) })
                    input.readInt()
                } while (kind != "IEND")
            }
        }
}
