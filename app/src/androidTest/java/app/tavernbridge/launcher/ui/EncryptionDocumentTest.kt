package app.tavernbridge.launcher.ui

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import app.tavernbridge.launcher.data.EncryptedBackupCodec
import app.tavernbridge.launcher.data.EncryptedBackupFiles
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@SdkSuppress(minSdkVersion = 29)
class EncryptionDocumentTest {
    /** Only the in-process resolver sees these URIs. No registered provider, user's Download,
     * or storage permission is used. Like a cloud/search provider the input only offers a pipe. */
    private class Documents(val source: Uri, val target: Uri, val out: File, var data: ByteArray) : ContentProvider() {
        var writes = 0
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, sort: String?): Cursor? = null
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unexpected insert")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("unexpected delete")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("unexpected update")
        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
            if (uri == source && mode == "r") {
                val (read, write) = ParcelFileDescriptor.createPipe()
                // This fixture is smaller than one pipe buffer; the EOF defines its length.
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(data) }
                return AssetFileDescriptor(read, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
            require(uri == target)
            if (mode == "w") writes++
            return AssetFileDescriptor(ParcelFileDescriptor.open(out, ParcelFileDescriptor.parseMode(mode)),
                0L, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
    }

    @Test fun unindexedPipeIsMeasuredBeforePickerAndEncryptsWithoutChangingOriginal() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val source = Uri.parse("content://fixture.invalid/selection")
        // Use a known Android document-shaped URI for isDocumentUri(); I/O is routed
        // exclusively to Documents via ContentResolver.wrap, never to external storage.
        val target = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:fixture")
        val original = ByteArrayOutputStream().also { sink ->
            ZipOutputStream(sink).use { it.putNextEntry(ZipEntry("example.txt")); it.write(65); it.closeEntry() }
        }.toByteArray()
        val local = File.createTempFile("encrypted-provider-test-", ".tmp", context.cacheDir)
        try {
            val docs = Documents(source, target, local, byteArrayOf(1,2,3,4))
            val files = EncryptedBackupFiles(context, ContentResolver.wrap(docs))
            assertTrue(runCatching { files.inspectSource(source) }.isFailure)
            assertEquals(0, docs.writes)
            docs.data = original.copyOf()
            val length = files.inspectSource(source)
            assertEquals(original.size.toLong(), length)
            files.encrypt(source, target, "test-password-only".toCharArray(), length) { _, _ -> }
            assertEquals(1, docs.writes)
            val plain = ByteArrayOutputStream()
            local.inputStream().use { EncryptedBackupCodec.decrypt(it, plain, "test-password-only".toCharArray(), length) }
            assertArrayEquals(original, plain.toByteArray())
            assertArrayEquals(original, docs.data)
            // Picker-returned nonempty output is never opened for writing or removed.
            val encrypted = local.readBytes()
            assertTrue(runCatching { files.encrypt(source, target, "test-password-only".toCharArray(), length) { _, _ -> } }.isFailure)
            assertEquals(1, docs.writes)
            assertArrayEquals(encrypted, local.readBytes())
        } finally { local.delete() }
        Unit
    }
}
