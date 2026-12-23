package moe.antimony.hoshi.features.web

import android.content.ContextWrapper
import android.webkit.WebView
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
            override val place: Any get() = steps
        }
        var steps = 0
        override fun getUrl(): String? = address
        override fun loadUrl(url: String) { requests += url }
        override fun reload() { requests += "reload" }
    }

    private val scheduler = TestCoroutineScheduler()
    private val saved = SavedStateHandle()
    private val session = WebSession(saved)
    private val browser = Browser()
    private val visits = mutableListOf<String>()
    private var time = 0L
    private val notices = mutableListOf<WebNotice>()
    private lateinit var events: WebSession.Events
    private val page get() = requireNotNull(session.page)

    @Before fun openFirstPage() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        session.open(first, null)
        events = session.events(WebSession.Owner(), browser.surface, { page, replacing ->
            if (replacing != null) assertEquals("Only the newest visit is replaced", visits.removeLast(), replacing)
            visits += page.url
        }, notices::add, now = { time })
        load(first)
        assertTrue(page.ready)
    }

    @After fun reset() = Dispatchers.resetMain()

    private fun load(address: String, reload: Boolean = false) {
        if (!reload) browser.steps++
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

    @Test fun anUploadButtonLeavesThePageAndOffersItToAnotherBrowser() {
        val document = page.document
        events.uploading()
        assertEquals(listOf<WebNotice>(WebNotice.Upload(first)), notices)
        assertTrue(page.ready)
        assertEquals(document, page.document)
        // A page left behind in another tab has nothing to say.
        session.home()
        events.uploading()
        assertEquals(1, notices.size)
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

    /** What a page does to its own address, once the pause that merges bursts has passed. */
    private fun move(address: String, afterMillis: Long, push: Boolean) {
        time += afterMillis
        if (push) browser.steps++
        browser.address = address
        events.committed(address, reload = false)
        scheduler.advanceUntilIdle()
    }

    @Test fun aPageThatKeepsRenamingItselfIsOneVisitAndKeepsItsCard() {
        val document = page.document
        repeat(20) { move("$first?scroll=$it", afterMillis = 1_500, push = false) }
        repeat(5) { move("$first?slow=$it", afterMillis = 60_000, push = false) }
        assertEquals(listOf("$first?slow=4"), visits)
        assertEquals("The lookup layer belongs to the document", document, page.document)
    }

    @Test fun pagesOfASiteThatNeverReloadsAreVisitsOfTheirOwn() {
        val document = page.document
        move("$first/chapter-1", afterMillis = 30_000, push = true)
        move("$first/chapter-2", afterMillis = 30_000, push = true)
        assertEquals(listOf(first, "$first/chapter-1", "$first/chapter-2"), visits)
        assertEquals(document + 2, page.document)
        // Leafing past a page within moments is not reading it.
        move("$first/chapter-3", afterMillis = 1_000, push = true)
        move("$first/chapter-4", afterMillis = 1_000, push = true)
        assertEquals(listOf(first, "$first/chapter-1", "$first/chapter-4"), visits)
        load(next)
        assertEquals("A real navigation never replaces a visit", next, visits.last())
        assertEquals(4, visits.size)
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
