package app.tavernbridge.launcher.share

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class NormalizedCardImage(val file: File, val sourceFormat: String)

private val conversionLock = Mutex()
private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
private val endChunk = byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126)
private const val SIZE_MESSAGE = "PNG 카드로 변환하면 20 MiB를 넘어요. 더 작은 원본 카드를 골라 주세요."
private const val PIXEL_MESSAGE = "그림 해상도가 너무 커서 원본 크기로 변환할 수 없어요. 해상도가 더 낮은 원본 카드를 골라 주세요."
private const val DECODE_MESSAGE = "그림이 손상되었거나 끝까지 저장되지 않았어요. 원본 파일을 다시 골라 주세요."
private const val WRITE_MESSAGE = "임시 PNG 카드를 저장하지 못했어요. 남은 저장 공간을 확인해 주세요."

/**
 * source is the caller's bounded, private snapshot. Native PNGs pass through byte-for-byte;
 * otherwise the caller owns the returned temporary PNG. Callers validate the PNG with the
 * normal card reader before staging. Never modify the original or copy EXIF/GPS into the PNG.
 */
internal suspend fun normalizeCardImage(source: File, privateDirectory: File): NormalizedCardImage {
    var generated: File? = null
    try {
        return withContext(Dispatchers.IO) {
            require(source.length() <= MAX_CARD_BYTES) { "파일이 너무 커요. 20 MiB 이하만 넣을 수 있어요." }
            val format = detectCardFormat(source)
            if (format == "PNG") return@withContext NormalizedCardImage(source, format)
            conversionLock.withLock {
                val context = currentCoroutineContext()
                context.ensureActive()
                val document = readEmbeddedCardDocument(source)
                val bounds = checkCardConversionDimensions(source, document.orientation)
                context.ensureActive()
                require(privateDirectory.usableSpace >= MAX_CARD_BYTES + 4L * 1024 * 1024) {
                    "PNG로 변환할 임시 저장 공간이 부족해요. 기기에서 24 MiB 이상을 비워 주세요."
                }
                val output = File(privateDirectory, UUID.randomUUID().toString() + ".png")
                try { require(output.createNewFile()) { WRITE_MESSAGE } }
                catch (failure: IOException) { throw IllegalArgumentException(WRITE_MESSAGE, failure) }
                generated = output
                var original: Bitmap? = null
                var oriented: Bitmap? = null
                try {
                    val bitmap = requireNotNull(BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply {
                        inScaled = false
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                    })) { DECODE_MESSAGE }
                    original = bitmap
                    require(bitmap.width == bounds.outWidth && bitmap.height == bounds.outHeight) { DECODE_MESSAGE }
                    context.ensureActive()
                    val pixelsToWrite = orient(bitmap, document.orientation)
                    oriented = pixelsToWrite
                    if (pixelsToWrite !== bitmap) bitmap.recycle()
                    try { encodePngCard(pixelsToWrite, document, output) { context.ensureActive() } }
                    catch (failure: IOException) {
                        throw IllegalArgumentException(if (failure.message == SIZE_MESSAGE) SIZE_MESSAGE else WRITE_MESSAGE, failure)
                    }
                    context.ensureActive()
                } catch (failure: OutOfMemoryError) {
                    throw IllegalArgumentException(PIXEL_MESSAGE, failure)
                } finally {
                    oriented?.recycle()
                    original?.takeUnless { it.isRecycled }?.recycle()
                }
                NormalizedCardImage(output, format)
            }
        }
    } catch (failure: Throwable) {
        // Also handles prompt cancellation on returning from the IO dispatcher.
        generated?.delete()
        throw failure
    }
}

internal fun checkCardConversionDimensions(file: File, orientation: Int): BitmapFactory.Options {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { DECODE_MESSAGE }
    val pixels = bounds.outWidth.toLong() * bounds.outHeight
    // Rotation/mirroring allocates a second bitmap; leave enough headroom for both native codecs.
    val pixelBudgetBytes = minOf(64L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 3)
    val bytesPerPixel = if (orientation == 1) 4 else 8
    require(bounds.outWidth <= 16_384 && bounds.outHeight <= 16_384 &&
        pixels <= minOf(12_000_000L, pixelBudgetBytes / bytesPerPixel)) { PIXEL_MESSAGE }
    return bounds
}

internal fun detectCardFormat(file: File): String {
    val count = minOf(file.length(), 12L).toInt()
    val magic = ByteArray(count)
    DataInputStream(file.inputStream()).use { it.readFully(magic) }
    return when {
        count >= 8 && pngSignature.indices.all { pngSignature[it] == magic[it] } -> "PNG"
        count >= 3 && magic[0] == (-1).toByte() && magic[1] == (-40).toByte() && magic[2] == (-1).toByte() -> "JPEG"
        count == 12 && String(magic, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(magic, 8, 4, Charsets.US_ASCII) == "WEBP" -> "WebP"
        else -> throw IllegalArgumentException("PNG·JPG·WebP 캐릭터 카드만 가져올 수 있어요.")
    }
}

private fun orient(source: Bitmap, orientation: Int): Bitmap {
    val affine = when (orientation) {
        2 -> floatArrayOf(-1f, 0f, 0f, 1f)
        3 -> floatArrayOf(-1f, 0f, 0f, -1f)
        4 -> floatArrayOf(1f, 0f, 0f, -1f)
        5 -> floatArrayOf(0f, 1f, 1f, 0f)
        6 -> floatArrayOf(0f, -1f, 1f, 0f)
        7 -> floatArrayOf(0f, -1f, -1f, 0f)
        8 -> floatArrayOf(0f, 1f, -1f, 0f)
        else -> return source
    }
    val matrix = Matrix().apply {
        setValues(floatArrayOf(affine[0], affine[1], 0f, affine[2], affine[3], 0f, 0f, 0f, 1f))
    }
    return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, false)
}

// Write the image to bounded disk storage, then insert the metadata immediately before IEND.
// Encoding the base64 and CRC incrementally avoids a second image buffer or a base64 copy.
private fun encodePngCard(bitmap: Bitmap, document: EmbeddedCardDocument, output: File, checkActive: () -> Unit) {
    check(document.keyword == "ccv3" || document.keyword == "chara")
    val prefix = (document.keyword + '\u0000').toByteArray(Charsets.US_ASCII)
    val textLength = prefix.size + 4L * ((document.json.size.toLong() + 2) / 3)
    val imageBudget = MAX_CARD_BYTES - 12L - textLength
    require(imageBudget > endChunk.size) { SIZE_MESSAGE }
    RandomAccessFile(output, "rw").use { target ->
        var remaining = imageBudget
        var exceeded = false
        val stream = object : OutputStream() {
            private fun reserve(n: Int) {
                checkActive()
                if (n > remaining) {
                    exceeded = true
                    throw IOException(SIZE_MESSAGE)
                }
                remaining -= n
            }
            override fun write(b: Int) { reserve(1); target.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { reserve(len); target.write(b, off, len) }
        }
        val complete = bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        checkActive()
        require(!exceeded) { SIZE_MESSAGE }
        require(complete) { WRITE_MESSAGE }
        val position = target.length() - endChunk.size
        check(position >= 8)
        target.seek(position)
        check(ByteArray(endChunk.size).also { target.readFully(it) }.contentEquals(endChunk))
        target.seek(position)
        target.writeInt(textLength.toInt())
        val crc = CRC32()
        val body = object : OutputStream() {
            override fun write(b: Int) { target.write(b); crc.update(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { target.write(b, off, len); crc.update(b, off, len) }
        }
        body.write("tEXt".toByteArray(Charsets.US_ASCII))
        body.write(prefix)
        Base64.getEncoder().wrap(body).use { base64 ->
            var offset = 0
            while (offset < document.json.size) {
                checkActive()
                val count = minOf(64 * 1024, document.json.size - offset)
                base64.write(document.json, offset, count)
                offset += count
            }
        }
        target.writeInt(crc.value.toInt())
        target.write(endChunk)
        check(target.length() <= MAX_CARD_BYTES)
    }
}
