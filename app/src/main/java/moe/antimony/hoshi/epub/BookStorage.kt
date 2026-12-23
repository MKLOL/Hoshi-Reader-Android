package moe.antimony.hoshi.epub

import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class Bookmark(
    val chapterIndex: Int,
    val progress: Double,
    val characterCount: Int,
    val lastModified: Double? = null,
)

@Serializable
data class BookInfo(
    val characterCount: Int,
    val chapterInfo: Map<String, ChapterInfo>,
) {
    @Serializable
    data class ChapterInfo(
        val spineIndex: Int?,
        val currentTotal: Int,
        val chapterCount: Int,
    )
}

@Serializable
data class BookMetadata(
    val id: String,
    // Swift omits these keys entirely when a portable backup has no title or cover.
    val title: String? = null,
    val cover: String? = null,
    val folder: String? = null,
    val lastAccess: Double,
    /** Stable HTTP-sync identity. New imports persist it; legacy records derive it on read. */
    val syncId: String? = null,
    /**
     * RFC 3339 UTC timestamp recording when this book was imported on the current device.
     * Optional for older books written before this field existed; new imports populate it
     * (user-side import in [moe.antimony.hoshi.features.bookshelf.BookshelfRepository],
     * v2 sync import in [moe.antimony.hoshi.features.sync.http.HttpSyncReconciler], and v3
     * sync import in [moe.antimony.hoshi.features.sync.v3.V3Executor]).
     *
     * Used by both sync engines to defeat a stale remote tombstone after a re-import: if
     * the local `importedAt` is strictly greater than the remote metadata's `deletedAt`,
     * the user re-imported the book *after* the deletion was published — the engines
     * overwrite the tombstone instead of deleting the freshly-imported local copy.
     */
    val importedAt: String? = null,
    val renamedTitle: String? = null,
    /** Explicit local open. A payload import can also set lastAccess. */
    val lastOpenedAt: Double? = null,
) {
    val displayTitle: String
        get() = renamedTitle?.takeIf { it.isNotBlank() } ?: title.orEmpty()
}

@Serializable
data class BookShelf(
    val name: String,
    val bookIds: List<String>,
)

/** These shelves with [bookIds] on [shelfName] only, which is added when missing; null takes them off every shelf. */
internal fun List<BookShelf>.placing(bookIds: Set<String>, shelfName: String?): List<BookShelf> {
    val name = shelfName?.trim()?.takeIf { it.isNotEmpty() }
    val placed = map { shelf ->
        val others = shelf.bookIds.filterNot { it in bookIds }
        shelf.copy(bookIds = if (shelf.name == name) others + bookIds else others)
    }
    return if (name == null || any { it.name == name }) placed else placed + BookShelf(name, bookIds.toList())
}

/** The book's folder is gone: deleted here or, through sync, on another device. */
internal class BookUnavailableException : java.io.IOException("The book is no longer on this device.")

data class BookEntry(
    val root: File,
    val metadata: BookMetadata,
    val bookmarkTime: Double? = null,
) {
    val displayTitle: String
        get() = metadata.displayTitle.ifBlank { root.name }
}

/** Older imports recorded lastAccess and importedAt together, then changed only lastAccess on open. */
internal fun BookMetadata.recordedOpen(): Double? = lastOpenedAt?.takeIf { it.isFinite() && it > 0 } ?: importedAt?.let {
    val imported = moe.antimony.hoshi.features.sync.http.rfc3339ToAppleSeconds(it)
    lastAccess.takeIf { time -> imported > 0 && time.isFinite() && time > imported + 1.0 }
}

enum class BookSortOption {
    Recent,
    Title,
}
