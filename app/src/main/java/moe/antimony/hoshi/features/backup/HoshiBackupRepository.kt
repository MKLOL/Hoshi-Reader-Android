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
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.RESTORED_POSITION_STORE
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.epub.recordedOpen
import moe.antimony.hoshi.epub.storableFolderName
import moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks
import moe.antimony.hoshi.features.sync.http.HttpSyncUploadSpool
import moe.antimony.hoshi.features.sync.http.isValidSyncId
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.mokuro.MokuroBookParser
import moe.antimony.hoshi.storage.ArchiveBudget
import moe.antimony.hoshi.storage.PickedDocument
import moe.antimony.hoshi.storage.STORAGE_RESERVE_BYTES
import moe.antimony.hoshi.storage.UserDocument
import moe.antimony.hoshi.storage.isSidecarTemporaryFile
import moe.antimony.hoshi.storage.replaceContent
import moe.antimony.hoshi.storage.writeSidecarAtomically
import java.io.EOFException
import java.io.FileNotFoundException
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
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class HoshiBackupRepository(
    private val filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dictionariesRestored: () -> Unit = {},
    private val maxEntryBytes: Long = ArchiveBudget.ENTRY_LIMIT,
    /** Cancels a running sync, which would otherwise hold up a restore until its last transfer. */
    private val stopSync: () -> Unit = {},
) {
    /** Returns whether the saved file could be checked (see [replaceContent]). */
    suspend fun exportBooks(contentResolver: ContentResolver, uri: Uri): Boolean =
        exportBooks(PickedDocument(contentResolver, uri))

    internal suspend fun exportBooks(document: UserDocument): Boolean = exportFolder(document, BackupTarget.Books)

    suspend fun exportBooks(output: OutputStream) {
        exportFolder(BackupTarget.Books, output)
    }

    /** Cancelling changes nothing until [beforeReplacing] has returned. From then on it is too late to. */
    suspend fun restoreBooks(contentResolver: ContentResolver, uri: Uri, beforeReplacing: suspend () -> Unit = {}): BackupRestoreReport =
        restoreFolder(contentResolver, uri, BackupTarget.Books, beforeReplacing)

    suspend fun restoreBooks(input: InputStream, beforeReplacing: suspend () -> Unit = {}): BackupRestoreReport =
        restoreFolder(BackupTarget.Books, input, beforeReplacing)

    /** Like [exportBooks]. */
    suspend fun exportDictionaries(contentResolver: ContentResolver, uri: Uri): Boolean =
        exportFolder(PickedDocument(contentResolver, uri), BackupTarget.Dictionaries)

    suspend fun exportDictionaries(output: OutputStream) {
        exportFolder(BackupTarget.Dictionaries, output)
    }

    /** Like [restoreBooks]. */
    suspend fun restoreDictionaries(contentResolver: ContentResolver, uri: Uri, beforeReplacing: suspend () -> Unit = {}): BackupRestoreReport =
        restoreFolder(contentResolver, uri, BackupTarget.Dictionaries, beforeReplacing)

    suspend fun restoreDictionaries(input: InputStream): BackupRestoreReport = restoreFolder(BackupTarget.Dictionaries, input) {}

    private suspend fun exportFolder(document: UserDocument, target: BackupTarget): Boolean =
        withContext(ioDispatcher) {
            // Opening the document empties it. With nothing to back up, an older backup the user
            // chose to replace is still the better one.
            val leftOut = unfinishedEntries(target)
            document.replaceContent { output -> writeArchive(target, leftOut, output) }
        }

    private suspend fun exportFolder(target: BackupTarget, output: OutputStream) {
        withContext(ioDispatcher) { writeArchive(target, unfinishedEntries(target), output) }
    }

    /** What a backup of [target] leaves out. Refuses a collection without anything to back up. */
    private fun unfinishedEntries(target: BackupTarget): Set<File> = filesDir.resolve(target.folderName).let { root ->
        when (target) {
            BackupTarget.Books -> unfinishedBookEntries(root)
            BackupTarget.Dictionaries -> unfinishedDictionaryEntries(root)
        }
    }

    private suspend fun writeArchive(target: BackupTarget, leftOut: Set<File>, output: OutputStream) {
        withContext(ioDispatcher) {
            val root = filesDir.resolve(target.folderName)
            val job = currentCoroutineContext()
            val budget = ArchiveBudget.forBackupExport(maxEntryBytes) { job.ensureActive() }
            // zip.close() normally writes the central directory even if reading the source
            // failed. Only finalize after every entry was read and the job is still active.
            BackupZip(output.buffered()).use { zip ->
                root.walkTopDown()
                    .onFail { directory, error -> if (!isDeletedBook(directory, root)) throw error }
                    .onEnter { it !in leftOut }
                    .filter { it != root && it !in leftOut }
                    .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
                    .forEach { file ->
                        val relativePath = file.relativeTo(root).invariantSeparatorsPath
                        val directory = file.isDirectory
                        // Opened before its entry starts, so the size and the bytes are one file's
                        // even when a sidecar is replaced meanwhile.
                        val source = if (directory) null else try {
                            file.inputStream()
                        } catch (missing: FileNotFoundException) {
                            // Deleted since the listing, with its book. Anything else missing
                            // would leave a book in the archive that cannot be opened.
                            if (isDeletedBook(file, root)) return@forEach
                            throw missing
                        }
                        source.use { input ->
                            val entry = ZipEntry(if (directory) "$relativePath/" else relativePath)
                            budget.begin(entry)
                            zip.putNextEntry(entry)
                            if (input != null) {
                                val length = input.channel.size()
                                if (budget.copy(input, zip) != length) throw IOException("Backup source changed during copy")
                            }
                            zip.closeEntry()
                        }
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

    /** The record of the book in [folder], or null when it has none that can be read. */
    private fun bookRecord(folder: File): BookMetadata? = try {
        folder.resolve(BOOK_RECORD).readRecord<BookMetadata>().takeIf { it.id.isNotBlank() }
    } catch (_: CorruptBackupException) {
        null
    }

    private fun isDictionary(folder: File): Boolean = try {
        folder.resolve(DICTIONARY_RECORD).readRecord<DictionaryIndex>().title.isNotBlank()
    } catch (_: CorruptBackupException) {
        false
    }

    /** Folders the shelf would show. A name with a leading dot is only a book when its record says so. */
    private fun bookFolders(root: File): List<File> = root.listFiles().orEmpty().filter { folder ->
        !skipBookState(folder) && folder.isDirectory &&
            (!folder.name.startsWith(".") || bookRecord(folder)?.folder == folder.name)
    }

    private fun File.folders(): List<File> = listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }

    /** Metadata, a container or a cover alone cannot establish that the backup is complete. */
    private fun opensAsBook(folder: File): Boolean = try {
        when (bookContentType(folder)) {
            ContentType.Epub -> EpubBookParser().hasCompleteSpine(folder)
            ContentType.Mokuro -> {
                val root = folder.canonicalFile
                MokuroBookParser().parse(folder).pages.all { page ->
                    val image = root.resolve(page.imagePath).canonicalFile
                    image.toPath().startsWith(root.toPath()) && image.isFile && image.length() > 0
                }
            }
        }
    } catch (_: Exception) {
        false
    }

    /** What is of no use after a restore: this device's sync state, and work the app never finished. */
    private fun unfinishedBookEntries(root: File): Set<File> {
        val entries = root.listFiles() ?: throw NothingToBackUpException()
        val books = bookFolders(root)
        val unfinished = books.filter { !it.resolve(BOOK_RECORD).exists() && !opensAsBook(it) }
        if (books.size == unfinished.size) throw NothingToBackUpException()
        return unfinished.toSet() + entries.filter {
            skipBookState(it) || it.isFile && (it.isSidecarTemporaryFile() || HttpSyncUploadSpool.isLeftover(it))
        }
    }

    private fun unfinishedDictionaryEntries(root: File): Set<File> {
        val (kinds, others) = root.listFiles().orEmpty().filter { it.isDirectory }
            .partition { folder -> DictionaryType.entries.any { it.directoryName == folder.name } }
        val (dictionaries, unfinished) = kinds.flatMap { it.listFiles().orEmpty().asList() }.filter { it.isDirectory }
            .partition { !it.name.startsWith(".") && isDictionary(it) }
        if (dictionaries.isEmpty()) throw NothingToBackUpException()
        return (others + unfinished).toSet()
    }

    /** [file]'s whole book (or the loose file itself) was deleted while the backup was written. */
    private fun isDeletedBook(file: File, root: File): Boolean =
        !generateSequence(file) { it.parentFile }.first { it.parentFile == root || it == root }.exists()

    /**
     * Makes an unpacked library usable: one damaged book must not keep all the others from being
     * restored. The restore replaces everything on this device, so an intact copy in [live] takes
     * a damaged one's place. Refuses what is not a library, or holds more than one.
     */
    private fun prepareBooks(restored: File, live: File): BackupRestoreReport {
        // Finder adds it when someone unpacks and packs a backup again.
        restored.resolve("__MACOSX").deleteRecursively()
        val folders = bookFolders(restored)
        val records = folders.associateWith(::bookRecord)
        val dictionaries = folders.any { folder ->
            DictionaryType.entries.any { it.directoryName == folder.name } && !folder.resolve(BOOK_RECORD).exists() &&
                folder.folders().any { it.resolve(DICTIONARY_RECORD).isFile }
        }
        if (dictionaries || records.values.all { it == null }) throw CorruptBackupException()

        val damaged = folders.filterTo(mutableSetOf()) { records[it] == null || !opensAsBook(it) }
        if (damaged.isEmpty()) return BackupRestoreReport()
        val localFolders = live.takeIf { it.isDirectory }?.let(::bookFolders).orEmpty()
        val installed = localFolders.mapNotNull { folder -> bookRecord(folder)?.let { folder to it } }
        // A local ID can be identical to a different book's title-derived sync key.
        val complete = records.filterKeys { it !in damaged }.values.filterNotNull()
        val bookIds = complete.mapTo(mutableSetOf()) { it.id }
        val syncIds = complete.mapNotNullTo(mutableSetOf(), ::syncIdForMetadata)
        val kept = mutableListOf<String>()
        val lost = mutableListOf<String>()
        for (folder in damaged) {
            val record = records[folder]
            // Check only a matching installed copy, never parse the entire live library.
            val explicitKey = record?.syncId?.takeIf(::isValidSyncId)
            val syncId = record?.let(::syncIdForMetadata)
            val copy = installed.firstOrNull { (root, book) ->
                record != null && book.id == record.id && opensAsBook(root)
            } ?: installed.firstOrNull { (root, book) ->
                syncId != null && syncIdForMetadata(book) == syncId &&
                    (explicitKey != null || (root.name == folder.name && book.title == record.title)) && opensAsBook(root)
            } ?: installed.firstOrNull { (root, _) ->
                // A folder name alone is useful only if the backup lost its identity entirely.
                record == null && root.name == folder.name && opensAsBook(root)
            }
            if (copy != null) {
                val (root, book) = copy
                folder.removeFromRestore()
                // The backup may hold the same book again, undamaged, in another folder.
                val restoredId = record?.id ?: book.id
                if (book.id in bookIds || restoredId in bookIds ||
                    book.syncId?.takeIf(::isValidSyncId)?.let { it in syncIds } == true) continue
                // A different book in the archive may already occupy the local folder name.
                val target = restored.resolve(root.name).takeUnless { it.exists() } ?: folder
                if (!root.copyRecursively(target)) throw IOException("Unable to keep ${root.name}")
                // A cross-device copy has a different local ID. Shelves in the backup use its original ID.
                if (target.name != root.name || restoredId != book.id) renameBookRecord(target, root.name, restoredId)
                bookIds += book.id
                bookIds += restoredId
                syncIdForMetadata(book)?.let { syncIds += it }
                kept += book.displayTitle.ifBlank { root.name }
            } else if (record != null) {
                // Without its files it still carries the position and the reading history.
                lost += record.displayTitle.ifBlank { folder.name }
            } else if (!opensAsBook(folder)) {
                // Without a record it was never on the shelf, so only a damaged one is reported.
                if (folder.resolve(BOOK_RECORD).exists()) lost += folder.name
                folder.removeFromRestore()
            }
            // A whole book without a readable record stays: the shelf writes it a new one.
        }
        // Position-only archives are useful on an empty device. They must never replace
        // a readable library with no readable books, even when their metadata survived.
        if (complete.isEmpty() && kept.isEmpty() &&
            folders.none { records[it] == null && opensAsBook(it) } && localFolders.any(::opensAsBook)
        ) throw CorruptBackupException()
        return BackupRestoreReport(kept.sorted(), lost.sorted())
    }

    private fun prepareDictionaries(restored: File, live: File): BackupRestoreReport {
        restored.resolve("__MACOSX").deleteRecursively()
        val kinds = restored.folders()
        if (kinds.any { kind -> DictionaryType.entries.none { it.directoryName == kind.name } || kind.resolve(BOOK_RECORD).exists() }) {
            throw CorruptBackupException()
        }
        val (complete, damaged) = kinds.flatMap { it.folders() }.partition(::isDictionary)
        if (complete.isEmpty()) throw CorruptBackupException()
        val (kept, lost) = damaged.partition { folder ->
            val installed = live.resolve(folder.parentFile!!.name).resolve(folder.name)
            folder.removeFromRestore()
            isDictionary(installed) && installed.copyRecursively(folder)
        }
        return BackupRestoreReport(kept.map { it.name }.sorted(), lost.map { it.name }.sorted())
    }

    private fun File.removeFromRestore() {
        if (!deleteRecursively()) throw IOException("Unable to remove $name from the unpacked backup")
    }

    private suspend fun restoreFolder(
        contentResolver: ContentResolver,
        uri: Uri,
        target: BackupTarget,
        beforeReplacing: suspend () -> Unit,
    ): BackupRestoreReport =
        withContext(ioDispatcher) {
            contentResolver.openInputStream(uri)?.use { input ->
                restoreFolder(target, input, beforeReplacing)
            } ?: error("Unable to open backup file.")
        }

    private suspend fun restoreFolder(target: BackupTarget, input: InputStream, beforeReplacing: suspend () -> Unit): BackupRestoreReport =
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
                val budget = ArchiveBudget(1, Long.MAX_VALUE, (filesDir.usableSpace - STORAGE_RESERVE_BYTES).coerceIn(0, 256L shl 30)) { job.ensureActive() }
                archiveFile.outputStream().use { output -> budget.copy(input, output) }
                val shortened = try {
                    unzipInto(archiveFile, tempRoot) { if (target == BackupTarget.Books) storableFolderName(it) else it }
                } catch (_: ZipException) {
                    // Cut off, empty or not a ZIP at all. The library's own wording is for developers.
                    throw CorruptBackupException()
                } catch (_: EOFException) {
                    throw CorruptBackupException()
                }
                shortened.forEach { (name, original) -> renameBookRecord(tempRoot.resolve(name), original) }
                val report = when (target) {
                    BackupTarget.Books -> prepareBooks(tempRoot, destination)
                    BackupTarget.Dictionaries -> prepareDictionaries(tempRoot, destination)
                }
                if (target == BackupTarget.Books) {
                    // A fresh generation is part of the same atomic swap as the restored
                    // bookmark files. A failed swap keeps the old journal and its outbox.
                    tempRoot.listFiles().orEmpty().filter(::skipBookState).forEach {
                        if (!it.deleteRecursively()) throw CorruptBackupException()
                    }
                    tempRoot.resolve(RESTORED_POSITION_STORE).writeText(UUID.randomUUID().toString())
                    markBooksImportedNow(tempRoot)
                }
                replaceDestinationWithRestoredFolder(target, tempRoot, destination, beforeReplacing)
                report
            } finally {
                tempRoot.deleteRecursively()
                archiveFile.delete()
                cleanupLease.close()
            }
        }

    /** [folder] was called [original] on the iPhone. Its record says so, and the book's sync identity may come from it. */
    private fun renameBookRecord(folder: File, original: String, restoredId: String? = null) {
        val book = bookRecord(folder) ?: return
        val file = folder.resolve(BOOK_RECORD)
        val record = records.parseToJsonElement(file.readText()).jsonObject.toMutableMap()
        record["folder"] = JsonPrimitive(folder.name)
        if (restoredId != null) record["id"] = JsonPrimitive(restoredId)
        book.cover?.let { cover ->
            val inside = cover.removePrefix("Books/$original/")
            if (inside != cover) record["cover"] = JsonPrimitive("Books/${folder.name}/$inside")
        }
        syncIdForMetadata(book.copy(folder = original))?.let { record["syncId"] = JsonPrimitive(it) }
        writeSidecarAtomically(file, records.encodeToString(JsonObject.serializer(), JsonObject(record)))
    }

    /**
     * Restoring a book is importing it again. With its old date, sync would apply a deletion made
     * since the backup and remove the book that was just brought back. The record is edited as
     * JSON, so fields only the iOS app writes stay in it.
     */
    private fun markBooksImportedNow(books: File) {
        val now = Instant.now().toString()
        for (folder in books.listFiles().orEmpty()) {
            val book = bookRecord(folder) ?: continue
            val file = folder.resolve(BOOK_RECORD)
            val stamped = records.parseToJsonElement(file.readText()).jsonObject.toMutableMap()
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
        beforeReplacing: suspend () -> Unit,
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
            BackupTarget.Books -> moe.antimony.hoshi.storage.BookCollectionAccess.restore(stopSync) {
                if (moe.antimony.hoshi.features.sync.http.HttpSyncActiveBooks.hasAny()) {
                    throw moe.antimony.hoshi.importing.RestoreWhileReadingException()
                }
                beforeReplacing()
                publish()
            }
            BackupTarget.Dictionaries -> {
                beforeReplacing()
                synchronized(moe.antimony.hoshi.dictionary.DictionaryRepository.lookupQueryLock) {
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
    }

    /** Returns the top folders that [folderName] renamed, by their new names. */
    private suspend fun unzipInto(archiveFile: File, destinationRoot: File, folderName: (String) -> String): Map<String, String> {
        val renamed = mutableMapOf<String, String>()
        val destinationCanonical = destinationRoot.canonicalFile
        val coroutineContext = currentCoroutineContext()
        val budget = ArchiveBudget.forDirectory(destinationRoot, backup = true) { coroutineContext.ensureActive() }
        ZipFile(archiveFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                coroutineContext.ensureActive()
                val entry = entries.nextElement()
                budget.begin(entry)
                val folder = entry.name.substringBefore('/')
                val name = folderName(folder)
                if (name != folder) renamed[name] = folder
                val target = destinationCanonical.resolve(name + entry.name.removePrefix(folder)).canonicalFile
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
        return renamed
    }

    private companion object {
        const val BOOK_RECORD = "metadata.json"
        const val DICTIONARY_RECORD = "index.json"
    }

    private enum class BackupTarget(val folderName: String) {
        Books("Books"),
        Dictionaries("Dictionaries"),
    }
}

/** The names of what a backup held damaged; everything else was restored. */
data class BackupRestoreReport(
    /** This device's intact copies, kept in place of the damaged ones. */
    val kept: List<String> = emptyList(),
    /** Neither the backup nor this device had an intact copy; at most their records came back. */
    val lost: List<String> = emptyList(),
)

/** Kept separate from IO details so restore screens can display their localized failure text. */
class CorruptBackupException : IllegalArgumentException()

/** The user has no books, or no dictionaries, yet. */
internal class NothingToBackUpException : IllegalStateException()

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
