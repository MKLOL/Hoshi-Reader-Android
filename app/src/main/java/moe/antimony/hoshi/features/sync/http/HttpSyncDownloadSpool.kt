package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.features.storage.StorageCleanupWork
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Resumable payload archives live beside the Books folder, one directory per account and remote
 * key, so a restarted process finds the same bytes. A directory is removed once its archive
 * unpacks; [pruneAfterSync] clears the ones no sync came back for.
 */
internal object HttpSyncDownloadSpool {
    const val DIRECTORY = ".http-sync-downloads"
    const val IMPORT_STAGING_PREFIX = ".http-sync-import-"

    /** Folders the video downloads keep here. */
    const val VIDEO_PREFIX = "video-"

    /** Nobody retried for a week: the book was deleted elsewhere or the account was replaced. */
    val ABANDONED_DOWNLOAD_MILLIS = TimeUnit.DAYS.toMillis(7)

    /** Import staging is never resumed, so a day-old folder was stranded by a killed process. */
    val ABANDONED_STAGING_MILLIS = TimeUnit.DAYS.toMillis(1)

    private val locks = Array(32) { Mutex() }

    /** Held while a download reads or writes the directory named [identity]. */
    fun lockFor(identity: String): Mutex = locks[(identity.hashCode() and Int.MAX_VALUE) % locks.size]

    suspend fun <T> withDownloadDirectory(parent: File, identity: String, block: suspend (File) -> T): T =
        lockFor(identity).withLock {
            val directory = parent.resolve(DIRECTORY).resolve(identity)
            StorageCleanupWork.hold(directory).use {
                check(directory.isDirectory || directory.mkdirs())
                block(directory)
            }
        }

    /**
     * Runs after a sync pass that finished without errors. Every archive the pass still needed was
     * just retried, which restarts its clock, so a returning user resumes rather than re-downloads.
     */
    suspend fun pruneAfterSync(booksDirectory: File) = withContext(Dispatchers.IO) {
        pruneAbandoned(booksDirectory.parentFile ?: booksDirectory)
        HttpSyncUploadSpool.removeLeftovers(booksDirectory)
    }

    /**
     * Removes abandoned archives and import staging under [spoolDir]; a held download is kept.
     * Video downloads clean up after themselves, because one on their list may wait for longer than
     * a week. Without the video player ([videos] false) nobody else removes what they left.
     */
    fun pruneAbandoned(spoolDir: File, now: Long = System.currentTimeMillis(), videos: Boolean = BuildConfig.VIDEO_PLAYER) {
        spoolDir.resolve(DIRECTORY).listFiles()?.forEach { directory ->
            if (videos && directory.name.startsWith(VIDEO_PREFIX)) return@forEach
            if (now - directory.lastActivityMillis() < ABANDONED_DOWNLOAD_MILLIS) return@forEach
            val lock = lockFor(directory.name)
            if (!lock.tryLock()) return@forEach
            try {
                if (now - directory.lastActivityMillis() >= ABANDONED_DOWNLOAD_MILLIS) directory.deleteRecursively()
            } finally {
                lock.unlock()
            }
        }
        spoolDir.listFiles { file -> file.name.startsWith(IMPORT_STAGING_PREFIX) }?.forEach { directory ->
            // Staging paths are unique and claimed before creation. No new job can reuse this path.
            if (StorageCleanupWork.isIdle(directory) && now - directory.lastActivityMillis() >= ABANDONED_STAGING_MILLIS) {
                directory.deleteRecursively()
            }
        }
    }
}

/** The newest modification anywhere in this file or directory tree. */
internal fun File.lastActivityMillis(): Long =
    walkTopDown().maxOfOrNull { it.lastModified() } ?: lastModified()
