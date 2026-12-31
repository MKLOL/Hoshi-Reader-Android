package moe.antimony.hoshi.features.sync.http

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.GENERATED_COVER_FILENAME
import moe.antimony.hoshi.epub.LibraryPublication
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.epub.inFolder
import moe.antimony.hoshi.mokuro.MokuroBookParser
import moe.antimony.hoshi.features.storage.StorageCleanupWork
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Resolves the [moe.antimony.hoshi.epub.BookMetadata.cover] path for a book directory
 * that has just been materialized by sync (v2 [HttpSyncReconciler.importRemoteOnlyBook]
 * or v3 [moe.antimony.hoshi.features.sync.v3.V3Executor.importRemoteBook]).
 *
 * Mirrors the cover-extraction step that the user-side import flow runs via
 * `AndroidBookshelfRepository.saveMetadata` / `saveMokuroMetadata`: parse the on-disk
 * book, hand the resulting `coverHref` / `coverImagePath` to
 * [BookRepository.metadataCoverPath], and return whatever that returns.
 *
 * Returns `null` if:
 *  - the book directory isn't a recognized format,
 *  - the parser fails (corrupt sidecar / unsupported variant), or
 *  - the parser produces no cover reference.
 *
 * This is the fix for "book cover doesn't render in the bookshelf after HTTPS sync until
 * the book is opened once." Before this helper existed, both sync engines wrote
 * `BookMetadata(cover = null)` post-unzip and relied on the user opening the book to
 * trigger the parse-and-rewrite path in [BookshelfRepository.openBook]. The bookshelf
 * cover loader reads `metadata.cover` directly, so until that first open the slot was
 * empty.
 */
internal suspend fun resolveSyncImportedCoverPath(
    bookRepository: BookRepository,
    bookRoot: File,
    epubParser: EpubBookParser = EpubBookParser(),
    mokuroParser: MokuroBookParser = MokuroBookParser(),
): String? {
    val coverHref = runCatching {
        when (bookContentType(bookRoot)) {
            ContentType.Mokuro -> mokuroParser.parse(bookRoot).coverImagePath
            ContentType.Epub -> epubParser.parse(bookRoot).coverHref
        }
    }.getOrNull() ?: return null
    return bookRepository.syncedCoverPath(bookRoot, coverHref)
}

/**
 * Repairs a book whose pre-fix build materialized a receiver-side cover into the root (poisoning
 * its content hash). Returns true when the payload actually matches [expectedSha] once that one
 * file is set aside — the cover is renamed to the hash-excluded name, metadata is repointed, and
 * the caller must skip the payload replacement it was about to run.
 */
internal suspend fun migrateLegacyGeneratedCoverAndRepoint(
    payloadCodec: HttpSyncPayloadCodec,
    bookRepository: BookRepository,
    bookRoot: File,
    expectedSha: String,
): Boolean {
    val metadata = bookRepository.loadMetadata(bookRoot)
    val candidates = buildList {
        add("cover.jpg")
        val name = metadata?.cover?.substringAfterLast('/')
        if (!name.isNullOrEmpty() && name !in this) add(name)
    }
    if (!payloadCodec.migrateLegacyGeneratedCover(bookRoot, expectedSha, candidates)) return false
    metadata?.let {
        bookRepository.saveMetadata(
            bookRoot,
            it.copy(cover = "Books/${bookRoot.name}/$GENERATED_COVER_FILENAME"),
        )
    }
    return true
}

/**
 * Requires a freshly downloaded EPUB to parse before sync registers it on the shelf and
 * returns its processed model so import can persist the same `bookinfo.json` as iOS.
 */
internal fun validateSyncImportedBook(
    bookRoot: File,
    epubParser: EpubBookParser = EpubBookParser(),
): EpubBook? = if (bookContentType(bookRoot) == ContentType.Epub) {
    epubParser.parse(bookRoot)
} else {
    null
}

/** Own the staging path from before creation until validation and publication finish. */
internal inline fun <T> withSyncImportStagingDirectory(booksDirectory: File, block: (File) -> T): T {
    Files.createDirectories(booksDirectory.toPath())
    val parent = booksDirectory.parentFile ?: booksDirectory
    val staging = parent.resolve(HttpSyncDownloadSpool.IMPORT_STAGING_PREFIX + UUID.randomUUID())
    StorageCleanupWork.hold(staging).use {
        Files.createDirectory(staging.toPath())
        try {
            return block(staging)
        } finally {
            staging.deleteRecursively()
        }
    }
}

internal data class PublishedBook(val root: File, val placement: HttpSyncShelfPlacementRecord?)

private val downloadJson = Json { ignoreUnknownKeys = true }

/** Publish only a still-live book. Both engines recheck after the last slow operation. */
internal suspend fun publishDownloadedBook(
    bookRepository: BookRepository,
    stagingRoot: File,
    syncId: String,
    manifest: HttpSyncPayloadManifest,
    epub: EpubBook?,
    transport: HttpSyncKvTransport,
    account: String,
    metadataListed: Boolean,
): PublishedBook? {
    val cover = if (epub != null) {
        bookRepository.syncedCoverPath(stagingRoot, epub.coverHref)
    } else {
        resolveSyncImportedCoverPath(bookRepository, stagingRoot)
    }
    epub?.let { bookRepository.saveBookInfo(stagingRoot, it.bookInfo) }
    // The initial listing can predate a deletion or shelf move on another device.
    // Read the current metadata outside the library lock. Legacy archives can lack it.
    val fetched = transport.get(metadataKey(syncId))
    val latest = fetched?.let {
        downloadJson.decodeFromString(HttpSyncMetadataBlob.serializer(), it.body.decodeToString())
    }
    if (latest?.deletedAt != null) return null
    if ((latest == null && metadataListed) || (latest != null && latest.contentType != manifest.format)) {
        throw HttpSyncException(R.string.http_sync_book_changed_elsewhere, "Book metadata changed during download.")
    }
    val placement = latest?.let {
        HttpSyncShelfPlacementRecord(it.shelfName, it.shelfUpdatedAt ?: fetched.lastModified)
    }
    return LibraryPublication.withLock {
        // User deletions take this same lock from staging the marker through removal.
        val pending = HttpSyncDeletedBookStateStore(downloadJson).load(bookRepository.booksDirectory, account)
        if (syncId in pending) return@withLock null
        val installed = bookRepository.loadAllBooks().any { root ->
            bookRepository.loadMetadata(root)?.let(::syncIdForMetadata) == syncId
        }
        if (installed) return@withLock null
        val folder = "http-sync-${UUID.randomUUID()}"
        bookRepository.saveMetadata(
            stagingRoot,
            BookMetadata(
                id = UUID.randomUUID().toString(),
                title = manifest.originalName,
                cover = cover?.inFolder(folder),
                folder = folder,
                lastAccess = 0.0,
                syncId = syncId,
                importedAt = latest?.importedAt,
            ),
        )
        val root = publishSyncImportDirectory(stagingRoot, bookRepository.booksDirectory, folder)
        bookRepository.noteLibraryChange()
        PublishedBook(root, placement)
    }
}

/** Atomically publishes a validated staging directory to a new, collision-free book folder. */
internal fun publishSyncImportDirectory(
    stagingRoot: File,
    booksDirectory: File,
    folder: String = "http-sync-${UUID.randomUUID()}",
): File {
    val target = booksDirectory.resolve(folder)
    check(!target.exists()) { "Sync import destination unexpectedly exists: $target" }
    try {
        Files.move(stagingRoot.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
        Files.move(stagingRoot.toPath(), target.toPath())
    }
    return target
}
