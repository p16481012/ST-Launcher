package app.tavernbridge.launcher.data

import android.content.Context
import app.tavernbridge.launcher.model.operationCheckpoint
import app.tavernbridge.launcher.share.MAX_CARD_BYTES
import app.tavernbridge.launcher.share.cardImportLabel
import app.tavernbridge.launcher.share.checkCardConversionDimensions
import app.tavernbridge.launcher.share.detectCardFormat
import app.tavernbridge.launcher.share.normalizeCardImage
import app.tavernbridge.launcher.share.readEmbeddedCardDocument
import app.tavernbridge.launcher.share.readPngCard
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class LibraryCardProof(val bytes: Long, val hash: String, val format: String, val cardName: String)

/** The digest in the confirmation sheet describes the source, not the eventual PNG. */
internal class LibraryCardImport(private val context: Context, private val staging: SharedImportStaging) {
    companion object {
        fun cacheRoot(context: Context) = File(context.cacheDir, "library-card-import")
        private var initialized: File? = null

        // All app components use the same process. Remove abandoned private snapshots after process death.
        @Synchronized private fun newSession(context: Context): File {
            val root = cacheRoot(context)
            check(root.isDirectory || root.mkdirs()) { "카드를 확인할 임시 공간을 만들지 못했어요." }
            if (initialized != root) {
                root.listFiles()?.filter { runCatching { UUID.fromString(it.name).toString() == it.name }.getOrDefault(false) }
                    ?.forEach { if (it.canonicalFile.parentFile == root.canonicalFile) clearSession(it) }
                initialized = root
            }
            return File(root, UUID.randomUUID().toString()).also { check(it.mkdir()) }
        }

        private fun clearSession(dir: File) {
            // The converter writes only flat files. Do not traverse any links or unknown directories.
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    suspend fun plan(basic: LibraryFilePlan): LibraryFilePlan {
        val digest = MessageDigest.getInstance("SHA-256")
        return checkNotNull(context.contentResolver.openInputStream(basic.uri)) { "선택한 카드를 읽지 못했어요." }
            .buffered().use { source ->
                source.mark(1)
                val looksPng = source.read() == 0x89
                source.reset()
                if (looksPng) {
                    // Common case: the PNG parser streams chunks and enforces its own 20 MiB cap.
                    val meter = LimitedInput(java.security.DigestInputStream(source, digest), MAX_CARD_BYTES.toLong())
                    val (name, _) = readPngCard(meter, null)
                    preview(basic, name, "PNG", meter.total, digest)
                } else inSession { dir ->
                    val snapshot = snapshot(source, dir, digest)
                    val format = detectCardFormat(snapshot)
                    val doc = readEmbeddedCardDocument(snapshot)
                    checkCardConversionDimensions(snapshot, doc.orientation)
                    preview(basic, doc.name, format, snapshot.length(), digest)
                }
            }
    }

    private fun preview(basic: LibraryFilePlan, name: String, format: String, bytes: Long, digest: MessageDigest): LibraryFilePlan {
        val label = basic.name.takeIf { it.length in 1..500 && !it.contains('\u0000') &&
            it.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in setOf("png", "jpg", "jpeg", "webp") }.orEmpty()
        val info = if (format == "PNG") "PNG 캐릭터 카드 · $name" else "$format → PNG · $name"
        return basic.copy(name = cardImportLabel(label.ifBlank { "$name.png" }, name), info = info,
            card = LibraryCardProof(bytes, digest.hexDigest(), format, name))
    }

    /** Only called after consent. PNG streams directly; JPEG/WebP is rechecked before conversion. */
    suspend fun stage(item: LibraryFilePlan, outputHash: MessageDigest): SharedImportStaging.Transfer {
        val proof = checkNotNull(item.card)
        if (proof.format == "PNG") return staging.copyLimited(item.uri, false, MAX_CARD_BYTES.toLong(),
            outputHash, measuredSourceBytes = proof.bytes)
        var published: SharedImportStaging.Transfer? = null
        try {
            return withContext(Dispatchers.IO) {
                inSession { dir ->
                    val sourceHash = MessageDigest.getInstance("SHA-256")
                    val raw = checkNotNull(context.contentResolver.openInputStream(item.uri)) { "선택한 카드를 읽지 못했어요." }
                        .use { snapshot(it, dir, sourceHash) }
                    check(raw.length() == proof.bytes && sourceHash.hexDigest() == proof.hash) { CARD_CHANGED }
                    val normalized = normalizeCardImage(raw, dir)
                    check(normalized.sourceFormat == proof.format && normalized.file != raw) { CARD_CHANGED }
                    check(readPngCard(normalized.file).first == proof.cardName) { "변환한 카드의 캐릭터 정보를 확인하지 못했어요." }
                    operationCheckpoint()
                    staging.copyLibraryCard(normalized.file, outputHash).also { published = it }
                }
            }
        } catch (cancel: CancellationException) {
            // withContext may be cancelled as ownership of a completed Download transfer returns.
            published?.let(staging::remove)
            throw cancel
        }
    }

    private suspend fun <T> inSession(block: suspend (File) -> T): T {
        val dir = newSession(context)
        return try { block(dir) } finally { clearSession(dir) }
    }

    private suspend fun snapshot(source: InputStream, dir: File, digest: MessageDigest): File {
        val target = File(dir, "original")
        val coroutine = currentCoroutineContext()
        target.outputStream().buffered().use { out ->
            var bytes = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                coroutine.ensureActive()
                operationCheckpoint()
                val n = source.read(buffer)
                if (n < 0) break
                bytes += n
                require(bytes <= MAX_CARD_BYTES) { "파일이 너무 커요. 20 MiB 이하만 넣을 수 있어요." }
                out.write(buffer, 0, n)
                digest.update(buffer, 0, n)
            }
        }
        return target
    }
}

internal const val CARD_CHANGED = "확인한 뒤 카드가 바뀌었어요. 원본을 다시 골라 주세요."
internal fun MessageDigest.hexDigest(): String = digest().joinToString("") { "%02x".format(it) }
