package app.tavernbridge.launcher.share

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels

internal data class EmbeddedCardDocument(
    val keyword: String,
    val json: ByteArray,
    val name: String,
    val creator: String,
    val orientation: Int = 1,
)

private const val MAX_HEADERS = 4096
private const val MAX_EXIF_BYTES = 4 * 1024 * 1024
private val exifPrefix = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
private fun malformed(): Nothing = throw IllegalArgumentException("그림의 파일 구조가 손상됐어요. 원본 파일을 다시 골라 주세요.")
internal fun invalidEmbeddedCard(): Nothing = throw IllegalArgumentException("카드 설정을 읽을 수 없어요. 설정이 담긴 원본 파일을 다시 골라 주세요.")
private fun animated(): Nothing = throw IllegalArgumentException("움직이는 WebP 카드는 아직 가져올 수 없어요. 정지 이미지로 된 원본 카드를 골라 주세요.")

/** Metadata is accepted only from the EXIF primary-image UserComment, never from pixel bytes. */
internal fun readEmbeddedCardDocument(file: File): EmbeddedCardDocument = RandomAccessFile(file, "r").use { input ->
    val size = input.length()
    require(size <= MAX_CARD_BYTES) { "카드 파일은 20 MiB 이하만 넣을 수 있어요." }
    if (size < 8) malformed()
    val metadata = ImageExif()
    try {
        if (input.readUnsignedShort() == 0xffd8) {
            input.readJpegMetadata(metadata)
        } else {
            input.seek(0)
            if (input.readInt() != 0x52494646) malformed() // RIFF
            input.readWebpMetadata(metadata)
        }
    } catch (_: EOFException) { malformed() }
    (metadata.document ?: throw IllegalArgumentException(CARD_WITHOUT_METADATA)).copy(orientation = metadata.orientation)
}

private fun RandomAccessFile.readJpegMetadata(metadata: ImageExif) {
    var fillBudget = 4096
    repeat(MAX_HEADERS) {
        if (readUnsignedByte() != 0xff) malformed()
        var marker = readUnsignedByte()
        while (marker == 0xff) {
            if (--fillBudget < 0) malformed()
            marker = readUnsignedByte()
        }
        when (marker) {
            0xda -> {
                if (metadata.document != null) verifyJpegScans()
                return
            }
            0x01, in 0xd0..0xd7 -> return@repeat
            0, 0xd8, 0xd9 -> malformed()
        }
        val size = readUnsignedShort() - 2
        val end = filePointer + size
        if (size < 0 || end > length()) malformed()
        if (marker == 0xe1 && size >= 6 && bytes(6).contentEquals(exifPrefix)) {
            metadata.readTiff(bytes(size - 6))
        }
        seek(end)
    }
    malformed()
}

// BitmapFactory accepts some truncated JPEGs. Follow scan markers to EOI, ignoring
// stuffed FF00, restart markers and inter-scan length-delimited payloads (progressive JPEG).
// Bytes after the real EOI are harmless. A tiny refillable cursor avoids a syscall per pixel byte.
private fun RandomAccessFile.verifyJpegScans() {
    val input = Channels.newInputStream(channel)
    val block = ByteArray(32 * 1024)
    var pos = 0
    var end = 0
    fun next(): Int {
        if (pos == end) {
            end = input.read(block)
            if (end <= 0) malformed()
            pos = 0
        }
        return block[pos++].toInt() and 255
    }
    fun skip(n: Int) {
        var remaining = n
        while (remaining > 0) {
            if (pos == end) { next(); remaining-- }
            else {
                val count = minOf(remaining, end - pos)
                pos += count
                remaining -= count
            }
        }
    }
    var marker = 0xda
    var segments = 0
    var inEntropy = false
    while (true) {
        when (marker) {
            0xd9 -> return
            0xd8 -> malformed()
            in 0xd0..0xd7, 0x00 -> if (!inEntropy) malformed()
            0x01 -> Unit
            else -> {
                if (++segments > MAX_HEADERS) malformed()
                val length = (next() shl 8) + next()
                if (length < 2) malformed()
                if (marker == 0xda) {
                    val components = next()
                    if (components !in 1..4 || length != 6 + 2 * components) malformed()
                    skip(length - 3)
                } else skip(length - 2)
                inEntropy = marker == 0xda || marker == 0xdc && inEntropy
            }
        }
        if (inEntropy) {
            while (true) {
                while (pos < end && block[pos] != (-1).toByte()) pos++
                if (next() == 0xff) break
            }
        } else if (next() != 0xff) malformed()
        do { marker = next() } while (marker == 0xff)
    }
}

private fun RandomAccessFile.le32(): Long = Integer.reverseBytes(readInt()).toLong() and 0xffffffffL
private fun RandomAccessFile.bytes(size: Int): ByteArray = ByteArray(size).also { readFully(it) }

private fun RandomAccessFile.readWebpMetadata(metadata: ImageExif) {
    val end = le32() + 8
    if (end != length() || readInt() != 0x57454250) malformed() // WEBP
    var image = false
    var chunks = 0
    while (filePointer < end) {
        if (++chunks > MAX_HEADERS || end - filePointer < 8) malformed()
        val type = readInt()
        val size = le32()
        val next = filePointer + size + (size and 1)
        if (next > end) malformed()
        when (type) {
            0x56503858 -> { // VP8X
                if (size != 10L) malformed()
                if (readUnsignedByte() and 2 != 0) animated()
            }
            0x414e494d, 0x414e4d46 -> animated() // ANIM, ANMF
            0x56503820, 0x5650384c -> { // VP8 or VP8L
                if (image || size == 0L) malformed()
                image = true
            }
            0x45584946 -> { // EXIF
                if (size > MAX_EXIF_BYTES) throw IllegalArgumentException("그림의 EXIF 설정이 너무 커요. 4 MiB 이하만 읽을 수 있어요.")
                metadata.readTiff(bytes(size.toInt()))
            }
        }
        seek(next)
    }
    if (!image) malformed()
}

private class ImageExif {
    var orientation = 1
        private set
    var document: EmbeddedCardDocument? = null
        private set
    private var seenComments = 0
    private var seenExif = 0

    fun readTiff(raw: ByteArray) {
        if (++seenExif > 8) malformed()
        val start = if (raw.size >= 6 && exifPrefix.indices.all { raw[it] == exifPrefix[it] }) 6 else 0
        val buf = ByteBuffer.wrap(raw, start, raw.size - start).slice()
        if (buf.limit() < 8) malformed()
        val order = when (buf.getShort(0).toInt()) {
            0x4949 -> ByteOrder.LITTLE_ENDIAN
            0x4d4d -> ByteOrder.BIG_ENDIAN
            else -> malformed()
        }
        buf.order(order)
        fun u16(p: Int) = buf.getShort(p).toInt() and 0xffff
        fun u32(p: Int) = buf.getInt(p).toLong() and 0xffffffffL
        fun range(offset: Long, count: Long): Int {
            if (offset < 0 || offset + count > buf.limit()) malformed()
            return offset.toInt()
        }
        if (u16(2) != 42) malformed()
        val root = u32(4)
        if (root == 0L) return
        var exifIfd: Long? = null
        fun readIfd(offset: Long, primary: Boolean) {
            val count = u16(range(offset, 2))
            if (count > 2048) malformed()
            val first = range(offset + 2, 12L * count + 4)
            repeat(count) { i ->
                val p = first + 12 * i
                val field = u16(p)
                val type = u16(p + 2)
                val n = u32(p + 4)
                when {
                    primary && field == 0x0112 && type == 3 && n == 1L -> {
                        u16(p + 8).takeIf { it in 1..8 }?.let { orientation = it }
                    }
                    primary && field == 0x8769 && type == 4 && n == 1L -> {
                        if (exifIfd != null) malformed()
                        exifIfd = u32(p + 8)
                    }
                    field == 0x9286 && (type == 1 || type == 2 || type == 7) -> {
                        if (++seenComments > 8) malformed()
                        val pos = range(if (n <= 4) (p + 8).toLong() else u32(p + 8), n)
                        val card = parseCharacterComment(raw.copyOfRange(start + pos, start + pos + n.toInt()), order)
                        if (card != null) {
                            if (document != null && !document!!.json.contentEquals(card.json)) {
                                throw IllegalArgumentException("서로 다른 캐릭터 설정이 여러 개 있어요. 원본 카드를 확인해 주세요.")
                            }
                            document = card
                        }
                    }
                }
            }
        }
        readIfd(root, true)
        exifIfd?.takeIf { it != 0L }?.let {
            if (it == root) malformed()
            readIfd(it, false)
        }
    }
}
