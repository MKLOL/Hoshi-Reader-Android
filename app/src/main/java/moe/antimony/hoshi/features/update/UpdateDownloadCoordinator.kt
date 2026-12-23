package moe.antimony.hoshi.features.update

import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class UpdateTransferSnapshot(
    val status: UpdateDownloadRecordStatus,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long = -1,
    val pauseReason: UpdateDownloadPauseReason? = null,
)

internal interface UpdateDownloadBackend {
    fun query(downloadId: Long): UpdateTransferSnapshot?
    fun enqueue(update: AvailableUpdate, url: String, target: File): Long
    fun remove(downloadId: Long)
}

/** Reconciles persisted state with the system download, including after a missed broadcast. */
internal class UpdateDownloadCoordinator(
    private val store: UpdateDownloadStore,
    private val backend: UpdateDownloadBackend,
    private val directory: File?,
    private val verified: File,
    private val acceptsArchive: (File, UpdateDownloadRecord) -> Boolean,
    private val acceptsUrl: (String) -> Boolean = ::isHttpsUpdateUrl,
    private val storageUnavailable: () -> String,
) : UpdateDownloadController {
    override suspend fun statusFor(update: AvailableUpdate): UpdateDownloadStatus = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            val record = refreshLocked() ?: return@withLock UpdateDownloadStatus.None
            when {
                !record.matches(update) -> UpdateDownloadStatus.None
                record.status == UpdateDownloadRecordStatus.Downloaded -> UpdateDownloadStatus.Downloaded(file(record))
                record.status.isInFlight && record.downloadId != null -> UpdateDownloadStatus.Downloading(record.downloadId)
                else -> UpdateDownloadStatus.None
            }
        }
    }

    suspend fun refresh(downloadId: Long? = null): UpdateDownloadRecord? = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            if (downloadId != null && store.load()?.downloadId != downloadId) return@withLock store.load()
            refreshLocked()
        }
    }

    private suspend fun refreshLocked(): UpdateDownloadRecord? {
        val record = store.load() ?: return null
        val downloaded = UpdateDownloadRecordStatus.Downloaded
        if (!record.status.isInFlight && record.status != downloaded) return record
        val target = file(record)
        val staging = directory?.let { File(it, record.fileName) }
        // A crash after promotion can leave only the private copy. Verify it independently
        // of the system download row, including when that row has already disappeared.
        if (record.downloadUrl?.let(acceptsUrl) == true &&
            record.downloadIsInstallable(target) && acceptsArchive(target, record)
        ) {
            if (record.status != downloaded) {
                store.updateTransfer(record, UpdateTransferSnapshot(downloaded, target.length(), target.length()))
                staging?.delete()
            }
            return store.load()
        }

        var snapshot = if (record.status == downloaded) UpdateTransferSnapshot(downloaded)
        else record.downloadId?.let(backend::query) ?: UpdateTransferSnapshot(UpdateDownloadRecordStatus.Failed)
        val completed = snapshot.status == downloaded
        if (completed) {
            snapshot = if (promote(record, staging, target)) {
                UpdateTransferSnapshot(downloaded, target.length(), target.length())
            } else {
                // A corrupt private copy must not leave the UI stuck on Install.
                record.downloadId?.let(backend::remove)
                snapshot.copy(status = UpdateDownloadRecordStatus.Failed)
            }
        }
        store.updateTransfer(record, snapshot)
        // Either copied to private storage or unusable. Do not keep a second full APK.
        if (completed) staging?.delete()
        return store.load()
    }

    override suspend fun enqueue(update: AvailableUpdate): Long = start(update, retry = false)

    suspend fun retry(update: AvailableUpdate): Long = start(update, retry = true)

    private suspend fun start(update: AvailableUpdate, retry: Boolean): Long = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            check(update.edition == store.edition.first())
            val previous = refreshLocked()
            if (previous?.matches(update) == true && previous.downloadId != null) {
                // A verified APK is never replaced: a Retry tap can land after the poll above
                // promoted the transfer it was aimed at to Downloaded.
                if (previous.status == UpdateDownloadRecordStatus.Downloaded) return@withLock previous.downloadId
                if (!retry && previous.status.isInFlight) return@withLock previous.downloadId
            }

            val failedUrl = previous?.takeIf { it.matches(update) && (retry || it.status == UpdateDownloadRecordStatus.Failed) }
                ?.downloadUrl
            val url = update.downloadUrlAfterFailed(failedUrl)
            require(acceptsUrl(url))
            val directory = directory ?: throw IOException(storageUnavailable())
            // Removal requests asynchronous writer shutdown. Its final cleanup may still
            // delete the old destination, so every transfer needs a different file name.
            previous?.downloadId?.let(backend::remove)
            val target = File(directory, "Hoshi-Reader-update-${UUID.randomUUID()}.apk")
            directory.mkdirs()
            directory.listFiles { item -> item.isFile && item.extension.equals("apk", ignoreCase = true) }
                ?.forEach { it.delete() }
            verified.listFiles()?.filter { it.extension == "apk" }?.forEach { it.delete() }
            val id = backend.enqueue(update, url, target)
            // Navigating away immediately after enqueue must not leave an untracked system download.
            withContext(NonCancellable) {
                try {
                    store.saveDownloading(update, target.name, id, url)
                } catch (error: Exception) {
                    backend.remove(id)
                    throw error
                }
            }
            id
        }
    }

    suspend fun cancel(downloadId: Long) = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            // About offers Cancel for in-flight transfers only, but the tap can land after a
            // refresh promoted the same id to Downloaded. Never discard a verified APK.
            val record = store.load()?.takeIf { it.downloadId == downloadId && it.status.isInFlight }
                ?: return@withLock
            backend.remove(downloadId)
            withContext(NonCancellable) {
                record.toAvailableUpdate()?.let { store.saveAvailable(it) } ?: store.clear()
            }
        }
    }

    /**
     * Saves which edition this device wants. A transfer or verified APK of the other edition is
     * removed first, so nothing is left that could still be offered for installation.
     */
    suspend fun chooseEdition(edition: AppEdition) = withContext(Dispatchers.IO + NonCancellable) {
        transferMutex.withLock {
            store.load()?.takeIf { it.edition != edition }?.let(::discard)
            store.chooseEdition(edition)
        }
    }

    private fun discard(record: UpdateDownloadRecord) {
        record.downloadId?.let(backend::remove)
        file(record).delete()
    }

    suspend fun discardInstalledUpdate(currentVersionName: String) = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            val currentVersion = AppVersion.parse(currentVersionName) ?: return@withLock
            val record = store.load() ?: return@withLock
            val downloadVersion = AppVersion.parse(record.versionName) ?: return@withLock
            // Installing the other edition by hand also changes which one this device follows.
            if (record.edition == store.edition.first() &&
                downloadVersion.replaces(currentVersion, record.edition, store.installedEdition)
            ) return@withLock
            // A manual upgrade may leave a paused request with an incomplete, unparseable APK.
            discard(record)
            store.clear(record)
        }
    }

    private fun file(record: UpdateDownloadRecord): File = File(verified, record.fileName)

    private fun promote(record: UpdateDownloadRecord, source: File?, destination: File): Boolean {
        if (source == null || !source.isFile || record.downloadUrl?.let(acceptsUrl) != true) return false
        verified.mkdirs()
        val temp = try { File.createTempFile("apk-", ".apk", verified) } catch (_: IOException) { return false }
        return try {
            source.inputStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        size += read
                        if (size > 1024L * 1024 * 1024) return false
                        output.write(buffer, 0, read)
                    }
                }
            }
            record.downloadIsInstallable(temp) && acceptsArchive(temp, record) &&
                temp.renameTo(destination)
        } catch (_: IOException) {
            false
        } finally {
            temp.delete()
        }
    }

    private companion object {
        // UI, startup reconciliation, workers and the completion receiver create separate adapters.
        val transferMutex = Mutex()
    }
}

internal fun isHttpsUpdateUrl(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() && uri.userInfo == null
}.getOrDefault(false)

internal fun UpdateDownloadRecord.downloadIsInstallable(file: File): Boolean {
    if (!file.isFile || file.length() == 0L) return false
    return try {
        val expected = sha256
        if (expected != null) {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)
        } else {
            // Unverifiable mirrors remain rejected; only the canonical GitHub origin is trusted.
            val host = downloadUrl?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }
            host == "github.com" || host == "api.github.com" || host == "objects.githubusercontent.com"
        }
    } catch (_: IOException) {
        false
    }
}
