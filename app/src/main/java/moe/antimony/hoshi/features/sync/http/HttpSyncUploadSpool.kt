package moe.antimony.hoshi.features.sync.http

import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import moe.antimony.hoshi.features.storage.StorageCleanupWork

/**
 * Archives being sent, beside the Books folder. Builds up to 1.2.5 packed them inside it, where
 * the leftover of a stopped upload took a book's size unseen and went into every backup.
 */
internal object HttpSyncUploadSpool {
    const val DIRECTORY = ".http-sync-uploads"
    private const val OLD_PREFIX = "hoshi-sync-upload-"

    /** Every archive in use is held; this only spares one another process just started writing. */
    private val LEFTOVER_MILLIS = TimeUnit.MINUTES.toMillis(10)

    /** Runs [block] with an empty file to pack a book into; the file is gone afterwards. */
    suspend fun <T> withArchive(booksDirectory: File, block: suspend (File) -> T): T {
        removeLeftovers(booksDirectory)
        val directory = directory(booksDirectory)
        val archive = directory.resolve("${UUID.randomUUID()}.zip")
        return StorageCleanupWork.hold(archive).use {
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "Unable to create $directory" }
            try {
                block(archive)
            } finally {
                archive.delete()
            }
        }
    }

    /** An archive is packed anew for every upload, so one that outlived its upload is of no use. */
    fun removeLeftovers(booksDirectory: File, now: Long = System.currentTimeMillis()) {
        val unused = directory(booksDirectory).listFiles().orEmpty().filter { now - it.lastModified() >= LEFTOVER_MILLIS }
        for (archive in unused + booksDirectory.listFiles().orEmpty().filter(::isLeftover)) {
            StorageCleanupWork.ifIdle(archive) { archive.delete() }
        }
    }

    /** Whether [file], directly in the Books folder, is what an older build left of an upload. */
    fun isLeftover(file: File): Boolean = file.name.startsWith(OLD_PREFIX) && file.name.endsWith(".zip") && file.isFile

    private fun directory(booksDirectory: File): File = (booksDirectory.parentFile ?: booksDirectory).resolve(DIRECTORY)
}
