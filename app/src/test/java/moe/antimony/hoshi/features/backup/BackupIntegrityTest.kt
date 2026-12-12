package moe.antimony.hoshi.features.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.importing.ArchiveLimitException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupIntegrityTest {
    @get:Rule val temp = TemporaryFolder()

    private suspend fun BookRepository.install(name: String = "Example"): File {
        val root = createBookDirectory(name)
        saveMetadata(root, BookMetadata(UUID.randomUUID().toString(), name, null, name, 1.0))
        return root
    }

    private suspend fun BookRepository.turn(root: File, page: Int) {
        val event = openReadingPosition(root).navigate(Bookmark(page - 1, 0.0, page, 800_000_000.0 + page))!!
        recordReadingPosition(root, event)
    }

    @Test fun wrongEmptyOrMixedArchiveNeverReplacesEitherCollection() = runBlocking {
        val files = temp.newFolder()
        val root = BookRepository(files).install()
        val index = files.resolve("Dictionaries/Term/Example/index.json")
        index.parentFile!!.mkdirs()
        index.writeText("""{"title":"Example","format":3,"revision":"1"}""")
        val backup = HoshiBackupRepository(files)
        val books = ByteArrayOutputStream().also { backup.exportBooks(it) }
        val dictionaries = ByteArrayOutputStream().also { backup.exportDictionaries(it) }
        val empty = ByteArrayOutputStream().also { ZipOutputStream(it).use {} }
        fun invalidEntry(name: String, record: String) = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(record.toByteArray())
            }
        }
        val invalidBook = invalidEntry("Book/metadata.json", """{"id":"Book"}""")
        val invalidDictionary = invalidEntry("Term/Other/index.json", """{"title":"Other"}""")
        val mixed = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("Example/metadata.json"))
                zip.write(root.resolve("metadata.json").readBytes())
                zip.putNextEntry(ZipEntry("Term/Example/index.json"))
                zip.write(index.readBytes())
            }
        }
        for (bad in listOf(empty, mixed, dictionaries, invalidBook)) {
            val failure = runCatching { backup.restoreBooks(bad.toByteArray().inputStream()) }.exceptionOrNull()
            assertTrue(failure is CorruptBackupException)
            assertTrue(root.resolve("metadata.json").isFile)
        }
        for (bad in listOf(empty, mixed, books, invalidDictionary)) {
            val failure = runCatching { backup.restoreDictionaries(bad.toByteArray().inputStream()) }.exceptionOrNull()
            assertTrue(failure is CorruptBackupException)
            assertTrue(index.isFile)
        }
    }

    @Test fun oldDotTitleCanBeTheOnlyBookInABackup() = runBlocking {
        val files = temp.newFolder()
        BookRepository(files).install(".hack")
        val bytes = ByteArrayOutputStream()
        HoshiBackupRepository(files).exportBooks(bytes)
        val dest = temp.newFolder()
        HoshiBackupRepository(dest).restoreBooks(bytes.toByteArray().inputStream())
        assertEquals(".hack", BookRepository(dest).loadBookEntries().single().metadata.title)
    }

    @Test fun legacySyncPrefixedBookSurvivesWithoutExportingDeviceState() = runBlocking {
        val files = temp.newFolder()
        val repo = BookRepository(files)
        repo.install()
        repo.install(".http_sync_notes").resolve("page.jpg").writeText("page")
        repo.booksDirectory.resolve(".http_sync_device_id").writeText("private")
        repo.booksDirectory.resolve(".http_sync_cloud").apply { mkdirs() }.resolve("books.json").writeText("cache")
        val bytes = ByteArrayOutputStream()
        HoshiBackupRepository(files).exportBooks(bytes)
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            val names = generateSequence { zip.nextEntry?.name }.toList()
            assertFalse(names.any { it == ".http_sync_device_id" || it.startsWith(".http_sync_cloud/") })
        }
        val dest = temp.newFolder()
        HoshiBackupRepository(dest).restoreBooks(bytes.toByteArray().inputStream())
        val restored = BookRepository(dest)
        assertEquals(setOf("Example", ".http_sync_notes"), restored.loadBookEntries().map { it.metadata.title }.toSet())
        assertEquals("page", restored.booksDirectory.resolve(".http_sync_notes/page.jpg").readText())
    }

    @Test fun aBookConflictingWithAReservedPathCannotBeSilentlyDiscarded() = runBlocking {
        for (name in listOf(".http_sync_cloud", ".reading-positions-generation")) {
            val files = temp.newFolder()
            val repo = BookRepository(files)
            val regular = repo.install()
            val conflicting = repo.install(name)
            val error = runCatching { HoshiBackupRepository(files).exportBooks(ByteArrayOutputStream()) }.exceptionOrNull()
            assertTrue(error is CorruptBackupException)
            val legacy = ByteArrayOutputStream()
            ZipOutputStream(legacy).use { zip ->
                for (book in listOf(regular, conflicting)) {
                    zip.putNextEntry(ZipEntry("${book.name}/metadata.json"))
                    zip.write(book.resolve("metadata.json").readBytes())
                    zip.closeEntry()
                }
            }
            val dest = temp.newFolder()
            val existing = BookRepository(dest).install("Keep")
            val result = runCatching { HoshiBackupRepository(dest).restoreBooks(legacy.toByteArray().inputStream()) }
            assertTrue(result.exceptionOrNull() is CorruptBackupException)
            assertTrue(existing.resolve("metadata.json").isFile)
        }
    }

    @Test fun cancellationCannotFinalizeARestorablePartialBook() = runBlocking {
        val source = temp.newFolder()
        val root = BookRepository(source).install()
        root.resolve("pages.bin").writeBytes(ByteArray(1024 * 1024).also { java.util.Random(42).nextBytes(it) })
        val output = ByteArrayOutputStream()
        val export = launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext.job
            HoshiBackupRepository(source).exportBooks(object : OutputStream() {
                override fun write(b: Int) = output.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    output.write(b, off, len)
                    job.cancel()
                }
            })
        }
        export.start()
        export.join()
        assertTrue(export.isCancelled)
        val target = temp.newFolder()
        val other = BookRepository(target).install("Other")
        assertTrue(runCatching { HoshiBackupRepository(target).restoreBooks(output.toByteArray().inputStream()) }.isFailure)
        assertTrue(other.resolve("metadata.json").isFile)
    }

    @Test fun oversizedSourceFailsExportAndDoesNotPublishAUsableZip() = runBlocking {
        val files = temp.newFolder()
        val root = BookRepository(files).install()
        root.resolve("recording.m4b").writeBytes(ByteArray(2049))
        val output = ByteArrayOutputStream()
        val backup = HoshiBackupRepository(files, maxEntryBytes = 2048)
        assertTrue(runCatching { backup.exportBooks(output) }.exceptionOrNull() is ArchiveLimitException)
        assertTrue(runCatching { backup.restoreBooks(output.toByteArray().inputStream()) }.isFailure)
        assertEquals(2049L, root.resolve("recording.m4b").length())
    }

    @Test fun restoreReplacesOldAndAbsentBookmarksAndTheirOutboxEvenAfterRestart() = runBlocking {
        val files = temp.newFolder()
        val journal = temp.newFolder()
        fun repository() = BookRepository(files, positionDirectory = journal)
        val repo = repository()
        val current = repo.install()
        val unread = repo.install("Unread")
        repo.turn(current, 5)
        val backup = HoshiBackupRepository(files)
        val output = ByteArrayOutputStream()
        backup.exportBooks(output)
        repo.turn(current, 30)
        repo.turn(unread, 15)
        assertTrue(repo.readingPositions.ownHistories().isNotEmpty())
        backup.restoreBooks(output.toByteArray().inputStream())
        for (reader in listOf(repo, repository())) {
            reader.openReadingPosition(current)
            reader.openReadingPosition(unread)
            assertEquals(4, reader.loadBookmark(current)?.chapterIndex)
            assertNull(reader.loadBookmark(unread))
            assertTrue(reader.readingPositions.ownHistories().values.all { it.isEmpty() })
        }
        repo.turn(current, 12)
        assertEquals(11, repository().openReadingPosition(current).initialBookmark?.chapterIndex)
        assertTrue(repository().readingPositions.ownHistories().isNotEmpty())
    }
}
