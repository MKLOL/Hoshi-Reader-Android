package moe.antimony.hoshi.features.backup

import moe.antimony.hoshi.features.storage.StorageCleanupWork
import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class HoshiBackupRepository(
    private val filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dictionariesRestored: () -> Unit = {},
) {
    suspend fun exportBooks(contentResolver: ContentResolver, uri: Uri) {
        exportFolder(contentResolver, uri, BackupTarget.Books)
    }

    suspend fun exportBooks(output: OutputStream) {
        exportFolder(BackupTarget.Books, output)
    }

    suspend fun restoreBooks(contentResolver: ContentResolver, uri: Uri) {
        restoreFolder(contentResolver, uri, BackupTarget.Books)
    }

    suspend fun restoreBooks(input: InputStream) {
        restoreFolder(BackupTarget.Books, input)
    }

    suspend fun exportDictionaries(contentResolver: ContentResolver, uri: Uri) {
        exportFolder(contentResolver, uri, BackupTarget.Dictionaries)
    }

    suspend fun exportDictionaries(output: OutputStream) {
        exportFolder(BackupTarget.Dictionaries, output)
    }

    suspend fun restoreDictionaries(contentResolver: ContentResolver, uri: Uri) {
        restoreFolder(contentResolver, uri, BackupTarget.Dictionaries)
    }

    suspend fun restoreDictionaries(input: InputStream) {
        restoreFolder(BackupTarget.Dictionaries, input)
    }

    private suspend fun exportFolder(contentResolver: ContentResolver, uri: Uri, target: BackupTarget) {
        withContext(ioDispatcher) {
            contentResolver.openOutputStream(uri)?.use { output ->
                exportFolder(target, output)
            } ?: error("Unable to open backup destination.")
        }
    }

    private suspend fun exportFolder(target: BackupTarget, output: OutputStream) {
        withContext(ioDispatcher) {
            ZipOutputStream(output.buffered()).use { zip ->
                val root = filesDir.resolve(target.folderName)
                if (!root.isDirectory) return@use
                root.walkTopDown()
                    // The cloud catalogue only mirrors the server, and the next sync rebuilds it.
                    // Restored, its taps would start downloads on a fresh install.
                    .onEnter { it == root || target != BackupTarget.Books || it.name != HttpSyncCloudBooks.DIRECTORY_NAME }
                    .filter { it != root }
                    .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
                    .forEach { file ->
                        val relativePath = file.relativeTo(root).invariantSeparatorsPath
                        val entryName = if (file.isDirectory) "$relativePath/" else relativePath
                        currentCoroutineContext().ensureActive()
                        zip.putNextEntry(ZipEntry(entryName))
                        if (file.isFile) {
                            file.inputStream().use { input -> input.copyRestoreDataTo(zip) }
                        }
                        zip.closeEntry()
                    }
            }
        }
    }

    private suspend fun restoreFolder(contentResolver: ContentResolver, uri: Uri, target: BackupTarget) {
        withContext(ioDispatcher) {
            contentResolver.openInputStream(uri)?.use { input ->
                restoreFolder(target, input)
            } ?: error("Unable to open backup file.")
        }
    }

    private suspend fun restoreFolder(target: BackupTarget, input: InputStream) {
        withContext(ioDispatcher) {
            val destination = filesDir.resolve(target.folderName)
            val archiveFile = filesDir.resolve(".${target.folderName.lowercase()}-restore-${UUID.randomUUID()}.hoshi")
            val tempRoot = filesDir.resolve(".${target.folderName.lowercase()}-restore-${UUID.randomUUID()}")
            archiveFile.delete()
            tempRoot.deleteRecursively()
            check(tempRoot.mkdirs()) { "Unable to create restore directory." }
            val cleanupLease = StorageCleanupWork.hold(tempRoot, archiveFile)
            try {
                val job = currentCoroutineContext()
                val budget = moe.antimony.hoshi.storage.ArchiveBudget(1, Long.MAX_VALUE, (filesDir.usableSpace - 32L * 1024 * 1024).coerceIn(0, 256L shl 30)) { job.ensureActive() }
                archiveFile.outputStream().use { output -> budget.copy(input, output) }
                unzipInto(archiveFile, tempRoot)
                replaceDestinationWithRestoredFolder(target, tempRoot, destination)
            } finally {
                tempRoot.deleteRecursively()
                archiveFile.delete()
                cleanupLease.close()
            }
        }
    }

    private suspend fun replaceDestinationWithRestoredFolder(
        target: BackupTarget,
        restoredFolder: File,
        destination: File,
    ) {
        val job = currentCoroutineContext()
        fun publish() {
            job.ensureActive()
            if (destination.exists()) {
                uniffi.hoshiepub.exchangeDirectories(restoredFolder.path, destination.path)
            } else {
                Files.move(restoredFolder.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        }
        when (target) {
            BackupTarget.Books -> moe.antimony.hoshi.storage.BookCollectionAccess.restore {
                if (moe.antimony.hoshi.features.sync.http.HttpSyncActiveBooks.hasAny()) {
                    throw moe.antimony.hoshi.importing.RestoreWhileReadingException()
                }
                publish()
            }
            BackupTarget.Dictionaries -> synchronized(moe.antimony.hoshi.dictionary.DictionaryRepository.lookupQueryLock) {
                val hadOriginal = destination.exists()
                publish()
                try {
                    dictionariesRestored()
                } catch (error: Exception) {
                    if (hadOriginal) uniffi.hoshiepub.exchangeDirectories(restoredFolder.path, destination.path)
                    else Files.move(destination.toPath(), restoredFolder.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    runCatching(dictionariesRestored).exceptionOrNull()?.let(error::addSuppressed)
                    throw error
                }
            }
        }
    }

    private suspend fun unzipInto(archiveFile: File, destinationRoot: File) {
        val destinationCanonical = destinationRoot.canonicalFile
        val coroutineContext = currentCoroutineContext()
        val budget = moe.antimony.hoshi.storage.ArchiveBudget.forDirectory(destinationRoot, backup = true) { coroutineContext.ensureActive() }
        ZipFile(archiveFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                coroutineContext.ensureActive()
                val entry = entries.nextElement()
                budget.begin(entry)
                val target = destinationCanonical.resolve(entry.name).canonicalFile
                require(target.path == destinationCanonical.path || target.path.startsWith(destinationCanonical.path + File.separator)) {
                    "Unsafe backup entry: ${entry.name}"
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    val checksum = CRC32()
                    val copied = CheckedInputStream(zip.getInputStream(entry), checksum).use { input ->
                        target.outputStream().use { output -> budget.copy(input, output) }
                    }
                    // ZipFile reads the central directory but does not verify entry checksums.
                    // Reject a damaged backup before replacing the existing library.
                    if (copied != entry.size || checksum.value != entry.crc) throw CorruptBackupException()
                }
            }
        }
    }

    private suspend fun InputStream.copyRestoreDataTo(output: OutputStream): Long {
        val coroutineContext = currentCoroutineContext()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
        while (true) {
            coroutineContext.ensureActive()
            val count = read(buffer)
            // A content provider can finish a blocking read after its caller was cancelled.
            coroutineContext.ensureActive()
            if (count < 0) return copied
            output.write(buffer, 0, count)
            copied += count
        }
    }

    private enum class BackupTarget(val folderName: String) {
        Books("Books"),
        Dictionaries("Dictionaries"),
    }
}

/** Kept separate from IO details so restore screens can display their localized failure text. */
class CorruptBackupException : IllegalArgumentException()

fun booksBackupFileName(
    now: Instant = Instant.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val timestamp = DateTimeFormatter
        .ofPattern("yyyy-MM-dd_HH-mm-ss")
        .withZone(zoneId)
        .format(now)
    return "Books_$timestamp.hoshi"
}

fun dictionariesBackupFileName(
    now: Instant = Instant.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val timestamp = DateTimeFormatter
        .ofPattern("yyyy-MM-dd_HH-mm-ss")
        .withZone(zoneId)
        .format(now)
    return "Dictionaries_$timestamp.hoshi"
}
