package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.features.ai.AiChatEntry
import java.io.File
import java.time.Instant

/**
 * Reader-hot, fire-and-forget single-PUT hooks. One class with one job: push the local
 * state for **one** book up to the server after checking its current server version.
 * Cursor advancement is the [HttpSyncReconciler]'s job.
 *
 * Both methods throw [HttpSyncException] on failure. Callers (the reader hooks) wrap
 * each call in `runCatching { }` so a 401 / offline / 5xx never affects the reader UI.
 *
 * Why split from [HttpSyncReconciler]: the reader's failure surface shrinks to one class,
 * and the reconciler's listing/cursor logic gets to be the heavy one. See the audit at
 * commit 42b2f17 for the rationale.
 */
class HttpSyncPusher(
    private val bookRepository: BookRepository,
    private val bookLocks: HttpSyncBookLocks = HttpSyncBookLocks(),
    private val transportFactory: (HttpSyncSettings) -> HttpSyncKvTransport = { settings ->
        HttpSyncKvClient(settings.baseUrl, settings.bearerToken)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val revisionStore = HttpSyncRevisionStore(json)

    /**
     * PUTs the current local bookmark for [bookRoot] under `books/{syncId}/bookmark` — but
     * **only** if the local edit out-revisions what the server already has.
     *
     * Each call registers ONE deliberate local edit batch (the reader hooks coalesce 5 page
     * turns into one call), so the bookmark key's rev is bumped exactly once per call via
     * [HttpSyncRevisionStore.bumpForLocalEdit] before the network round-trip. Mirrors iOS
     * `HttpSyncManager.onPageTurnPersisted` + `pushBookmark`.
     *
     * Overwrite protection: device A reading page 50 while device B is at page 100 used to
     * clobber B's progress when A's reader hook fired. Now we fetch the remote bookmark
     * first; if its reading event is newer (timestamp, then revision as a tie-breaker), we apply
     * it to the local file and return without pushing. Otherwise we push our local copy.
     */
    suspend fun pushBookmark(bookRoot: File, title: String, settings: HttpSyncSettings) =
        pushBookmark(bookRoot, title, settings, persistedSyncId = null)

    suspend fun pushBookmark(
        bookRoot: File,
        title: String,
        settings: HttpSyncSettings,
        persistedSyncId: String?,
    ) {
        require(settings.isConfigured) { "Book Sync is not configured." }
        val syncId = persistedSyncId ?: deriveSyncId(title)
            ?: throw HttpSyncException("Book '$title' has no title to derive a syncId from.")
        val transport = transportFactory(settings)
        val key = bookmarkKey(syncId)
        val booksRoot = bookRepository.booksDirectory
        // Hold the per-book mutex for the entire fetch + compare + write/PUT cycle so the
        // reconciler can't race us on this same key. Without it the second writer's stale
        // local copy could clobber the first's freshly-pulled-or-pushed value.
        bookLocks.withBookLock(bookRoot) {
            withContext(ioDispatcher) {
                // Missing local bookmark = nothing to push; quiet success (mirrors iOS).
                // Do this before bumping: a spurious push on an unopened book must not
                // create a local rev that later blocks a legacy remote bookmark.
                val local = bookRepository.loadBookmark(bookRoot) ?: return@withContext
                // One persisted edit batch = one rev bump. Persist before any network IO
                // so the bump survives even when the push itself fails (Lamport monotonicity).
                val localRev = revisionStore.bumpForLocalEdit(booksRoot, key)
                // Fetch + compare. The extra GET adds ~50ms to a typical push, well worth
                // it to never lose a reading position because of a stale push.
                val remote = transport.get(key)
                if (remote != null) {
                    val remoteBlob = runCatching {
                        json.decodeFromString(
                            HttpSyncBookmarkBlob.serializer(),
                            remote.body.toString(Charsets.UTF_8),
                        )
                    }.getOrNull()
                    if (remoteBlob != null) {
                        val localStamp = local.lastModified?.let(::appleSecondsToRfc3339)
                        if (compareRevisioned(
                                localRev = localRev,
                                remoteRev = remoteBlob.rev,
                                localStamp = localStamp,
                                remoteStamp = remoteBlob.lastModified,
                            ) == SyncComparison.REMOTE_WINS
                        ) {
                            // Server's edit chain is deeper; pull it into the local file and bail
                            // on the push. Caller treats success as "the local state is now in
                            // sync with the server", which is true either way.
                            bookRepository.saveBookmark(
                                bookRoot,
                                Bookmark(
                                    chapterIndex = remoteBlob.chapterIndex,
                                    progress = remoteBlob.progress,
                                    characterCount = remoteBlob.characterCount,
                                    lastModified = rfc3339ToAppleSeconds(remoteBlob.lastModified),
                                ),
                            )
                            revisionStore.noteRemote(booksRoot, key, remoteBlob.rev, appliedLocally = true)
                            return@withContext
                        }
                    }
                }
                // A newer local edit may have superseded this push while the GET was in
                // flight — let its own push deliver the deeper rev instead of racing it
                // with stale content. Mirrors iOS HttpSyncManager.pushBookmark.
                if (revisionStore.current(booksRoot, key).localRev != localRev) return@withContext
                transport.put(
                    key = key,
                    contentType = JSON_CONTENT_TYPE,
                    body = json.encodeToString(
                        HttpSyncBookmarkBlob.serializer(),
                        local.toBlob().copy(rev = localRev),
                    ).toByteArray(),
                )
                revisionStore.noteRemote(booksRoot, key, localRev, appliedLocally = true)
            }
        }
    }

    /**
     * Fire-and-forget metadata PUT with the same merge rules as the reconciler's outbound
     * pass: honour a winning remote tombstone, keep a fresher remote shelf placement,
     * advance importedAt. A newer import can undo a deletion even without a shelf edit.
     *
     * The hook that constructs [upload] has already bumped the key's local rev; the changed
     * field's freshness (e.g. shelfUpdatedAt = now) makes the shelf-LWW merge below keep the
     * local change while preserving fresher remote fields.
     *
     * Throws [HttpSyncException] / IO errors on failure; a "remote out-revisions us, push
     * correctly skipped" outcome is a normal (successful) return.
     */
    suspend fun pushMetadata(upload: HttpSyncMetadataUpload, settings: HttpSyncSettings) {
        require(settings.isConfigured) { "Book Sync is not configured." }
        val transport = transportFactory(settings)
        val key = metadataKey(upload.syncId)
        val booksRoot = bookRepository.booksDirectory
        withContext(ioDispatcher) {
            if (upload.deletedAt != null) {
                val deletion = HttpSyncDeletedBookStateStore(json).load(booksRoot, settings.account)[upload.syncId]
                    ?.takeIf { it.deletedAt == upload.deletedAt } ?: return@withContext
                bookLocks.publishDeletion(
                    bookRepository, transport, settings.account, upload.syncId, deletion, queuedRevision = upload.localRev,
                )
                return@withContext
            }
            bookLocks.withKeyLock(key) {
                val remote = transport.get(key)
                val remoteBlob = remote?.let {
                    json.decodeFromString(HttpSyncMetadataBlob.serializer(), it.body.decodeToString())
                }
                if (remoteBlob != null) {
                    if (remoteBlob.contentType != upload.contentType) {
                        throw HttpSyncException("Metadata at $key: book format differs from the local copy.")
                    }
                    // Imports can lack a shelf timestamp. Compare a tombstone to the import stamp
                    // itself: a later shelf move alone cannot bring back a deleted copy.
                    val dates = ImportDates(Instant.now(), listOf(remote?.lastModified))
                    val remoteWins = if (remoteBlob.deletedAt != null) {
                        !dates.importedSince(upload.importedAt, remoteBlob.deletedAt)
                    } else if (upload.isImport &&
                        dates.importedSince(upload.importedAt, remoteBlob.importedAt ?: Instant.EPOCH.toString())
                    ) {
                        // A remote shelf edit and a newer import can both be kept.
                        false
                    } else {
                        compareRevisioned(
                            localRev = upload.localRev,
                            remoteRev = remoteBlob.rev,
                            localStamp = upload.shelfUpdatedAt,
                            remoteStamp = remoteBlob.shelfUpdatedAt,
                        ) == SyncComparison.REMOTE_WINS
                    }
                    if (remoteWins) {
                        revisionStore.noteRemote(booksRoot, key, remoteBlob.rev, appliedLocally = false)
                        return@withKeyLock
                    }
                }
                // Merge: keep the fresher shelf placement, advance importedAt, honour tombstones.
                var shelfName = upload.shelfName
                var shelfUpdatedAt = upload.shelfUpdatedAt
                if (remoteBlob != null &&
                    shouldApplyRemoteShelfPlacement(
                        remoteShelfUpdatedAt = remoteBlob.shelfUpdatedAt,
                        localShelvesUpdatedAt = shelfUpdatedAt,
                    )
                ) {
                    shelfName = remoteBlob.shelfName
                    shelfUpdatedAt = remoteBlob.shelfUpdatedAt
                }
                val blob = HttpSyncMetadataBlob(
                    title = upload.title,
                    contentType = upload.contentType,
                    shelfName = shelfName,
                    shelfUpdatedAt = shelfUpdatedAt,
                    importedAt = if (remoteBlob?.deletedAt != null) upload.importedAt
                        else maxRfc(remoteBlob?.importedAt, upload.importedAt),
                    deletedAt = null,
                    rev = maxOf(upload.localRev, remoteBlob?.rev ?: 0),
                )
                if (remoteBlob != null && remoteBlob.copy(rev = blob.rev) == blob) {
                    // Content identical — skip the PUT (and the rev-inflation it would cause).
                    revisionStore.noteRemote(booksRoot, key, remoteBlob.rev, appliedLocally = true)
                    return@withKeyLock
                }
                // A newer local edit or observed remote write may have superseded this push
                // while the GET was in flight; skip so the newer push/sync delivers it.
                val current = revisionStore.current(booksRoot, key)
                if (current.localRev != upload.localRev || current.baseRev > (blob.rev ?: 0)) {
                    return@withKeyLock
                }
                revisionStore.noteRemote(booksRoot, key, remoteBlob?.rev, appliedLocally = false)
                transport.putIfUnchanged(
                    key = key,
                    contentType = JSON_CONTENT_TYPE,
                    body = json.encodeToString(HttpSyncMetadataBlob.serializer(), blob).toByteArray(),
                    expectedEtag = remote?.etag,
                )
                revisionStore.noteRemote(booksRoot, key, blob.rev, appliedLocally = true)
            }
        }
    }

    /**
     * PUTs a single chat entry at `books/{syncId}/chat/{ts}-{contenthash}`. The key is
     * content-addressable, so re-pushes are idempotent on the server.
     */
    suspend fun pushChatEntry(title: String, entry: AiChatEntry, settings: HttpSyncSettings) =
        pushChatEntry(title, entry, settings, persistedSyncId = null)

    suspend fun pushChatEntry(
        title: String,
        entry: AiChatEntry,
        settings: HttpSyncSettings,
        persistedSyncId: String?,
    ) {
        require(settings.isConfigured) { "Book Sync is not configured." }
        val syncId = persistedSyncId ?: deriveSyncId(title)
            ?: throw HttpSyncException("Book '$title' has no title to derive a syncId from.")
        val blob = entry.toBlob()
        val suffix = chatEntryKeySuffix(entry.timestampSeconds, entry.bubbleText, entry.response)
        withContext(ioDispatcher) {
            transportFactory(settings).put(
                key = chatKey(syncId, suffix),
                contentType = JSON_CONTENT_TYPE,
                body = json.encodeToString(HttpSyncChatEntryBlob.serializer(), blob).toByteArray(),
            )
        }
    }

    internal companion object {
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    }
}

/**
 * One fire-and-forget metadata upload for [HttpSyncPusher.pushMetadata]. The hook that
 * constructs it ([HttpSyncAutoPush]) has already bumped the metadata key's local rev and
 * passes it as [localRev]. Mirrors iOS `HttpSyncManager.MetadataUpload`.
 */
data class HttpSyncMetadataUpload(
    val syncId: String,
    val title: String,
    val contentType: HttpSyncContentType,
    val shelfName: String?,
    val shelfUpdatedAt: String?,
    val importedAt: String?,
    val deletedAt: String?,
    val localRev: Int,
    val isImport: Boolean = false,
)
