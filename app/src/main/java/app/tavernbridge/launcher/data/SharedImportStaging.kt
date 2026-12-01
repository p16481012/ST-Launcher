package app.tavernbridge.launcher.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.tavernbridge.launcher.model.operationCancellationControl
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** App-owned transfer files only. The user-selected original is never removed here. */
internal class SharedImportStaging(private val context: Context) {
    data class Transfer(val uri: Uri, val name: String)
    data class ReadProbe(val transfer: Transfer, val token: String)
    data class CopyProgress(val bytes: Long, val total: Long, val name: String, val finished: Boolean = false)
    private val pending = context.getSharedPreferences("pending_import_transfers", Context.MODE_PRIVATE)
    private companion object { val processNonce = UUID.randomUUID().toString() }

    suspend fun markPlainReader(file: Transfer, finished: Boolean) = withContext(Dispatchers.IO) {
        val key = file.uri.toString()
        val receipt = TransferCleanupReceipt.parse(pending.getString(key, null))
        check(receipt != null && receipt.name == file.name) { "임시 ZIP의 소유 기록을 확인할 수 없어 전달하지 않았어요." }
        check(pending.edit().putString(key, receipt.forReader(processNonce, finished).encode()).commit()) {
            "평문 ZIP 정리 기록을 저장하지 못했어요."
        }
    }

    /** Publish a tiny app-owned file so the other app must prove actual read access. */
    suspend fun <T> withReadProbe(action: suspend (ReadProbe) -> T): T = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IllegalStateException(
            "[SHARED_STORAGE_PROBE_UNSUPPORTED]\n실제 공유 파일 접근 검사는 Android 10 이상에서 지원합니다. Android 9 이하는 Termux 저장소 권한을 직접 확인해 주세요.")
        currentCoroutineContext().ensureActive()
        currentCoroutineContext().operationCancellationControl()?.checkpoint()
        val name = "SillyTavern-Probe-${UUID.randomUUID()}.txt"
        val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: error("[SHARED_STORAGE_PROBE_FAILED]\nDownload 폴더에 접근 검사 파일을 만들지 못했습니다.")
        val transfer = Transfer(uri, name)
        try {
            check(pending.edit().putString(uri.toString(), "${System.currentTimeMillis()}|$name").commit())
            resolver.openOutputStream(uri, "w")?.use { it.write(token.toByteArray(Charsets.US_ASCII)) }
                ?: error("[SHARED_STORAGE_PROBE_FAILED]\nDownload 폴더에 접근 검사 파일을 쓰지 못했습니다.")
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) == 1)
            action(ReadProbe(transfer, token))
        } finally {
            remove(transfer)
        }
    }

    suspend fun copy(source: Uri, backup: Boolean, onProgress: (CopyProgress) -> Unit = {}): Transfer =
        copyLimited(source, backup, BackupTransferLimits.MAX_BYTES, null, onProgress)

    /** Library imports apply a smaller per-format cap even if a document provider omits SIZE.
     * Hash exactly the original bytes being copied, not a subsequent read of shared Download. */
    suspend fun copyLimited(source: Uri, backup: Boolean, maxBytes: Long, digest: java.security.MessageDigest?,
        onProgress: (CopyProgress) -> Unit = {}, measuredSourceBytes: Long? = null): Transfer {
        require(source.scheme == "content") { "파일 선택 화면에서 가져올 파일을 선택해 주세요." }
        return copyChecked(source, backup, maxBytes, digest, onProgress, measuredSourceBytes)
    }

    /** Internally generated card only. Never accept file:// from an Intent or document picker. */
    suspend fun copyLibraryCard(file: java.io.File, digest: java.security.MessageDigest): Transfer {
        val base = LibraryCardImport.cacheRoot(context).canonicalFile
        val local = file.canonicalFile
        require(local.parentFile?.parentFile == base && local.isFile) { "변환한 카드를 확인하지 못했어요." }
        return copyChecked(Uri.fromFile(local), false, app.tavernbridge.launcher.share.MAX_CARD_BYTES.toLong(),
            digest, {}, local.length())
    }

    private suspend fun copyChecked(source: Uri, backup: Boolean, maxBytes: Long, digest: java.security.MessageDigest?,
        onProgress: (CopyProgress) -> Unit, measuredSourceBytes: Long?): Transfer {
        var published: Transfer? = null
        try {
            return withContext(Dispatchers.IO) {
                copyToDownloads(source, backup, maxBytes, digest, onProgress, measuredSourceBytes).also { published = it }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // Cancellation while returning to Main can otherwise lose the completed Download URI.
            published?.let { transfer -> withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { remove(transfer) } }
            throw cancelled
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.copyToDownloads(source: Uri, backup: Boolean, maxBytes: Long,
        digest: java.security.MessageDigest?, onProgress: (CopyProgress) -> Unit, measuredSourceBytes: Long?): Transfer {
        require(maxBytes in 1L..BackupTransferLimits.MAX_BYTES)
        val operation = currentCoroutineContext().operationCancellationControl()
        operation?.checkpoint()
        val providerCancellation = CancellationSignal()
        val reading = AtomicReference<InputStream?>(null)
        val writing = AtomicReference<OutputStream?>(null)
        val cancellationWatcher = operation?.let { control -> launch(Dispatchers.IO) {
            control.awaitCancellationRequested()
            runCatching { providerCancellation.cancel() }
            runCatching { reading.get()?.close() }
            runCatching { writing.get()?.close() }
        } }
        return try {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("파일 가져오기는 Android 10 이상에서 지원합니다.")
        }
        val resolver = context.contentResolver
        onProgress(CopyProgress(0, -1, "선택한 파일 확인 중"))
        val sourceName = if (measuredSourceBytes != null) "선택한 PNG 카드" else displayName(source, providerCancellation)
        val declaredSize = measuredSourceBytes ?: resolver.query(source, arrayOf(OpenableColumns.SIZE), null, null, null, providerCancellation)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
        } ?: -1L
        onProgress(CopyProgress(0, declaredSize, sourceName))
        val limitMessage = if (maxBytes == BackupTransferLimits.MAX_BYTES) "가져올 파일은 8 GiB 이하여야 합니다."
            else "파일은 ${maxBytes / (1024 * 1024)} MiB 이하여야 해요."
        require(declaredSize <= maxBytes) { limitMessage }
        fun available() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (declaredSize >= 0) BackupTransferLimits.checkDownloadStagingSpace(declaredSize, available())
        val name = if (backup) "SillyTavern-Import-${UUID.randomUUID()}.zip" else "SillyTavern-File-${UUID.randomUUID()}.tmp"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, if (backup) "application/zip" else "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Download 폴더에 임시 파일을 만들지 못했습니다.")
        val transfer = Transfer(target, name)
        try {
            check(pending.edit().putString(target.toString(), "${System.currentTimeMillis()}|$name").commit()) {
                "임시 ZIP의 정리 기록을 남기지 못해 공유를 중단했어요."
            }
            val coroutine = currentCoroutineContext()
            resolver.openAssetFileDescriptor(source, "r", providerCancellation)?.use { descriptor ->
              descriptor.createInputStream().use { input ->
                reading.set(input)
                writeToDownload { resolver.openOutputStream(target, "w") }?.use { output ->
                    writing.set(output)
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    var sinceCheck = 0L
                    var lastReport = 0L
                    while (true) {
                        coroutine.ensureActive()
                        operation?.checkpoint()
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(total + count <= maxBytes) { limitMessage }
                        sinceCheck += count
                        if (sinceCheck >= 8 * 1024 * 1024) {
                            BackupTransferLimits.checkDownloadStagingSpace(
                                if (declaredSize >= total) declaredSize - total else null, available())
                            sinceCheck = 0
                        }
                        writeToDownload { output.write(buffer, 0, count) }
                        digest?.update(buffer, 0, count)
                        operation?.checkpoint()
                        total += count
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250L) {
                            onProgress(CopyProgress(total, declaredSize, sourceName))
                            lastReport = now
                        }
                    }
                    check(declaredSize < 0 || total == declaredSize) { "가져오는 동안 원본 파일 크기가 바뀌었습니다. 다시 선택해 주세요." }
                    writeToDownload { output.flush() }
                    operation?.checkpoint()
                    onProgress(CopyProgress(total, if (declaredSize >= 0) declaredSize else total, sourceName, true))
                } ?: error("임시 파일에 쓸 수 없습니다.")
              }
            } ?: error("선택한 파일을 읽을 수 없습니다.")
            check(resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) == 1) {
                "임시 파일을 Termux에 전달하지 못했어요."
            }
            operation?.checkpoint()
            transfer
        } catch (error: Exception) {
            remove(transfer)
            throw error
        }
        } catch (error: Exception) {
            // Closing a blocked provider read may surface as IOException rather
            // than the cooperative exception; retain its intentional outcome.
            if (error is OperationCanceledException ||
                error is IOException && error.message.orEmpty().contains(Regex("(?i)closed|cancelled|canceled|interrupted|EBADF"))) {
                operation?.checkpoint()
            }
            throw error
        } finally {
            cancellationWatcher?.cancel()
            reading.set(null)
            writing.set(null)
        }
    }

    suspend fun displayNameCancellable(source: Uri): String = withContext(Dispatchers.IO) {
        val operation = currentCoroutineContext().operationCancellationControl()
        operation?.checkpoint()
        val signal = CancellationSignal()
        val watcher = operation?.let { control -> launch(Dispatchers.IO) {
            control.awaitCancellationRequested()
            runCatching { signal.cancel() }
        } }
        try { displayName(source, signal).also { operation?.checkpoint() } }
        catch (error: Exception) {
            if (error is OperationCanceledException) operation?.checkpoint()
            throw error
        }
        finally { watcher?.cancel() }
    }

    fun displayName(source: Uri, cancellationSignal: CancellationSignal? = null): String = context.contentResolver.query(
        source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, cancellationSignal,
    )?.use { if (it.moveToFirst()) it.getString(0) else null }
        ?: throw IllegalArgumentException("파일 이름을 확인할 수 없습니다.")

    fun remove(transfer: Transfer) {
        // Best-effort cleanup must not turn a completed restore into a false failure.
        runCatching {
            context.contentResolver.delete(transfer.uri, null, null)
            pending.edit().remove(transfer.uri.toString()).apply()
        }
    }

    /** Only the private snapshots made by the share screen, never paths from an incoming Intent. */
    suspend fun stageCard(file: java.io.File): Transfer = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("공유로 가져오기는 Android 10 이상에서 지원해요.")
        val base = java.io.File(context.cacheDir, "share-import").canonicalFile
        require(file.canonicalFile.parentFile?.parentFile == base && file.isFile &&
            file.length() in 1L..(20L*1024*1024)) { "공유한 임시 파일을 확인할 수 없어요." }
        BackupTransferLimits.checkDownloadStagingSpace(file.length(), StatFs(Environment.getExternalStorageDirectory().path).availableBytes)
        val resolver = context.contentResolver
        val name = "SillyTavern-File-${UUID.randomUUID()}.tmp"
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE,"application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS); put(MediaStore.Downloads.IS_PENDING,1)
        }) ?: error("Download 임시 파일을 만들지 못했어요.")
        val transfer = Transfer(uri,name)
        try {
            check(pending.edit().putString(uri.toString(), "${System.currentTimeMillis()}|$name").commit())
            resolver.openOutputStream(uri,"w")?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("임시 파일에 쓰지 못했어요.")
            check(resolver.update(uri,ContentValues().apply { put(MediaStore.Downloads.IS_PENDING,0) },null,null)==1)
            transfer
        } catch (e: Throwable) { remove(transfer); throw e }
    }

    /** Never clean a live transfer. Called only after doctor confirms the manager is idle. */
    suspend fun cleanAbandoned() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        pending.all.forEach { (rawUri, rawRecord) ->
            val receipt = TransferCleanupReceipt.parse(rawRecord as? String) ?: return@forEach
            if (!receipt.abandoned(now, processNonce)) return@forEach
            val name = receipt.name
            val uri = Uri.parse(rawUri)
            if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY) return@forEach
            runCatching {
                if (displayName(uri) == name) remove(Transfer(uri, name))
            }
        }
    }
}
