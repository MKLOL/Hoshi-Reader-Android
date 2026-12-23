package moe.antimony.hoshi.features.sync.integration

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.features.bookshelf.BookshelfLoadResult
import moe.antimony.hoshi.features.bookshelf.BookshelfRepository
import moe.antimony.hoshi.features.bookshelf.BookshelfSettings
import moe.antimony.hoshi.features.bookshelf.BookshelfUiState
import moe.antimony.hoshi.features.bookshelf.BookshelfViewModel
import moe.antimony.hoshi.features.bookshelf.BookshelfViewModelTest
import moe.antimony.hoshi.features.bookshelf.loadBookshelfResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The shelf is open and nobody touches this device; the other one adds, shelves and deletes books. */
class ShelfFollowsSyncTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
    }

    @get:Rule val temp = TemporaryFolder()
    private val server get() = serverRule.server
    private val devices = mutableListOf<SyncDevice>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Before fun reset() = server.reset()
    @After fun close() {
        scope.cancel()
        devices.forEach(SyncDevice::close)
    }

    private fun device(name: String, engine: SyncEngine) = SyncDevice(
        name, engine, temp.newFolder("$name$engine"), server,
        installationId = UUID.nameUUIDFromBytes(name.toByteArray()).toString(),
    ).also { devices += it }

    @Test
    fun theOpenShelfShowsWhatAutomaticSyncChanged() = runBlocking {
        for (engine in SyncEngine.entries) {
            server.reset()
            val phone = device("phone", engine)
            val tablet = device("tablet", engine)
            phone.importNovel()
            phone.sync()

            val library = object : BookshelfRepository by BookshelfViewModelTest.FakeBookshelfRepository() {
                override val libraryVersion = phone.repo.libraryVersion
                override suspend fun loadBooks(sortOption: BookSortOption): BookshelfLoadResult =
                    loadBookshelfResult(phone.repo, sortOption, BookshelfSettings(sortOption = sortOption))
            }
            val shelf = BookshelfViewModel(library, scope)
            shelf.reloadBookEntries()
            val following = scope.launch { shelf.followLibrary() }
            suspend fun shelfWith(condition: (BookshelfUiState) -> Boolean) = withTimeout(40_000) { shelf.uiState.first(condition) }
            shelfWith { it.bookEntries.size == 1 }
            phone.automaticSync(scope).start()

            val manga = tablet.importManga()
            tablet.turnPage(manga, SyncCorpus.MANGA_TITLE, SyncCorpus.bookmark(2, 800_000_000.0))
            tablet.sync()
            val added = shelfWith { it.bookEntries.size == 2 }.bookEntries.single { it.metadata.syncId == SyncCorpus.MANGA_SYNC_ID }
            assertEquals("$engine: shown with its position", 2, phone.repo.loadBookmark(added.root)?.chapterIndex)

            tablet.placeOnShelf(tablet.book(SyncCorpus.MANGA_SYNC_ID), "Favourites")
            shelfWith { state -> state.shelves.any { it.name == "Favourites" && added.metadata.id in it.bookIds } }

            tablet.deleteBook(tablet.book(SyncCorpus.MANGA_SYNC_ID))
            val left = shelfWith { it.bookEntries.size == 1 }
            assertEquals(listOf(SyncCorpus.NOVEL_SYNC_ID), left.bookEntries.map { it.metadata.syncId })
            assertFalse(added.root.exists())
            following.cancel()
        }
    }
}
