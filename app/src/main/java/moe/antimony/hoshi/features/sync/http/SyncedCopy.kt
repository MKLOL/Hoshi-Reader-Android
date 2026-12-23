package moe.antimony.hoshi.features.sync.http

import java.io.File
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE

/**
 * Whether [root] has a book in it and not only its record. A backup can bring back a record whose
 * files were damaged. Uploaded as a book, it failed to open, and to sync, on every other device.
 */
internal fun holdsBook(root: File): Boolean =
    root.resolve("META-INF/container.xml").length() > 0 || root.resolve(MOKURO_SIDECAR_FILE).length() > 0

/**
 * The one of several books with the same sync identity that sync means. Builds up to 1.2.5 could
 * leave two. With the engine exchanging one of them and the shared map naming the other, two open
 * devices ran full syncs without end, so everything in sync has to ask here.
 *
 * The copy the server has goes first: it needs no transfer, and no other copy is replaced by it.
 * Then one waiting to be uploaded. The rest is a fixed order and not the shelf's, where opening the
 * other copy would make that one the synced book. The copies left out stay as they are.
 */
internal fun syncedCopy(copies: List<File>, remoteSha: String?): File {
    copies.singleOrNull()?.let { return it }
    val codec = HttpSyncPayloadCodec()
    val whole = copies.filter(::holdsBook).ifEmpty { copies }.sortedBy { it.name }
    return whole.firstOrNull { remoteSha != null && codec.cachedPayloadSha(it) == remoteSha }
        ?: whole.firstOrNull(codec::hasPayloadContentDirty)
        ?: whole.first()
}

/** The folder of every installed book the shared map speaks about, by identity; [remote] is that map. */
internal fun syncedBooks(entries: List<BookEntry>, remote: Map<String, String>): Map<String, File> =
    entries.filter { holdsBook(it.root) }
        .mapNotNull { entry -> syncIdForMetadata(entry.metadata)?.let { it to entry.root } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (syncId, copies) -> syncedCopy(copies, remote[syncId]) }
