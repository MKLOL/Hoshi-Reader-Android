package moe.antimony.hoshi.features.sync.http

import java.io.File
import moe.antimony.hoshi.epub.BookRepository

/**
 * A device that splits a shared slug publishes the new IDs without deleting another
 * device's archive. Suppress only a proven alias. On a fresh device that requires two
 * matching manifests. A peer with just the old copy keeps its folder and saved page.
 */
internal suspend fun BookRepository.resolveLegacyBookAliases(
    localRoots: Map<String, File>,
    metadata: Map<String, HttpSyncMetadataBlob>,
    manifestIds: Set<String>,
    locks: HttpSyncBookLocks,
    manifest: suspend (String) -> HttpSyncPayloadManifest?,
): Map<String, String> {
    val aliases = mutableMapOf<String, String>()
    val retired = readingPositions.quarantinedKeys
    for (old in manifestIds) {
        if (metadata[old]?.deletedAt != null) continue
        val title = metadata[old]?.title ?: manifest(old)?.originalName ?: continue
        if (title.all { it.code <= 127 } || deriveSyncId(title) != old) continue
        val current = deriveSyncId(title, title)?.takeUnless { it == old } ?: continue
        val root = localRoots[old]
        val replacement = localRoots[current]
        if (root == null && old in retired && replacement != null && loadMetadata(replacement)?.title == title) {
            aliases[old] = current
            continue
        }
        // A deletion retains the canonical archive. Its alias must stay hidden too.
        if (current !in manifestIds || (root != null && replacement != null)) continue
        if (metadata[current]?.title?.let { it != title } == true) continue
        val original = manifest(old) ?: continue
        val updated = manifest(current) ?: continue
        if (original.format != updated.format || original.originalName != updated.originalName) continue
        val sameContent = (original.sha256.isNotBlank() && original.sha256 == updated.sha256) ||
            (!original.contentSha256.isNullOrBlank() && original.contentSha256 == updated.contentSha256)
        if (!sameContent) continue
        if (root != null) {
            val moved = locks.withBookLock(root) {
                val book = loadMetadata(root) ?: return@withBookLock false
                if (book.syncId != old || book.title != title) return@withBookLock false
                HttpSyncActiveBooks.runIfInactive(old) {
                    readingPositions.quarantineCollision(old)
                    saveMetadata(root, book.copy(syncId = current))
                    readingPositions.finishSplit(old)
                }
            }
            if (!moved) throw HttpSyncException("Book identity changed or is open. Retry after closing the book.")
        }
        aliases[old] = current
    }
    return aliases
}
