package app.tavernbridge.launcher.ui

import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.tavernbridge.launcher.data.CARD_CHANGED
import app.tavernbridge.launcher.data.DataLibraryAccess
import app.tavernbridge.launcher.data.LibraryCardImport
import app.tavernbridge.launcher.data.LibraryKind
import app.tavernbridge.launcher.data.hexDigest
import app.tavernbridge.launcher.data.libraryDecode
import app.tavernbridge.launcher.share.normalizeCardImage
import app.tavernbridge.launcher.share.readPngCard
import app.tavernbridge.launcher.share.realExifCard
import app.tavernbridge.launcher.termux.TermuxCommandResult
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LibraryCardImageImportTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun source(suffix: String): File {
        val dir = File(context.cacheDir, "encrypted-restore")
        check(dir.isDirectory || dir.mkdirs())
        // A private test document provider; no broad storage permission or source write grant.
        return File.createTempFile("portrait-", suffix, dir)
    }

    private fun uri(file: File) = FileProvider.getUriForFile(context, context.packageName + ".private-backup", file)
    private fun cleanupVerified() = assertTrue(LibraryCardImport.cacheRoot(context).listFiles().orEmpty().isEmpty())

    @Test fun selectedJpegAndWebpUseConfirmedPngBytesAndLeaveOriginalsAlone() = runBlocking {
        val inputs = listOf(source(".jpeg"), source(".webp"), source(".png"))
        var calls = 0
        try {
            val jpeg = realExifCard("JPEG", "Kim")
            inputs.first().writeBytes(jpeg)
            val native = normalizeCardImage(inputs.first(), checkNotNull(inputs.first().parentFile)).file
            val png = try { native.readBytes() } finally { native.delete() }
            val images = listOf(jpeg, realExifCard("WebP", "Kim"), png)
            val library = DataLibraryAccess(context, { listOf("default-user") }) { command, _ ->
                assertTrue(command.startsWith("library-import "))
                val args = Regex("'([^']*)'").findAll(command).map { it.groupValues[1] }.toList()
                assertEquals("cards", args[1])
                assertEquals(inputs[calls].nameWithoutExtension + ".png", libraryDecode(args[3]))
                val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val id = context.contentResolver.query(downloads, arrayOf("_id"), "_display_name = ?",
                    arrayOf(args[2]), null)!!.use { check(it.moveToFirst()); it.getLong(0) }
                val bytes = context.contentResolver.openInputStream(ContentUris.withAppendedId(downloads, id))!!.use { it.readBytes() }
                assertEquals("Kim" to "Writer", readPngCard(bytes.inputStream(), bytes.size.toLong()))
                if (calls == 2) assertArrayEquals(png, bytes)
                assertEquals(MessageDigest.getInstance("SHA-256").apply { update(bytes) }.hexDigest(), args[4])
                calls++
                TermuxCommandResult("", "imported_b64=" + args[3], "", 0, Activity.RESULT_OK, "")
            }
            val plans = inputs.zip(images).map { (file, image) ->
                file.writeBytes(image)
                library.plan(uri(file), LibraryKind.CARDS).also {
                    assertEquals("", it.rejection)
                    assertEquals(it.info, file.extension != "png", it.info.contains("→ PNG"))
                }
            }
            assertEquals(0, calls)
            cleanupVerified()
            val request = library.import("default-user", LibraryKind.CARDS, plans)
            assertTrue(request.execute().isSuccess)
            assertEquals(3, calls)
            for ((file, image) in inputs.zip(images)) assertArrayEquals(image, file.readBytes())
            cleanupVerified()
        } finally { inputs.forEach { it.delete() } }
    }

    @Test fun changedJpegAtSameUriIsNotAllowedByAStillValidOldConfirmation() = runBlocking {
        val file = source(".jpg")
        try {
            val library = DataLibraryAccess(context, { listOf("default-user") }) { _, _ ->
                error("A changed source must not reach Termux")
            }
            file.writeBytes(realExifCard("JPEG", "Alice"))
            val plan = library.plan(uri(file), LibraryKind.CARDS)
            assertEquals("", plan.rejection)
            val replacement = realExifCard("JPEG", "Grace")
            assertEquals(file.length(), replacement.size.toLong())
            file.writeBytes(replacement)
            val error = runCatching { library.import("default-user", LibraryKind.CARDS, listOf(plan)).execute() }.exceptionOrNull()
            assertTrue(error?.message, error?.message.orEmpty().contains(CARD_CHANGED))
            cleanupVerified()
            assertArrayEquals(replacement, file.readBytes())
        } finally { file.delete() }
    }
}
