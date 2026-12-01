package app.tavernbridge.launcher.ui

import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tavernbridge.launcher.model.AppTheme
import app.tavernbridge.launcher.share.*
import app.tavernbridge.launcher.ui.theme.SillyTavernLauncherTheme
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareCardImportTest {
    @get:Rule val ui = createComposeRule()

    @Test fun missingMetadataOffersANewFileSelectionWithoutGuessingTheSenderOrImporting() {
        var picks = 0
        ui.setContent { SillyTavernLauncherTheme(AppTheme.LIGHT) {
            ShareImportScreen(CardScreenState(step = ShareStep.INVALID, detail = CARD_WITHOUT_METADATA), {}, {},
                { _,_ -> }, { fail("No file was approved") }, {}, {}, {}, { picks++ })
        } }
        ui.onNodeWithText("디스코드", substring = true).assertDoesNotExist()
        ui.onNodeWithText("원본 카드 다시 선택").performClick()
        ui.runOnIdle { assertEquals(1, picks) }
    }

    @Test fun previewRequiresUserActionAndOffersActualCollisionName() {
        val card = SharedCard(File("Alice.png"), "Alice.png", "Alice", "작가", "", null)
        val state = CardScreenState(step = ShareStep.READY, incoming = listOf(IncomingCard("Alice",card)),
            users = listOf("default-user","guest"), user = "default-user", serverRunning = true,
            plans = listOf(true to "Alice (2).png"))
        var submitted = false; var selected = ""; var skip = false
        ui.setContent { SillyTavernLauncherTheme(AppTheme.LIGHT) {
            ShareImportScreen(state, {}, { selected=it }, { _,value -> skip=value }, { submitted=true }, {}, {}, {})
        } }
        ui.onNodeWithText("Alice (2).png").assertExists()
        ui.onNodeWithText("사용자").performClick()
        ui.onNodeWithText("guest").performClick()
        ui.runOnIdle { assertEquals("guest",selected); assertFalse(submitted) }
        ui.onNodeWithText("넣지 않기").performClick()
        ui.runOnIdle { assertTrue(skip) }
        ui.onNodeWithText("가져오기").performClick()
        ui.runOnIdle { assertTrue(submitted) }
    }

    @Test fun metadataAcceptsBothKeywordLengthsAndPrefersV3() {
        fun make(vararg entries: Pair<String,String>, encode: (String) -> ByteArray = { Base64.getEncoder().encode(it.toByteArray()) }): File {
            val stream=ByteArrayOutputStream()
            val out=DataOutputStream(stream)
            out.write(byteArrayOf(0x89.toByte(),80,78,71,13,10,26,10))
            fun chunk(kind:String,body:ByteArray) {
                val t=kind.toByteArray(Charsets.US_ASCII)
                out.writeInt(body.size);out.write(t);out.write(body)
                out.writeInt(CRC32().apply { update(t);update(body) }.value.toInt())
            }
            chunk("IHDR",byteArrayOf(0,0,0,1,0,0,0,1,8,2,0,0,0))
            entries.forEach { (key,json) -> chunk("tEXt",key.toByteArray()+byteArrayOf(0)+encode(json)) }
            chunk("IDAT",byteArrayOf(0));chunk("IEND",byteArrayOf())
            return File.createTempFile("card-parser-",".png",InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
                .apply { writeBytes(stream.toByteArray()) }
        }
        val v2="chara" to """{"data":{"name":"Alice","creator":"artist"}}"""
        val v3="ccv3" to """{"data":{"name":"V3","creator":"artist"}}"""
        val compat = make("ChArA" to v2.second,"CcV3" to v3.second) { s ->
            Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray()).chunked(5).joinToString("\r\n").toByteArray()
        }
        for ((file, expected) in listOf(make(v2) to "Alice", make(v2,v3) to "V3",compat to "V3")) {
            try { assertEquals(expected to "artist", readPngCard(file)) } finally { file.delete() }
        }
        val noName = make("chara" to """{"data":{}}""")
        val missing=make(); val corrupt=make(v3){ "!!".toByteArray() }
        val duplicated=make(v2,"ChArA" to v2.second)
        for((file,message) in listOf(noName to "이름이 없어요",missing to "설정이 없어요",corrupt to "내용을 읽을 수 없어요",duplicated to "내용을 읽을 수 없어요")) {
            try { assertTrue(runCatching { readPngCard(file) }.exceptionOrNull()?.message.orEmpty().contains(message)) }
            finally { file.delete() }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class ShareCardIntentTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    @Test fun realSendWithMatchingReadGrantShowsOriginalCardWithoutWritingItToTermux() {
        // An app-owned MediaStore fixture has an external provider, unlike the launcher's
        // private FileProvider (which incoming shares must never be allowed to dereference).
        val title = "공유 카드 검증"
        val raw = ByteArrayOutputStream()
        val bitmap = android.graphics.Bitmap.createBitmap(1,1,android.graphics.Bitmap.Config.ARGB_8888)
        try { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, raw)) }
        finally { bitmap.recycle() }
        val image = raw.toByteArray()
        val meta = ("CcV3\u0000"+Base64.getEncoder().withoutPadding().encodeToString(
            """{"data":{"name":"$title"}}""".toByteArray())).toByteArray()
        val type = "tEXt".toByteArray()
        val card = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.write(image,0,image.size-12);out.writeInt(meta.size);out.write(type);out.write(meta)
                out.writeInt(CRC32().apply { update(type);update(meta) }.value.toInt())
                out.write(image,image.size-12,12)
            }
        }.toByteArray()
        assertSharedPreview(title, "image/png", "png", card, "PNG ·")
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    @Test fun realJpegShareOffersConvertedCardWithoutChangingTheSharedFile() {
        val title = "JPEG 공유 검증"
        assertSharedPreview(title, "image/jpeg", "jpg", realExifCard("JPEG", title), "JPEG → PNG")
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    @Test fun realWebpShareOffersConvertedCardWithoutChangingTheSharedFile() {
        val title = "WebP 공유 검증"
        assertSharedPreview(title, "image/webp", "webp", realExifCard("WebP", title), "WebP → PNG")
    }

    private fun assertSharedPreview(title: String, mime: String, extension: String, card: ByteArray, format: String) {
        val uri = checkNotNull(ctx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,"st-card-test-${java.util.UUID.randomUUID()}.$extension")
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE,mime)
                put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
            }))
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        try {
            checkNotNull(ctx.contentResolver.openOutputStream(uri)).use { it.write(card) }
            ctx.contentResolver.update(uri,android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)
            },null,null)
            // Deliver the URI, on this intent, with a matching ClipData and actual OS grant.
            ctx.grantUriPermission(ctx.packageName,uri,flags)
            val intent = Intent(ctx, ShareImportActivity::class.java).setAction(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM,uri).addFlags(flags).apply { clipData=android.content.ClipData.newRawUri("card",uri) }
            ActivityScenario.launch<ShareImportActivity>(intent).use {
                ui.waitUntil(20_000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText(title).assertIsDisplayed()
                ui.onNodeWithText(format, substring = true).assertExists()
                // Never tap import: getting the file is not consent to publish it.
            }
            checkNotNull(ctx.contentResolver.openInputStream(uri)).use { assertArrayEquals(card, it.readBytes()) }
        } finally {
            try { ctx.revokeUriPermission(uri,flags) } finally { ctx.contentResolver.delete(uri,null,null) }
        }
    }

    @Test fun realSendRejectsNoReadGrantAndConfirmationReturnsToSender() {
        val intent = Intent(ctx,ShareImportActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM,Uri.parse("content://untrusted.shared/no-grant")).apply {
                // Do not allow Android to synthesize a matching ClipData grant for this invalid fixture.
                clipData = android.content.ClipData.newPlainText("fixture", "no-grant")
            }
        ActivityScenario.launch<ShareImportActivity>(intent).use {
            ui.onNodeWithText("공유 앱이 파일 읽기 권한을 주지 않았어요.").assertExists()
            ui.onNodeWithText("원본 카드 다시 선택").assertHasClickAction()
            ui.onNodeWithText("확인").performClick()
            ui.waitUntil(5_000) { it.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
    }

    @Test fun realMultipleRejectsMoreThanTwentyBeforeReadingOrContactingTermux() {
        val uris = ArrayList<Parcelable>((0..20).map { Uri.parse("content://untrusted.shared/" + it) })
        val intent = Intent(ctx,ShareImportActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
        ActivityScenario.launch<ShareImportActivity>(intent).use {
            ui.onNodeWithText("한 번에 20개까지 넣을 수 있어요.").assertExists()
        }
    }

    @Test fun unrelatedClipGrantCannotOpenUnsharedExtraStream() {
        val intent = Intent(ctx,ShareImportActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM,Uri.parse("content://untrusted.shared/other")).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = android.content.ClipData.newPlainText("not a grant for other", "fixture")
            }
        ActivityScenario.launch<ShareImportActivity>(intent).use {
            ui.onNodeWithText("공유한 파일과 읽기 권한이 일치하지 않아요.").assertExists()
        }
    }
}
