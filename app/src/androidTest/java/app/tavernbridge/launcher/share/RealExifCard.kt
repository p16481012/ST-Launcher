package app.tavernbridge.launcher.share

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

internal fun fixtureCardJson(name: String): ByteArray = JSONObject().apply {
    put("spec", "chara_card_v2")
    put("spec_version", "2.0")
    put("data", JSONObject().apply {
        put("name", name)
        put("creator", "Writer")
        put("description", "Keep all of my character settings!")
        put("personality", "A quiet friend")
        put("scenario", "A meeting in Seorak")
        put("first_mes", "Hi.")
        put("mes_example", "<START>")
        put("character_book", JSONObject().put("name", "Lore"))
        put("extensions", JSONObject().put("keep_me", 361))
    })
}.toString().toByteArray(Charsets.UTF_8)

/** A real JPEG/WebP portrait with an ExifIFD UserComment. No disguised PNG or mocked codec. */
@Suppress("DEPRECATION")
internal fun realExifCard(format: String, name: String = "Alice", orientation: Int = 1): ByteArray {
    val width = 32
    val height = 16
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val image = try {
        bitmap.setPixels(IntArray(width * height) { if (it % width < width / 2) Color.RED else Color.BLUE },
            0, width, 0, 0, width, height)
        ByteArrayOutputStream().use { output ->
            val codec = when (format) {
                "JPEG" -> Bitmap.CompressFormat.JPEG
                "WebP" -> Bitmap.CompressFormat.WEBP
                else -> error("Unknown fixture format")
            }
            check(bitmap.compress(codec, 100, output))
            output.toByteArray()
        }
    } finally { bitmap.recycle() }

    val comment = "ASCII\u0000\u0000\u0000".toByteArray() + fixtureCardJson(name)
    val tiff = ByteBuffer.allocate(56 + comment.size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put('I'.code.toByte()); put('I'.code.toByte()); putShort(42); putInt(8)
        putShort(2)
        putShort(0x0112); putShort(3); putInt(1); putShort(orientation.toShort()); putShort(0)
        putShort(0x8769.toShort()); putShort(4); putInt(1); putInt(38)
        putInt(0)
        putShort(1)
        putShort(0x9286.toShort()); putShort(7); putInt(comment.size); putInt(56)
        putInt(0); put(comment)
    }.array()
    if (format == "JPEG") {
        val data = "Exif\u0000\u0000".toByteArray() + tiff
        return ByteArrayOutputStream().use { output ->
            val writer = DataOutputStream(output)
            writer.write(image, 0, 2); writer.writeShort(0xffe1); writer.writeShort(data.size + 2)
            writer.write(data); writer.write(image, 2, image.size - 2)
            output.toByteArray()
        }
    }
    fun le32(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    fun chunk(type: String, bytes: ByteArray): ByteArray =
        type.toByteArray() + le32(bytes.size) + bytes + ByteArray(bytes.size % 2)
    val originalChunks = image.copyOfRange(12, image.size)
    val hasVp8x = String(originalChunks, 0, 4, Charsets.US_ASCII) == "VP8X"
    val chunks = if (hasVp8x) {
        originalChunks[8] = (originalChunks[8].toInt() or 8).toByte()
        originalChunks
    } else {
        chunk("VP8X", byteArrayOf(8, 0, 0, 0, (width - 1).toByte(), 0, 0, (height - 1).toByte(), 0, 0)) + originalChunks
    }
    val body = "WEBP".toByteArray() + chunks + chunk("EXIF", tiff)
    return "RIFF".toByteArray() + le32(body.size) + body
}
