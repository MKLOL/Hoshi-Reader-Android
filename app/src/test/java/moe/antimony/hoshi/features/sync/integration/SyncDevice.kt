package moe.antimony.hoshi.features.sync.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookFileDataSource
import moe.antimony.hoshi.epub.BookImport
import moe.antimony.hoshi.epub.BookImportDataSource
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.DeviceIdentity
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.ai.AiChatHistoryStore
import moe.antimony.hoshi.features.bookshelf.deleteBookFromShelf
import moe.antimony.hoshi.features.sync.http.HttpSyncAutoPush
import moe.antimony.hoshi.features.sync.http.HttpSyncBatchState
import moe.antimony.hoshi.features.sync.http.HttpSyncBookLocks
import moe.antimony.hoshi.features.sync.http.HttpSyncBookmarkScheduler
import moe.antimony.hoshi.features.sync.http.HttpSyncBookParts
import moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks
import moe.antimony.hoshi.features.sync.http.HttpSyncResult
import moe.antimony.hoshi.features.sync.http.HttpSyncDeletedBookStateStore
import moe.antimony.hoshi.features.sync.http.HttpSyncEngineDispatcher
import moe.antimony.hoshi.features.sync.http.HttpSyncFastSync
import moe.antimony.hoshi.features.sync.http.StatisticsPreferencesStore
import moe.antimony.hoshi.features.sync.http.HttpSyncFullCycleRunner
import moe.antimony.hoshi.features.sync.http.HttpSyncKvClient
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadCodec
import moe.antimony.hoshi.features.sync.http.HttpSyncPusher
import moe.antimony.hoshi.features.sync.http.HttpSyncReconciler
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings
import moe.antimony.hoshi.features.sync.http.PAYLOAD_EXCLUDED_DIRS
import moe.antimony.hoshi.features.sync.http.PAYLOAD_EXCLUDED_FILES
import moe.antimony.hoshi.features.sync.v3.V3SyncEngine
import java.io.File
import java.util.UUID

/** Which "Sync now" engine a simulated install runs. Production defaults to [V3]; [V2] is the rollback path. */
enum class SyncEngine { V2, V3 }

/** Engine-neutral view of one sync pass, so a scenario reads the same for either engine. */
data class SyncOutcome(
    val uploadedPayloads: Int,
    val downloadedPayloads: Int,
    val uploadedBookmarks: Int,
    val downloadedBookmarks: Int,
    val downloadedChatEntries: Int,
    val errors: List<String>,
) {
    val transferredPayloads: Int get() = uploadedPayloads + downloadedPayloads
}

/**
 * One simulated install of the app: its own files directory, [BookRepository], chat history,
 * revision/shelf sidecars, and the production sync surface — the map-layer "Sync now"
 * ([HttpSyncFastSync] + [HttpSyncEngineDispatcher]), the reader's page-turn outbox
 * ([HttpSyncBatchState]), and the bookshelf hooks ([HttpSyncAutoPush]) — all talking to the
 * real test server through the production [HttpSyncKvClient].
 *
 * [close] cancels the hooks' push scope so a late push can never land on a server another
 * test has already reset.
 */
class SyncDevice(
    val name: String,
    val engine: SyncEngine,
    private val filesDir: File,
    server: SyncTestServer,
    multipartThresholdBytes: Long = 64L * 1024L * 1024L,
    multipartPartSizeBytes: Long = 64L * 1024L * 1024L,
    installationId: String = UUID.randomUUID().toString(),
    deviceIdentity: DeviceIdentity? = null,
    decorateTransport: (HttpSyncKvTransport) -> HttpSyncKvTransport = { it },
    /** The streak goal and day reset this install keeps, as the app's settings store would. */
    statisticsPreferences: StatisticsPreferencesStore? = null,
    /** This install's usage log, exchanged with the other devices' like the app's. */
    val usageLog: moe.antimony.hoshi.features.usage.UsageLog? = null,
    /** Lists remote-only manga in a cloud catalogue (as the app does) instead of downloading them. */
    cloudCatalogue: Boolean = false,
    /** The app's sizes for splitting a large archive, or small ones a test can reach. */
    parts: HttpSyncBookParts = HttpSyncBookParts(),
) : AutoCloseable {
    private val bookLocks = HttpSyncBookLocks()
    val repo = BookRepository(filesDir, bookLocks = bookLocks, deviceIdentity = deviceIdentity)
    /** The app's catalogue; covers are stored as read, since JVM tests cannot decode images. */
    val cloudBooks: HttpSyncCloudBooks? = if (cloudCatalogue) {
        HttpSyncCloudBooks(repo.booksDirectory, coverThumbnail = { it }, ioDispatcher = Dispatchers.IO)
    } else {
        null
    }
    val history = AiChatHistoryStore()
    val codec = HttpSyncPayloadCodec(parts = parts, coverThumbnail = { it })
    val settings = HttpSyncSettings(server.baseUrl, server.token, useV3Sync = engine == SyncEngine.V3)
    /** False while the user has no sync token entered: the shelf's hooks then see no account. */
    var connected = true
    private var cursor: String? = null
    /** The full result of the latest [sync]. */
    var lastResult: HttpSyncResult? = null
        private set
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val deletedBooks = HttpSyncDeletedBookStateStore(json)

    private val transportFactory: (HttpSyncSettings) -> HttpSyncKvTransport = { s ->
        decorateTransport(HttpSyncKvClient(
            baseUrl = s.baseUrl,
            bearerToken = s.bearerToken,
            ioDispatcher = Dispatchers.IO,
            multipartPartSizeBytes = multipartPartSizeBytes,
            multipartThresholdBytes = multipartThresholdBytes,
        ))
    }

    val reconciler = HttpSyncReconciler(
        bookRepository = repo,
        bookLocks = bookLocks,
        aiHistoryStore = history,
        payloadCodec = codec,
        transportFactory = transportFactory,
        ioDispatcher = Dispatchers.IO,
    )
    val v3 = V3SyncEngine(
        bookRepository = repo,
        bookLocks = bookLocks,
        aiHistoryStore = history,
        payloadCodec = codec,
        transportFactory = transportFactory,
        ioDispatcher = Dispatchers.IO,
        cloudBooks = cloudBooks,
        beforeCloudBooksShown = { roots -> batchState.applyKnownBookmarks(roots) },
    )
    /** The reader's fire-and-forget push path (page turns, chat replies). */
    val pusher = HttpSyncPusher(bookRepository = repo, bookLocks = bookLocks, transportFactory = transportFactory, ioDispatcher = Dispatchers.IO)
    private val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The import/delete/shelf hooks the app fires outside the reader. */
    val autoPush = HttpSyncAutoPush(
        bookRepository = repo,
        pusher = pusher,
        reconciler = reconciler,
        currentSettings = { settings.takeIf { connected } },
        scope = pushScope,
        pushDispatcher = Dispatchers.IO,
    )

    /** The bookmark-map layer every production sync goes through (five-second exchange + maps). */
    val batchState = HttpSyncBatchState(
        bookRepository = repo,
        bookLocks = bookLocks,
        installationId = installationId,
        statisticsPreferences = statisticsPreferences,
        usageLog = usageLog,
        cloudBooks = cloudBooks,
        cloudCatalogueActive = { settings.useV3Sync },
    )
    private val fastSync = HttpSyncFastSync(
        state = batchState,
        fullCycleRunner = HttpSyncFullCycleRunner(pushScope),
        transportFactory = transportFactory,
    )

    /** The five-second poll with the full passes it starts by itself, wired as in the app. */
    fun automaticSync(scope: CoroutineScope): HttpSyncBookmarkScheduler = HttpSyncBookmarkScheduler(
        state = batchState,
        currentSettings = { settings },
        syncBooksNow = { settings, transport, report -> HttpSyncEngineDispatcher.syncOnce(reconciler, v3, settings, transport, report) },
        fullCycleRunner = HttpSyncFullCycleRunner(scope),
        scope = scope,
        transportFactory = transportFactory,
    )

    /**
     * One "Sync now", exactly as the settings screen runs it: the map preflight, then the
     * engine selected by [SyncEngine] through [HttpSyncEngineDispatcher], then map publication —
     * including cursor persistence for v2.
     */
    suspend fun sync(): SyncOutcome {
        lastResult = fastSync.syncNow(
            settings.copy(lastSyncedAt = cursor),
            forceFullSync = settings.useV3Sync && cloudBooks?.hasRequestedDownloads() == true,
        ) { reconcileSettings, transport, report ->
            HttpSyncEngineDispatcher.syncOnce(
                reconciler = reconciler,
                v3Engine = v3,
                settings = reconcileSettings,
                transport = transport,
                onProgress = report,
            )
        }
        val result = lastResult!!
        result.newLastSyncedAt?.let { cursor = it }
        return SyncOutcome(
            uploadedPayloads = result.uploadedPayloads,
            downloadedPayloads = result.downloadedPayloads,
            uploadedBookmarks = result.uploadedBookmarks,
            downloadedBookmarks = result.downloadedBookmarks,
            downloadedChatEntries = result.downloadedChatEntries,
            errors = result.errors,
        )
    }

    /** A user import: the corpus manga on disk, then the hook the bookshelf fires afterwards. */
    suspend fun importManga(
        title: String = SyncCorpus.MANGA_TITLE,
        pageCount: Int = 3,
        extraBytesPerPage: Int = 0,
        shipCover: Boolean = true,
    ): File = registerImport(
        SyncCorpus.importManga(repo, title, pageCount, extraBytesPerPage, shipCover),
        title,
        ContentType.Mokuro,
    )

    /** A user import: the corpus novel on disk, then the hook the bookshelf fires afterwards. */
    suspend fun importNovel(
        title: String = SyncCorpus.NOVEL_TITLE,
        chapterText: String = SyncCorpus.NOVEL_SENTENCE,
    ): File = registerImport(SyncCorpus.importNovel(repo, title, chapterText), title, ContentType.Epub)

    private suspend fun registerImport(root: File, title: String, contentType: ContentType): File {
        val metadata = repo.loadMetadata(root)
        autoPush.onBookImported(root, title, contentType, metadata?.importedAt, metadata?.syncId)
        awaitPushes()
        return root
    }

    /** The user picks an EPUB file, including a repeat selection of the installed edition. */
    suspend fun importEpubFile(title: String, chapterText: String = SyncCorpus.NOVEL_SENTENCE, waitForPush: Boolean = true): BookImport {
        val staged = filesDir.resolve("ImportTemp/${UUID.randomUUID()}")
        SyncCorpus.writeEpub(staged, title, chapterText)
        val book = BookImportDataSource(filesDir, BookFileDataSource(filesDir), bookLocks = bookLocks)
            .installImportedEpub(staged, title, coverHref = "OEBPS/images/cover.jpg")
        staged.deleteRecursively()
        val metadata = repo.loadMetadata(book.root)!!
        autoPush.onBookImported(
            book.root, title, ContentType.Epub, metadata.importedAt, metadata.syncId,
            payloadChanged = !book.alreadyInstalled,
        )
        if (waitForPush) awaitPushes()
        return book
    }

    /**
     * Deleting from the shelf: the production path, then its fire-and-forget push. Without
     * [waitForPush] the caller may itself run inside this install's sync.
     */
    suspend fun deleteBook(entry: BookEntry, waitForPush: Boolean = true) {
        repo.deleteBookFromShelf(entry, autoPush)
        if (waitForPush) awaitPushes()
    }

    /** Deletions this install still has to tell [settings]'s account about. */
    fun stagedDeletions(account: String = settings.account): Set<String> = deletedBooks.load(repo.booksDirectory, account).keys

    /** Moving a book onto a shelf (`null` = unshelved), as `BookshelfRepository.moveBooks` does it. */
    suspend fun placeOnShelf(entry: BookEntry, shelfName: String?) {
        val id = entry.metadata.id
        val cleared = repo.loadShelves().map { shelf -> shelf.copy(bookIds = shelf.bookIds.filterNot { it == id }) }
        val shelves = when {
            shelfName == null -> cleared
            cleared.any { it.name == shelfName } ->
                cleared.map { if (it.name == shelfName) it.copy(bookIds = (it.bookIds + id).distinct()) else it }
            else -> cleared + BookShelf(shelfName, listOf(id))
        }
        repo.saveShelves(shelves)
        autoPush.onShelfPlacementChanged(entry.metadata.title, bookContentType(entry.root), entry.metadata.importedAt, shelfName, entry.metadata.syncId)
        awaitPushes()
    }

    /** The shelf this install keeps the book with [syncId] on, or `null` when unshelved. */
    suspend fun shelfNameOf(syncId: String): String? {
        val id = book(syncId).metadata.id
        return repo.loadShelves().firstOrNull { id in it.bookIds }?.name
    }

    /** A ChatGPT reply saved in the manga reader: appended locally, then pushed as the reader does. */
    suspend fun authorChat(entry: BookEntry, chat: AiChatEntry) {
        history.append(entry.root, chat)
        pusher.pushChatEntry(entry.metadata.title ?: requireNotNull(entry.metadata.syncId), chat, settings)
    }

    /**
     * A page turn as the reader persists it: the position is queued into the durable outbox and
     * the next five-second map exchange uploads this install's shard.
     */
    suspend fun turnPage(root: File, title: String, bookmark: Bookmark) {
        repo.saveBookmark(root, bookmark)
        batchState.queueBookmark(root, title, repo.loadMetadata(root)?.syncId)
        batchState.syncMaps(transportFactory(settings))
    }

    /** What leaving a reader sends: this device's unsent reading, at once (the statistics lane's flush). */
    suspend fun pushReaderStatistics() = batchState.syncStatisticsNow(transportFactory(settings), flush = true)

    /** The five-second poll: the map exchange, then the statistics lane when it has work. */
    suspend fun poll() {
        val transport = transportFactory(settings)
        val changes = batchState.syncMaps(transport)
        if (changes.statisticsNeeded) batchState.runStatistics(transport, changes.listing)
    }

    /** The reader-open gate: one cheap map exchange before a book is displayed. */
    suspend fun beforeOpen(bookId: String) {
        batchState.pullReaderBookmark(transportFactory(settings), bookId)
    }

    /** Waits for every fire-and-forget push the hooks have launched so far. */
    suspend fun awaitPushes() {
        pushScope.coroutineContext.job.children.forEach { it.join() }
    }

    suspend fun books(): List<BookEntry> = repo.loadBookEntries()

    suspend fun book(syncId: String): BookEntry =
        books().single { it.metadata.syncId == syncId }

    suspend fun bookOrNull(syncId: String): BookEntry? =
        books().singleOrNull { it.metadata.syncId == syncId }

    /** Every file that travels in the payload, keyed by forward-slash relative path. */
    fun payloadFiles(root: File): Map<String, ByteArray> = root.walkTopDown()
        .filter { it.isFile && it.name !in PAYLOAD_EXCLUDED_FILES }
        .filter { file -> file.relativeTo(root).invariantSeparatorsPath.split('/').dropLast(1).none { it in PAYLOAD_EXCLUDED_DIRS } }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readBytes() }

    override fun close() {
        pushScope.cancel()
    }
}
