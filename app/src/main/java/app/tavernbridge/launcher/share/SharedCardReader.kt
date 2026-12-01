package app.tavernbridge.launcher.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.JsonReader
import android.util.JsonToken
import java.io.DataInputStream
import java.io.File
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX_CARD_BYTES = 20 * 1024 * 1024
internal const val MAX_SHARED_CARDS = 20
internal data class SharedCard(val file: File, val label: String, val name: String, val creator: String,
    val hash: String, val preview: Bitmap?, val sourceFormat: String = "PNG")
internal data class IncomingCard(val label: String, val card: SharedCard? = null, val error: String = "")
internal const val CARD_WITHOUT_METADATA = "그림 안에 캐릭터 설정이 없어요."
internal const val TERMUX_CARD_GRANT_HINT = "Termux가 이 파일의 읽기 권한을 전달하지 않았어요. 아래 ‘원본 카드 다시 선택’에서 파일을 직접 골라 주세요."

private fun bad(): Nothing = throw IllegalArgumentException("카드 설정은 있지만 내용을 읽을 수 없어요. 원본 PNG 파일을 확인해 주세요.")
private fun badImage(): Nothing = throw IllegalArgumentException("PNG가 손상되었거나 끝까지 저장되지 않았어요. 원본 파일을 다시 골라 주세요.")
private val signature = byteArrayOf(0x89.toByte(),80,78,71,13,10,26,10)

// SillyTavern reads the tEXt payload with Buffer.from(text, 'base64').
// Accept conventional wrapping, URL alphabet and omitted padding, but never discard
// unrelated bytes or accept bad padding/tail bits. The PNG snapshot itself stays unchanged.
private fun decodeCardText(input: ByteArray): ByteArray {
    var size = 0
    for (raw in input) when (val n = raw.toInt() and 255) {
        9, 10, 13, 32 -> Unit
        else -> input[size++] = when (n) { 45 -> 43; 95 -> 47; else -> n }.toByte()
    }
    if (size == 0) bad()
    val bytes = try { Base64.getDecoder().decode(if (size == input.size) input else input.copyOf(size)) }
        catch (_: IllegalArgumentException) { bad() }
    if (bytes.isEmpty()) bad()
    val quantum = 1 + (bytes.size - 1) % 3
    val tail = Base64.getEncoder().encode(bytes.copyOfRange(bytes.size - quantum, bytes.size))
    val count = if (size % 4 == 0) 4 else size % 4
    if (!(0 until count).all { tail[it] == input[size-count+it] }) bad()
    return bytes
}

internal fun readPngCard(file: File): Pair<String,String> =
    file.inputStream().use { readPngCard(it,file.length()) }

/** Handles providers without SIZE without loading an image or trusting unbounded chunk lengths. */
internal fun readPngCard(source: InputStream, size: Long?): Pair<String,String> {
    require(size == null || size in 8L..MAX_CARD_BYTES.toLong()) { "PNG 파일 크기를 확인해 주세요. 20 MiB 이하만 넣을 수 있어요." }
    DataInputStream(source.buffered()).use { input ->
        for (i in signature.indices) if (input.read() != (signature[i].toInt() and 255))
            throw IllegalArgumentException("캐릭터 카드는 PNG만 넣을 수 있어요.")
        var left = (size ?: MAX_CARD_BYTES.toLong()) - 8
        var chunks = 0
        var data = false
        var end = false
        val tags = mutableMapOf<String,ByteArray>()
        val buffer = ByteArray(64 * 1024)
        while (left >= 12 && ++chunks <= 65536) {
            val n = input.readInt()
            if (n < 0 || n + 12L > left) badImage()
            val type = ByteArray(4).also { input.readFully(it) }
            val kind = String(type, Charsets.US_ASCII)
            if (chunks == 1 && (kind != "IHDR" || n != 13) || chunks != 1 && kind == "IHDR") badImage()
            val crc = CRC32().apply { update(type) }
            // Inspect only the 5-byte card keyword; stream unrelated images and text without retaining them.
            val prefix = if (kind == "tEXt") ByteArray(minOf(n,6)).also { input.readFully(it); crc.update(it) } else ByteArray(0)
            val zero = prefix.indexOf(0.toByte())
            val key = if (zero > 0) String(prefix,0,zero,Charsets.US_ASCII).lowercase(java.util.Locale.ROOT) else ""
            var remaining = n-prefix.size
            if (key == "ccv3" || key == "chara") {
                if (key in tags) bad()
                val buffered = prefix.size - zero - 1
                tags[key] = ByteArray(buffered + remaining).also {
                    prefix.copyInto(it, 0, zero+1)
                    input.readFully(it,buffered,remaining); crc.update(it,buffered,remaining)
                }
            } else while (remaining > 0) {
                val count = minOf(buffer.size,remaining)
                input.readFully(buffer,0,count); crc.update(buffer,0,count); remaining -= count
            }
            if (crc.value.toInt() != input.readInt()) badImage()
            left -= n+12L
            if (kind == "IDAT") data = true
            if (kind == "IEND") { end = n == 0 && (size == null || left == 0L) && input.read() == -1; break }
        }
        if (!end || !data) badImage()
        val encoded = tags["ccv3"] ?: tags["chara"] ?: throw IllegalArgumentException(CARD_WITHOUT_METADATA)
        val bytes = decodeCardText(encoded)
        var name = ""; var nested = ""; var creator = ""
        try {
            JsonReader(InputStreamReader(ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder())).use { r ->
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "name" -> if (r.peek() == JsonToken.STRING) name=r.nextString() else r.skipValue()
                    "data" -> if (r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject()
                        while (r.hasNext()) when (r.nextName()) {
                            "name" -> if (r.peek()==JsonToken.STRING) nested=r.nextString() else r.skipValue()
                            "creator" -> if (r.peek()==JsonToken.STRING) creator=r.nextString() else r.skipValue()
                            else -> r.skipValue()
                        }
                        r.endObject()
                    } else r.skipValue()
                    else -> r.skipValue()
                }
                r.endObject()
                if (r.peek()!=JsonToken.END_DOCUMENT) bad()
            }
        } catch (_: Exception) { bad() }
        val chosen = cardText(nested.ifBlank { name })
        require(chosen.isNotEmpty()) { "카드 설정에 캐릭터 이름이 없어요. 원본 파일을 확인해 주세요." }
        return chosen to cardText(creator)
    }
}

internal fun cardText(s: String) = s.replace(Regex("[\\p{Cc}\\p{Cf}]")," ").trim().take(200)

internal fun cardImportLabel(sourceLabel: String, cardName: String): String {
    if (sourceLabel.isBlank()) return cardName
    return if (sourceLabel.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in setOf("jpg", "jpeg", "webp"))
        sourceLabel.substringBeforeLast('.').ifBlank { cardName } + ".png"
    else sourceLabel
}

private suspend fun sha256Of(file: File): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val scope = currentCoroutineContext()
    file.inputStream().use { input ->
        val block = ByteArray(64 * 1024)
        while (true) {
            scope.ensureActive()
            val n = input.read(block)
            if (n < 0) break
            digest.update(block, 0, n)
        }
    }
    return digest.digest()
}

internal suspend fun receiveCard(context: Context, source: Uri, directory: File): IncomingCard {
    var label = "공유 파일"
    var cached: File? = null
    var converted: File? = null
    try {
        require(source.scheme=="content" && !source.authority.isNullOrBlank() && source.authority?.contains('@')==false) { "공유한 파일을 읽을 수 없어요." }
        val provider = context.packageManager.resolveContentProvider(source.authority!!,0)
        require(source.authority!=context.packageName+".private-backup" && provider?.applicationInfo?.uid != android.os.Process.myUid()) { "런처 내부 파일은 공유로 가져올 수 없어요." }
        // Never dereference a content URI for which the sender has not delegated read access.
        if (context.checkUriPermission(source,android.os.Process.myPid(),android.os.Process.myUid(),
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw IllegalArgumentException(if (provider?.packageName == "com.termux" || source.authority == "com.termux.files")
                TERMUX_CARD_GRANT_HINT else "파일 읽기 권한이 없어요. 원본 카드 파일을 파일 앱에서 직접 골라 주세요.")
        label = runCatching { context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) cardText(it.getString(0).orEmpty()) else ""
        } }.getOrNull().orEmpty()
        val hasSourceName=label.isNotBlank()
        if (!hasSourceName) label="공유 파일"
        val file = File(directory,UUID.randomUUID().toString()+".png")
        check(file.createNewFile()); cached=file
        val digest=MessageDigest.getInstance("SHA-256"); val scope=currentCoroutineContext()
        context.contentResolver.openInputStream(source)?.use { input -> file.outputStream().buffered().use { out ->
            val block=ByteArray(64*1024);var total=0
            while(true){
                scope.ensureActive()
                val n=input.read(block); if(n<0)break
                total+=n; require(total<=MAX_CARD_BYTES) { "파일이 너무 커요. 20 MB 이하만 넣을 수 있어요." }
                out.write(block,0,n);digest.update(block,0,n)
            }
        } } ?: error("공유 파일을 열지 못했어요.")
        if ((label.endsWith(".json",true) || label.endsWith(".charx",true)) &&
            runCatching { detectCardFormat(file) }.exceptionOrNull() is IllegalArgumentException) {
            throw IllegalArgumentException("이 형식은 실리태번 화면의 ‘캐릭터 가져오기’로 넣어 주세요.")
        }
        val normalized = normalizeCardImage(file, directory)
        val png = normalized.file
        if (png != file) converted = png
        val (name,creator) = readPngCard(png)
        val bounds=BitmapFactory.Options().also { it.inJustDecodeBounds=true; BitmapFactory.decodeFile(png.path,it) }
        if(bounds.outWidth<=0 || bounds.outHeight<=0)badImage()
        var sample=1
        while(maxOf(bounds.outWidth,bounds.outHeight).toLong()/sample>288)sample*=2
        require(bounds.outWidth.toLong()*bounds.outHeight<=100_000_000) { "그림 크기가 너무 커서 안전하게 미리 볼 수 없어요." }
        val hash = if (png == file) digest.digest() else sha256Of(png)
        val preview=BitmapFactory.decodeFile(png.path,BitmapFactory.Options().apply { inSampleSize=sample }) ?: badImage()
        val incoming = IncomingCard(label,SharedCard(png, cardImportLabel(if (hasSourceName) label else "", name),name,creator,
            hash.joinToString("") { "%02x".format(it) },preview,normalized.sourceFormat))
        if (png == file) cached = null else converted = null
        return incoming
    } catch(e: kotlinx.coroutines.CancellationException){throw e}
    catch(e: java.io.EOFException){return IncomingCard(label,error="그림이 끝까지 저장되지 않았어요. 원본 파일을 다시 골라 주세요.")}
    catch(e: SecurityException){return IncomingCard(label,error="공유 앱이 원본을 읽을 권한을 주지 않았어요. 파일 앱에서 직접 골라 주세요.")}
    catch(e: Exception){return IncomingCard(label,error=if(e is IllegalArgumentException) e.message ?: "카드를 확인할 수 없어요." else "파일을 읽을 수 없어요. 원본을 다시 공유해 주세요.")}
    finally{converted?.delete(); cached?.delete()}
}
