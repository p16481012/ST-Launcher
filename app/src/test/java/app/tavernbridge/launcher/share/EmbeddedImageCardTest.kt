package app.tavernbridge.launcher.share

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class EmbeddedImageCardTest {
    @get:Rule val temp = TemporaryFolder()
    private val document = """{ "spec":"chara_card_v3","data":{"name":"달","creator":"작가","first_mes":"hi","x-extension":{"extra":[true,"🙂"]}}}"""
    private val ascii = "ASCII\u0000\u0000\u0000".toByteArray()
    private val prefix = "Exif\u0000\u0000".toByteArray()

    private fun tiff(text: ByteArray, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteArray {
        // IFD0: orientation and ExifIFD pointer. ExifIFD: its own UserComment entry.
        val buf = ByteBuffer.allocate(56 + text.size).order(order)
        buf.putShort(if (order == ByteOrder.LITTLE_ENDIAN) 0x4949 else 0x4d4d)
            .putShort(42).putInt(8)
            .putShort(2).putShort(0x0112).putShort(3).putInt(1).putShort(6).putShort(0)
            .putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(38).putInt(0)
            .putShort(1).putShort(0x9286.toShort()).putShort(7).putInt(text.size).putInt(56).putInt(0).put(text)
        return buf.array()
    }

    private fun seg(tiff: ByteArray): ByteArray {
        val b = prefix + tiff
        return ByteBuffer.allocate(4 + b.size).putShort(0xffe1.toShort()).putShort((b.size + 2).toShort()).put(b).array()
    }
    private fun jpeg(vararg segments: ByteArray) = byteArrayOf(-1, -40) +
        segments.fold(ByteArray(0)) { a, b -> a + b } + byteArrayOf(-1, -38, 0, 8, 1, 1, 0, 0, 63, 0, 0, -1, -39)
    private fun chunk(type: String, data: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + data.size + data.size % 2).order(ByteOrder.LITTLE_ENDIAN)
            .put(type.toByteArray()).putInt(data.size).put(data).array()
    private fun webp(vararg chunks: ByteArray): ByteArray {
        val body = chunks.fold("WEBP".toByteArray()) { a, b -> a + b }
        return ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(body.size).put(body).array()
    }
    private val imageChunk get() = chunk("VP8L", byteArrayOf(47, 0, 0, 0, 0))
    private fun read(bytes: ByteArray) = readEmbeddedCardDocument(temp.newFile().apply { writeBytes(bytes) })
    private fun error(bytes: ByteArray): String =
        assertThrows(IllegalArgumentException::class.java) { read(bytes) }.message.orEmpty()

    @Test fun jpegReadsBase64ExifPreservingUnknownFieldsAndOrientation() {
        val c = read(jpeg(seg(tiff(ascii + Base64.getEncoder().encode(document.toByteArray()), ByteOrder.BIG_ENDIAN))))
        assertEquals("ccv3", c.keyword)
        assertEquals("달", c.name)
        assertEquals("작가", c.creator)
        assertEquals(6, c.orientation)
        assertArrayEquals(document.toByteArray(), c.json)
    }

    @Test fun webpAcceptsTiffWithOrWithoutExifPreamble() {
        val text = document.replace("chara_card_v3", "chara_card_v2")
        for (head in listOf(prefix, ByteArray(0))) {
            val c = read(webp(imageChunk, chunk("EXIF", head + tiff(ascii + text.toByteArray()))))
            assertEquals("chara", c.keyword)
            assertArrayEquals(text.toByteArray(), c.json)
        }
    }

    @Test fun acceptsLegacyUtf8BytesAndUtf16Comment() {
        val legacy = """{"name":"하나","description":"","first_mes":"안녕"}"""
        val decimal = legacy.toByteArray().joinToString(",") { (it.toInt() and 255).toString() }.toByteArray()
        val unicode = "UNICODE\u0000".toByteArray() + legacy.toByteArray(Charsets.UTF_16BE)
        for (raw in listOf(ascii + decimal, unicode)) {
            val c = read(webp(chunk("EXIF", tiff(raw, ByteOrder.BIG_ENDIAN)), imageChunk))
            assertEquals("chara", c.keyword)
            assertEquals("하나", c.name)
            assertArrayEquals(legacy.toByteArray(), c.json)
        }
    }

    @Test fun returnsNoMetadataForOrdinaryPicturesAndPhotoCaptions() {
        for (picture in listOf(jpeg(), webp(imageChunk), jpeg(seg(tiff(ascii + "A picnic".toByteArray()))),
            webp(imageChunk, chunk("EXIF", tiff(ascii + """{"name":"Camera","description":"Picnic"}""".toByteArray()))))) {
            assertEquals(CARD_WITHOUT_METADATA, error(picture))
        }
    }

    @Test fun rejectsBadCardsWithoutFallingBackToAnEmptyPhoto() {
        for (body in listOf("""{"spec":"chara_card_v2","data":{"name":" "}}""", document + " rubbish",
            """{"spec":"chara_card_v3","data":{"name":"A","name":"B"}}""", """{"name": """)) {
            assertTrue(error(jpeg(seg(tiff(ascii + body.toByteArray())))).contains("카드 설정을 읽을 수 없어요"))
        }
        val first = seg(tiff(ascii + document.toByteArray()))
        val second = seg(tiff(ascii + document.replace("달", "해").toByteArray()))
        assertTrue(error(jpeg(first, second)).contains("서로 다른"))
    }

    @Test fun rejectsTruncatedOrAnimatedWebp() {
        val exif = chunk("EXIF", tiff(ascii + document.toByteArray()))
        val complete = webp(imageChunk, exif)
        assertTrue(error(complete.copyOf(complete.size - 1)).contains("손상"))
        for (animation in listOf(chunk("VP8X", ByteArray(10).apply { this[0] = 2 }), chunk("ANIM", ByteArray(6)), chunk("ANMF", ByteArray(16)))) {
            assertTrue(error(webp(animation, imageChunk, exif)).contains("움직이는"))
        }
    }

    @Test fun jpegRequiresRealEndOfImageEvenWithACompleteExifSegment() {
        val complete = jpeg(seg(tiff(ascii + document.toByteArray())))
        assertTrue(error(complete.copyOf(complete.size - 2)).contains("손상"))
        assertEquals("달", read(complete + byteArrayOf(0, 0)).name)
        // Progressive images can contain another table/scan between entropy data and EOI.
        val tableAndScan = byteArrayOf(-1, -60, 0, 4, -1, -39, -1, -38, 0, 8, 1, 1, 0, 0, 63, 0, -1, 0, 42)
        val intermediate = complete.copyOf(complete.size - 2) + tableAndScan
        assertTrue(error(intermediate).contains("손상"))
        assertEquals("달", read(intermediate + byteArrayOf(-1, -39)).name)
    }
}
