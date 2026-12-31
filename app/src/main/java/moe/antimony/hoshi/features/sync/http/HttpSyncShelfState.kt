package moe.antimony.hoshi.features.sync.http

import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.LibraryPublication
import moe.antimony.hoshi.epub.placing
import moe.antimony.hoshi.storage.writeSidecarAtomically
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class HttpSyncShelfPlacementRecord(
    val shelfName: String? = null,
    val updatedAt: String,
)

/**
 * Stores the per-book shelf-placement sidecar (`.http_sync_shelf_state.json`).
 *
 * Concurrency: the sidecar is mutated from several in-process call sites — both sync
 * engines (the v2 reconciler and the v3 executor) do a whole-map load at the start of a
 * (potentially long) sync and save at the end, while
 * [HttpSyncAutoPush.onShelfPlacementChanged] records single placements the moment the user
 * moves a book. Same shape as the deleted-book sidecar's Bug 3: an unlocked
 * load-modify-save in any one of them can clobber a concurrent write from another.
 *
 * Two-part fix (mirrors iOS `HttpSyncShelfStateStore`):
 *  - every read/write is serialized under a process-wide [lock], and single-key mutations
 *    go through the atomic [recordPlacement] helper (same pattern as
 *    [HttpSyncDeletedBookStateStore.recordDeletedBook]);
 *  - [save] merges per key against the latest disk state — see its doc — so the engines'
 *    end-of-sync whole-map saves can't silently lose a shelf move recorded mid-sync.
 */
class HttpSyncShelfStateStore(
    private val json: Json,
) {
    fun load(booksRoot: File?): Map<String, HttpSyncShelfPlacementRecord> =
        synchronized(lock) { loadLocked(booksRoot) }

    /**
     * Merge-on-save: a fire-and-forget shelf hook can write a fresher record while a long
     * sync holds an in-memory copy of the whole map — a blind overwrite here would silently
     * lose that move (and the stale snapshot could then revert it via LWW). Per key, the
     * newer `updatedAt` wins ([compareRfc3339]); disk-only keys are kept (a hook may have
     * created them mid-sync). The cost is that records removed for tombstoned books can
     * linger as harmless orphans until the book's syncId is reused. Mirrors iOS
     * `HttpSyncShelfStateStore.save`.
     */
    fun save(booksRoot: File?, state: Map<String, HttpSyncShelfPlacementRecord>) {
        synchronized(lock) {
            val merged = state.toMutableMap()
            for ((key, diskRecord) in loadLocked(booksRoot)) {
                val memory = merged[key]
                if (memory == null || compareRfc3339(diskRecord.updatedAt, memory.updatedAt) > 0) {
                    merged[key] = diskRecord
                }
            }
            saveLocked(booksRoot, merged)
        }
    }

    /**
     * Atomically add (or replace) the placement record for [syncId]. Re-reads the latest
     * disk state under the lock before writing, so a concurrent whole-map [save] or
     * another `recordPlacement` cannot lose either side's update.
     */
    fun recordPlacement(booksRoot: File?, syncId: String, record: HttpSyncShelfPlacementRecord) {
        synchronized(lock) {
            val updated = loadLocked(booksRoot).toMutableMap()
            updated[syncId] = record
            saveLocked(booksRoot, updated)
        }
    }

    /**
     * A user move can land while a listing or metadata GET is in flight. Check the
     * book's actual shelf inside the same edit that changes it, including the window
     * before the UI records its stamp. A different book's move is irrelevant.
     */
    internal suspend fun applyIfCurrent(
        books: BookRepository,
        bookId: String,
        syncId: String,
        expectedShelf: String?,
        placement: HttpSyncShelfPlacementRecord,
    ): Boolean {
        var current = false
        books.updateShelves { shelves ->
            val name = shelves.firstOrNull { bookId in it.bookIds }?.name
            if (name != expectedShelf) return@updateShelves shelves
            val stamp = load(books.booksDirectory)[syncId]?.takeIf { it.shelfName == name }?.updatedAt
            current = shouldApplyRemoteShelfPlacement(placement.updatedAt, stamp)
            if (current && name != placement.shelfName) shelves.placing(setOf(bookId), placement.shelfName) else shelves
        }
        return current
    }

    private fun loadLocked(booksRoot: File?): Map<String, HttpSyncShelfPlacementRecord> {
        val file = stateFile(booksRoot) ?: return emptyMap()
        if (!file.isFile) return emptyMap()
        return runCatching {
            json.decodeFromString(serializer, file.readText())
        }.getOrDefault(emptyMap())
    }

    private fun saveLocked(booksRoot: File?, state: Map<String, HttpSyncShelfPlacementRecord>) {
        val file = stateFile(booksRoot) ?: return
        file.parentFile?.mkdirs()
        writeSidecarAtomically(file, json.encodeToString(serializer, state.toSortedMap()))
    }

    private fun stateFile(booksRoot: File?): File? =
        booksRoot?.resolve(STATE_FILE_NAME)

    private companion object {
        const val STATE_FILE_NAME = ".http_sync_shelf_state.json"
        val serializer = MapSerializer(String.serializer(), HttpSyncShelfPlacementRecord.serializer())

        /**
         * Process-wide lock — multiple store instances (auto-push hooks, v2 reconciler,
         * v3 executor/local-state) operate on the same file, so an instance-level lock
         * would not serialize them. See [HttpSyncDeletedBookStateStore.lock].
         */
        val lock = Any()
    }
}

@Serializable
data class HttpSyncDeletedBookRecord(
    val title: String,
    val contentType: HttpSyncContentType,
    val deletedAt: String,
    /** The import date of the copy deleted here; null in records of older builds. */
    val importedAt: String? = null,
)

/**
 * Stores the local "deleted-book" tombstone sidecar (`.http_sync_deleted_books.json`): deletions
 * made here that the server has not heard of yet, by account and then by sync id.
 *
 * A record belongs to the account the book was deleted from, and only that account is ever told.
 * Builds up to 1.2.5 kept one flat map for whichever account connected next, so freeing space on
 * a signed-out phone deleted the books of the account it joined later. Such a file does not
 * decode here: its records name no account, and a book that comes back can be deleted again,
 * while a wrong deletion takes it from every device. iOS does the same.
 *
 * Concurrency: the sidecar is mutated from several call sites in-process
 * ([HttpSyncAutoPush.stageBookDeletion] on a user's delete, both engines when they push or drop a
 * record). Every mutation goes through one of the atomic per-key helpers below, which re-read the
 * file under a process-wide [lock]. Saving a snapshot taken at the start of a sync would lose a
 * delete the user made while it ran.
 */
class HttpSyncDeletedBookStateStore(
    private val json: Json,
) {
    /** The deletions staged under [account] (see [HttpSyncSettings.account]). */
    fun load(booksRoot: File?, account: String): Map<String, HttpSyncDeletedBookRecord> =
        synchronized(lock) { loadLocked(booksRoot)[account].orEmpty() }

    /**
     * Take this snapshot before scanning for reimports. A shelf deletion holds the same lock
     * from staging through removal, so its original folder cannot invalidate its own record.
     * A later deletion is absent from this snapshot and keeps its own retry record.
     */
    internal suspend fun snapshotBeforeBookScan(booksRoot: File?, account: String) =
        LibraryPublication.withLock { load(booksRoot, account) }

    /** Atomically adds (or replaces) [account]'s tombstone for [syncId]. */
    fun recordDeletedBook(booksRoot: File?, account: String, syncId: String, record: HttpSyncDeletedBookRecord) {
        synchronized(lock) {
            val state = loadLocked(booksRoot)
            saveLocked(booksRoot, state + (account to state[account].orEmpty() + (syncId to record)))
        }
    }

    /**
     * Atomically removes [account]'s tombstone for [syncId]; no-op when there is none, or when it
     * is no longer [judged]: the user may have deleted the book again since that one was read.
     */
    fun removeDeletedBook(booksRoot: File?, account: String, syncId: String, judged: HttpSyncDeletedBookRecord? = null) {
        synchronized(lock) {
            val state = loadLocked(booksRoot)
            val records = state[account]?.takeIf { syncId in it && (judged == null || it[syncId] == judged) } ?: return
            val left = records - syncId
            saveLocked(booksRoot, if (left.isEmpty()) state - account else state + (account to left))
        }
    }

    private fun loadLocked(booksRoot: File?): Map<String, Map<String, HttpSyncDeletedBookRecord>> {
        val file = stateFile(booksRoot) ?: return emptyMap()
        if (!file.isFile) return emptyMap()
        return runCatching {
            json.decodeFromString(serializer, file.readText())
        }.getOrDefault(emptyMap())
    }

    private fun saveLocked(booksRoot: File?, state: Map<String, Map<String, HttpSyncDeletedBookRecord>>) {
        val file = stateFile(booksRoot) ?: return
        file.parentFile?.mkdirs()
        writeSidecarAtomically(file, json.encodeToString(serializer, state.toSortedMap().mapValues { it.value.toSortedMap() }))
    }

    private fun stateFile(booksRoot: File?): File? =
        booksRoot?.resolve(STATE_FILE_NAME)

    private companion object {
        const val STATE_FILE_NAME = ".http_sync_deleted_books.json"
        val serializer = MapSerializer(
            String.serializer(), MapSerializer(String.serializer(), HttpSyncDeletedBookRecord.serializer()),
        )

        /** Process-wide: several store instances operate on the same file. */
        val lock = Any()
    }
}
