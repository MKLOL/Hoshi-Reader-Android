package moe.antimony.hoshi.navigation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.epub.BookUnavailableException
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.BookInfo
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.epub.ReaderRouteBookRepository
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter
import moe.antimony.hoshi.features.news.NewsFeedStore
import moe.antimony.hoshi.ui.UiText
import java.io.File

internal class ReaderRouteStateHolder(
    private val repository: ReaderRouteBookRepository,
    private val parser: ReaderRouteEpubParser = DefaultReaderRouteEpubParser,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onBookmarkPersisted: suspend (File, String?, String?) -> Unit = { _, _, _ -> },
    /** `flush` is true when the reader is being left or backgrounded, so the push should not wait. */
    private val onStatisticsPersisted: suspend (File, String?, String?, Boolean) -> Unit = { _, _, _, _ -> },
    private val newsFeed: NewsFeedStore? = null,
    private val saveRecovery: ReaderSaveRecovery = ReaderSaveRecovery(),
) {
    /**
     * @param beforeBookmarkLoad runs once the entry is known, before the EPUB is parsed (sync
     *   lease, time-bounded map refresh, optional Drive import).
     * @param beforeBookmarkRead runs immediately before the saved bookmark is read — the point
     *   from which the route must react to `remoteBookmarkUpdates` itself, because a remote
     *   winner landing later can no longer be picked up by this load.
     */
    suspend fun load(
        bookId: String,
        beforeBookmarkLoad: suspend (moe.antimony.hoshi.epub.BookEntry) -> Unit = {},
        beforeBookmarkRead: () -> Unit = {},
    ): ReaderRouteLoadState = withContext(ioDispatcher) {
        var bookRoot: File? = null
        runCatching {
            val entry = repository.loadBookEntry(bookId) ?: throw BookUnavailableException()
            bookRoot = entry.root
            // HTTP sync may atomically replace static EPUB bytes. Finish that refresh before
            // parsing so the in-memory spine and the files underneath it are one version.
            beforeBookmarkLoad(entry)
            val cachedBookInfo = repository.loadReaderBookInfo(entry.root)
            val parsedBook = parser.parse(entry.root, entry.metadata.title, cachedBookInfo)
            val metadata = entry.metadata.copy(
                title = parsedBook.title,
                cover = repository.syncedCoverPath(entry.root, parsedBook.coverHref),
                folder = entry.root.name,
                lastAccess = repository.currentAppleReferenceDateSeconds(),
            )
            repository.saveMetadata(
                entry.root,
                metadata,
            )
            val displayEntry = entry.copy(metadata = metadata)
            val displayBook = parsedBook.copy(title = displayEntry.displayTitle)
            if (cachedBookInfo != displayBook.bookInfo) {
                repository.saveBookInfo(entry.root, displayBook.bookInfo)
            }
            beforeBookmarkRead()
            val positionSession = repository.openReadingPosition(entry.root)
            val bookmark = positionSession?.initialBookmark ?: repository.loadBookmark(entry.root)
            ReaderRouteLoadState.Ready(
                entry = displayEntry,
                bookRoot = entry.root,
                book = displayBook,
                bookmark = bookmark,
                positionSession = positionSession,
                savedNewsUrl = if (displayBook.chapters.singleOrNull()?.href == NewsArticleEpubWriter.ARTICLE_HREF)
                    newsFeed?.loadSaved()?.firstOrNull { it.bookId == bookId }?.url else null,
            )
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            ReaderRouteLoadState.Error(readerOpenFailure(error, bookRoot))
        }
    }

    suspend fun saveBookmark(
        state: ReaderRouteLoadState.Ready,
        chapterIndex: Int,
        progress: Double,
        statistics: List<ReadingStatistics>? = null,
        onBookmarkSaved: () -> Unit,
        occurredAt: Double = repository.currentAppleReferenceDateSeconds(),
        event: moe.antimony.hoshi.epub.ReadingPositionEvent? = null,
        captureAlreadyDone: Boolean = false,
        /** The exact character when the caller knows it, rather than one floored from [progress]. */
        characterCount: Int? = null,
    ) {
        val root = state.bookRoot
        val metadata = state.entry.metadata
        val bookmark = Bookmark(
            chapterIndex = chapterIndex,
            progress = progress,
            characterCount = characterCount ?: state.book.characterCountAt(chapterIndex, progress),
            lastModified = occurredAt,
        )
        val navigation = if (captureAlreadyDone) event else event ?: state.positionSession?.navigate(bookmark)
        // A retry must replay the captured event, never call navigate a second time.
        val saved = if (navigation != null || state.positionSession == null) {
            saveRecovery.save(root, metadata.id, ReaderSaveRecovery.Kind.Position) {
                if (navigation != null) repository.recordReadingPosition(root, navigation)
                else repository.saveBookmark(root, bookmark)
                onBookmarkPersisted(root, metadata.title, metadata.syncId)
            }
        } else true
        if (statistics != null) saveStatistics(state, statistics, flush = false)
        if (saved) onBookmarkSaved()
    }

    /** Statistics only: the reader was left or backgrounded and must not write a new bookmark. */
    suspend fun saveStatistics(state: ReaderRouteLoadState.Ready, statistics: List<ReadingStatistics>, flush: Boolean = true) {
        val root = state.bookRoot
        val metadata = state.entry.metadata
        saveRecovery.save(root, metadata.id, ReaderSaveRecovery.Kind.Statistics) {
            repository.saveStatistics(root, statistics)
            onStatisticsPersisted(root, metadata.title, metadata.syncId, flush)
        }
    }
}

internal interface ReaderRouteEpubParser {
    /** [storedTitle] stays the title of a book whose package has none. */
    fun parse(root: File, storedTitle: String? = null, cachedBookInfo: BookInfo? = null): EpubBook
}

private object DefaultReaderRouteEpubParser : ReaderRouteEpubParser {
    override fun parse(root: File, storedTitle: String?, cachedBookInfo: BookInfo?): EpubBook =
        EpubBookParser().parse(root, fallbackTitle = storedTitle, cachedBookInfo = cachedBookInfo)
}

internal sealed interface ReaderRouteLoadState {
    data object Loading : ReaderRouteLoadState

    data class Ready(
        val entry: moe.antimony.hoshi.epub.BookEntry,
        val bookRoot: File,
        val book: EpubBook,
        val bookmark: Bookmark?,
        val positionSession: moe.antimony.hoshi.epub.ReadingPositionSession? = null,
        val savedNewsUrl: String? = null,
    ) : ReaderRouteLoadState

    data class Error(
        val message: UiText,
    ) : ReaderRouteLoadState
}
