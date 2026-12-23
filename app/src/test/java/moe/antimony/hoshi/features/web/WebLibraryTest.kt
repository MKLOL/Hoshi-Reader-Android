package moe.antimony.hoshi.features.web

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebLibraryTest {
    @get:Rule val temp = TemporaryFolder()
    private val page = WebPage("https://example.org/news", "春の新聞")
    private val another = WebPage("https://example.org/music", "音楽")

    private fun reopen(file: File, block: suspend WebLibraryStore.() -> Unit) = runBlocking {
        val job = SupervisorJob()
        try {
            val store = WebLibraryStore(CoroutineScope(job + Dispatchers.IO)) { file }
            withTimeout(10_000) { store.block() }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun orderedActionsSurviveRestartsAndKeepBookmarksSeparateFromHistory() {
        val file = File(temp.root, "web.json")
        reopen(file) {
            visit(page)
            toggleBookmark(page)
            visit(another)
            visit(page.copy(url = "https://EXAMPLE.ORG:443/news", title = "今日の新聞"))
            setLookupEnabled(false)
            val result = state.first { !it.lookupEnabled }
            assertEquals(listOf(page.copy(title = "今日の新聞"), another), result.history)
            assertEquals(listOf(page), result.bookmarks)
        }
        reopen(file) {
            // These events can arrive while the initial disk read is still pending.
            removeVisit(another.url)
            val result = state.first { it.history.size == 1 }
            assertEquals(page.url, result.history.single().url)
            assertFalse(result.lookupEnabled)
            visit(another)
            clearHistory()
            setLookupEnabled(true)
            val final = state.first { it.bookmarks.isNotEmpty() && it.lookupEnabled }
            assertEquals(listOf(page), final.bookmarks)
            assertTrue(final.history.isEmpty())
        }
        reopen(file) {
            val result = state.first { it.bookmarks.isNotEmpty() }
            assertTrue(result.history.isEmpty())
            toggleBookmark(page.copy(title = "new tab title"))
            state.first { it.bookmarks.isEmpty() }
        }
        assertFalse(file.readText().contains("example.org"))
    }

    @Test fun linkedWordsAreOptInAndRespectTheMainLookupSwitchAcrossRestarts() {
        val file = temp.newFile().apply { writeText("""{"lookupEnabled":false}""") }
        reopen(file) {
            assertFalse(state.first { !it.lookupEnabled }.lookupLinks)
            setLookupLinks(true)
            assertTrue(state.first { it.lookupLinks }.linkLookupActive)
            setLookupEnabled(false)
            assertFalse(state.first { !it.lookupEnabled }.linkLookupActive)
        }
        reopen(file) {
            assertTrue(state.first { !it.lookupEnabled }.lookupLinks)
            setLookupEnabled(true)
            assertTrue(state.first { it.lookupEnabled }.linkLookupActive)
            setLookupLinks(false)
            assertTrue(state.first { !it.lookupLinks }.lookupEnabled)
        }
    }

    @Test fun aVisitReplacesOnlyTheNewestEntryAndNeverAnOlderOne() {
        val file = File(temp.root, "web.json")
        reopen(file) {
            visit(page)
            visit(another)
            visit(another.copy(url = "https://example.org/music?at=1"), replacing = another.url)
            // Meanwhile something else became the newest entry.
            visit(another.copy(url = "https://example.org/music?at=2"), replacing = page.url)
            setLookupEnabled(false)
            assertEquals(
                listOf("https://example.org/music?at=2", "https://example.org/music?at=1", page.url),
                state.first { !it.lookupEnabled }.history.map { it.url },
            )
        }
    }

    @Test fun thePageTextSizeIsKeptWithinItsRange() {
        val file = temp.newFile().apply { writeText("""{"textZoom":9000}""") }
        reopen(file) {
            assertEquals(250, state.first { it.textZoom != 100 }.textZoom)
            setTextZoom(150)
            state.first { it.textZoom == 150 }
        }
        reopen(file) {
            assertEquals(150, state.first { it.textZoom != 100 }.textZoom)
            setTextZoom(50)
            assertEquals(75, state.first { it.textZoom < 100 }.textZoom)
        }
    }

    @Test fun pagesFollowTheSystemFontSizeUnderTheChosenOne() {
        assertEquals(100, webTextZoom(100, 1f))
        assertEquals(150, webTextZoom(100, 1.5f))
        assertEquals(195, webTextZoom(150, 1.3f))
        assertEquals(85, webTextZoom(100, 0.85f))
    }

    @Test fun anAddressBeingEditedFollowsThePageUntilTheUserChangesIt() {
        val old = "https://example.org/"
        val new = "https://other.example/"
        assertEquals(new, addressToShow(typed = old, shown = old, current = new))
        assertEquals("ねこ", addressToShow(typed = "ねこ", shown = old, current = new))
    }

    @Test fun ignoresUnsafeRecordsAndCapsVisitsNewestFirst() {
        val file = File(temp.root, "web.json")
        reopen(file) {
            val unsafe = WebPage("https://hoshi.local/epub/", "reader")
            toggleBookmark(unsafe)
            repeat(202) { visit(WebPage("https://example.org/$it", "Page $it")) }
            visit(unsafe)
            setLookupEnabled(false)
            val result = state.first { !it.lookupEnabled }
            assertTrue(result.bookmarks.isEmpty())
            assertEquals(200, result.history.size)
            assertEquals("Page 201", result.history.first().title)
            assertEquals("Page 2", result.history.last().title)
        }
    }

    @Test fun reloadRevalidatesStoredLinksAndTitles() {
        val file = temp.newFile().apply {
            writeText(
                """{"bookmarks":[{"url":"javascript:bad","title":"one"},{"url":"https://EXAMPLE.ORG","title":"\u202E"},
                 {"url":"https://example.org/","title":"duplicate"}],"history":[{"url":"file:///bad","title":"three"}]}""",
            )
        }
        reopen(file) {
            val restored = state.first { it.bookmarks.isNotEmpty() }
            assertEquals(listOf(WebPage("https://example.org/", "example.org")), restored.bookmarks)
            assertTrue(restored.history.isEmpty())
        }
    }

    @Test fun recoversFromCorruptionAndCanWriteAgain() {
        val file = temp.newFile().apply { writeText("{truncated") }
        reopen(file) {
            toggleBookmark(page)
            val result = state.first { it.bookmarks.isNotEmpty() }
            assertFalse(result.storageError)
            assertTrue(result.lookupEnabled)
        }
        reopen(file) { assertEquals(listOf(page), state.first { it.bookmarks.isNotEmpty() }.bookmarks) }
    }
}
