package moe.antimony.hoshi.features.bookshelf

import moe.antimony.hoshi.storage.BookCollectionAccess
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BOOKINFO_FILE_NAME
import moe.antimony.hoshi.epub.BookImport
import moe.antimony.hoshi.epub.BookInfo
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.epub.BookUnavailableException
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.LibraryPublication
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.epub.isUuidString
import moe.antimony.hoshi.epub.placing
import moe.antimony.hoshi.features.sync.StatisticsSyncMode
import moe.antimony.hoshi.features.sync.SyncDirection
import moe.antimony.hoshi.features.sync.SyncManager
import moe.antimony.hoshi.features.sync.SyncResult
import moe.antimony.hoshi.features.sync.http.HttpSyncActiveBooks
import moe.antimony.hoshi.features.sync.http.HttpSyncAutoPush
import moe.antimony.hoshi.features.sync.http.HttpSyncDeletedBookRecord
import moe.antimony.hoshi.features.sync.http.HttpSyncContentType
import moe.antimony.hoshi.features.sync.http.deriveSyncId
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.mokuro.MokuroBookParser
import moe.antimony.hoshi.mokuro.MokuroImportException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

internal interface BookshelfRepository {
    /** Moves when [loadBooks] has something new to show (see [BookRepository.libraryVersion]). */
    val libraryVersion: StateFlow<Long>
    suspend fun loadBooks(sortOption: BookSortOption): BookshelfLoadResult

    /** Local ids of [entries] whose translation sidecars the readers can use. */
    suspend fun loadPretranslatedBookIds(entries: List<BookEntry>): Set<String>
    suspend fun openBook(entry: BookEntry): String
    suspend fun importBook(uri: Uri): String
    suspend fun importMokuroFolder(treeUri: Uri): String

    /**
     * Registers an already-extracted EPUB tree written by the app itself (a saved news article)
     * as a book: moves it under `Books/`, writes the metadata and book-info sidecars and publishes
     * it to sync exactly like [importBook]. [folderName] becomes the directory name and must be
     * unique per article; the title comes from the package. Returns the reader book id.
     */
    suspend fun importExtractedEpubDirectory(tempRoot: File, folderName: String): String
    suspend fun deleteBook(entry: BookEntry)
    suspend fun deleteBooks(entries: Collection<BookEntry>)
    suspend fun moveBooks(bookIds: Set<String>, shelfName: String?)
    suspend fun createShelf(name: String)
    suspend fun deleteShelf(name: String)
    suspend fun moveShelf(fromIndex: Int, toIndex: Int)
    suspend fun markRead(entry: BookEntry)
    suspend fun renameBook(entry: BookEntry, title: String?)
    suspend fun changeSort(sortOption: BookSortOption)
    suspend fun changeShowReading(showReading: Boolean)
    suspend fun rebuildLookupQuery()
    suspend fun syncBook(
        entry: BookEntry,
        direction: SyncDirection?,
        syncStats: Boolean,
        statsSyncMode: StatisticsSyncMode,
        syncAudioBook: Boolean,
    ): SyncResult
}

internal class AndroidBookshelfRepository(
    private val context: Context,
    private val bookRepository: BookRepository,
    private val dictionaryRepository: DictionaryRepository,
    private val settingsRepository: BookshelfSettingsRepository,
    private val syncManager: SyncManager,
    private val bookParser: EpubBookParser = EpubBookParser(),
    private val mokuroParser: MokuroBookParser = MokuroBookParser(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Fire-and-forget HTTP-sync hooks for metadata-class edits (shelf moves, deletes,
     * imports). Optional so tests that don't exercise sync can omit it.
     */
    private val httpSyncAutoPush: HttpSyncAutoPush? = null,
) : BookshelfRepository {
    private val contentResolver = context.contentResolver

    override val libraryVersion: StateFlow<Long> get() = bookRepository.libraryVersion

    override suspend fun loadBooks(sortOption: BookSortOption): BookshelfLoadResult = withContext(ioDispatcher) {
        loadBookshelfResult(
            bookRepository = bookRepository,
            sortOption = sortOption,
            settings = settingsRepository.settings.first(),
        )
    }

    override suspend fun loadPretranslatedBookIds(entries: List<BookEntry>): Set<String> =
        BookTranslationAvailability.load(entries)

    override suspend fun openBook(entry: BookEntry): String = withContext(ioDispatcher) {
        openBookshelfBook(bookRepository, entry) { root ->
            bookRepository.writeMokuroSidecars(root, mokuroParser)
        }
    }

    override suspend fun importBook(uri: Uri): String = BookCollectionAccess.use(ioDispatcher) {
        announce(bookRepository.importBook(contentResolver, uri))
    }

    override suspend fun importExtractedEpubDirectory(tempRoot: File, folderName: String): String = BookCollectionAccess.use(ioDispatcher) {
        try {
            announce(bookRepository.installWrittenEpub(tempRoot, folderName, bookParser.parse(tempRoot)))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    override suspend fun importMokuroFolder(treeUri: Uri): String = BookCollectionAccess.use(ioDispatcher) {
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw MokuroImportException("Unable to open the selected folder.")
        announce(bookRepository.importMokuroFolder(tree, contentResolver::openInputStream))
    }

    /** Publishes a new book's metadata immediately; its payload uploads with the next full sync. */
    private suspend fun announce(book: BookImport): String {
        notifyBookImported(book.root, payloadChanged = !book.alreadyInstalled)
        return readerBookId(book.root)
    }

    override suspend fun deleteBook(entry: BookEntry) = deleteBooks(listOf(entry))

    override suspend fun deleteBooks(entries: Collection<BookEntry>) = BookCollectionAccess.use(ioDispatcher) {
        bookRepository.deleteBooksFromShelf(entries, httpSyncAutoPush, ::releasePersistedSasayakiAudioUri)
    }

    override suspend fun moveBooks(bookIds: Set<String>, shelfName: String?) = withContext(ioDispatcher) {
        bookRepository.updateShelves { it.placing(bookIds, shelfName) }
        // Metadata edits sync immediately (fire-and-forget; no-op when sync is off).
        notifyShelfPlacementChanged(bookIds, shelfName)
    }

    override suspend fun createShelf(name: String): Unit = withContext(ioDispatcher) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@withContext
        bookRepository.updateShelves { shelves ->
            if (shelves.any { it.name == trimmed }) shelves else shelves + BookShelf(trimmed, emptyList())
        }
    }

    override suspend fun deleteShelf(name: String) = withContext(ioDispatcher) {
        // Books on the deleted shelf become unshelved — a placement change for each of them.
        var orphanedIds = emptySet<String>()
        bookRepository.updateShelves { shelves ->
            orphanedIds = shelves.firstOrNull { it.name == name }?.bookIds.orEmpty().toSet()
            shelves.filterNot { it.name == name }
        }
        notifyShelfPlacementChanged(orphanedIds, shelfName = null)
    }

    override suspend fun moveShelf(fromIndex: Int, toIndex: Int): Unit = withContext(ioDispatcher) {
        bookRepository.updateShelves { shelves ->
            if (fromIndex !in shelves.indices || toIndex !in shelves.indices) shelves
            else shelves.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
        }
    }

    override suspend fun markRead(entry: BookEntry) = withContext(ioDispatcher) {
        val bookInfo = bookRepository.loadBookInfo(entry.root) ?: return@withContext
        when (bookContentType(entry.root)) {
            ContentType.Epub -> {
                val lastChapter = bookInfo.chapterInfo.values
                    .mapNotNull { it.spineIndex }
                    .maxOrNull()
                    ?: 0
                bookRepository.navigateReadingPosition(
                    entry.root,
                    Bookmark(
                        chapterIndex = lastChapter,
                        progress = 1.0,
                        characterCount = bookInfo.characterCount,
                        lastModified = bookRepository.currentAppleReferenceDateSeconds(),
                    ),
                    action = "markRead",
                )
            }
            ContentType.Mokuro -> {
                // For manga, bookinfo.characterCount is the page count: the last page index
                // is one below it, and that index doubles as the bookmark position.
                val totalPages = bookInfo.characterCount
                val lastPageIndex = (totalPages - 1).coerceAtLeast(0)
                bookRepository.navigateReadingPosition(
                    entry.root,
                    Bookmark(
                        chapterIndex = lastPageIndex,
                        progress = 1.0,
                        characterCount = totalPages,
                        lastModified = bookRepository.currentAppleReferenceDateSeconds(),
                    ),
                    action = "markRead",
                )
            }
        }
        // "Mark read" is a deliberate bookmark edit just like a page turn: route it through
        // the same rev bump + fire-and-forget push path the reader hooks use, so the fresh
        // end-of-book bookmark out-revisions (instead of losing to) an older remote position.
        notifyBookmarkEdited(entry)
    }

    override suspend fun renameBook(entry: BookEntry, title: String?) = withContext(ioDispatcher) {
        withInstalledBook(entry.root) { root ->
            val metadata = bookRepository.loadMetadata(root) ?: entry.metadata
            bookRepository.saveMetadata(root, metadata.copy(renamedTitle = title))
        }
    }

    override suspend fun changeSort(sortOption: BookSortOption) {
        settingsRepository.update { it.copy(sortOption = sortOption) }
    }

    override suspend fun changeShowReading(showReading: Boolean) {
        settingsRepository.update { it.copy(showReading = showReading) }
    }

    override suspend fun rebuildLookupQuery() {
        dictionaryRepository.rebuildLookupQuery()
    }

    override suspend fun syncBook(
        entry: BookEntry,
        direction: SyncDirection?,
        syncStats: Boolean,
        statsSyncMode: StatisticsSyncMode,
        syncAudioBook: Boolean,
    ): SyncResult = withContext(ioDispatcher) {
        syncManager.syncBook(
            entry = entry,
            direction = direction,
            syncStats = syncStats,
            statsSyncMode = statsSyncMode,
            syncAudioBook = syncAudioBook,
        )
    }

    private suspend fun readerBookId(root: File): String =
        bookRepository.loadMetadata(root)?.id ?: root.name

    // ----- Fire-and-forget HTTP-sync notifications (mirror iOS BookshelfViewModel hooks) ---

    private suspend fun notifyBookImported(root: File, payloadChanged: Boolean) {
        val autoPush = httpSyncAutoPush ?: return
        val metadata = bookRepository.loadMetadata(root) ?: return
        autoPush.onBookImported(
            bookRoot = root,
            title = metadata.title,
            contentType = bookContentType(root),
            importedAt = metadata.importedAt,
            persistedSyncId = syncIdForMetadata(metadata),
            payloadChanged = payloadChanged,
        )
    }

    private suspend fun notifyBookmarkEdited(entry: BookEntry) {
        httpSyncAutoPush?.onBookmarkEdited(
            entry.root,
            entry.metadata.title,
            syncIdForMetadata(entry.metadata),
        )
    }

    private suspend fun notifyShelfPlacementChanged(bookIds: Set<String>, shelfName: String?) {
        val autoPush = httpSyncAutoPush ?: return
        if (bookIds.isEmpty()) return
        val entriesById = bookRepository.loadBookEntries().associateBy { it.metadata.id }
        for (bookId in bookIds) {
            val entry = entriesById[bookId] ?: continue
            autoPush.onShelfPlacementChanged(
                title = entry.metadata.title,
                contentType = bookContentType(entry.root),
                importedAt = entry.metadata.importedAt,
                shelfName = shelfName,
                persistedSyncId = syncIdForMetadata(entry.metadata),
            )
        }
    }

    private fun releasePersistedSasayakiAudioUri(uriString: String) {
        contentResolver.releasePersistableUriPermission(
            Uri.parse(uriString),
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
    }
}

/** A stale confirmation for one entry does not cancel the user's other selections. */
internal suspend fun BookRepository.deleteBooksFromShelf(
    entries: Collection<BookEntry>,
    autoPush: HttpSyncAutoPush?,
    releasePersistedSasayakiAudioUri: (String) -> Unit = {},
) {
    var stale: BookUnavailableException? = null
    for (entry in entries) {
        try {
            deleteBookFromShelf(entry, autoPush, releasePersistedSasayakiAudioUri)
        } catch (error: BookUnavailableException) {
            stale = error
        }
    }
    stale?.let { throw it }
}

/** The user deleted [entry]: it leaves this device, and the connected sync account hears of it. */
internal suspend fun BookRepository.deleteBookFromShelf(
    entry: BookEntry,
    autoPush: HttpSyncAutoPush?,
    releasePersistedSasayakiAudioUri: (String) -> Unit = {},
) {
    val syncId = syncIdForMetadata(entry.metadata)
    // A confirmation can outlive the original import. Check the owner before staging anything,
    // under the same gates (and in the same order) as an incoming sync deletion.
    suspend fun removeCurrentCopy(): HttpSyncDeletedBookRecord? = LibraryPublication.withLock {
        val current = loadMetadata(entry.root)
        if (current == null) {
            // The fallback entry for an unreadable record has only the folder name as its id.
            if (syncId != null || entry.metadata.id != entry.root.name || !entry.root.isDirectory) {
                throw BookUnavailableException()
            }
            deleteBook(entry.root, releasePersistedSasayakiAudioUri)
            return@withLock null
        }
        if (current.id != entry.metadata.id || syncIdForMetadata(current) != syncId ||
            current.importedAt != entry.metadata.importedAt
        ) throw BookUnavailableException()
        val title = current.title?.takeIf { it.isNotBlank() }
        // Another copy with the same identity is still the synced book: publishing a deletion would
        // remove it here and on every other device.
        val anotherCopy = loadAllBooks().any { root ->
            root.canonicalPath != entry.root.canonicalPath && loadMetadata(root)?.let(::syncIdForMetadata) == syncId
        }
        val contentType = HttpSyncContentType.fromLocal(bookContentType(entry.root))
        suspend fun stage() = if (title == null || syncId == null || anotherCopy) null else {
            autoPush?.stageBookDeletion(syncId, title, contentType, entry.metadata.importedAt)
        }
        // Staged before the files go, so an interrupted delete still reaches the other devices. On a
        // full disk that fails, but deleting is how the user makes room, so it goes on.
        val early = try {
            Result.success(stage())
        } catch (error: IOException) {
            Result.failure(error)
        }
        deleteBook(entry.root, releasePersistedSasayakiAudioUri)
        early.getOrElse {
            try {
                stage()
            } catch (_: IOException) {
                null // The other devices keep the book, and the next sync brings it back.
            }
        }
    }
    if (syncId == null) {
        removeCurrentCopy()
        return
    }
    var staged: HttpSyncDeletedBookRecord? = null
    val removed = HttpSyncActiveBooks.runIfInactive(syncId) { staged = removeCurrentCopy() }
    if (!removed) throw BookUnavailableException()
    // Publish outside both gates. The staged record remains the retry path for the next sync.
    staged?.let { autoPush?.onBookDeleted(syncId, it.title, it.contentType, it.deletedAt) }
}

/** Repairing book info on first open must not turn a passive download into a new import. */
internal suspend fun BookRepository.writeMokuroSidecars(root: File, parser: MokuroBookParser) {
    val book = parser.parse(root)
    val previous = loadMetadata(root)
    val metadata = BookMetadata(
        id = previous?.id?.takeIf { it.isUuidString() } ?: UUID.randomUUID().toString(),
        title = book.title,
        cover = metadataCoverPath(root, book.coverImagePath),
        folder = root.name,
        lastAccess = previous?.lastAccess ?: currentAppleReferenceDateSeconds(),
        syncId = previous?.syncId ?: deriveSyncId(book.title, root.name),
        importedAt = previous?.importedAt,
        renamedTitle = previous?.renamedTitle,
        lastOpenedAt = previous?.lastOpenedAt,
    )
    saveMetadata(root, metadata)
    // Manga use page count as the denominator for bookshelf progress.
    saveBookInfo(root, BookInfo(characterCount = book.pages.size, chapterInfo = emptyMap()))
}

/**
 * Sync can remove a book between the shelf's last refresh and the tap, or while [block] works on
 * it. Whatever file is then missing first, the user is told that the book is gone.
 */
private suspend fun <T> withInstalledBook(root: File, block: suspend (File) -> T): T {
    if (!root.isDirectory) throw BookUnavailableException()
    return try {
        block(root)
    } catch (error: IOException) {
        if (root.isDirectory) throw error
        throw BookUnavailableException()
    }
}

/** Prepare navigation without reading EPUB chapter text before the reader loads it itself. */
internal suspend fun openBookshelfBook(
    bookRepository: BookRepository,
    entry: BookEntry,
    repairMokuroSidecars: suspend (File) -> Unit,
): String = withInstalledBook(entry.root) { root ->
    if (bookContentType(root) == ContentType.Mokuro && mokuroSidecarsNeedRewrite(
            root,
            bookRepository.loadMetadata(root),
            bookRepository.loadBookInfo(root),
        )
    ) {
        repairMokuroSidecars(root)
    }
    // EPUB parsing and cache repair belong to ReaderRouteStateHolder, after its sync hook.
    // Touch lastAccess for recents while retaining import/sync identity and renamed titles.
    val metadata = bookRepository.loadMetadata(root) ?: entry.metadata
    val opened = bookRepository.currentAppleReferenceDateSeconds()
    bookRepository.saveMetadata(
        root,
        metadata.copy(lastAccess = opened, lastOpenedAt = maxOf(opened, metadata.lastOpenedAt ?: opened)),
    )
    metadata.id
}

internal suspend fun loadBookshelfResult(
    bookRepository: BookRepository,
    sortOption: BookSortOption,
    settings: BookshelfSettings,
): BookshelfLoadResult {
    val progress = mutableMapOf<String, Double>()
    val entries = bookRepository.loadBookEntries(sortOption).map { entry ->
        val bookmark = bookRepository.loadBookmark(entry.root)
        progress[entry.metadata.id] = bookRepository.loadReadingProgress(entry.root, bookmark)
        entry.copy(bookmarkTime = bookmark?.lastModified)
    }
    return BookshelfLoadResult(
        entries = entries,
        progressById = progress,
        coverSourcesById = loadBookCoverSourcesById(entries, bookRepository),
        shelves = bookRepository.loadShelves(),
        settings = settings,
    )
}

internal suspend fun loadBookCoverSourcesById(
    entries: List<BookEntry>,
    bookRepository: BookRepository,
): Map<String, BookCoverSource> =
    entries.mapNotNull { entry ->
        bookRepository.coverFile(entry)?.toBookCoverSource()?.let { source ->
            entry.metadata.id to source
        }
    }.toMap()

internal fun File.toBookCoverSource(): BookCoverSource =
    BookCoverSource(
        path = absolutePath,
        cacheKey = "$absolutePath:${lastModified()}:${length()}",
    )

/**
 * Whether opening a mokuro book must re-derive `metadata.json` / `bookinfo.json` from
 * `mokuro.json`. Every open used to re-parse the sidecar and rewrite both files, which is
 * pure I/O on the open path; now that only happens when a sidecar is missing or unusable, or
 * when `mokuro.json` was modified after `bookinfo.json` was last written (a re-import, or a
 * sync that replaced the book's files).
 */
internal fun mokuroSidecarsNeedRewrite(root: File, metadata: BookMetadata?, bookInfo: BookInfo?): Boolean {
    if (metadata == null || metadata.title.isNullOrBlank()) return true
    if (bookInfo == null || bookInfo.characterCount <= 0) return true
    val mokuroModified = root.resolve(MOKURO_SIDECAR_FILE).lastModified()
    val bookInfoModified = root.resolve(BOOKINFO_FILE_NAME).lastModified()
    return mokuroModified > bookInfoModified
}
