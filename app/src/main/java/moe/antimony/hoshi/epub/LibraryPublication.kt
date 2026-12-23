package moe.antimony.hoshi.epub

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One book at a time becomes visible in `Books/`, whether it was imported here or downloaded by
 * sync. Holding this between looking at the installed books and the rename that adds one keeps an
 * import and a download of the same book from both landing, and two books from taking one folder
 * or one sync identity. Process-wide: several repositories can exist over the same folder.
 *
 * Do the slow work (downloading, unpacking, hashing) before taking it. It is not reentrant.
 */
internal object LibraryPublication {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}

/** The book an import left in the library. */
data class BookImport(
    val root: java.io.File,
    /** The library already held exactly this book; its files were left alone. */
    val alreadyInstalled: Boolean = false,
)

/** The user chose this book's file again, which is newer than any deletion made before now. */
internal fun BookMetadata.importedAgain(now: java.time.Instant = java.time.Instant.now()): BookMetadata =
    // Older records tell an opened book from an unopened one by the two dates together.
    copy(importedAt = now.toString(), lastOpenedAt = recordedOpen())
