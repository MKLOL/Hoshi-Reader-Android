package moe.antimony.hoshi.features.web

import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.storage.PickedDocument
import moe.antimony.hoshi.storage.UserDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebArchiveInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val page = BrowserPage("https://novel.example.org/article", title = "星雲", ready = true)
    private fun stagingFile() = File(context.cacheDir, "web-test-" + UUID.randomUUID() + ".mht")

    @Test fun exportsRenderedPageAfterBrowserClosesWithoutMakingNetworkRequests() = runBlocking {
        val staged = stagingFile()
        val saved = stagingFile()
        try {
            document { view -> captureWebArchive(view, page, staged) { true } }
            finishWebArchive(staged, PickedDocument(context.contentResolver, Uri.fromFile(saved)))
            assertFalse(staged.exists())
            val archive = saved.readText().replace("=\r\n", "")
            assertTrue(archive.contains("multipart/related", ignoreCase = true))
            assertTrue(archive.contains("text/html", ignoreCase = true))
            assertTrue(archive.contains("RenderedStory"))
        } finally {
            staged.delete()
            saved.delete()
        }
    }

    @Test fun refusesStaleUrlAndDocumentChangesDuringCapture() = runBlocking {
        val staged = stagingFile()
        try {
            document { view ->
                val stale = page.copy(url = page.url + "/different")
                assertTrue(runCatching { captureWebArchive(view, stale, staged) { true } }.isFailure)
                assertFalse(staged.exists())
                var checks = 0
                assertTrue(runCatching { captureWebArchive(view, page, staged) { ++checks == 1 } }.isFailure)
                assertEquals(2, checks)
            }
        } finally {
            finishWebArchive(staged, null)
        }
        assertFalse(staged.exists())
    }

    @Test fun cancellationAndProviderFailuresDiscardPrivateSnapshot() = runBlocking {
        val staged = stagingFile()
        staged.writeText("cancelled")
        finishWebArchive(staged, null)
        assertFalse(staged.exists())
        staged.writeText("failed")
        class Broken(var opened: Boolean = false) : UserDocument {
            override fun openForWriting(mode: String): FileOutputStream? { opened = true; throw IOException("offline") }
            override fun openForReading(): FileInputStream? = null
        }
        assertTrue(runCatching { finishWebArchive(staged, Broken()) }.isFailure)
        assertFalse(staged.exists())
        val untouched = Broken()
        assertTrue(runCatching { finishWebArchive(staged, untouched) }.isFailure)
        assertFalse(untouched.opened)
    }

    @Test fun suggestedNamesNeverIncludePathsOrQueryParametersFromUrlFallbacks() {
        assertEquals("星雲.mht", webArchiveFilename(page.copy(title = "../星\u202e雲?")))
        assertEquals("novel.example.org.mht", webArchiveFilename(page.copy(title = page.url + "?token=abc")))
        assertTrue(webArchiveFilename(page.copy(title = "星雲".repeat(200))).toByteArray().size < 255)
    }

    private suspend fun document(block: suspend (WebView) -> Unit) = withContext(Dispatchers.Main) {
        val loaded = CompletableDeferred<Unit>()
        val view = WebView(context)
        try {
            view.applyBrowserSettings()
            view.settings.blockNetworkLoads = true
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) { loaded.complete(Unit) }
            }
            view.loadDataWithBaseURL(
                page.url,
                """<html><head><meta charset="utf-8"></head><body>
                    <p>星雲を見た。</p><script>document.body.append("RenderedStory")</script>
                </body></html>""",
                "text/html", "UTF-8", page.url,
            )
            withTimeout(10_000) { loaded.await() }
            assertEquals(page.url, view.url)
            block(view)
        } finally {
            view.destroy()
        }
    }
}
