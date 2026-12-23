package moe.antimony.hoshi.features.backup

import moe.antimony.hoshi.features.storage.StorageCleanupWork
import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import moe.antimony.hoshi.dictionary.DictionaryIndex
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.RESTORED_POSITION_STORE
import moe.antimony.hoshi.epub.recordedOpen
import moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks
import moe.antimony.hoshi.storage.ArchiveBudget
import moe.antimony.hoshi.storage.writeSidecarAtomically
import java.io.IOException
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
    private val maxEntryBytes: Long = ArchiveBudget.ENTRY_LIMIT,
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
            val root = filesDir.resolve(target.folderName)
            validateContents(root, target)
            val job = currentCoroutineContext()
            val budget = ArchiveBudget.forBackupExport(maxEntryBytes) { job.ensureActive() }
            // zip.close() normally writes the central directory even if reading the source
            // failed. Only finalize after every entry was read and the job is still active.
            BackupZip(output.buffered()).use { zip ->
                root.walkTopDown()
                    .onFail { _, error -> throw error }
                    .onEnter { it == root || it.parentFile != root || target != BackupTarget.Books ||
                        !skipBookState(it) }
                    .filter { it != root && !(target == BackupTarget.Books && it.parentFile == root && skipBookState(it)) }
                    .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
                    .forEach { file ->
                        val relativePath = file.relativeTo(root).invariantSeparatorsPath
                        val directory = file.isDirectory
                        val entry = ZipEntry(if (directory) "$relativePath/" else relativePath)
                        budget.begin(entry)
                        zip.putNextEntry(entry)
                        if (!directory) {
                            val length = file.length()
                            val copied = file.inputStream().use { input -> budget.copy(input, zip) }
                            if (copied != length) throw IOException("Backup source changed during copy")
                        }
                        zip.closeEntry()
                    }
                job.ensureActive()
                zip.complete = true
            }
        }
    }

    private class BackupZip(output: OutputStream) : ZipOutputStream(output) {
        var complete = false
        override fun finish() {
            if (complete) super.finish()
        }
    }

    // Portable archives contain book sidecars, never an installation's identity or pending writes.
    private fun skipBookState(entry: File): Boolean {
        val name = entry.name
        if (name == RESTORED_POSITION_STORE) {
            if (entry.isDirectory) throw CorruptBackupException()
            return true
        }
        if (!name.startsWith(".http_sync_")) return false
        if (!entry.isDirectory) return name != ".http_sync_shelf_state.json"
        // Only the cloud catalogue is a directory. Older imports can have sync-prefixed
        // titles. Refuse an ambiguous catalogue instead of silently dropping a book.
        if (name != HttpSyncCloudBooks.DIRECTORY_NAME) return false
        if (entry.resolve("metadata.json").exists()) throw CorruptBackupException()
        return true
    }

    private val records = Json { ignoreUnknownKeys = true }

    private inline fun <reified T> File.readRecord(): T {
        if (!isFile || length() !in 1..(4L shl 20)) throw CorruptBackupException()
        return try {
            records.decodeFromString<T>(readText())
        } catch (_: IllegalArgumentException) {
            throw CorruptBackupException()
        }
    }

    private fun validateContents(root: File, target: BackupTarget) {
        val directories = root.listFiles()?.filter { dir ->
            dir.isDirectory && (!dir.name.startsWith(".") ||
                (target == BackupTarget.Books && !skipBookState(dir) && dir.resolve("metadata.json").isFile &&
                    dir.resolve("metadata.json").readRecord<BookMetadata>().folder == dir.name))
        }.orEmpty()
        if (directories.isEmpty()) throw CorruptBackupException()
        val matches = when (target) {
            BackupTarget.Books -> directories.all { dir ->
                dir.resolve("metadata.json").readRecord<BookMetadata>().id.isNotBlank()
            }
            BackupTarget.Dictionaries -> {
                val dictionaries = directories.flatMap { dir ->
                    if (DictionaryType.entries.none { it.directoryName == dir.name } || dir.resolve("metadata.json").exists()) {
                        throw CorruptBackupException()
                    }
                    dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: throw CorruptBackupException()
                }
                dictionaries.isNotEmpty() && dictionaries.all { dir ->
                    dir.resolve("index.json").readRecord<DictionaryIndex>().title.isNotBlank()
                }
            }
        }
        if (!matches) throw CorruptBackupException()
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
                val budget = ArchiveBudget(1, Long.MAX_VALUE, (filesDir.usableSpace - 32L * 1024 * 1024).coerceIn(0, 256L shl 30)) { job.ensureActive() }
                archiveFile.outputStream().use { output -> budget.copy(input, output) }
                unzipInto(archiveFile, tempRoot)
                validateContents(tempRoot, target)
                if (target == BackupTarget.Books) {
                    // A fresh generation is part of the same atomic swap as the restored
                    // bookmark files. A failed swap keeps the old journal and its outbox.
                    tempRoot.listFiles().orEmpty().filter(::skipBookState).forEach {
                        if (!it.deleteRecursively()) throw CorruptBackupException()
                    }
                    tempRoot.resolve(RESTORED_POSITION_STORE).writeText(UUID.randomUUID().toString())
                    markBooksImportedNow(tempRoot)
                }
                replaceDestinationWithRestoredFolder(target, tempRoot, destination)
            } finally {
                tempRoot.deleteRecursively()
                archiveFile.delete()
                cleanupLease.close()
            }
        }
    }

    /**
     * Restoring a book is importing it again. With its old date, sync would apply a deletion made
     * since the backup and remove the book that was just brought back. The record is edited as
     * JSON, so fields only the iOS app writes stay in it.
     */
    private fun markBooksImportedNow(books: File) {
        val now = Instant.now().toString()
        for (file in books.listFiles().orEmpty().filter { it.isDirectory }.map { it.resolve("metadata.json") }) {
            if (!file.isFile) continue
            val text = file.readText()
            val book = records.decodeFromString<BookMetadata>(text)
            val stamped = records.parseToJsonElement(text).jsonObject.toMutableMap()
            stamped["importedAt"] = JsonPrimitive(now)
            // Older records tell an opened book from an unopened one by the two dates together.
            book.recordedOpen()?.let { stamped["lastOpenedAt"] = JsonPrimitive(it) }
            writeSidecarAtomically(file, records.encodeToString(JsonObject.serializer(), JsonObject(stamped)))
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
        val budget = ArchiveBudget.forDirectory(destinationRoot, backup = true) { coroutineContext.ensureActive() }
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
