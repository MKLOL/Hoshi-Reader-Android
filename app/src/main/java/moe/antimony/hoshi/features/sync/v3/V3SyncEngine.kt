package moe.antimony.hoshi.features.sync.v3

import moe.antimony.hoshi.features.sync.http.MangaPackChanges
import moe.antimony.hoshi.storage.BookCollectionAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.features.ai.AiChatHistoryStore
import moe.antimony.hoshi.features.ai.AiChatSettingsRepository
import moe.antimony.hoshi.features.sync.http.HttpSyncBookLocks
import moe.antimony.hoshi.features.sync.http.resolveLegacyBookAliases
import moe.antimony.hoshi.features.sync.http.syncedCopy
import moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks
import moe.antimony.hoshi.features.sync.http.HttpSyncKvClient
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadCodec
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings

/**
 * Public entry point for the v3 sync algorithm.
 *
 * Design contract: see `docs/SYNC_V3_SPEC.md`. The production default behind
 * [moe.antimony.hoshi.features.sync.http.HttpSyncEngineDispatcher].
 *
 * Algorithm (four steps):
 *   1. snapshot local state via [V3LocalState].
 *   2. snapshot remote state via [V3RemoteState].
 *   3. compute a deterministic plan via [V3Planner].
 *   4. execute the plan via [V3Executor], collecting per-action results + errors.
 */
class V3SyncEngine(
    private val bookRepository: BookRepository,
    aiHistoryStore: AiChatHistoryStore = AiChatHistoryStore(),
    aiSettingsRepository: AiChatSettingsRepository? = null,
    private val payloadCodec: HttpSyncPayloadCodec = HttpSyncPayloadCodec(),
    private val bookLocks: HttpSyncBookLocks = HttpSyncBookLocks(),
    private val transportFactory: (HttpSyncSettings) -> HttpSyncKvTransport = { settings ->
        HttpSyncKvClient(settings.baseUrl, settings.bearerToken)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * When set, remote-only manga are listed in this cloud catalogue instead of downloaded, and
     * only the ones the user tapped are downloaded. Null downloads every remote-only book.
     */
    private val cloudBooks: HttpSyncCloudBooks? = null,
    onMangaPack: (String?, MangaPackChanges) -> Unit = { _, _ -> },
    /** Runs on downloaded cloud manga before they leave the catalogue (see [V3Executor]). */
    beforeCloudBooksShown: suspend (List<java.io.File>) -> Unit = {},
) {
    private val localState = V3LocalState(
        bookRepository = bookRepository,
        aiHistoryStore = aiHistoryStore,
        aiSettingsRepository = aiSettingsRepository,
    )
    private val remoteState = V3RemoteState(bookRepository.booksDirectory)
    private val planner = V3Planner()
    private val pushOps = V3PushOps(
        bookRepository = bookRepository,
        aiSettingsRepository = aiSettingsRepository,
        payloadCodec = payloadCodec,
        bookLocks = bookLocks,
    )
    private val executor = V3Executor(
        bookRepository = bookRepository,
        aiHistoryStore = aiHistoryStore,
        payloadCodec = payloadCodec,
        pushOps = pushOps,
        bookLocks = bookLocks,
        cloudBooks = cloudBooks,
        beforeCloudBooksShown = beforeCloudBooksShown,
        onMangaPack = onMangaPack,
    )

    // Serialize syncOnce calls. The shelf-state and deleted-book sidecars are written
    // once at the end of each sync; two concurrent passes against the same engine
    // would race on those file writes and clobber one device's state. The reader hook
    // does NOT take this lock — it uses per-book locks via V3PushOps so a page-turn
    // push can still interleave with a running sync, just not with the shared write.
    private val syncMutex = Mutex()

    /**
     * Run one sync pass. See spec for ordering + error semantics. Calls are serialized
     * — a concurrent invocation waits for the in-flight sync to finish rather than
     * racing on the shelf-state / deleted-book sidecar writes at the end of execution.
     */
    suspend fun syncOnce(
        settings: HttpSyncSettings,
        transportOverride: HttpSyncKvTransport? = null,
        onProgress: suspend (V3Progress) -> Unit = {},
    ): V3SyncResult = BookCollectionAccess.use(ioDispatcher) {
        require(settings.isConfigured) { "Book Sync is not configured." }
        syncMutex.withLock {
            val transport = transportOverride ?: transportFactory(settings)

            onProgress(V3Progress(V3Phase.ReadingLocal, "Reading local books"))
            val local = localState.read(settings.account)

            onProgress(V3Progress(V3Phase.ListingRemote, "Listing remote state"))
            val remoteResult = remoteState.read(
                transport,
                onProgress = { progress -> onProgress(progress) },
                readBookmarks = settings.exchangeLegacyBookmarks,
            )

            onProgress(V3Progress(V3Phase.Planning, "Computing plan"))
            // Taps after this point are left for the next pass (see hasUnplannedRequests).
            val remote = remoteResult.snapshot
            val roots = local.withOneCopyEach(remote).books.filter { it.pendingDeletion == null }.associate { it.syncId to it.root }
            val aliases = bookRepository.resolveLegacyBookAliases(
                roots,
                remote.books.mapNotNull { (id, book) -> book.metadata?.let { id to it } }.toMap(),
                remote.books.filterValues { it.manifest != null }.keys,
                bookLocks,
            ) { remote.books[it]?.manifest }
            val updated = if (aliases.keys.any { it in roots }) localState.read(settings.account) else local
            val filtered = if (aliases.isEmpty()) remote else remote.copy(books = remote.books - aliases.keys)
            val selected = updated.withOneCopyEach(filtered)
            val planned = selected.copy(cloudDownloadRequests = cloudBooks?.takeRequestsForPlan())
            val plan = planner.compute(planned, filtered, legacyBookmarks = settings.exchangeLegacyBookmarks)

            // Per-key remote-listing errors (decoding failures, etc) and planner-level
            // conflicts (e.g. cross-content-type syncId collisions, Bug 6) accumulate
            // alongside any per-action executor errors so the UI surfaces them in one
            // place.
            val executed = executor.run(plan.copy(updates = remoteResult.updates), transport, settings.account, onProgress)
            // A remote payload swap can change the spine while preserving the translation file.
            val sentenceErrors = plan.checkInstalledSentences.mapNotNull { book ->
                bookLocks.withBookLock(book.root) {
                    localState.checkInstalledSentences(book)?.let { V3Error(book.syncId, "ImportSentences", it) }
                }
            }
            executed.copy(errors = remoteResult.errors + plan.errors + executed.errors + sentenceErrors)
        }
    }
    /** The planner decides per identity, so it gets one of the books that share one (see [syncedCopy]). */
    private suspend fun V3LocalSnapshot.withOneCopyEach(remote: V3RemoteSnapshot): V3LocalSnapshot =
        copy(books = books.groupBy { it.syncId }.map { (syncId, copies) ->
            copies.singleOrNull() ?: run {
                copies.forEach { payloadCodec.ensurePayloadContentSha(it.root) }
                val synced = syncedCopy(copies.map { it.root }, remote.books[syncId]?.manifest?.contentSha256)
                copies.first { it.root == synced }
            }
        })
}
