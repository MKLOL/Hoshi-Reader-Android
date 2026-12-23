package moe.antimony.hoshi.features.web

import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.children
import java.util.concurrent.atomic.AtomicReference
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.tapWindowAt
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WebBrowserInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val session = WebSession()
    private val address = "https://page.invalid/"
    private fun text(id: Int) = compose.activity.getString(id)

    /** The address is reserved, so nothing answers and the page area shows that it could not load. */
    private fun openBrowser() {
        val app = HoshiAppContainer(compose.activity)
        compose.runOnUiThread { session.open(address, null) }
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                MaterialTheme { WebBrowser(Modifier.fillMaxSize(), {}, {}, false, {}, session = session) }
            }
        }
        compose.waitUntil(20_000) { session.page?.error == true }
    }

    private fun showPage(html: String): WebView {
        openBrowser()
        fun find(view: View): WebView? = view as? WebView ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::find)
        val browser = requireNotNull(find(compose.activity.window.decorView))
        compose.runOnUiThread {
            // The same load as Retry, answered here instead of by a server.
            val client = browser.webViewClient
            browser.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    WebResourceResponse("text/html", "UTF-8", (if (request.isForMainFrame) html else "").byteInputStream())
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = client.onPageStarted(view, url, favicon)
                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) =
                    client.doUpdateVisitedHistory(view, url, isReload)
                override fun onPageCommitVisible(view: WebView, url: String?) = client.onPageCommitVisible(view, url)
                override fun onPageFinished(view: WebView, url: String?) = client.onPageFinished(view, url)
            }
            session.open(address, browser)
        }
        compose.waitUntil(20_000) { session.page?.ready == true }
        compose.waitForIdle()
        return browser
    }

    @Test fun touchingThePageEndsEditingSoThatTheAddressIsTheOneOnScreen() {
        openBrowser()
        compose.onNodeWithContentDescription(text(R.string.web_edit)).performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.web_failed)).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
        compose.onNodeWithText("page.invalid").assertIsDisplayed()
    }

    /** The page was once drawn over the address bar and buttons until the next scroll. */
    @Test fun aPageThatDrawsOutsideItsBoundsNeverCoversTheToolbar() {
        val browser = showPage("<body style='background:#f00'></body>")
        compose.runOnUiThread { browser.translationY = -browser.height / 2f }
        lateinit var picture: Bitmap
        // Wait until the page itself is on screen: the check above it means nothing before that.
        compose.waitUntil(20_000) {
            picture = compose.onRoot().captureToImage().asAndroidBitmap()
            val row = IntArray(picture.width).also { picture.getPixels(it, 0, picture.width, 0, picture.height / 3, picture.width, 1) }
            row.count { it == Color.RED } > row.size * 9 / 10
        }
        val bar = compose.onNodeWithContentDescription(text(R.string.web_edit)).fetchSemanticsNode().boundsInRoot
        val height = bar.height.toInt()
        val pixels = IntArray(picture.width * height)
        picture.getPixels(pixels, 0, picture.width, 0, bar.top.toInt(), picture.width, height)
        assertEquals(0, pixels.count { it == Color.RED })
    }

    /** Pages made to fill the screen, such as covers and web apps, were a thin line at the top. */
    @Test fun aPageCanFillTheScreen() {
        val browser = showPage("<!DOCTYPE html><body style='margin:0'><div id=full style='height:100vh'></div></body>")
        val sizes = AtomicReference("")
        compose.waitUntil(20_000) {
            compose.runOnUiThread {
                browser.evaluateJavascript("[document.getElementById('full').offsetHeight, innerHeight].join()") { sizes.set(it.trim('"')) }
            }
            val (full, screen) = sizes.get().split(',').mapNotNull(String::toIntOrNull).takeIf { it.size == 2 } ?: return@waitUntil false
            screen > 100 && full >= screen
        }
    }

    /** Real taps on a real page: an unanswered request would leave the button dead after the first one. */
    @Test fun anUploadButtonSaysThatItCannotWorkHereAndStaysUsable() {
        val browser = showPage(
            "<body style='margin:0'><input type=file id=file hidden>" +
                "<button style='width:100%;height:600px' onclick='document.getElementById(\"file\").click()'>Upload</button></body>",
        )
        fun notices() = compose.onAllNodesWithText(text(R.string.web_upload_unsupported)).fetchSemanticsNodes().size
        repeat(2) {
            tapWindowAt(browser, 0.5, 0.3)
            compose.waitUntil(10_000) { notices() == 1 }
            compose.onNodeWithText(text(R.string.web_open_browser)).assertIsDisplayed()
            compose.waitUntil(30_000) { notices() == 0 }
        }
    }
}
