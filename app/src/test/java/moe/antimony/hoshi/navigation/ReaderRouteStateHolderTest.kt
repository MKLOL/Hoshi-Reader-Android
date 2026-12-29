package moe.antimony.hoshi.navigation

import org.junit.Assert.assertFalse
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.R
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookInfo
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.epub.ReaderRouteBookRepository
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter
import moe.antimony.hoshi.features.news.NewsFeedStore
import moe.antimony.hoshi.features.news.SavedNewsArticle
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReaderRouteStateHolderTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun newsIllustrationsAreEnabledOnlyForTheSavedArticleBookAndSpine() = runBlocking {
        val store = NewsFeedStore(files.root)
        val url = "https://news.example.org/story"
        store.upsertSaved(SavedNewsArticle("article-a", "book-a", "shared-link", url, "News", 42))
        suspend fun open(id: String, href: String): ReaderRouteLoadState.Ready {
            val repo = FakeReaderRouteBookRepository(
                BookEntry(files.root, BookMetadata(id, "News", null, id, 0.0)),
            )
            val book = EpubBook("News", listOf(EpubChapter("chapter", href, "application/xhtml+xml", "<p>猫</p>")))
            return ReaderRouteStateHolder(repo, FakeReaderRouteEpubParser(book), newsFeed = store)
                .load(id) as ReaderRouteLoadState.Ready
        }
        val href = NewsArticleEpubWriter.ARTICLE_HREF
        assertEquals(url, open("book-a", href).savedNewsUrl)
        assertEquals(null, open("other-book", href).savedNewsUrl)
        assertEquals(null, open("book-a", "OPS/chapter.xhtml").savedNewsUrl)
    }

    @Test
    fun cancelledPreOpenRefreshPropagatesWithoutWritingReaderSidecars() = runBlocking {
        val root = File("book-a")
        val repository = FakeReaderRouteBookRepository(
            entry = BookEntry(root, BookMetadata("book-a", "Book", null, "book-a", 0.0)),
        )
        val stateHolder = ReaderRouteStateHolder(repository, FakeReaderRouteEpubParser(readerBook()))
        val cancellation = CancellationException("Reader closed during refresh")

        val result = runCatching {
            stateHolder.load("book-a", beforeBookmarkLoad = { throw cancellation })
        }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(cancellation.message, result.exceptionOrNull()?.message)
        assertEquals(null, repository.savedMetadata)
        assertEquals(null, repository.savedBookInfo)
    }

    @Test
    fun loadReadyParsesBookUpdatesSidecarsAndRestoresBookmark() = runBlocking {
        val root = File("book-a")
        val parsedBook = readerBook(title = "Parsed Title", coverHref = "cover.jpg")
        val bookmark = Bookmark(chapterIndex = 0, progress = 0.5, characterCount = 4, lastModified = 10.0)
        val repository = FakeReaderRouteBookRepository(
            entry = BookEntry(
                root = root,
                metadata = BookMetadata(
                    id = "book-a",
                    title = "Old Title",
                    cover = null,
                    folder = "book-a",
                    lastAccess = 1.0,
                ),
            ),
            bookmark = bookmark,
            now = 42.0,
        )
        val stateHolder = ReaderRouteStateHolder(repository, FakeReaderRouteEpubParser(parsedBook))

        val state = stateHolder.load("book-a")

        assertTrue(state is ReaderRouteLoadState.Ready)
        state as ReaderRouteLoadState.Ready
        assertEquals(root, state.bookRoot)
        assertEquals(parsedBook, state.book)
        assertEquals(bookmark, state.bookmark)
        assertEquals(
            BookMetadata(
                id = "book-a",
                title = "Parsed Title",
                cover = "Books/book-a/cover.jpg",
                folder = "book-a",
                lastAccess = 42.0,
            ),
            repository.savedMetadata,
        )
        assertEquals(parsedBook.bookInfo, repository.savedBookInfo)
    }

    @Test
    fun openingABookWhosePackageHasNoTitleKeepsTheStoredOne() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("Vol_1_folder").toFile()
        try {
            moe.antimony.hoshi.features.sync.integration.SyncCorpus.writeEpub(root, "", "Text")
            val repository = FakeReaderRouteBookRepository(
                entry = BookEntry(root, BookMetadata(id = "a", title = "Vol: 1.5", cover = null, folder = root.name, lastAccess = 1.0)),
                bookmark = null,
                now = 42.0,
            )

            val state = ReaderRouteStateHolder(repository).load("a")

            assertTrue(state is ReaderRouteLoadState.Ready)
            assertEquals("Vol: 1.5", repository.savedMetadata?.title)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun loadRunsThePreOpenHookBeforeParsingAndSignalsRightBeforeTheBookmarkRead() = runBlocking {
        val root = File("book-a")
        val repository = FakeReaderRouteBookRepository(
            entry = BookEntry(root, BookMetadata("book-a", "Book", null, "book-a", 0.0)),
            bookmark = Bookmark(chapterIndex = 0, progress = 0.1, characterCount = 1, lastModified = 10.0),
            now = 42.0,
        )
        val remoteWinner = Bookmark(chapterIndex = 3, progress = 0.9, characterCount = 9, lastModified = 20.0)
        val stateHolder = ReaderRouteStateHolder(repository, FakeReaderRouteEpubParser(readerBook()))
        val order = mutableListOf<String>()

        val state = stateHolder.load(
            bookId = "book-a",
            beforeBookmarkLoad = { order += "beforeBookmarkLoad" },
            beforeBookmarkRead = {
                order += "beforeBookmarkRead"
                // A remote winner landing at this very moment is still what this load opens on,
                // which is why the route only starts reloading on remote updates from here.
                repository.bookmark = remoteWinner
            },
        )

        assertEquals(listOf("beforeBookmarkLoad", "beforeBookmarkRead"), order)
        assertEquals(remoteWinner, (state as ReaderRouteLoadState.Ready).bookmark)
    }

    @Test
    fun loadErrorReportsMissingBook() = runBlocking {
        val stateHolder = ReaderRouteStateHolder(
            repository = FakeReaderRouteBookRepository(entry = null),
            parser = FakeReaderRouteEpubParser(readerBook()),
        )

        val state = stateHolder.load("missing")

        assertEquals(ReaderRouteLoadState.Error(UiText.Resource(R.string.bookshelf_book_unavailable)), state)
    }

    /** Sync removes the book while its position is being checked; the parser then misses a file. */
    @Test
    fun aBookThatDisappearsWhileOpeningIsNotReportedAsAMissingFile() = runBlocking {
        val repository = moe.antimony.hoshi.epub.BookRepository(java.nio.file.Files.createTempDirectory("vanishing-book").toFile())
        val root = repository.createBookDirectory("book")
        moe.antimony.hoshi.features.sync.integration.SyncCorpus.writeEpub(root, "Book", "Text")
        repository.saveMetadata(root, BookMetadata("book-id", "Book", null, "book", 1.0))
        val id = repository.loadBookEntries().single().metadata.id

        val state = ReaderRouteStateHolder(repository).load(id, beforeBookmarkLoad = { repository.deleteBook(it.root) })

        assertEquals(ReaderRouteLoadState.Error(UiText.Resource(R.string.bookshelf_book_unavailable)), state)
        assertFalse("opening it does not bring an empty folder back", root.exists())
    }

    @Test
    fun loadReusesCachedBookInfoWhenPresent() = runBlocking {
        val root = File("book-a")
        val cachedBookInfo = BookInfo(
            characterCount = 10,
            chapterInfo = mapOf(
                "chapter-1.xhtml" to BookInfo.ChapterInfo(
                    spineIndex = 0,
                    currentTotal = 0,
                    chapterCount = 10,
                ),
            ),
        )
        val parser = FakeReaderRouteEpubParser(readerBook(html = "ignored"))
        val repository = FakeReaderRouteBookRepository(
            entry = BookEntry(root, BookMetadata("book-a", "Book", null, "book-a", 0.0)),
            bookInfo = cachedBookInfo,
        )
        val stateHolder = ReaderRouteStateHolder(repository, parser)

        val state = stateHolder.load("book-a")

        assertTrue(state is ReaderRouteLoadState.Ready)
        assertEquals(cachedBookInfo, parser.cachedBookInfo)
        assertEquals(null, repository.savedBookInfo)
    }

    @Test
    fun saveBookmarkCalculatesCharacterCountAndNotifiesRefresh() = runBlocking {
        val root = File("book-a")
        val book = readerBook(html = "1234567890")
        val repository = FakeReaderRouteBookRepository(entry = null, now = 99.0)
        var queued: Triple<File, String?, String?>? = null
        val stateHolder = ReaderRouteStateHolder(
            repository,
            FakeReaderRouteEpubParser(book),
            onBookmarkPersisted = { savedRoot, title, syncId ->
                // The durable HTTP outbox hook must run after the bookmark exists.
                assertTrue(repository.savedBookmark != null)
                queued = Triple(savedRoot, title, syncId)
            },
        )
        var refreshCount = 0

        stateHolder.saveBookmark(
            state = ReaderRouteLoadState.Ready(
                entry = BookEntry(
                    root,
                    BookMetadata("book-a", "Book", null, "book-a", 0.0, syncId = "stable-book"),
                ),
                bookRoot = root,
                book = book,
                bookmark = null,
            ),
            chapterIndex = 0,
            progress = 0.5,
            onBookmarkSaved = { refreshCount += 1 },
        )

        assertEquals(
            Bookmark(
                chapterIndex = 0,
                progress = 0.5,
                characterCount = 5,
                lastModified = 99.0,
            ),
            repository.savedBookmark,
        )
        assertEquals(1, refreshCount)
        assertEquals(Triple(root, "Book", "stable-book"), queued)
    }

    @Test
    fun saveBookmarkPersistsStatisticsThroughSameRepositoryPath() = runBlocking {
        val root = File("book-a")
        val book = readerBook(html = "1234567890")
        val statistics = listOf(ReadingStatistics(title = "Book", dateKey = "2026-05-13", charactersRead = 5))
        val repository = FakeReaderRouteBookRepository(entry = null, now = 99.0)
        val stateHolder = ReaderRouteStateHolder(repository, FakeReaderRouteEpubParser(book))

        stateHolder.saveBookmark(
            state = ReaderRouteLoadState.Ready(
                entry = BookEntry(root, BookMetadata("book-a", "Book", null, "book-a", 0.0)),
                bookRoot = root,
                book = book,
                bookmark = null,
            ),
            chapterIndex = 0,
            progress = 0.5,
            statistics = statistics,
            onBookmarkSaved = {},
        )

        assertEquals(statistics, repository.savedStatistics)
    }

    @Test
    fun saveStatisticsAloneWritesTheSidecarWithoutABookmarkOrASyncQueueEntry() = runBlocking {
        val root = File("book-a")
        val book = readerBook(html = "1234567890")
        val statistics = listOf(ReadingStatistics(title = "Book", dateKey = "2026-09-12", readingTime = 95.0, charactersRead = 40))
        val repository = FakeReaderRouteBookRepository(entry = null, now = 99.0)
        var bookmarkQueued = false
        val stateHolder = ReaderRouteStateHolder(
            repository,
            FakeReaderRouteEpubParser(book),
            onBookmarkPersisted = { _, _, _ -> bookmarkQueued = true },
        )

        stateHolder.saveStatistics(
            state = ReaderRouteLoadState.Ready(
                entry = BookEntry(root, BookMetadata("book-a", "Book", null, "book-a", 0.0)),
                bookRoot = root,
                book = book,
                bookmark = null,
            ),
            statistics = statistics,
        )

        assertEquals(statistics, repository.savedStatistics)
        assertEquals(null, repository.savedBookmark)
        assertEquals(false, bookmarkQueued)
    }

    private class FakeReaderRouteBookRepository(
        private val entry: BookEntry?,
        var bookmark: Bookmark? = null,
        private val bookInfo: BookInfo? = null,
        private val now: Double = 1.0,
    ) : ReaderRouteBookRepository {
        var savedMetadata: BookMetadata? = null
            private set
        var savedBookInfo: BookInfo? = null
            private set
        var savedBookmark: Bookmark? = null
            private set
        var savedStatistics: List<ReadingStatistics>? = null
            private set

        override suspend fun loadBookEntry(bookId: String): BookEntry? = entry

        override suspend fun syncedCoverPath(bookRoot: File, coverHref: String?): String? =
            coverHref?.let { "Books/${bookRoot.name}/${File(it).name}" }

        override suspend fun saveMetadata(bookRoot: File, metadata: BookMetadata) {
            savedMetadata = metadata
        }

        override suspend fun loadBookmark(bookRoot: File): Bookmark? = bookmark

        override suspend fun saveBookmark(bookRoot: File, bookmark: Bookmark) {
            savedBookmark = bookmark
        }

        override suspend fun loadStatistics(bookRoot: File): List<ReadingStatistics> = emptyList()

        override suspend fun saveStatistics(bookRoot: File, statistics: List<ReadingStatistics>) {
            savedStatistics = statistics
        }

        override suspend fun loadReaderBookInfo(bookRoot: File): BookInfo? = bookInfo

        override suspend fun saveBookInfo(bookRoot: File, bookInfo: BookInfo) {
            savedBookInfo = bookInfo
        }

        override fun currentAppleReferenceDateSeconds(): Double = now
    }

    private class FakeReaderRouteEpubParser(
        private val book: EpubBook,
    ) : ReaderRouteEpubParser {
        var cachedBookInfo: BookInfo? = null
            private set

        override fun parse(root: File, storedTitle: String?, cachedBookInfo: BookInfo?): EpubBook {
            this.cachedBookInfo = cachedBookInfo
            return cachedBookInfo?.let { book.copy(bookInfo = it) } ?: book
        }
    }

    private fun readerBook(
        title: String = "Book",
        coverHref: String? = null,
        html: String = "abcdefghij",
    ): EpubBook =
        EpubBook(
            title = title,
            coverHref = coverHref,
            chapters = listOf(
                EpubChapter(
                    id = "chapter-1",
                    href = "chapter-1.xhtml",
                    mediaType = "application/xhtml+xml",
                    html = html,
                ),
            ),
        )
}
