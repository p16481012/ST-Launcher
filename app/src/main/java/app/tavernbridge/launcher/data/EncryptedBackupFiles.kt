package app.tavernbridge.launcher.data

import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Only the decrypt staging directory is owned here. Never removes a user-selected input. */
internal class EncryptedBackupFiles(context: Context, private val resolver: ContentResolver = context.contentResolver) {
    private val context = context.applicationContext
    private val directory = File(context.cacheDir, "encrypted-restore")
    companion object { private val activeFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>() }
    init {
        // A new process has no active owners. Only this feature's exact private filenames are removed.
        if (directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
            directory.listFiles()?.forEach { if (it.absolutePath !in activeFiles) remove(it) }
        }
    }

    fun remove(file: File?) = runCatching {
        if (file != null && file.parentFile?.canonicalFile == directory.canonicalFile &&
            file.name.matches(Regex("decrypt-[a-f0-9-]{36}\\.zip")) && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
            file.delete(); activeFiles.remove(file.absolutePath)
        }
    }.getOrNull()
    fun uri(file: File): Uri = FileProvider.getUriForFile(context, "${context.packageName}.private-backup", file)

    private fun preflight(condition: Boolean, message: String) {
        if (!condition) throw BackupTransferPreflightException(message)
    }

    /** Check before ACTION_CREATE_DOCUMENT, so an unreadable original cannot create an empty output. */
    suspend fun inspectSource(source: Uri): Long = withSourceAccess { signal, reading ->
        preflight(source.scheme == "content", "파일 앱에서 원본 ZIP을 선택해 주세요.")
        val coroutine = currentCoroutineContext()
        resolver.openAssetFileDescriptor(source, "r", signal)?.use { descriptor ->
            descriptor.createInputStream().use { input ->
                reading.set(input)
                val length = descriptor.length
                if (length >= 0) BackupTransferLimits.checkEncryptedSize(length)
                BackupTransferPolicy.measureOpenedZip(length, input, BackupTransferLimits.MAX_BYTES,
                    allowSpanned = true, checkpoint = coroutine::ensureActive)
            }
        } ?: throw BackupTransferPreflightException("원본 ZIP을 열지 못했어요. 파일 앱에서 다시 선택해 주세요.")
    }

    suspend fun encrypt(source: Uri, target: Uri, password: CharArray, bytes: Long, progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val signal = CancellationSignal()
        val reading = AtomicReference<InputStream?>(null)
        val writing = AtomicReference<OutputStream?>(null)
        val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { signal.cancel(); runCatching { reading.get()?.close() }; runCatching { writing.get()?.close() } }
        }
        try {
            preflight(source.scheme == "content" && target.scheme == "content" && source != target && DocumentsContract.isDocumentUri(context, target), "새 저장 파일을 선택해 주세요.")
            preflight(!(source.authority == target.authority && runCatching { DocumentsContract.getDocumentId(source) == DocumentsContract.getDocumentId(target) }.getOrDefault(false)), "원본에는 덮어쓰지 않습니다. 다른 새 파일을 선택해 주세요.")
            BackupTransferLimits.checkEncryptedSize(bytes)
            val coroutine = currentCoroutineContext()
            resolver.openAssetFileDescriptor(source, "r", signal)?.use { descriptor ->
                val length = descriptor.length
                preflight(length < 0 || length == bytes, "선택한 뒤 원본 ZIP의 크기가 바뀌었어요. 다시 선택해 주세요.")
                PushbackInputStream(descriptor.createInputStream(), 4).use { input ->
                    reading.set(input)
                    input.unread(BackupTransferPolicy.readZipPrefix(input, true, coroutine::ensureActive))
                    writeSelectedBackupDocument({ resolver.isEmptyPickedDocument(target) }, coroutine::ensureActive) {
                        resolver.openAssetFileDescriptor(target, "w", signal)?.use { destination ->
                            destination.createOutputStream().use { output ->
                                writing.set(output)
                                EncryptedBackupCodec.encrypt(input, output, password, bytes, { coroutine.ensureActive() }) { progress(it, bytes) }
                            }
                        } ?: error("새 파일을 열지 못했습니다.")
                    }
                }
            } ?: error("원본을 읽지 못했습니다.")
            coroutine.ensureActive()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is BackupTransferPreflightException || error is SelectedBackupWriteException) throw error
            throw IOException("암호화 저장을 완료하지 못했습니다. 원본 ZIP은 유지했습니다. 저장 공간과 파일 접근을 확인해 주세요.", error)
        } finally { password.fill('\u0000'); watcher.cancel(); reading.set(null); writing.set(null) }
    }

    suspend fun decrypt(source: Uri, password: CharArray, progress: (Long, Long) -> Unit): File {
      var produced: File? = null
      try { return withContext(Dispatchers.IO) {
        val signal = CancellationSignal()
        val reading = AtomicReference<InputStream?>(null)
        val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { signal.cancel(); runCatching { reading.get()?.close() } }
        }
        var outputFile: File? = null
        var complete = false
        try {
            require(source.scheme == "content")
            val header = resolver.openAssetFileDescriptor(source, "r", signal)?.use { fd ->
                fd.createInputStream().use { input -> reading.set(input); EncryptedBackupCodec.inspectHeader(input) }
            } ?: error("암호화 백업을 열 수 없습니다.")
            BackupTransferLimits.checkDecryptionSpace(header.plaintextBytes,
                StatFs(context.cacheDir.absolutePath).availableBytes,
                StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes)
            check(directory.isDirectory || directory.mkdir())
            check(!java.nio.file.Files.isSymbolicLink(directory.toPath()))
            val file = File(directory, "decrypt-${UUID.randomUUID()}.zip")
            check(file.createNewFile()); outputFile = file; produced = file
            activeFiles.add(file.absolutePath)
            file.setReadable(false, false); file.setWritable(false, false); file.setReadable(true, true); file.setWritable(true, true)
            val coroutine = currentCoroutineContext()
            resolver.openAssetFileDescriptor(source, "r", signal)?.use { fd ->
                fd.createInputStream().use { input ->
                    reading.set(input)
                    FileOutputStream(file).use { output ->
                        EncryptedBackupCodec.decrypt(input, output, password, header.plaintextBytes, { coroutine.ensureActive() }) { progress(it, header.plaintextBytes) }
                        output.fd.sync()
                    }
                }
            } ?: error("암호화 백업을 읽지 못했습니다.")
            coroutine.ensureActive(); complete = true; file
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is EncryptedBackupException || error is BackupTransferPreflightException) throw error
            throw IOException("복호화를 완료하지 못했습니다. 설치 데이터는 변경하지 않았습니다. 앱 저장 공간과 파일 접근을 확인해 주세요.", error)
        } finally {
            password.fill('\u0000'); watcher.cancel(); reading.set(null)
            if (!complete) remove(outputFile)
        }
      } } catch (cancelled: CancellationException) {
          // withContext can discard a completed result when returning to a cancelled caller.
          remove(produced)
          throw cancelled
      } finally { password.fill('\u0000') }
    }
}
