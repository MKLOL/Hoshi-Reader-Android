package moe.antimony.hoshi.features.web

import android.content.ContextWrapper
import android.webkit.WebView
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The orders of events were recorded from WebView 133, except where a test says otherwise. */
@OptIn(ExperimentalCoroutinesApi::class)
class WebSessionTest {
    private val first = "https://example.org/one"
    private val next = "https://example.org/two"

    private class Browser : WebView(ContextWrapper(null)) {
        val requests = mutableListOf<String>()
        var address: String? = null
        val surface = object : WebSurface {
            override val url: String? get() = address
            override val title = "読書"
            override val canGoForward = false
        }
        override fun getUrl(): String? = address
        override fun loadUrl(url: String) { requests += url }
        override fun reload() { requests += "reload" }
    }

    private val saved = SavedStateHandle()
    private val session = WebSession(saved)
    private val browser = Browser()
    private val visits = mutableListOf<String>()
    private val notices = mutableListOf<WebNotice>()
    private lateinit var events: WebSession.Events
    private val page get() = requireNotNull(session.page)

    @Before fun openFirstPage() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        session.open(first, null)
        events = session.events(WebSession.Owner(), browser.surface, { visits += it.url }, notices::add)
        load(first)
        assertTrue(page.ready)
    }

    @After fun reset() = Dispatchers.resetMain()

    private fun load(address: String, reload: Boolean = false) {
        assertTrue(events.started(address))
        browser.address = address
        events.committed(address, reload)
        events.visible(address)
        events.finished(address)
    }

    private fun assertBackShows(address: String) {
        assertTrue(session.uncover())
        assertTrue(page.ready)
        assertEquals(address, page.url)
    }

    @Test fun anAddressThatEndsWithoutAPageFailsInsteadOfLoadingForever() {
        // A certificate that cannot be trusted, an empty answer: WebView only says "finished".
        session.open(next, browser)
        assertFalse(page.ready)
        events.finished(next)
        assertTrue(page.error)
        assertEquals(next, page.url)
        // The page on screen before is still in the WebView, so Back must not skip it.
        assertBackShows(first)
        assertEquals(listOf(first), visits)
    }

    @Test fun anAddressThatRedirectsToAnUnsafeOneFails() {
        for (target in listOf("http://example.org/two", "https://192.168.1.1/", "https://hoshi.local/", "intent://x")) {
            notices.clear()
            session.open(next, browser)
            assertTrue(target, events.refuses(target, gesture = false, redirect = true))
            assertTrue(target, page.error)
            assertEquals(listOf<WebNotice>(WebNotice.Blocked), notices)
            events.finished(next)
            assertBackShows(first)
        }
    }

    @Test fun aTypedDownloadReturnsToThePageAndSaysSo() {
        // The two reports can come in either order.
        for (downloadFirst in listOf(true, false)) {
            notices.clear()
            session.open("$next/book.zip", browser)
            if (downloadFirst) events.downloading("$next/book.zip")
            events.finished("$next/book.zip")
            if (!downloadFirst) events.downloading("$next/book.zip")
            assertTrue(page.ready)
            assertEquals(first, page.url)
            assertEquals(listOf<WebNotice>(WebNotice.Download("$next/book.zip")), notices)
        }
    }

    @Test fun linksThatLeadNowhereLeaveThePageAndSayWhy() {
        assertFalse(events.refuses("$next/book.epub", gesture = true, redirect = false))
        events.downloading("$next/book.epub")
        events.finished("$next/book.epub")
        assertFalse(events.refuses(next, gesture = true, redirect = false))
        events.distrusted("https://example.org/image.png")
        events.distrusted(next)
        events.finished(next)
        assertFalse(events.refuses(next, gesture = true, redirect = false))
        assertTrue(events.refuses("http://example.org/", gesture = false, redirect = true))
        events.finished(next)
        assertEquals(listOf(WebNotice.Download("$next/book.epub"), WebNotice.Failed, WebNotice.Blocked), notices)
        assertTrue(page.ready)
        assertEquals(first, page.url)
    }

    @Test fun scriptsCannotRaiseMessagesByThemselves() {
        assertTrue(events.refuses("intent://example", gesture = false, redirect = false))
        assertTrue(notices.isEmpty())
        assertTrue(page.ready)
    }

    @Test fun olderWebViewsAnnounceALinkBeforeKnowingWhetherItIsAPage() {
        assertFalse(events.refuses(next, gesture = true, redirect = false))
        events.started(next)
        assertFalse(page.ready)
        events.finished(next)
        assertTrue(page.ready)
        assertEquals(first, page.url)
    }

    @Test fun anAbandonedReloadIsNotMistakenForThePageItReplaces() {
        session.open(first, browser)
        assertEquals("reload", browser.requests.single())
        events.finished(first)
        assertTrue(page.error)
        assertBackShows(first)
    }

    @Test fun reloadingBeforeThePageHasFinishedDoesNotFail() {
        events.refuses(next, gesture = true, redirect = false)
        events.started(next)
        browser.address = next
        events.committed(next, reload = false)
        events.visible(next)
        assertTrue(page.ready)
        session.open(next, browser)
        events.finished(next) // the page that was still loading
        assertFalse(page.error)
        load(next, reload = true)
        assertTrue(page.ready)
        // Once it has finished, the same report means that the reload was given up.
        session.open(next, browser)
        events.finished(next)
        assertTrue(page.error)
    }

    @Test fun reloadAsksForThePageAgainEvenAtAFragment() {
        browser.address = "$first#part"
        events.committed("$first#part", reload = false)
        assertEquals("$first#part", page.url)
        session.open("$first#part", browser)
        session.open(next, browser)
        assertEquals(listOf("reload", next), browser.requests)
    }

    @Test fun followingAFragmentTypedAsAnAddressIsNotAFailure() {
        session.open("$first#part", browser)
        browser.address = "$first#part"
        events.committed("$first#part", reload = false)
        events.finished("$first#part")
        assertTrue(page.ready)
        assertEquals("$first#part", page.url)
    }

    @Test fun aPageThatChangesItsAddressWhileLoadingStillShows() {
        session.open(next, browser)
        events.started(next)
        browser.address = next
        events.committed(next, reload = false)
        browser.address = "$next?view=1"
        events.committed("$next?view=1", reload = false)
        events.finished(next)
        assertTrue(page.ready)
        assertEquals("$next?view=1", page.url)
    }

    @Test fun aServerErrorKeepsItsMessageAndItsPlaceInHistory() {
        session.open(next, browser)
        events.started(next)
        browser.address = next
        events.failed(next)
        events.finished(next)
        events.committed(next, reload = false)
        events.visible(next)
        assertTrue(page.error)
        assertFalse("WebView's own Back returns to the first page", session.uncover())
    }

    @Test fun aRedirectedAddressShowsWhereItEnded() {
        session.open(next, browser)
        assertFalse(events.refuses("$next/final", gesture = false, redirect = true))
        load("$next/final")
        assertTrue(page.ready)
        assertEquals("$next/final", page.url)
        assertEquals(listOf(first, "$next/final"), visits)
    }

    @Test fun theAddressSurvivesTheProcessAndClearingForgetsIt() {
        load(next)
        val restored = WebSession(SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        assertEquals(next, restored.page?.url)
        assertFalse(requireNotNull(restored.page).ready)
        session.home()
        assertNull(WebSession(SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })).page)
        assertNull(WebSession(SavedStateHandle(mapOf("web_address" to "https://hoshi.local/"))).page)
    }
}
