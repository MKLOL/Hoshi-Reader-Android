package moe.antimony.hoshi.storage

import moe.antimony.hoshi.importing.ArchiveLimitException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry

/** Left free by everything that fills the storage at once, so that reading progress can still be saved. */
internal const val STORAGE_RESERVE_BYTES = 32L * 1024 * 1024

/** Counts actual inflated bytes, including streams whose headers omit or understate the size. */
internal class ArchiveBudget(
    private val maxEntries: Int,
    private val maxEntryBytes: Long,
    private val maxBytes: Long,
    private val checkActive: () -> Unit = {},
) {
    private var entries = 0
    private var bytes = 0L
    private val buffer = ByteArray(64 * 1024)

    fun begin(entry: ZipEntry) {
        checkActive()
        if (++entries > maxEntries) throw ArchiveLimitException()
        if (entry.size > minOf(maxEntryBytes, maxBytes - bytes)) throw ArchiveLimitException()
        require(!entry.isDirectory || entry.size <= 0) { "Invalid directory entry" }
    }

    fun copy(input: InputStream, output: OutputStream): Long {
        var count = 0L
        while (true) {
            checkActive()
            val read = input.read(buffer)
            checkActive()
            if (read < 0) return count
            if (read > maxEntryBytes - count || read > maxBytes - bytes) throw ArchiveLimitException()
            output.write(buffer, 0, read)
            bytes += read
            count += read
        }
    }

    companion object {
        private const val GIB = 1024L * 1024 * 1024
        const val ENTRY_LIMIT = 8 * GIB
        fun forBackupExport(entryLimit: Long = ENTRY_LIMIT, checkActive: () -> Unit = {}) =
            ArchiveBudget(1_000_000, entryLimit, 256 * GIB, checkActive)

        fun forDirectory(root: File, backup: Boolean = false, checkActive: () -> Unit = {}): ArchiveBudget {
            val available = (root.usableSpace - STORAGE_RESERVE_BYTES).coerceAtLeast(0)
            return ArchiveBudget(if (backup) 1_000_000 else 100_000, ENTRY_LIMIT,
                minOf(available, (if (backup) 256 else 16) * GIB), checkActive)
        }
    }
}
