package app.tavernbridge.launcher.ui

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import app.tavernbridge.launcher.data.SharedImportStaging
import app.tavernbridge.launcher.data.TransferCleanupReceipt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ReviewedPlaintextCleanupTest {
    @SdkSuppress(minSdkVersion = 29)
    @Test fun nextIdleSessionRemovesOnlyTheConfirmedAbandonedPreview() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val testId = UUID.randomUUID().toString()
        val prefs = app.getSharedPreferences("test-cleanup-$testId", Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        val staging = SharedImportStaging(isolated)
        val resolver = app.contentResolver
        val created = mutableListOf<Uri>()
        fun seed(phase: String): SharedImportStaging.Transfer {
            val name = "SillyTavern-Import-${UUID.randomUUID()}.zip"
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }))
            created.add(uri)
            val r = TransferCleanupReceipt(System.currentTimeMillis(), name)
            if (phase != "untracked") {
                val proof = if (phase == "ordinary") r else r.forReader(testId, phase == "reviewed")
                assertTrue(prefs.edit().putString(uri.toString(), proof.encode()).commit())
            }
            return SharedImportStaging.Transfer(uri, name)
        }
        fun exists(f: SharedImportStaging.Transfer) = resolver.query(f.uri, arrayOf(MediaStore.Downloads._ID), null, null, null)?.use { it.moveToFirst() } == true
        try {
            val old = seed("reviewed"); val active = seed("handoff"); val mine = seed("ordinary")
            val ordinary = seed("ordinary"); val original = seed("untracked")
            staging.markPlainReader(mine, finished = true)
            staging.cleanAbandoned()
            assertFalse(exists(old))
            for (keep in listOf(active, mine, ordinary, original)) assertTrue(exists(keep))
        } finally {
            for (uri in created) resolver.delete(uri, null, null)
            app.deleteSharedPreferences("test-cleanup-$testId")
        }
        Unit
    }
}
