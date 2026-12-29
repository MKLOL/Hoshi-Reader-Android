package moe.antimony.hoshi.features.sync.http

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.LibraryPublication
import java.io.File
import java.time.Instant

private val deletionJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/**
 * Only the installed copy observed before the network request may be removed. Picking
 * the same file again changes its import stamp even when it keeps the same id. Hold
 * both the reader gate and the publication lock through the ownership check and move.
 */
internal suspend fun BookRepository.deleteSyncedCopy(
    root: File,
    syncId: String,
    bookId: String,
    importedAt: String?,
) {
    val removed = HttpSyncActiveBooks.runIfInactive(syncId) {
        LibraryPublication.withLock {
            if (!root.exists()) return@withLock
            val current = loadMetadata(root)
            if (current == null || current.id != bookId || syncIdForMetadata(current) != syncId ||
                current.importedAt != importedAt
            ) {
                throw HttpSyncException("Deletion deferred because the local copy changed during sync.")
            }
            deleteBook(root)
        }
    }
    if (!removed) throw HttpSyncException("Deletion deferred while this book is open.")
}

/**
 * Deletes can wait behind a long download, a retry, or another device's upload. Both
 * sync engines and the immediate push must check the current record and then replace
 * only that version. A null result means no write was needed. On error the caller
 * keeps the staged delete, including when the server cannot read the current version.
 */
internal suspend fun HttpSyncBookLocks.publishDeletion(
    books: BookRepository,
    transport: HttpSyncKvTransport,
    account: String,
    syncId: String,
    deletion: HttpSyncDeletedBookRecord,
    queuedRevision: Int? = null,
): HttpSyncKvWriteResponse? {
    val root = books.booksDirectory
    val key = metadataKey(syncId)
    val revisions = HttpSyncRevisionStore(deletionJson)
    val pending = HttpSyncDeletedBookStateStore(deletionJson)

    fun HttpSyncKvFetched.decode(): HttpSyncMetadataBlob {
        val blob = try {
            deletionJson.decodeFromString(HttpSyncMetadataBlob.serializer(), body.decodeToString())
        } catch (error: IllegalArgumentException) {
            throw HttpSyncException("Metadata at $key: malformed JSON (${error.message})")
        }
        if (blob.contentType != deletion.contentType) {
            throw HttpSyncException("Metadata at $key: book format differs from the deleted copy.")
        }
        return blob
    }

    fun resolved(blob: HttpSyncMetadataBlob, serverDate: String?): Boolean {
        val newer = blob.deletedAt?.let { compareRfc3339(it, deletion.deletedAt) >= 0 }
            ?: ImportDates(Instant.now(), listOf(serverDate)).importedSince(blob.importedAt, deletion)
        if (newer) revisions.noteRemote(root, key, blob.rev, appliedLocally = blob.deletedAt != null)
        return newer
    }

    return withKeyLock(key) {
        val remote = transport.get(key)
        val blob = remote?.decode()
        // An import on this device can finish after the local scan, even while this GET
        // waits. Its immediate push may itself be waiting for this metadata key. Match the
        // scan's rule that a live copy cancels an old deletion, without locking across I/O
        // to the server.
        val stillDeleted = LibraryPublication.withLock {
            pending.load(root, account)[syncId] == deletion && books.loadAllBooks().none { folder ->
                books.loadMetadata(folder)?.let(::syncIdForMetadata) == syncId
            }
        }
        if (!stillDeleted) return@withKeyLock null
        if (blob != null && resolved(blob, remote.lastModified)) return@withKeyLock null
        val current = revisions.current(root, key)
        if (queuedRevision != null) {
            // A later local edit supersedes the immediate push. The next full pass
            // handles any outstanding deletion, as it does for a newer shelf edit.
            if (current.localRev != queuedRevision || current.baseRev > queuedRevision) return@withKeyLock null
            if (blob != null && compareRevisioned(
                    queuedRevision, blob.rev, deletion.deletedAt, blob.shelfUpdatedAt ?: blob.deletedAt,
                ) == SyncComparison.REMOTE_WINS
            ) {
                revisions.noteRemote(root, key, blob.rev, appliedLocally = false)
                return@withKeyLock null
            }
        }
        // Keep a simultaneous edit above the remote revision, even while the PUT waits.
        val rev = maxOf(current.localRev, blob?.rev ?: 0)
        if (blob?.rev != null) revisions.noteRemote(root, key, blob.rev, appliedLocally = false)
        val marker = HttpSyncMetadataBlob(
            title = deletion.title, contentType = deletion.contentType, deletedAt = deletion.deletedAt, rev = rev,
        )
        try {
            val response = transport.putIfUnchanged(
                key, HttpSyncPusher.JSON_CONTENT_TYPE,
                deletionJson.encodeToString(HttpSyncMetadataBlob.serializer(), marker).encodeToByteArray(), remote?.etag,
            )
            revisions.noteRemote(root, key, rev, appliedLocally = true)
            response
        } catch (error: HttpSyncException) {
            if (error.httpCode != 412) throw error
            // A competing retry may have succeeded, or a re-import won the race.
            // Anything else needs a fresh reconciliation, never an unconditional PUT.
            val latest = transport.get(key) ?: throw error
            if (!resolved(latest.decode(), latest.lastModified)) throw error
            null
        }
    }
}
