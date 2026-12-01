package app.tavernbridge.launcher.data

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Closing the active stream also interrupts providers already blocked in read(). */
internal suspend fun <T> withSourceAccess(
    block: suspend (CancellationSignal, AtomicReference<InputStream?>) -> T,
): T = withContext(Dispatchers.IO) {
    val signal = CancellationSignal()
    val reading = AtomicReference<InputStream?>(null)
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally {
            runCatching { signal.cancel() }
            runCatching { reading.get()?.close() }
        }
    }
    try {
        currentCoroutineContext().ensureActive()
        block(signal, reading).also { currentCoroutineContext().ensureActive() }
    } catch (error: Exception) {
        // Providers commonly report IOException / OperationCanceledException on close.
        // Preserve coroutine cancellation instead of opening another picker or showing failure.
        currentCoroutineContext().ensureActive()
        throw error
    } finally {
        watcher.cancel()
        reading.set(null)
    }
}

/** ACTION_CREATE_DOCUMENT can return an existing URI. Prove it is empty without opening
 * it for writing; a stale SIZE=0 must never authorize truncation. A pipe needs one byte. */
internal suspend fun ContentResolver.isEmptyPickedDocument(uri: Uri): Boolean = withSourceAccess { signal, reading ->
    openAssetFileDescriptor(uri, "r", signal)?.use { descriptor ->
        when (descriptor.length) {
            0L -> true
            in 1L..Long.MAX_VALUE -> false
            else -> descriptor.createInputStream().use { stream -> reading.set(stream); stream.read() == -1 }
        }
    } == true
}
