package moe.antimony.hoshi.features.sync.http

import moe.antimony.hoshi.storage.BookCollectionAccess
import moe.antimony.hoshi.storage.writeSidecarAtomically
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.bookContentType
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** The two opaque maps live in the existing v1 KV store; no backend release is required. */
internal const val SYNC_MAP_PREFIX = "sync/maps/"
internal const val BOOKS_MAP_KEY = "sync/maps/books.json"
internal const val BOOKMARKS_MAP_KEY = "sync/maps/bookmarks.json"
internal const val BOOKMARKS_MAP_PREFIX = "sync/maps/bookmarks/"

@Serializable
private data class CachedMapState(
    val account: String? = null,
    val booksEtag: String? = null,
    val books: Map<String, String> = emptyMap(),
    val bookmarkEtags: Map<String, String> = emptyMap(),
    val bookmarkShards: Map<String, Map<String, HttpSyncBookmarkMapEntry>> = emptyMap(),
    // Null identifies pre-upgrade caches which also acknowledged malformed shards.
    val unreadableShards: Set<String>? = null,
    /**
     * This installation's own shard while its body cannot be decoded: damaged, or written by a
     * newer build. It may hold places that are no longer on this device, after a reinstall for
     * example, so it is never replaced. Nothing else is held up by it, and this device's positions
     * still leave through its histories. A readable or deleted shard ends this.
     */
    val ownShardKept: Boolean = false,
    val ownedBookmarks: Map<String, HttpSyncBookmarkMapEntry> = emptyMap(),
    val legacyEtags: Map<String, String> = emptyMap(),
    val initialized: Boolean = false,
    val reconciledLocalGeneration: String? = null,
    /** Books the last full pass found on the server without a usable archive (see [HttpSyncResult.unavailableBooks]). */
    val unavailableBooks: Set<String> = emptySet(),
)

/** Local shelf, chat and AI edits can be invisible to every remote ETag. A single durable
 * generation coalesces all such edits. Only a successful full pass records the generation it
 * started with. Older caches reconcile once to recover edits missed before this marker existed. */
internal object LocalReconcileEdits {
    private const val NAME = ".http_sync_local_generation"

    fun mark(books: File) {
        books.mkdirs()
        writeSidecarAtomically(books.resolve(NAME), UUID.randomUUID().toString())
    }

    fun generation(books: File): String =
        books.resolve(NAME).takeIf { it.isFile }?.readText() ?: "initial"
}

@Serializable
private data class PendingBookmarkWrite(
    val key: String,
    val mutationId: String,
)

internal data class HttpSyncMapChanges(
    val needsBootstrap: Boolean = false,
    val booksChanged: Boolean = false,
    /** Keys only the full reconcile handles changed (chat, metadata, payloads, settings). */
    val otherChanged: Boolean = false,
    val localGeneration: String = "initial",
    val uploadedBookmarks: Int = 0,
    val downloadedBookmarks: Int = 0,
    val observedLegacyEtags: Map<String, String> = emptyMap(),
    /** Statistics have work for [HttpSyncBatchState.runStatistics]; they never need the full reconcile. */
    val statisticsNeeded: Boolean = false,
    /** The metadata listing this pass judged by, for the statistics lane. */
    val listing: List<HttpSyncKvKeyMeta> = emptyList(),
    /** Bookmark keys whose queued local positions this pass published. */
    val uploadedBookmarkKeys: Set<String> = emptySet(),
    val positionErrors: List<String> = emptyList(),
    /** Books of the server's map the last full pass could not get (see [HttpSyncResult.unavailableBooks]). */
    val unavailableBooks: Set<String> = emptySet(),
)

/** Among a pass's errors: this device's own bookmark map on the server is unreadable and was left alone. */
private const val OWN_SHARD_KEPT = "bookmarks: this device's map on the server could not be read"

/** Per-book reading statistics keys; the statistics lane owns them (see [HttpSyncStatisticsLane]). */
internal fun isStatisticsKey(key: String): Boolean = key.startsWith("books/") &&
    (key.endsWith("/statistics") || key.endsWith("/manga_statistics"))

/** Per-book bookmark keys of released clients; the bookmark maps carry positions now. */
private fun isLegacyBookmarkKey(key: String): Boolean = key.startsWith("books/") && key.endsWith("/bookmark")

/**
 * Keys whose change calls for the full reconcile: the books and the AI settings, which are all it
 * reads. Statistics and per-book bookmark keys have their own exchange; letting their writes start
 * full reconciles made two devices trigger each other's full passes for as long as someone was
 * reading. Maps, reader settings, videos and the parts of a large archive never concern it: every
 * part of a long upload used to make each open app read its whole library.
 */
internal fun isReconcileKey(key: String): Boolean =
    key == AI_CHAT_SETTINGS_KEY || key.startsWith(ALL_BOOKS_PREFIX) && !isStatisticsKey(key) && !isLegacyBookmarkKey(key)

// Older clients acknowledged unknown keys without applying them. Change the local
// fingerprint once on upgrade so patches, and books stored in parts, that are already on the
// server are picked up.
private fun reconcileEtag(key: String, etag: String): String = when {
    key.contains("/updates/") && isMangaUpdateKey(key) -> "manga-v1/$etag"
    HttpSyncPayloadKeys.isSplitManifest(key) -> "parts-v1/$etag"
    else -> etag
}

private fun HttpSyncKvKeyMeta.reconcileEtag() = reconcileEtag(key, etag)

/** Tracks exact legacy-key mutations authored by one full reconcile. */
private class HttpSyncWriteTrackingTransport(
    private val delegate: HttpSyncKvTransport,
) : HttpSyncKvTransport {
    override val cacheIdentity: String? get() = delegate.cacheIdentity
    private data class Mutation(val key: String, val etag: String?)
    private val mutations = mutableListOf<Mutation>()
    private val transfers = mutableSetOf<String>()

    /** The keys sent or downloaded completely so far. */
    val transferredKeys: Set<String> get() = synchronized(mutations) { transfers.toSet() }

    override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse =
        delegate.put(key, contentType, body).also { response -> record(key, response.etag) }

    override suspend fun putIfUnchanged(
        key: String, contentType: String, body: ByteArray, expectedEtag: String?,
    ): HttpSyncKvWriteResponse =
        delegate.putIfUnchanged(key, contentType, body, expectedEtag).also { response -> record(key, response.etag) }

    override suspend fun putFile(
        key: String,
        contentType: String,
        file: File,
        onByteProgress: ((Long, Long) -> Unit)?,
    ): HttpSyncKvWriteResponse = delegate.putFile(key, contentType, file, onByteProgress).also { response ->
        record(key, response.etag)
    }

    override suspend fun putFileSlice(
        key: String,
        contentType: String,
        file: File,
        offset: Long,
        length: Long,
        onByteProgress: ((Long, Long) -> Unit)?,
    ): HttpSyncKvWriteResponse = delegate.putFileSlice(key, contentType, file, offset, length, onByteProgress).also { response ->
        record(key, response.etag)
    }

    override suspend fun get(key: String): HttpSyncKvFetched? = delegate.get(key)

    override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? =
        delegate.getBounded(key, maxBytes)

    override suspend fun downloadToFile(
        key: String,
        targetFile: File,
        onByteProgress: ((Long, Long) -> Unit)?,
    ): HttpSyncKvFileFetched? = delegate.downloadToFile(key, targetFile, onByteProgress).also { fetched ->
        if (fetched != null) synchronized(mutations) { transfers += key }
    }

    override suspend fun list(
        prefix: String?,
        since: String?,
        cursor: String?,
        limit: Int?,
    ): HttpSyncKvList = delegate.list(prefix, since, cursor, limit)

    override suspend fun delete(key: String) {
        delegate.delete(key)
        record(key, null)
    }

    override suspend fun getRange(key: String, start: Long?, length: Int): HttpSyncKvRange? =
        delegate.getRange(key, start, length)

    fun expectedLegacyEtags(after: Map<String, String>): Map<String, String> = synchronized(mutations) {
        after.toMutableMap().apply {
            for (mutation in mutations) {
                if (!isReconcileKey(mutation.key)) continue
                if (mutation.etag == null) remove(mutation.key) else this[mutation.key] = reconcileEtag(mutation.key, mutation.etag)
            }
        }
    }

    private fun record(key: String, etag: String?) = synchronized(mutations) {
        mutations += Mutation(key, etag)
        transfers += key
    }
}

/**
 * Durable logical two-map state and bookmark outbox. Bookmark storage is physically sharded by
 * installation so page turns on different devices can be uploaded independently.
 *
 * No-change is one metadata-list request. A normal page-turn pass adds one PUT containing every
 * dirty book. A changed remote shard adds one GET before the merge. Concurrent device PUTs target
 * different keys, so neither can erase the other's newer position.
 */
class HttpSyncBatchState(
    private val bookRepository: BookRepository,
    private val bookLocks: HttpSyncBookLocks = HttpSyncBookLocks(),
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
    private val installationId: String? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** The streak goal and day reset the statistics lane keeps equal on every device. */
    statisticsPreferences: StatisticsPreferencesStore? = null,
    /** This device's usage log, exchanged with every other device's alongside the statistics. */
    usageLog: moe.antimony.hoshi.features.usage.UsageLog? = null,
    /**
     * Manga listed but not downloaded. They belong to the library as much as installed books:
     * they count as present when the server's book map is compared, and are kept in the map
     * this device publishes.
     */
    private val cloudBooks: HttpSyncCloudBooks? = null,
    /**
     * Whether the selected engine keeps the catalogue (v3). The v2 engine downloads every book,
     * so under it a listed manga is missing like any other and must start a full sync.
     */
    private val cloudCatalogueActive: suspend () -> Boolean = { true },
    /** Shared by both manual engines and the small automatic exchange. */
    readerSettings: moe.antimony.hoshi.features.reader.ReaderSettingsSyncStore? = null,
    /** Both lists come from the same pass, even when no full reconcile is needed. */
    private val onLibraryListed: (String, List<HttpSyncKvKeyMeta>, List<BookEntry>, Boolean) -> Unit = { _, _, _, _ -> },
    private val accountIsCurrent: suspend (HttpSyncKvTransport) -> Boolean = { true },
) {
    internal val booksDirectory: java.io.File get() = bookRepository.booksDirectory

    /** Ends a full pass, also a failed or stopped one: the shelf shows what it did change. */
    internal suspend fun <T> showingLibraryChanges(pass: suspend () -> T): T = try {
        pass()
    } finally {
        bookRepository.announceLibraryChanges()
    }

    private val revisionStore = HttpSyncRevisionStore(json)
    private val syncMutex = Mutex()
    /** A kept own shard is read again once per process: an app update may understand it. */
    private var ownShardReadAgain = false
    private val metadataIndex = HttpSyncMetadataIndex(bookRepository.booksDirectory)
    private val statisticsLane = HttpSyncStatisticsLane(
        bookRepository, bookLocks, statisticsPreferences, usageLane = usageLog?.let { HttpSyncUsageLane(it) },
    )
    private val statisticsMutex = Mutex()
    private val readerPreferences = readerSettings?.let { HttpSyncReaderSettings(it, isCurrentTransport = accountIsCurrent) }

    internal suspend fun syncReaderSettings(
        transport: HttpSyncKvTransport,
        listing: List<HttpSyncKvKeyMeta>? = null,
    ): ReaderSettingsSyncResult = withContext(ioDispatcher) {
        try {
            readerPreferences?.sync(transport, listing) ?: ReaderSettingsSyncResult()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReaderSettingsSyncResult(errors = listOf(ReaderSettingsSyncError.Exchange))
        }
    }
    internal val shelfRecents = HttpSyncShelfRecents(bookRepository.booksDirectory)
    private val positionSync = ReadingPositionSync(bookRepository, requireCurrentAccount = ::requireCurrentAccount)

    private suspend fun requireCurrentAccount(transport: HttpSyncKvTransport) {
        check(accountIsCurrent(transport)) { "Sync account changed" }
    }
    /** One history pass at a time; never held together with [syncMutex] (see [syncMaps]). */
    private val positionMutex = Mutex()
    internal var positionSyncErrors: List<String> = emptyList()
        private set
    private val booksRoot: File get() = bookRepository.booksDirectory

    /** How current other devices' reading history is here (see [HttpSyncStatisticsLane]). */
    val statisticsStatus: StateFlow<StatisticsSyncStatus> get() = statisticsLane.status
    private val _remoteBookmarkUpdates = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val remoteBookmarkUpdates: SharedFlow<String> = _remoteBookmarkUpdates.asSharedFlow()

    init {
        // A killed process may leave the live folder parked in a hidden swap backup.
        HttpSyncPayloadCodec().recoverInterruptedReplacements(booksRoot)
    }

    suspend fun queueBookmark(bookRoot: File, title: String?, persistedSyncId: String? = null) = BookCollectionAccess.use(ioDispatcher) {
        val bookmark = bookRepository.loadBookmark(bookRoot) ?: return@use false
        val metadata = bookRepository.loadMetadata(bookRoot)
        val syncId = persistedSyncId
            ?: metadata?.let(::syncIdForMetadata)
            ?: deriveSyncId(title, bookRoot.name)
            ?: return@use false
        val key = bookmarkKey(syncId)
        val rev = revisionStore.bumpForLocalEdit(booksRoot, key)
        val body = json.encodeToString(
            HttpSyncBookmarkBlob.serializer(),
            bookmark.toBlob().copy(rev = rev),
        ).toByteArray(Charsets.UTF_8)
        synchronized(stateLock) {
            val previousPending = loadPendingLocked()
            val pending = previousPending.associateBy { it.key }.toMutableMap()
            pending[key] = PendingBookmarkWrite(
                key = key,
                mutationId = UUID.randomUUID().toString(),
            )
            savePendingLocked(pending.values.sortedBy { it.key }, previousPending)
            val state = loadStateLocked()
            saveStateLocked(
                state.copy(
                    ownedBookmarks = state.ownedBookmarks + (
                        syncId to HttpSyncBookmarkMapEntry(
                            etag = body.sha256Etag(),
                            lastModified = bookmark.toBlob().lastModified,
                            value = bookmark.toBlob().copy(rev = rev),
                        )
                    ),
                ),
                previous = state,
            )
            previousPending.isEmpty()
        }
    }

    internal fun hasPending(): Boolean = synchronized(stateLock) { loadPendingLocked().isNotEmpty() }

    /** Check the opened book against a fresh server listing, independent of the library poll. */
    internal suspend fun pullReaderBookmark(transport: HttpSyncKvTransport, bookId: String) = BookCollectionAccess.useUntilRestore(ioDispatcher) {
        val entry = bookRepository.loadBookEntry(bookId) ?: throw IllegalStateException("Reader book disappeared")
        val id = syncIdForMetadata(entry.metadata) ?: return@useUntilRestore
        // The two representations are independently published. A late or failed request on
        // either must not prevent the other from delivering a newer position to an open reader.
        supervisorScope {
            val history = async { positionSync.pullBook(transport, id, entry) { _remoteBookmarkUpdates.emit(id) } }
            val maps = async { pullReaderMap(transport, id, entry) }
            val mapResult = runCatching { maps.await() }
            history.await()
            mapResult.getOrThrow()
        }
        // Even an empty listing only verifies the account that supplied it.
        requireCurrentAccount(transport)
    }

    private suspend fun pullReaderMap(transport: HttpSyncKvTransport, id: String, entry: BookEntry) {
        val cached = synchronized(stateLock) { loadStateForAccountLocked(transport) }
        val projection = ReaderMapProjection()
        suspend fun apply(candidate: HttpSyncBookmarkMapEntry) {
            applyRemoteWinners(mapOf(id to candidate), emptyMap(), listOf(entry), projection) {
                requireCurrentAccount(transport)
            }
        }
        val shards = transport.listReaderKeys(BOOKMARKS_MAP_PREFIX.removeSuffix("/")).filter {
            it.key == BOOKMARKS_MAP_KEY || it.key.startsWith(BOOKMARKS_MAP_PREFIX)
        }
        // Before an account's first map publication the released per-book key is authoritative.
        // After migration it can be stale indefinitely, so only consult it when no maps exist.
        if (shards.isEmpty()) {
            transport.get(bookmarkKey(id))?.let { fetched ->
                val blob = runCatching {
                    json.decodeFromString(HttpSyncBookmarkBlob.serializer(), fetched.body.toString(Charsets.UTF_8))
                        .also { rfc3339ToAppleSecondsStrict(it.lastModified) }
                }.getOrNull() ?: return
                apply(HttpSyncBookmarkMapEntry(fetched.etag, blob.lastModified, blob))
            }
            return
        }
        val permits = Semaphore(4)
        val failures = coroutineScope {
            shards.map { meta -> async {
                try {
                    val candidate = permits.withPermit {
                        val previous = cached.bookmarkShards[meta.key]
                        if (previous != null && cached.bookmarkEtags[meta.key] == meta.etag &&
                            cached.unreadableShards != null
                        ) previous[id] else {
                            val fetched = transport.get(meta.key)
                            // No retry makes a damaged shard readable, so it must not hold up every
                            // open. This device's own is no exception: its place is saved here, and
                            // the poll never replaces what it could not read.
                            runCatching { decodeBookmarksMap(fetched) {}[id] }.getOrNull()
                        }
                    }
                    if (candidate != null) apply(candidate)
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error
                }
            } }.awaitAll()
        }
        failures.firstOrNull { it != null }?.let { throw it }
    }

    /** Compare later shards to the wire entry we actually applied, including its original ETag.
     * A subsequent local edit or a different winning history makes this observation obsolete.
     * Read and written only under the book lock.
     */
    private class ReaderMapProjection {
        var entry: HttpSyncBookmarkMapEntry? = null
        var revision = 0

        fun matching(current: HttpSyncBookmarkBlob): HttpSyncBookmarkMapEntry? = entry?.takeIf {
            val blob = it.value
            revision == current.rev && blob != null && compareRfc3339(blob.lastModified, current.lastModified) == 0 &&
                blob.copy(rev = revision, lastModified = current.lastModified) == current
        }
    }

    /**
     * Poll and merge both maps without calling a custom backend endpoint, then exchange the
     * position histories with the same listing.
     *
     * The history lane runs after the maps and outside [syncMutex], so it never delays the map
     * positions every build reads, a statistics listing or the start of a full reconcile
     * ([onMapsApplied] runs before it). Either order of the two lanes reaches the same winner:
     * a map entry enters a history only when it is newer than the history's winner, and a peer's
     * history head then wins or loses against it by the same timestamps.
     */
    internal suspend fun syncMaps(
        transport: HttpSyncKvTransport,
        onProgress: suspend (HttpSyncProgress) -> Unit = {},
        manual: Boolean = false,
        onMapsApplied: (HttpSyncMapChanges) -> Unit = {},
    ): HttpSyncMapChanges = BookCollectionAccess.useUntilRestore(ioDispatcher) {
        onProgress(HttpSyncProgress(messageResource = R.string.http_sync_checking_changes))
        val catalogueActive = cloudCatalogueActive()
        var listed: List<HttpSyncKvKeyMeta>? = null
        var entries: List<BookEntry>? = null
        var mapMoved = emptySet<String>()
        // A history can publish even if the map PUT fails, or include a newer turn made
        // while it was in flight. Only clear turns covered by BOTH successful lanes.
        val coveredByMap = try {
            bookRepository.readingPositions.ownHistories()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A broken journal must not prevent the map exchange.
            emptyMap()
        }
        val maps = try {
            syncMutex.withLock {
                mapsLocked(transport, onProgress, catalogueActive,
                    onListed = { listed = it }, onEntries = { entries = it }, onMoved = { mapMoved = it })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The maps failed after the listing: histories are still exchanged with it.
            listed?.let { exchangePositions(transport, it, entries, emptyMap()) }
            throw error
        }
        onMapsApplied(maps)
        transport.cacheIdentity?.let { account -> onLibraryListed(account, maps.listing, entries.orEmpty(), manual) }
        // The initial legacy pass deliberately skips map publication. Its journal
        // alone is insufficient to clear a turn, just like a failed map PUT.
        val positions = exchangePositions(transport, maps.listing, entries,
            if (maps.needsBootstrap) emptyMap() else coveredByMap)
        val uploaded = maps.uploadedBookmarkKeys + positions.published.map { bookmarkKey(it) }
        maps.copy(
            uploadedBookmarks = uploaded.size,
            uploadedBookmarkKeys = uploaded,
            downloadedBookmarks = (mapMoved + positions.moved).size,
            positionErrors = maps.positionErrors + positions.errors,
        )
    }

    /** The history lane of [syncMaps]; a local storage failure in it is reported, not thrown. */
    private suspend fun exchangePositions(
        transport: HttpSyncKvTransport,
        listing: List<HttpSyncKvKeyMeta>,
        entries: List<BookEntry>?,
        coveredByMap: Map<String, Set<String>>,
    ): ReadingPositionExchange = positionMutex.withLock {
        val positions = try {
            positionSync.exchange(transport, listing, entries ?: bookRepository.loadBookEntries(), coveredByMap)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ReadingPositionExchange(emptySet(), emptySet(), listOf("positions: ${error.message ?: error.javaClass.simpleName}"))
        }
        positionSyncErrors = positions.errors
        positions.moved.forEach { _remoteBookmarkUpdates.emit(it) }
        positions
    }

    private suspend fun mapsLocked(
        transport: HttpSyncKvTransport,
        onProgress: suspend (HttpSyncProgress) -> Unit,
        catalogueActive: Boolean,
        onListed: (List<HttpSyncKvKeyMeta>) -> Unit,
        onEntries: (List<BookEntry>) -> Unit,
        onMoved: (Set<String>) -> Unit,
    ): HttpSyncMapChanges {
        suspend fun syncShelfRecents(listing: List<HttpSyncKvKeyMeta>, entries: List<BookEntry>,
            bookmarks: Map<String, HttpSyncBookmarkMapEntry>): List<String> = try {
            shelfRecents.exchange(transport, listing, loadDeviceIdLocked(), entries, bookmarks)
            emptyList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            listOf("bookshelf activity: ${error.message}")
        }
        val before = synchronized(stateLock) { loadStateForAccountLocked(transport) }
        val localGeneration = LocalReconcileEdits.generation(booksRoot)
        // The cached metadata index fetches only changed keys on routine checks. It also
        // notices writes from per-book clients and changes to chats/settings/translations
        // without fetching unchanged bodies.
        val listing = listAllMetadata(transport)
        requireCurrentAccount(transport)
        onListed(listing.keys)
        val booksMeta = listing.keys.firstOrNull { it.key == BOOKS_MAP_KEY }
        val bookmarkMetas = listing.keys.filter {
            it.key == BOOKMARKS_MAP_KEY || it.key.startsWith(BOOKMARKS_MAP_PREFIX)
        }
        val legacyKeyEtags = listing.keys
            .filter { isReconcileKey(it.key) }
            .associate { it.key to it.reconcileEtag() }.toMutableMap()
        // Reading statistics have their own lane, decided per key against this listing, so a
        // statistics write never waits for (or starts) a full reconcile.
        suspend fun statisticsNeeded(entries: List<BookEntry>?): Boolean = try {
            statisticsLane.needsRun(transport, listing.keys, entries).also { if (!it) statisticsLane.markChecked() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            statisticsLane.markFailed(error)
            true
        }

        // Old accounts have per-book keys but no maps. Never publish local state over them:
        // do the legacy bidirectional reconciliation once and then publishMaps().
        if (booksMeta == null || bookmarkMetas.isEmpty()) {
            val localEntries = bookRepository.loadBookEntries().also(onEntries)
            return HttpSyncMapChanges(
                needsBootstrap = true,
                localGeneration = localGeneration,
                positionErrors = syncShelfRecents(listing.keys, localEntries, emptyMap()),
                observedLegacyEtags = legacyKeyEtags,
                statisticsNeeded = statisticsNeeded(localEntries),
                listing = listing.keys,
            )
        }

        val remoteBooks = if (!before.initialized || before.booksEtag != booksMeta.etag) {
            decodeBooksMap(transport.get(BOOKS_MAP_KEY))
        } else {
            before.books
        }
        val shardBodies = linkedMapOf<String, Map<String, HttpSyncBookmarkMapEntry>>()
        val ownShardKey = bookmarkMapKey(loadDeviceIdLocked())
        val acknowledgedShards = before.bookmarkEtags.filterKeys { key -> bookmarkMetas.any { it.key == key } }.toMutableMap()
        val unreadable = before.unreadableShards.orEmpty().intersect(acknowledgedShards.keys).toMutableSet()
        var ownShardKept = before.ownShardKept && ownShardKey in acknowledgedShards
        for (meta in bookmarkMetas) {
            shardBodies[meta.key] = if (!before.initialized || before.unreadableShards == null ||
                before.bookmarkEtags[meta.key] != meta.etag ||
                meta.key == ownShardKey && before.ownShardKept && !ownShardReadAgain
            ) {
                // A failed request aborts this poll, so the shard is fetched again. An
                // unreadable one, or another device's just-deleted one, is passed over (until it
                // changes), so it cannot stop every other device's positions from applying.
                val fetched = transport.get(meta.key)
                if (meta.key == ownShardKey) ownShardReadAgain = true
                try {
                    // This installation's own shard deleted on the server: its owned
                    // positions are merged below and published again.
                    unreadable.remove(meta.key)
                    val decoded = if (fetched == null && meta.key == ownShardKey) emptyMap()
                        else decodeBookmarksMap(fetched) { unreadable.add(meta.key) }
                    acknowledgedShards[meta.key] = fetched?.let { acknowledgedEtag(meta.etag, it) } ?: meta.etag
                    if (meta.key == ownShardKey) ownShardKept = false
                    decoded
                } catch (_: HttpSyncException) {
                    if (meta.key == ownShardKey) ownShardKept = true
                    unreadable.add(meta.key)
                    acknowledgedShards[meta.key] = meta.etag
                    before.bookmarkShards[meta.key].orEmpty()
                }
            } else {
                before.bookmarkShards[meta.key].orEmpty()
            }
        }
        val remoteBookmarks = mergeShards(shardBodies.values)
        val legacyFingerprint = legacyKeyEtags.toMap()
        // Older builds acknowledged statistics and per-book bookmark keys too; they are not
        // part of the comparison any more.
        val legacyChangedBeforeWrites = before.initialized &&
            before.legacyEtags.filterKeys(::isReconcileKey) != legacyFingerprint

        val pendingSnapshot = synchronized(stateLock) { loadPendingLocked() }
        onProgress(HttpSyncProgress(messageResource = R.string.http_sync_reading_local))
        val localEntries = bookRepository.loadBookEntries().also(onEntries)
        val localBookmarks = readLocalBookmarks(localEntries)
        onProgress(HttpSyncProgress(messageResource = R.string.http_sync_updating_positions))
        val downloaded = applyRemoteWinners(remoteBookmarks, localBookmarks, localEntries) {
            requireCurrentAccount(transport)
        }.also(onMoved)

        val deviceKey = bookmarkMapKey(loadDeviceIdLocked())
        val ownRemote = shardBodies[deviceKey].orEmpty()
        val ambiguous = bookRepository.readingPositions.ambiguousMapKeys(localEntries)
        val owned = (mergeBookmarkMaps(ownRemote, before.ownedBookmarks) - ambiguous).toMutableMap()
        // Recover edits made before the map hooks existed (or just before a crash). Equal
        // remote values are not copied into this device's shard; only genuinely newer local
        // events become this device's responsibility.
        for ((syncId, local) in localBookmarks) {
            val remote = remoteBookmarks[syncId]
            if ((remote == null || compareBookmarkEntries(local, remote) > 0) &&
                (owned[syncId] == null || compareBookmarkEntries(local, owned.getValue(syncId)) > 0)
            ) owned[syncId] = local
        }
        var uploadedKeys = emptySet<String>()
        var ownEtag = bookmarkMetas.firstOrNull { it.key == deviceKey }?.etag
        if (owned != ownRemote && !ownShardKept) {
            val body = json.encodeToString(
                bookmarkMapSerializer,
                owned.toSortedMap(),
            ).toByteArray(Charsets.UTF_8)
            requireCurrentAccount(transport)
            ownEtag = transport.put(deviceKey, JSON_CONTENT_TYPE, body).etag
            uploadedKeys = uploadedKeys + pendingSnapshot.map { it.key }
            shardBodies[deviceKey] = owned
            unreadable.remove(deviceKey)
        }
        requireCurrentAccount(transport)
        // Remove only mutations captured by this pass. A page turn queued while the PUT was
        // in flight remains durable for the next five-second pass.
        val completed = pendingSnapshot.associate { it.key to it.mutationId }
        synchronized(stateLock) {
            val pending = loadPendingLocked()
            savePendingLocked(pending.filterNot { completed[it.key] == it.mutationId }, pending)
            val latest = loadStateForAccountLocked(transport)
            saveStateLocked(
                CachedMapState(
                    account = transport.cacheIdentity,
                    booksEtag = booksMeta.etag,
                    books = remoteBooks,
                    bookmarkEtags = acknowledgedShards.apply {
                        if (ownEtag != null) this[deviceKey] = ownEtag
                    },
                    bookmarkShards = shardBodies,
                    unreadableShards = unreadable,
                    ownShardKept = ownShardKept,
                    ownedBookmarks = mergeBookmarkMaps(owned, latest.ownedBookmarks) - ambiguous,
                    // Do not acknowledge a changed legacy snapshot until the full reconcile
                    // succeeds; a crash between preflight and reconcile must retry it.
                    legacyEtags = if (legacyChangedBeforeWrites) {
                        before.legacyEtags
                    } else {
                        legacyKeyEtags
                    },
                    initialized = before.initialized,
                    reconciledLocalGeneration = before.reconciledLocalGeneration,
                    unavailableBooks = before.unavailableBooks,
                ),
                previous = latest,
            )
        }

        val syncedBooks = syncedBooks(localEntries, remoteBooks)
        val localBookIds = syncedBooks.keys
        val cachedLocalHashes = readCachedLocalBookHashes(syncedBooks)
        // A cloud manga still in the map counts as present; its archive changing is noticed
        // by the next full sync, which reads its manifest.
        // Neither can a book whose archive is not there yet be fetched by another full sync.
        val unavailable = before.unavailableBooks.intersect(remoteBooks.keys) - localBookIds
        val knownBookIds = localBookIds + cloudBookHashes(localBookIds, remoteBooks, catalogueActive).keys + unavailable
        val localBookMismatch = knownBookIds != remoteBooks.keys ||
            (localBookIds - cachedLocalHashes.keys).any { !HttpSyncActiveBooks.contains(it) } ||
            hasPendingPayload(syncedBooks) ||
            cachedLocalHashes.any { (id, sha) ->
                !HttpSyncActiveBooks.contains(id) && remoteBooks[id] != sha
            }
        return HttpSyncMapChanges(
            positionErrors = syncShelfRecents(listing.keys, localEntries, remoteBookmarks) +
                listOfNotNull(OWN_SHARD_KEPT.takeIf { ownShardKept }),
            needsBootstrap = !before.initialized,
            booksChanged = localBookMismatch,
            otherChanged = legacyChangedBeforeWrites || before.reconciledLocalGeneration != localGeneration,
            localGeneration = localGeneration,
            uploadedBookmarks = uploadedKeys.size,
            downloadedBookmarks = downloaded.size,
            observedLegacyEtags = legacyKeyEtags,
            statisticsNeeded = statisticsNeeded(localEntries),
            listing = listing.keys,
            uploadedBookmarkKeys = uploadedKeys,
            unavailableBooks = unavailable,
        )
    }

    /**
     * One pass of the statistics lane on [listing] (normally the listing [syncMaps] just took).
     * Runs outside the map mutex, so a long first exchange never holds up page-turn uploads or a
     * reader opening; passes queue behind each other. [flush] sends local days at once.
     */
    internal suspend fun runStatistics(
        transport: HttpSyncKvTransport,
        listing: List<HttpSyncKvKeyMeta>,
        flush: Boolean = false,
        retryFailed: Boolean = false,
        onProgress: suspend (HttpSyncProgress) -> Unit = {},
    ): StatisticsLaneResult = BookCollectionAccess.useUntilRestore(ioDispatcher) {
        statisticsMutex.withLock {
            try {
                statisticsLane.run(transport, listing, flush, retryFailed, onProgress)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                statisticsLane.markFailed(error)
                StatisticsLaneResult(errors = listOf("statistics: ${error.message ?: error.javaClass.simpleName}"))
            }
        }
    }

    /**
     * Lists the server and runs the statistics lane: leaving a reader, opening Statistics, the
     * background flush ([flush]), or a poll whose bookmark maps failed (only when it has work).
     */
    internal suspend fun syncStatisticsNow(
        transport: HttpSyncKvTransport,
        flush: Boolean = true,
        retryFailed: Boolean = false,
        onlyIfNeeded: Boolean = false,
    ): StatisticsLaneResult {
        val listing = try {
            withContext(ioDispatcher) { syncMutex.withLock { listAllMetadata(transport).keys } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            statisticsLane.markFailed(error)
            throw error
        }
        if (onlyIfNeeded && !withContext(ioDispatcher) { statisticsLane.needsRun(transport, listing) }) {
            statisticsLane.markChecked()
            return StatisticsLaneResult.NONE
        }
        return runStatistics(transport, listing, flush, retryFailed)
    }

    /** Whether page turns are queued for this installation's bookmark shard. */
    internal suspend fun hasPendingBookmarks(): Boolean = withContext(ioDispatcher) {
        hasPending() || bookRepository.readingPositions.ownHistories().values.any { it.isNotEmpty() }
    }

    /** Called from the main thread on every save: the pending file is read on [ioDispatcher]. */
    internal suspend fun pendingBookmarkGeneration(): String? = withContext(ioDispatcher) {
        val maps = synchronized(stateLock) { loadPendingLocked().map { it.mutationId } }
        val events = bookRepository.readingPositions.ownHistories().values.flatten().sorted()
        (maps + events).takeIf { it.isNotEmpty() }?.joinToString("|")
    }

    /** Every installed book's reading position, to count the books a sync actually moved. */
    internal suspend fun bookmarkPositions(): Map<String, Triple<Int, Double, Int>> = withContext(ioDispatcher) {
        buildMap {
            for (entry in bookRepository.loadBookEntries()) {
                val syncId = syncIdForMetadata(entry.metadata) ?: continue
                val bookmark = bookRepository.loadBookmark(entry.root) ?: continue
                put(syncId, Triple(bookmark.chapterIndex, bookmark.progress, bookmark.characterCount))
            }
        }
    }

    /** Publish maps only after the one-time/full book reconcile has succeeded. */
    internal suspend fun publishMaps(
        transport: HttpSyncKvTransport,
        acknowledgedLegacyEtags: Map<String, String> = emptyMap(),
        reconciledLocalGeneration: String? = null,
        /** [HttpSyncResult.unavailableBooks] of that reconcile. */
        unavailableBooks: Set<String> = emptySet(),
    ): HttpSyncMapChanges = BookCollectionAccess.use(ioDispatcher) {
        val generation = reconciledLocalGeneration ?: LocalReconcileEdits.generation(booksRoot)
        val catalogueActive = cloudCatalogueActive()
        syncMutex.withLock {
            val before = synchronized(stateLock) { loadStateForAccountLocked(transport) }
            val pendingSnapshot = synchronized(stateLock) { loadPendingLocked() }
            val localEntries = bookRepository.loadBookEntries()
            // The preflight fetched every shard before the reconcile imported remote-only books,
            // so it could not place their positions yet. Apply the newest known position to the
            // books that exist now; otherwise a fresh install's first "Sync now" leaves each
            // imported book at the older legacy-key position until the next map pass.
            val applied = applyRemoteWinners(
                mergeShards(before.bookmarkShards.values),
                readLocalBookmarks(localEntries),
                localEntries,
            ) { requireCurrentAccount(transport) }.size
            val localBookmarks = readLocalBookmarks(localEntries)
            val ambiguous = bookRepository.readingPositions.ambiguousMapKeys(localEntries)
            val owned = mergeBookmarkMaps(before.ownedBookmarks, localBookmarks) - ambiguous
            // A successful full reconcile has materialized a SHA sidecar for every live payload.
            // Use exactly that set so a deleted book does not remain in the server map forever.
            val syncedBooks = syncedBooks(localEntries, before.books)
            val books = readCachedLocalBookHashes(syncedBooks).toMutableMap().apply {
                // A concurrently changed open payload was deliberately deferred. Preserve the
                // server's new hash instead of publishing this reader's old local baseline.
                for ((id, remoteSha) in before.books) {
                    if (HttpSyncActiveBooks.contains(id) && id in this) this[id] = remoteSha
                }
                for ((id, sha) in cloudBookHashes(syncedBooks.keys, before.books, catalogueActive)) putIfAbsent(id, sha)
                // Not installed only because this device could not get the archive. Dropping such a
                // book from the map would tell the device that has it that it is gone.
                for (id in unavailableBooks) before.books[id]?.let { putIfAbsent(id, it) }
            }

            requireCurrentAccount(transport)
            val booksResponse = transport.put(
                BOOKS_MAP_KEY,
                JSON_CONTENT_TYPE,
                json.encodeToString(bookMapSerializer, books.toSortedMap()).toByteArray(Charsets.UTF_8),
            )
            val deviceKey = bookmarkMapKey(synchronized(stateLock) { loadDeviceIdLocked() })
            requireCurrentAccount(transport)
            val published = if (before.ownShardKept) null else transport.put(
                deviceKey,
                JSON_CONTENT_TYPE,
                json.encodeToString(bookmarkMapSerializer, owned.toSortedMap())
                    .toByteArray(Charsets.UTF_8),
            )
            requireCurrentAccount(transport)
            synchronized(stateLock) {
                val latest = loadStateForAccountLocked(transport)
                saveStateLocked(
                    CachedMapState(
                        account = transport.cacheIdentity,
                        booksEtag = booksResponse.etag,
                        books = books,
                        bookmarkEtags = if (published == null) before.bookmarkEtags
                            else before.bookmarkEtags + (deviceKey to published.etag),
                        bookmarkShards = if (published == null) before.bookmarkShards
                            else before.bookmarkShards + (deviceKey to owned),
                        unreadableShards = if (published == null) before.unreadableShards
                            else before.unreadableShards.orEmpty() - deviceKey,
                        ownShardKept = before.ownShardKept,
                        ownedBookmarks = mergeBookmarkMaps(owned, latest.ownedBookmarks) - ambiguous,
                        // A write arriving after preflight was not reconciled. Acknowledge only
                        // that exact snapshot so the next five-second list notices the new ETag.
                        legacyEtags = acknowledgedLegacyEtags,
                        reconciledLocalGeneration = generation,
                        initialized = true,
                        unavailableBooks = unavailableBooks,
                    ),
                    previous = latest,
                )
                // Preserve a page turn queued while either PUT was in flight.
                val completed = pendingSnapshot.associate { it.key to it.mutationId }
                val pending = loadPendingLocked()
                savePendingLocked(pending.filterNot { completed[it.key] == it.mutationId }, pending)
            }
            HttpSyncMapChanges(uploadedBookmarks = localBookmarks.size, downloadedBookmarks = applied)
        }
    }

    /**
     * Gives books a full sync just installed the newest position the maps already hold.
     * [publishMaps] applies it too, but only after the whole pass. A downloaded cloud manga
     * shows on the shelf before that, and opening it at the first page would publish that page.
     */
    internal suspend fun applyKnownBookmarks(roots: Collection<File>): Int = BookCollectionAccess.use(ioDispatcher) {
        if (roots.isEmpty()) return@use 0
        syncMutex.withLock {
            val state = synchronized(stateLock) { loadStateLocked() }
            val wanted = roots.mapTo(mutableSetOf()) { it.canonicalPath }
            val entries = bookRepository.loadBookEntries().filter { it.root.canonicalPath in wanted }
            applyRemoteWinners(mergeShards(state.bookmarkShards.values), readLocalBookmarks(entries), entries).size
        }
    }

    /** Snapshot after reconcile; a changed ETag requires one stabilizing pass before ack. */
    internal suspend fun observeLegacyEtags(transport: HttpSyncKvTransport): Map<String, String> = withContext(ioDispatcher) {
        syncMutex.withLock {
            listAllMetadata(transport).keys
                .filter { isReconcileKey(it.key) }
                .associate { it.key to it.reconcileEtag() }
        }
    }

    private suspend fun applyRemoteWinners(
        remote: Map<String, HttpSyncBookmarkMapEntry>,
        local: Map<String, HttpSyncBookmarkMapEntry>,
        localEntries: List<BookEntry>,
        readerProjection: ReaderMapProjection? = null,
        beforeWrite: suspend () -> Unit = {},
    ): Set<String> {
        val roots = localEntries.mapNotNull { entry ->
            syncIdForMetadata(entry.metadata)?.let { it to entry.root }
        }.toMap()
        val applied = mutableSetOf<String>()
        for ((syncId, remoteEntry) in remote) {
            val localEntry = local[syncId]
            if (localEntry != null && compareBookmarkEntries(remoteEntry, localEntry) <= 0) continue
            val blob = remoteEntry.value ?: continue
            val root = roots[syncId] ?: continue
            // A shard entry with an unparseable stamp is skipped, as on iOS; it must not abort
            // the whole pass (and it cannot be "newer" than anything real).
            val appliedStamp = runCatching { rfc3339ToAppleSecondsStrict(blob.lastModified) }.getOrNull() ?: continue
            val moved = bookLocks.withBookLock(root) {
                // Re-read under the lock: a page turn may have landed after readLocalBookmarks().
                val current = bookRepository.loadBookmark(root)
                val currentRevision = revisionStore.current(booksRoot, bookmarkKey(syncId)).localRev
                if (current != null) {
                    val currentBlob = current.toBlob().copy(
                        rev = currentRevision,
                    )
                    val currentBody = json.encodeToString(
                        HttpSyncBookmarkBlob.serializer(),
                        currentBlob,
                    ).toByteArray(Charsets.UTF_8)
                    val currentEntry = HttpSyncBookmarkMapEntry(
                        etag = currentBody.sha256Etag(),
                        lastModified = currentBlob.lastModified,
                        value = currentBlob,
                    )
                    if (compareBookmarkEntries(remoteEntry, readerProjection?.matching(currentBlob) ?: currentEntry) <= 0) {
                        return@withBookLock false
                    }
                }
                bookRepository.readingPositions.saveLegacy(
                    root,
                    Bookmark(
                        chapterIndex = blob.chapterIndex,
                        progress = blob.progress,
                        characterCount = blob.characterCount,
                        lastModified = appliedStamp,
                    ),
                    beforeWrite,
                )
                revisionStore.noteRemote(booksRoot, bookmarkKey(syncId), blob.rev, appliedLocally = true)
                var revision = maxOf(currentRevision, blob.rev ?: 0)
                if (current != null && currentRevision == (blob.rev ?: 0) &&
                    compareRfc3339(current.toBlob().lastModified, blob.lastModified) == 0 &&
                    (current.chapterIndex != blob.chapterIndex || current.progress != blob.progress || current.characterCount != blob.characterCount)) {
                    // A map ETag can select this position at an identical timestamp/revision.
                    // Its per-book JSON has a different hash: carry that resolved ordering
                    // forward as a compatibility revision, without authoring navigation/time.
                    revision = revisionStore.bumpForLocalEdit(booksRoot, bookmarkKey(syncId))
                }
                readerProjection?.entry = remoteEntry
                readerProjection?.revision = revision
                // A newer stamp for the very same place only converges the stamps: the reader
                // stays where it is and nothing was "downloaded".
                current == null || current.chapterIndex != blob.chapterIndex ||
                    current.progress != blob.progress || current.characterCount != blob.characterCount
            }
            if (moved) {
                applied += syncId
                _remoteBookmarkUpdates.emit(syncId)
            }
        }
        return applied
    }

    private suspend fun readLocalBookmarks(
        entries: List<BookEntry>,
    ): Map<String, HttpSyncBookmarkMapEntry> {
        val result = linkedMapOf<String, HttpSyncBookmarkMapEntry>()
        for (entry in entries) {
            val syncId = syncIdForMetadata(entry.metadata) ?: continue
            val bookmark = bookRepository.readingPositions.bookmarkForMap(syncId, entry.root) ?: continue
            val key = bookmarkKey(syncId)
            val rev = revisionStore.current(booksRoot, key).localRev
            val blob = bookmark.toBlob().copy(rev = rev)
            val body = json.encodeToString(HttpSyncBookmarkBlob.serializer(), blob)
                .toByteArray(Charsets.UTF_8)
            result[syncId] = HttpSyncBookmarkMapEntry(
                etag = body.sha256Etag(),
                lastModified = blob.lastModified,
                value = blob,
            )
        }
        return result
    }

    private fun readCachedLocalBookHashes(books: Map<String, File>): Map<String, String> {
        val hashes = linkedMapOf<String, String>()
        for ((syncId, root) in books) {
            val raw = runCatching {
                root.resolve(PAYLOAD_SHA_CACHE_FILENAME).readText().trim()
            }.getOrNull()
            if (raw != null && SHA256_ETAG.matches(raw)) hashes[syncId] = raw
        }
        return hashes
    }

    /**
     * The cloud manga not installed here that the server's map still lists, with the map's own
     * values. A device that only lists a book never adds it to the map or changes its value:
     * a catalogue entry left behind (a book deleted elsewhere, a rollback to the v2 engine,
     * which keeps no catalogue) must not put the book back, or devices would trade the map
     * every poll.
     */
    private fun cloudBookHashes(
        localIds: Set<String>,
        remoteBooks: Map<String, String>,
        catalogueActive: Boolean,
    ): Map<String, String> {
        if (!catalogueActive) return emptyMap()
        val records = cloudBooks?.records() ?: return emptyMap()
        return records.filter { it.syncId !in localIds }
            .mapNotNull { record -> remoteBooks[record.syncId]?.let { record.syncId to it } }
            .toMap()
    }

    private fun hasPendingPayload(books: Map<String, File>): Boolean {
        val codec = HttpSyncPayloadCodec()
        return books.any { (syncId, root) ->
            !HttpSyncActiveBooks.contains(syncId) && (codec.hasPayloadContentDirty(root) || codec.hasPendingVerification(root))
        }
    }

    private fun mergeBookmarkMaps(
        remote: Map<String, HttpSyncBookmarkMapEntry>,
        local: Map<String, HttpSyncBookmarkMapEntry>,
    ): Map<String, HttpSyncBookmarkMapEntry> = remote.toMutableMap().apply {
        for ((syncId, localEntry) in local) {
            val remoteEntry = this[syncId]
            if (remoteEntry == null || compareBookmarkEntries(localEntry, remoteEntry) > 0) {
                this[syncId] = localEntry
            }
        }
    }

    private fun mergeShards(
        shards: Collection<Map<String, HttpSyncBookmarkMapEntry>>,
    ): Map<String, HttpSyncBookmarkMapEntry> {
        var merged: Map<String, HttpSyncBookmarkMapEntry> = emptyMap()
        for (shard in shards) merged = mergeBookmarkMaps(merged, shard)
        return merged
    }

    private fun loadDeviceIdLocked(): String {
        installationId?.let { if (DEVICE_ID.matches(it)) return it.lowercase() }
        val file = booksRoot.resolve(DEVICE_ID_FILE_NAME)
        val existing = runCatching { file.readText().trim() }.getOrNull()
        if (existing != null && DEVICE_ID.matches(existing)) return existing
        val created = UUID.randomUUID().toString().lowercase()
        booksRoot.mkdirs()
        writeSidecarAtomically(file, created)
        return created
    }

    private suspend fun listAllMetadata(transport: HttpSyncKvTransport): HttpSyncKvList {
        return HttpSyncKvList(keys = metadataIndex.list(transport) { requireCurrentAccount(transport) })
    }

    private fun decodeBooksMap(fetched: HttpSyncKvFetched?): Map<String, String> {
        val body = fetched?.body ?: throw HttpSyncException("The server's book map disappeared during sync.")
        return runCatching {
            json.decodeFromString(bookMapSerializer, body.toString(Charsets.UTF_8))
        }.getOrElse { throw HttpSyncException("The server's book map is malformed (${it.message}).") }
    }

    private fun decodeBookmarksMap(
        fetched: HttpSyncKvFetched?,
        onMalformedEntry: (String) -> Unit,
    ): Map<String, HttpSyncBookmarkMapEntry> {
        val body = fetched?.body ?: throw HttpSyncException("The server's bookmark map disappeared during sync.")
        return runCatching {
            json.decodeFromString(bookmarkMapSerializer, body.toString(Charsets.UTF_8))
                .filter { (id, entry) ->
                    val valid = entry.value == null || runCatching {
                        rfc3339ToAppleSecondsStrict(entry.lastModified)
                        rfc3339ToAppleSecondsStrict(entry.value.lastModified)
                    }.isSuccess
                    if (!valid) onMalformedEntry(id)
                    valid
                }
        }.getOrElse { throw HttpSyncException("The server's bookmark map is malformed (${it.message}).") }
    }

    private fun loadStateForAccountLocked(transport: HttpSyncKvTransport): CachedMapState {
        val account = transport.cacheIdentity
        val state = loadStateLocked()
        if (state.account == account) return state
        // Older builds already persisted their account in the listing index. Keep their
        // completed bootstrap, but read the actual map bodies once to establish this cache.
        if (state.account == null && state.initialized && account == metadataIndex.restoredAccount()) {
            return CachedMapState(account = account, initialized = true, legacyEtags = state.legacyEtags,
                reconciledLocalGeneration = state.reconciledLocalGeneration)
        }
        return CachedMapState(account = account)
    }

    private fun loadStateLocked(): CachedMapState {
        val file = booksRoot.resolve(CACHE_FILE_NAME)
        if (!file.isFile) return CachedMapState()
        return runCatching { json.decodeFromString(CachedMapState.serializer(), file.readText()) }
            .getOrDefault(CachedMapState())
    }

    private fun saveStateLocked(state: CachedMapState, previous: CachedMapState) {
        if (state == previous) return
        booksRoot.mkdirs()
        writeSidecarAtomically(
            booksRoot.resolve(CACHE_FILE_NAME),
            json.encodeToString(CachedMapState.serializer(), state),
        )
    }

    private fun loadPendingLocked(): List<PendingBookmarkWrite> {
        val file = booksRoot.resolve(PENDING_FILE_NAME)
        if (!file.isFile) return emptyList()
        return runCatching { json.decodeFromString(pendingSerializer, file.readText()) }
            .getOrDefault(emptyList())
    }

    private fun savePendingLocked(pending: List<PendingBookmarkWrite>, previous: List<PendingBookmarkWrite>) {
        if (pending == previous) return
        booksRoot.mkdirs()
        writeSidecarAtomically(
            booksRoot.resolve(PENDING_FILE_NAME),
            json.encodeToString(pendingSerializer, pending),
        )
    }

    private companion object {
        const val CACHE_FILE_NAME = ".http_sync_exchange_cache.json"
        const val PENDING_FILE_NAME = ".http_sync_pending_bookmarks.json"
        const val DEVICE_ID_FILE_NAME = ".http_sync_device_id"
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        val SHA256_ETAG = Regex("^sha256:[0-9a-f]{64}$")
        val DEVICE_ID = Regex("^[0-9a-f-]{36}$")
        val stateLock = Any()
        val pendingSerializer = ListSerializer(PendingBookmarkWrite.serializer())
        val bookMapSerializer = MapSerializer(String.serializer(), String.serializer())
        val bookmarkMapSerializer = MapSerializer(
            String.serializer(),
            HttpSyncBookmarkMapEntry.serializer(),
        )
    }
}

/** Makes the manual button use the same O(1) map preflight as the reader hot path. */
class HttpSyncFastSync(
    private val state: HttpSyncBatchState,
    private val fullCycleRunner: HttpSyncFullCycleRunner,
    /** Production builds the real client; integration tests point it at a local server. */
    private val transportFactory: (HttpSyncSettings) -> HttpSyncKvTransport = { settings ->
        HttpSyncKvClient(settings.baseUrl, settings.bearerToken)
    },
) {
    suspend fun syncNow(
        settings: HttpSyncSettings,
        onProgress: suspend (HttpSyncProgress) -> Unit = {},
        /** Runs the full reconcile even when the maps show no change (a tapped cloud manga). */
        forceFullSync: Boolean = false,
        fullSync: suspend (HttpSyncSettings, HttpSyncKvTransport, suspend (HttpSyncProgress) -> Unit) -> HttpSyncResult,
    ): HttpSyncResult {
        val client = HttpSyncWriteTrackingTransport(transportFactory(settings))
        // "N bookmarks down" means N books whose reading position this sync moved, however many
        // passes touched them (the map preflight, the reconcile, the map publication).
        val positionsBefore = state.bookmarkPositions()
        val maps = state.syncMaps(client, onProgress, manual = true)
        var uploadedKeys = maps.uploadedBookmarkKeys
        var bookmarkErrors = maps.positionErrors
        val preferences = state.syncReaderSettings(client, maps.listing)
        // A tap sends this device's reading at once and takes every other device's, before and
        // independently of any book transfer.
        onProgress(HttpSyncProgress(messageResource = R.string.http_sync_reading_history))
        val statistics = state.runStatistics(client, maps.listing, flush = true, retryFailed = true, onProgress = onProgress)
        val result = if (!forceFullSync && !maps.needsBootstrap && !maps.booksChanged && !maps.otherChanged) {
            // Nothing left to download, so any remaining partial archive has no retry coming.
            HttpSyncDownloadSpool.pruneAfterSync(state.booksDirectory)
            emptyResult(maps)
        } else {
            onProgress(HttpSyncProgress(messageResource = R.string.http_sync_waiting_for_sync))
            // An existing flight may have snapshotted the server before this tap. Wait for it,
            // then validate fresh state ourselves; joining an old result is not proof of sync.
            fullCycleRunner.run(onProgress, requireOwnPass = true) { report ->
                state.showingLibraryChanges {
                    val work = state.syncMaps(client, report)
                    uploadedKeys = uploadedKeys + work.uploadedBookmarkKeys
                    bookmarkErrors = bookmarkErrors + work.positionErrors
                    if (!forceFullSync && !work.needsBootstrap && !work.booksChanged && !work.otherChanged) {
                        return@showingLibraryChanges emptyResult(work)
                    }
                    val reconciled = fullSync(work.reconcileSettings(settings), client, report)
                    if (reconciled.errors.isEmpty()) {
                        report(HttpSyncProgress(messageResource = R.string.http_sync_finishing_maps))
                        val after = state.observeLegacyEtags(client)
                        val expected = client.expectedLegacyEtags(work.observedLegacyEtags)
                        if (after == expected) {
                            state.publishMaps(client, expected, work.localGeneration, reconciled.unavailableBooks)
                        }
                    }
                    reconciled
                }
            }
        }
        val positionsAfter = state.bookmarkPositions()
        return result.copy(
            uploadedBookmarks = uploadedKeys.size,
            downloadedBookmarks = positionsAfter.count { (syncId, position) -> positionsBefore[syncId] != position },
            uploadedStatistics = result.uploadedStatistics + statistics.uploadedBooks,
            downloadedStatistics = result.downloadedStatistics + statistics.downloadedBooks,
            uploadedReaderSettings = result.uploadedReaderSettings || preferences.uploaded,
            downloadedReaderSettings = result.downloadedReaderSettings || preferences.downloaded,
            errors = (bookmarkErrors + statistics.errors + result.errors).distinct(),
            localizedErrors = if (OWN_SHARD_KEPT !in bookmarkErrors) result.localizedErrors else result.localizedErrors +
                (OWN_SHARD_KEPT to HttpSyncLocalizedError(null, R.string.http_sync_own_bookmarks_unreadable)),
            readerSettingsErrors = (result.readerSettingsErrors + preferences.errors).distinct(),
        )
    }

    private fun emptyResult(maps: HttpSyncMapChanges) = HttpSyncResult(
        uploadedBookmarks = 0,
        uploadedChatEntries = 0,
        uploadedMetadata = 0,
        downloadedBookmarks = 0,
        downloadedChatEntries = 0,
        errors = emptyList(),
        unavailableBooks = maps.unavailableBooks,
    )
}

/**
 * The settings a full reconcile runs with: a deferred payload can predate the old engine's
 * incremental cursor, and only an account's bootstrap still exchanges per-book bookmark keys.
 */
internal fun HttpSyncMapChanges.reconcileSettings(settings: HttpSyncSettings): HttpSyncSettings = settings.copy(
    lastSyncedAt = if (needsBootstrap || booksChanged) null else settings.lastSyncedAt,
    exchangeLegacyBookmarks = needsBootstrap,
)

/** Polls every five seconds; the durable outbox coalesces all intervening page turns. */
class HttpSyncBookmarkScheduler(
    private val state: HttpSyncBatchState,
    private val currentSettings: suspend () -> HttpSyncSettings?,
    private val syncBooksNow: suspend (HttpSyncSettings, HttpSyncKvTransport, suspend (HttpSyncProgress) -> Unit) -> HttpSyncResult,
    private val fullCycleRunner: HttpSyncFullCycleRunner,
    private val scope: CoroutineScope,
    private val transportFactory: (HttpSyncSettings) -> HttpSyncKvTransport = { settings ->
        HttpSyncKvClient(settings.baseUrl, settings.bearerToken)
    },
    initiallyForeground: Boolean = true,
    private val scheduleBackgroundFlush: () -> Unit = {},
    private val fullRetry: FullSyncRetry = FullSyncRetry(),
    /** Shares each pass's listing with lanes outside this package, so they need no request of their own. */
    private val onListing: (account: String?, List<HttpSyncKvKeyMeta>) -> Unit = { _, _ -> },
) {
    private val jobLock = Any()
    private var pollingJob: Job? = null
    private var mapFlight: Deferred<MapPass>? = null
    private var backgroundFullJob: Job? = null
    private var statisticsFlight: Job? = null
    private var readerSettingsFlight: Job? = null
    private var readerSettingsEditJob: Job? = null
    private var fullRetryDeferredForReader = false
    /** What a full pass has to do. */
    private data class FullWork(val localGeneration: String, val booksChanged: Boolean, val remoteEtags: Map<String, String>)

    /**
     * Whether any of the app's screens is started. The five-second poll pauses in the background
     * (a playing podcast keeps the process alive, not the need to poll); returning to the app
     * polls at once, so another device's reading shows as soon as the app is looked at.
     */
    private val foreground = MutableStateFlow(initiallyForeground)

    fun setForeground(visible: Boolean) {
        if (foreground.value == visible) return
        foreground.value = visible
        // Arriving: pull now. Leaving: send what is queued (page turns, reading time) now.
        refreshNow()
        if (!visible) refreshStatistics()
    }

    suspend fun onBookmarkChanged(bookRoot: File, title: String?, persistedSyncId: String? = null) {
        // Without a server nothing is queued or sent. Once sync is set up, its first map pass
        // publishes every local position newer than the server's, and each history's unsent
        // events; nothing waits in this queue for that.
        if (!mayBeConfigured()) return
        val shouldSchedule = try {
            state.queueBookmark(bookRoot, title, persistedSyncId)
        } catch (_: java.io.IOException) {
            // The reader already committed the event. Recovery reads that journal directly
            // even when writing the separate map queue failed (e.g. a full disk).
            true
        }
        if (shouldSchedule) scheduleBackgroundFlush()
        start()
        // While the app is visible the five-second poll sends every queued page turn in one pass.
        // The poll waits while the app is not visible; a position saved just after leaving it
        // (a debounced page turn, audio still playing) goes up now instead of at the next visit.
        if (!foreground.value) publishQueuedPositions()
    }

    /**
     * Publishes queued positions while no screen is visible: a pass already running may have
     * taken its snapshot before this page turn, so a second pass follows when one is left. No
     * full reconcile starts from here; the process may be frozen at any moment.
     */
    private fun publishQueuedPositions() {
        scope.launch {
            runMaps(allowFullReconcile = false)
            if (pendingGeneration().getOrNull() != null) runMaps(allowFullReconcile = false)
        }
    }

    /** An unreadable setting is treated as set up: queueing a page turn is never lost work. */
    private suspend fun mayBeConfigured(): Boolean = try {
        currentSettings()?.isConfigured == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        true
    }

    /** What is queued for this installation's keys; a failure to read it must not end the app. */
    private suspend fun pendingGeneration(): Result<String?> = try {
        Result.success(state.pendingBookmarkGeneration())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    fun start() = synchronized(jobLock) {
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch {
            // Started by a background job, the process does not poll (nor start a full
            // reconcile it could be frozen in) until a screen is shown.
            foreground.first { it }
            if (mayBeConfigured() && pendingGeneration().getOrNull() != null) scheduleBackgroundFlush()
            runMaps()
            while (isActive) {
                delay(BOOKMARK_SYNC_INTERVAL_MS)
                foreground.first { it }
                runMaps()
            }
        }
    }

    /** Persisted local edits are coalesced; an offline failure is retried by normal polling. */
    fun onReaderSettingsChanged() = synchronized(jobLock) {
        readerSettingsEditJob?.cancel()
        readerSettingsEditJob = scope.launch {
            delay(1_000)
            refreshNow()
        }
    }

    fun refreshNow() {
        scope.launch { runMaps() }
    }

    /** A reader just released a book: retry its deferred static mutation immediately. */
    fun refreshAfterReaderClosed() {
        synchronized(jobLock) {
            if (fullRetryDeferredForReader) resetFullRetryLocked()
        }
        refreshNow()
    }

    /** Audio and other nonblocking consumers may stop waiting while the actual request continues. */
    suspend fun refreshBeforeOpen(bookId: String, timeoutMillis: Long = REFRESH_BEFORE_OPEN_TIMEOUT_MS): Boolean {
        val pull = readerBookmarkPull(bookId)
        return withTimeoutOrNull(timeoutMillis) { pull.await() } ?: false
    }

    /** Each open checks a fresh listing. A previous route's late pull may still be running. */
    internal fun readerBookmarkPull(bookId: String): Deferred<Boolean> = scope.async {
        try {
            val settings = currentSettings()
            if (settings != null && settings.isConfigured) state.pullReaderBookmark(transportFactory(settings), bookId)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    fun flushNow() = refreshNow()

    /** One map pass: whether sync was set up, and the queue it started from. */
    private class MapPass(val configured: Boolean, val generation: String?)

    private fun flight(allowFullReconcile: Boolean): Deferred<MapPass> = synchronized(jobLock) {
        mapFlight?.takeIf { it.isActive } ?: scope.async { runMapsOnce(allowFullReconcile) }.also { mapFlight = it }
    }

    private suspend fun runMaps(allowFullReconcile: Boolean = true) {
        repeat(8) {
            val pass = flight(allowFullReconcile).await()
            // Sync is off: no queue is read and no pass follows until it is set up again.
            if (!pass.configured) return
            // An unreadable queue waits for the next poll like a failed generation.
            val pending = pendingGeneration().getOrElse { return }
            // A failed generation waits for the normal retry; a NEW generation queued after
            // this flight's snapshot gets another pass now, including on foreground close.
            if (pending == null || pending == pass.generation) return
        }
    }

    /**
     * Exchanges reading statistics with every other device. [flush] sends local days at once
     * (leaving a reader, opening Statistics); without it local days follow their batching
     * cadence (the reader's periodic push). Null when sync is not set up.
     */
    suspend fun syncStatisticsNow(flush: Boolean = true): StatisticsLaneResult? {
        val settings = currentSettings() ?: return null
        if (!settings.isConfigured) return null
        return state.syncStatisticsNow(transportFactory(settings), flush = flush)
    }

    /** Periodic recovery after a process death. With no unsent position it makes no requests. */
    internal suspend fun recoverPendingBookmarks(): Boolean {
        val settings = currentSettings() ?: return true
        if (!settings.isConfigured || !state.hasPendingBookmarks()) return true
        state.syncMaps(transportFactory(settings))
        return !state.hasPendingBookmarks()
    }

    /**
     * What the background flush worker does: publishes queued page turns and sends this
     * device's reading time. Null when sync is not set up.
     */
    suspend fun flushInBackground(): StatisticsLaneResult? {
        val settings = currentSettings() ?: return null
        if (!settings.isConfigured) return null
        val client = transportFactory(settings)
        // Positions failing to go up must not keep the reading time from going up.
        val bookmarks = runCatching { if (state.hasPendingBookmarks()) state.syncMaps(client) }.exceptionOrNull()
        if (bookmarks is CancellationException) throw bookmarks
        // This device's own writes are retried at once: the in-app flush may have just failed.
        val statistics = state.syncStatisticsNow(client, flush = true, retryFailed = true)
        return if (bookmarks != null || state.hasPendingBookmarks()) {
            statistics.copy(errors = statistics.errors + "bookmarks: ${bookmarks?.message ?: "still queued"}")
        } else {
            statistics
        }
    }

    /** [syncStatisticsNow] without waiting; a failure shows on the Statistics screen. */
    fun refreshStatistics() {
        scope.launch {
            try {
                syncStatisticsNow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Recorded in HttpSyncBatchState.statisticsStatus.
            }
        }
    }

    private suspend fun runMapsOnce(allowFullReconcile: Boolean): MapPass {
        val settings = try {
            currentSettings()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (settings == null || !settings.isConfigured) return MapPass(configured = false, generation = null)
        // Taken before the pass reads the queue: anything queued later gets another pass.
        val generation = pendingGeneration().getOrNull()
        val client = HttpSyncWriteTrackingTransport(transportFactory(settings))
        try {
            state.syncMaps(client) { changes ->
                // Started before the history lane, so statistics and book transfers never wait for it.
                if (changes.statisticsNeeded) launchStatistics(client, changes.listing)
                launchReaderSettings(client, changes.listing)
                onListing(client.cacheIdentity, changes.listing)
                if (allowFullReconcile) {
                    if (changes.needsBootstrap || changes.booksChanged || changes.otherChanged) {
                        scheduleFullReconcile(changes, changes.reconcileSettings(settings), client)
                    } else {
                        synchronized(jobLock) { resetFullRetryLocked() }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The bookmark maps could not be read. Reading statistics do not depend on them, so
            // they still get their own pass (it lists the server again and reports a failure).
            launchStatistics(client, listing = null)
            launchReaderSettings(client, listing = null)
        }
        return MapPass(configured = true, generation = generation)
    }

    /** Preferences never wait behind book archives; their durable journals survive process death. */
    private fun launchReaderSettings(client: HttpSyncKvTransport, listing: List<HttpSyncKvKeyMeta>?) = synchronized(jobLock) {
        if (readerSettingsFlight?.isActive == true) return
        readerSettingsFlight = scope.launch {
            state.syncReaderSettings(client, listing)
        }
    }

    /** One statistics pass at a time, never queued behind book transfers or their retry pause. */
    private fun launchStatistics(client: HttpSyncKvTransport, listing: List<HttpSyncKvKeyMeta>?) = synchronized(jobLock) {
        if (statisticsFlight?.isActive == true) return
        statisticsFlight = scope.launch {
            try {
                if (listing == null) state.syncStatisticsNow(client, flush = false, onlyIfNeeded = true) else state.runStatistics(client, listing)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Recorded in HttpSyncBatchState.statisticsStatus.
            }
        }
    }

    private fun scheduleFullReconcile(
        changes: HttpSyncMapChanges,
        settings: HttpSyncSettings,
        client: HttpSyncWriteTrackingTransport,
    ) = synchronized(jobLock) {
        if (backgroundFullJob?.isActive == true) return
        val work = FullWork(changes.localGeneration, changes.booksChanged, changes.observedLegacyEtags)
        if (!fullRetry.isDue(work)) return
        if (fullRetryDeferredForReader) fullRetryDeferredForReader = false

        backgroundFullJob = scope.launch {
            val outcome = runCatching {
                fullCycleRunner.run { report ->
                    state.showingLibraryChanges {
                        val result = syncBooksNow(settings, client, report)
                        if (!result.hasErrors) {
                            report(HttpSyncProgress(messageResource = R.string.http_sync_finishing_maps))
                            val after = state.observeLegacyEtags(client)
                            val expected = client.expectedLegacyEtags(changes.observedLegacyEtags)
                            if (after == expected) {
                                state.publishMaps(client, expected, changes.localGeneration, result.unavailableBooks)
                            }
                        }
                        result
                    }
                }
            }.getOrNull()
            val succeeded = outcome?.errors?.isEmpty() == true
            val readerDeletionDeferred = outcome?.errors?.any {
                it.contains("deletion deferred while this book is open", ignoreCase = true)
            } == true && HttpSyncActiveBooks.hasAny()

            synchronized(jobLock) {
                if (succeeded) {
                    resetFullRetryLocked()
                } else {
                    fullRetry.failed(work, client.transferredKeys)
                }
                fullRetryDeferredForReader = readerDeletionDeferred
            }
        }.also { created ->
            created.invokeOnCompletion {
                synchronized(jobLock) {
                    if (backgroundFullJob === created) backgroundFullJob = null
                }
            }
        }
    }

    private fun resetFullRetryLocked() {
        fullRetryDeferredForReader = false
        fullRetry.reset()
    }

    companion object {
        const val BOOKMARK_SYNC_INTERVAL_MS: Long = 5_000L

        /** Longest a reader waits on the pre-open map refresh before opening on the local bookmark. */
        const val REFRESH_BEFORE_OPEN_TIMEOUT_MS: Long = 1_500L
    }
}

/** When a failed full pass is tried again. */
class FullSyncRetry(private val now: () -> Long = System::currentTimeMillis) {
    private var failures = 0
    private var failedAt = 0L
    private var failedWork: Any? = null
    private val transferred = mutableSetOf<String>()

    /** An edit here or on another device is new [work] and does not wait out the longer pauses. */
    fun isDue(work: Any): Boolean = failures == 0 || now() >= failedAt + pause(if (work == failedWork) failures else 1)

    /**
     * The same work failing again and again is tried less often, unless the pass got further than
     * the ones before it: [transferredKeys] are those it sent or downloaded completely. An archive
     * that is transferred again for nothing is no progress.
     */
    fun failed(work: Any, transferredKeys: Set<String>) {
        if (work != failedWork) transferred.clear()
        val progressed = transferred.addAll(transferredKeys)
        failures = if (work == failedWork && !progressed) failures + 1 else 1
        failedWork = work
        failedAt = now()
    }

    fun reset() {
        failures = 0
        failedWork = null
        transferred.clear()
    }

    companion object {
        private const val SHORTEST_MILLIS = 60_000L
        private const val LONGEST_MILLIS = 30 * 60_000L

        /** One minute, doubling to half an hour: a retry can send hundreds of megabytes. */
        fun pause(failures: Int): Long = (SHORTEST_MILLIS shl (failures - 1).coerceIn(0, 5)).coerceAtMost(LONGEST_MILLIS)
    }
}

internal suspend fun HttpSyncKvTransport.listReaderKeys(prefix: String): List<HttpSyncKvKeyMeta> =
    moe.sui.booksync.listBookSyncKeys(this, prefix) { HttpSyncException(R.string.http_sync_invalid_pagination) }

internal fun compareBookmarkEntries(
    left: HttpSyncBookmarkMapEntry,
    right: HttpSyncBookmarkMapEntry,
): Int {
    val timestamp = compareRfc3339(left.lastModified, right.lastModified)
    if (timestamp != 0) return timestamp
    val revision = (left.value?.rev ?: 0).compareTo(right.value?.rev ?: 0)
    if (revision != 0) return revision
    return left.etag.compareTo(right.etag)
}

private fun rfc3339ToAppleSecondsStrict(value: String): Double {
    val converted = rfc3339ToAppleSeconds(value)
    if (converted == 0.0 && value != "2001-01-01T00:00:00Z" && value != "2001-01-01T00:00:00.000Z") {
        throw HttpSyncException("Invalid bookmark timestamp: $value")
    }
    return converted
}

/**
 * The ETag a fetched body is acknowledged by, compared with later listings. The listed one when
 * the body is the listed version (the server's ETag is the body's SHA-256), or when the response
 * header is missing or weak (a proxy may drop it, or weaken it while compressing): the next
 * listing then matches. Otherwise the header, for a body that changed after the listing.
 */
internal fun acknowledgedEtag(listed: String, fetched: HttpSyncKvFetched): String {
    if (listed == fetched.body.sha256Etag()) return listed
    val header = fetched.etag.trim()
    return if (header.isEmpty() || header.startsWith("W/")) listed else header
}

private fun ByteArray.sha256Etag(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(this)
    return "sha256:" + digest.joinToString("") { "%02x".format(it) }
}

private fun bookmarkMapKey(deviceId: String): String = "$BOOKMARKS_MAP_PREFIX$deviceId.json"
