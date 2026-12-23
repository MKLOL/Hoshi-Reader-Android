package moe.antimony.hoshi.features.web

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebSessionInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val start = "https://example.org/one"
    private val next = "https://example.org/two"

    // Deliver WebView callbacks deterministically without contacting any servers.
    private class Page(context: Context) : WebView(context) {
        var location = ""
        override fun loadUrl(url: String) { location = url }
        override fun getUrl(): String = location
        override fun getTitle(): String = "読書"
        fun complete() {
            webViewClient.onPageStarted(this, location, null)
            webViewClient.onPageCommitVisible(this, location)
            webViewClient.onPageFinished(this, location)
        }
    }

    private class Navigation(private val address: String) : WebResourceRequest {
        override fun getUrl() = Uri.parse(address)
        override fun isForMainFrame() = true
        override fun hasGesture() = true
        override fun isRedirect() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = mutableMapOf<String, String>()
    }

    @Test fun restrictsNavigationAndIgnoresLateCallbacksFromPreviousTab() = runBlocking {
        withContext(Dispatchers.Main) {
            val session = WebSession()
            val first = Page(context)
            val second = Page(context)
            val old = WebSession.Owner()
            val active = WebSession.Owner()
            val visits = mutableListOf<WebPage>()
            var blocked = 0
            session.open(start, null)
            session.attach(first, old, { page, _ -> visits += page }, { blocked++ }, {})
            assertFalse(first.settings.allowFileAccess)
            assertFalse(first.settings.allowContentAccess)
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, first.settings.mixedContentMode)
            val client = first.webViewClient
            for (bad in listOf("file:///sdcard/test", "http://example.org/", "https://hoshi.local/", "intent://test",
                "https://hoshi.local/?q=a|b", "https://192.168.4.1/", "https://127.1/?q={x}", "https://localhost/#a b")) {
                assertTrue(client.shouldOverrideUrlLoading(first, Navigation(bad)))
                assertEquals(403, client.shouldInterceptRequest(first, Navigation(bad))?.statusCode)
            }
            assertEquals(8, blocked)
            // Characters that Chromium leaves as they are must not cost a page its fonts or images.
            assertNull(client.shouldInterceptRequest(first, Navigation("https://fonts.example.org/css?family=A|B")))
            assertFalse(client.shouldOverrideUrlLoading(first, Navigation(next)))
            assertNull(client.shouldInterceptRequest(first, Navigation(next)))
            session.attach(second, active, { page, _ -> visits += page }, {}, {})
            first.complete()
            assertTrue(visits.isEmpty())
            session.detach(first, old)
            second.complete()
            assertEquals(listOf(WebPage(start, "読書")), visits)
            session.open(next, second)
            assertFalse(requireNotNull(session.page).ready)
            second.complete()
            assertEquals(next, visits.last().url)
            session.home()
            second.complete()
            assertNull(session.page)
            assertEquals(2, visits.size)
            session.detach(second, active)
        }
    }

    @Test fun sameDocumentUpdatesAreCoalescedAndClearingHistoryCancelsPendingVisit() = runBlocking {
        withContext(Dispatchers.Main) {
            val session = WebSession()
            val view = Page(context)
            val token = WebSession.Owner()
            val visits = mutableListOf<WebPage>()
            session.open(start, null)
            session.attach(view, token, { page, _ -> visits += page }, {}, {})
            view.complete()
            repeat(100) {
                view.location = "$start#$it"
                view.webViewClient.doUpdateVisitedHistory(view, view.location, false)
            }
            delay(650)
            assertEquals(listOf(start, "$start#99"), visits.map { it.url })
            view.location = "$start#last"
            view.webViewClient.doUpdateVisitedHistory(view, view.location, false)
            session.home()
            delay(600)
            assertEquals(2, visits.size)
            session.detach(view, token)
        }
    }
}
