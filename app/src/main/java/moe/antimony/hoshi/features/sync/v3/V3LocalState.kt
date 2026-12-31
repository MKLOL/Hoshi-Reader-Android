package moe.antimony.hoshi.features.sync.v3

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.DamagedSidecarException
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.features.ai.AiChatHistoryStore
import moe.antimony.hoshi.features.ai.AiChatSettingsRepository
import moe.antimony.hoshi.features.sync.http.HttpSyncDeletedBookStateStore
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadCodec
import moe.antimony.hoshi.features.sync.http.HttpSyncRevisionStore
import moe.antimony.hoshi.features.sync.http.HttpSyncShelfStateStore
import moe.antimony.hoshi.features.sync.http.MAX_EPUB_SENTENCES_BLOB_BYTES
import moe.antimony.hoshi.features.sync.http.bookmarkKey
import moe.antimony.hoshi.features.sync.http.holdsBook
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.features.sync.http.metadataKey
import java.time.Instant
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import moe.antimony.hoshi.features.ai.PRETRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.ai.EPUB_TRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.ai.EpubTranslationStore
import uniffi.hoshiepub.parseExtractedEpub

/**
 * Step 1 of the v3 algorithm. Reads everything an immediate sync would need to know
 * about the local device into a [V3LocalSnapshot]. Stateless; reusable across syncs.
 *
 * Implementation guidance: see `docs/SYNC_V3_SPEC.md` § Step 1. Reads:
 *  - `BookRepository.loadBookEntries()` for the book list, and for each:
 *    - `loadBookmark(root)` (may be null),
 *    - `aiHistoryStore.load(root).entries` (Mokuro only — non-Mokuro returns empty),
 *  - the existing shelf-state sidecar (`.http_sync_shelf_state.json`),
 *  - the existing deleted-book sidecar (`.http_sync_deleted_books.json`),
 *  - `aiSettingsRepository?.settings?.first()` if a repo was supplied.
 *
 * The snapshot's [V3LocalSnapshot.readAt] is captured fresh per call.
 */
class V3LocalState(
    private val bookRepository: BookRepository,
    private val aiHistoryStore: AiChatHistoryStore,
    private val aiSettingsRepository: AiChatSettingsRepository?,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val payloadCodec = HttpSyncPayloadCodec()
    private val shelfStateStore = HttpSyncShelfStateStore(json)
    private val deletedBookStateStore = HttpSyncDeletedBookStateStore(json)
    private val revisionStore = HttpSyncRevisionStore(json)
    private data class ValidatedBook(
        val bookId: String, val syncId: String, val payloadSha: String?, val directoryKey: Any,
    )

    private data class CachedHash(
        val modified: java.nio.file.attribute.FileTime,
        val size: Long,
        val fileKey: Any?,
        val etag: String,
        var validatedFor: ValidatedBook? = null,
    )
    private val translationHashes = mutableMapOf<String, CachedHash>()

    private fun translationEtag(file: File): String? = runCatching {
        val stat = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (!stat.isRegularFile) return@runCatching null
        val cached = translationHashes[file.path]
        if (cached != null && cached.fileKey != null && cached.modified == stat.lastModifiedTime() && cached.size == stat.size() && cached.fileKey == stat.fileKey()) {
            return@runCatching cached.etag
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        val etag = "sha256:" + digest.digest().joinToString("") { "%02x".format(it) }
        translationHashes[file.path] = CachedHash(stat.lastModifiedTime(), stat.size(), stat.fileKey(), etag)
        etag
    }.getOrNull()

    /**
     * Equal hashes prove only that both copies contain the same bytes. A restore
     * may supply those bytes without ever validating them against this EPUB.
     * Check once per file and book identity, without reading chapter text.
     */
    fun checkInstalledSentences(book: V3LocalBook): String? {
        val file = book.root.resolve(EPUB_TRANSLATIONS_FILENAME)
        // An edit or removal since the initial scan is a new version for the next sync.
        if (translationEtag(file) != book.sentencesEtag) return null
        val stamp = translationHashes[file.path] ?: return null
        return try {
            // A replacement moves the same translation file to a new EPUB directory.
            // Its inode and both book IDs can survive the swap. Never reuse validation
            // when the filesystem cannot identify the directory.
            val rootKey = Files.readAttributes(book.root.toPath(), BasicFileAttributes::class.java).fileKey()
            val identity = rootKey?.let { ValidatedBook(book.bookId, book.syncId, book.payloadSha, it) }
            if (identity != null && stamp.validatedFor == identity) return null
            stamp.validatedFor = null
            require(stamp.size <= MAX_EPUB_SENTENCES_BLOB_BYTES) { "Sentence translations exceed the size limit." }
            val count = parseExtractedEpub(book.root.absolutePath).use { it.spine().size }
            EpubTranslationStore.decodeAndValidate(file.readText(), book.syncId, count)
            stamp.validatedFor = identity
            null
        } catch (error: Exception) {
            error.message ?: error.javaClass.simpleName
        }
    }

    /** [account] selects the staged deletions to publish; another account's are left alone. */
    suspend fun read(account: String): V3LocalSnapshot {
        val pending = deletedBookStateStore.snapshotBeforeBookScan(bookRepository.booksDirectory, account)
        val entries = bookRepository.loadBookEntries()
        for (entry in entries) {
            val resolved = syncIdForMetadata(entry.metadata) ?: continue
            if (entry.metadata.syncId != resolved) {
                bookRepository.saveMetadata(entry.root, entry.metadata.copy(syncId = resolved))
            }
        }
        val shelfRecords = shelfStateStore.load(bookRepository.booksDirectory)
        // Edit-depth revisions for every key this device has revisioned. Read once per
        // snapshot (the store re-reads the sidecar file on each call).
        val revisionRecords = revisionStore.load(bookRepository.booksDirectory)
        val deletedRecords = pending
            .let { records ->
                // Bug 1: a live local book with the same syncId as a recorded
                // tombstone means the user re-imported the title after deleting
                // (and before the next sync flushed the tombstone). The user wants
                // this book — drop the stale tombstone BEFORE building the snapshot
                // so the planner sees an ordinary live book, and persist the cleanup
                // so future syncs don't re-trigger the wipe.
                // Spec contract (`docs/SYNC_V3_SPEC.md` §449): "Re-import after delete.
                // A deletes; tombstone is on server; A re-imports the same title —
                // local re-import survives, doesn't get wiped by its own tombstone."
                val liveSyncIds = entries.asSequence()
                    .mapNotNull { e -> syncIdForMetadata(e.metadata) }
                    .toSet()
                val stale = records.keys.intersect(liveSyncIds)
                if (stale.isEmpty()) {
                    records
                } else {
                    // Bug 3 coordination: the per-key remove re-reads disk under the
                    // store's lock, so a delete the user makes meanwhile is kept.
                    for (syncId in stale) {
                        runCatching {
                            deletedBookStateStore.removeDeletedBook(
                                bookRepository.booksDirectory,
                                account,
                                syncId,
                                judged = records.getValue(syncId),
                            )
                        }
                    }
                    records.filterKeys { it !in stale }
                }
            }
        // A damaged file does not say that no book is on a shelf. Publishing that emptied the
        // shelves on every device; without any placement of its own, this one takes the server's.
        val shelves = try {
            bookRepository.readShelvesStrictly()
        } catch (_: DamagedSidecarException) {
            null
        }
        val shelvesUpdatedAt: String? = bookRepository.shelvesLastModifiedMillis()
            ?.let { Instant.ofEpochMilli(it).toString() }
        // Build a quick bookId -> shelfName lookup.
        val shelfNameByBookId = linkedMapOf<String, String>()
        for (shelf in shelves.orEmpty()) {
            for (bookId in shelf.bookIds) {
                shelfNameByBookId.putIfAbsent(bookId, shelf.name)
            }
        }

        val seenSyncIds = mutableSetOf<String>()
        val books = mutableListOf<V3LocalBook>()
        for (entry in entries) {
            val title = entry.metadata.title.orEmpty()
            if (title.isBlank()) continue
            val syncId = syncIdForMetadata(entry.metadata) ?: continue
            // Several books can share an identity; which one is synced depends on the server
            // (see `syncedCopy`).
            seenSyncIds += syncId

            val bookmark = runCatching { bookRepository.loadBookmark(entry.root) }.getOrNull()
            val contentType = bookContentType(entry.root)
            val chatEntries = if (contentType == moe.antimony.hoshi.epub.ContentType.Mokuro) {
                runCatching { aiHistoryStore.load(entry.root).entries }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val shelfName = shelfNameByBookId[entry.metadata.id]
            val sidecar = shelfRecords[syncId]
            // Mirror v2's `localShelfUpdatedAtForBook`: the sidecar wins when it matches
            // the current shelf; otherwise fall back to the directory mtime so the planner
            // has a non-null stamp to compare against the remote shelfUpdatedAt.
            val shelfUpdatedAt: String? = when {
                shelves == null -> null
                sidecar != null && sidecar.shelfName == shelfName -> sidecar.updatedAt
                sidecar != null || shelfName != null -> shelvesUpdatedAt ?: Instant.now().toString()
                else -> null
            }
            val pendingDeletion = deletedRecords[syncId]
            books += V3LocalBook(
                bookId = entry.metadata.id,
                syncId = syncId,
                title = title,
                root = entry.root,
                contentType = contentType,
                shelfName = shelfName,
                shelfUpdatedAt = shelfUpdatedAt,
                bookmark = bookmark,
                chatEntries = chatEntries,
                pendingDeletion = pendingDeletion,
                importedAt = entry.metadata.importedAt,
                bookmarkLocalRev = revisionRecords[bookmarkKey(syncId)]?.localRev ?: 0,
                metadataLocalRev = revisionRecords[metadataKey(syncId)]?.localRev ?: 0,
                payloadSha = runCatching {
                    entry.root.resolve(moe.antimony.hoshi.features.sync.http.PAYLOAD_SHA_CACHE_FILENAME)
                        .readText().trim()
                }.getOrNull(),
                payloadDirty = payloadCodec.hasPayloadContentDirty(entry.root),
                payloadVerificationPending = payloadCodec.hasPendingVerification(entry.root),
                pretranslationsEtag = translationEtag(entry.root.resolve(PRETRANSLATIONS_FILENAME)),
                sentencesEtag = translationEtag(entry.root.resolve(EPUB_TRANSLATIONS_FILENAME)),
                hasContent = holdsBook(entry.root),
            )
        }

        // Tombstones can exist for books that have no live local entry — surface them as
        // headless V3LocalBook rows so the planner emits PushTombstone for them.
        for ((syncId, record) in deletedRecords) {
            if (syncId in seenSyncIds) continue
            seenSyncIds += syncId
            books += V3LocalBook(
                bookId = "",
                syncId = syncId,
                title = record.title,
                root = bookRepository.booksDirectory.resolve(".tombstone-$syncId"),
                contentType = record.contentType.toLocal(),
                shelfName = null,
                shelfUpdatedAt = null,
                bookmark = null,
                chatEntries = emptyList(),
                pendingDeletion = record,
            )
        }

        val aiSettings = aiSettingsRepository?.let { repo ->
            runCatching { repo.settings.first() }.getOrNull()
        }

        return V3LocalSnapshot(
            books = books,
            aiSettings = aiSettings,
            readAt = Instant.now(),
        )
    }
}
