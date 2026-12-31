package moe.antimony.hoshi.features.backup

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.features.sync.http.HttpSyncBatchState
import moe.antimony.hoshi.features.sync.http.HttpSyncFullCycleRunner
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.features.sync.http.HttpSyncKvList
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import moe.antimony.hoshi.importing.ArchiveLimitException
import moe.antimony.hoshi.importing.importMessageResource
import moe.antimony.hoshi.storage.BookCollectionAccess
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

    private fun archive(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            for ((name, body) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun record(id: String, folder: String, title: String = folder): ByteArray =
        """{"id":"$id","title":"$title","folder":"$folder","lastAccess":1.0}""".toByteArray()

    /** A whole EPUB with its record, as entries of a backup. */
    private fun epub(id: String, folder: String, text: String = folder): Array<Pair<String, ByteArray>> {
        val root = temp.newFolder()
        SyncCorpus.writeEpub(root, folder, text)
        return (root.walkTopDown().filter { it.isFile }.map { "$folder/${it.relativeTo(root).invariantSeparatorsPath}" to it.readBytes() }.toList() +
            ("$folder/metadata.json" to record(id, folder))).toTypedArray()
    }

    private fun text(books: File, folder: String) = books.resolve("$folder/OEBPS/chapter.xhtml").readText()

    @Test fun oneUnusableFolderDoesNotKeepTheOtherBooksFromBeingRestored() = runBlocking {
        val files = temp.newFolder()
        val books = files.resolve("Books")
        // This device's own copies, before the restore replaces everything.
        HoshiBackupRepository(files).restoreBooks(archive(
            *epub("kept-id", "Kept", "This device's copy"), *epub("other-id", "Not in the backup"),
        ).inputStream())
        val good = epub("good-id", "Good")
        val whole = epub("whole-id", "Whole").filterNot { it.first.endsWith("/metadata.json") }.toTypedArray()
        val backup = archive(
            *good,
            "Kept/metadata.json" to record("kept-id", "Kept"), "Kept/META-INF/container.xml" to ByteArray(0),
            "Lost/metadata.json" to "damaged".toByteArray(), "Lost/mokuro.json" to ByteArray(0),
            "Position only/metadata.json" to record("position-id", "Position only"), "Position only/bookmark.json" to "{}".toByteArray(),
            *whole, "Whole/metadata.json" to "damaged".toByteArray(),
            // Left in the library by an iPhone build that stopped while unpacking, and by Finder.
            "Half unpacked/OEBPS/page.xhtml" to "half".toByteArray(),
            "__MACOSX/Good/._metadata.json" to ByteArray(4),
        )

        val report = HoshiBackupRepository(files).restoreBooks(backup.inputStream())

        assertEquals(BackupRestoreReport(kept = listOf("Kept"), lost = listOf("Lost", "Position only")), report)
        assertEquals(setOf("Good", "Kept", "Position only", "Whole"), books.listFiles()!!.filter { it.isDirectory }.map { it.name }.toSet())
        assertTrue(text(books, "Kept").contains("This device's copy"))
        val shelf = BookRepository(files).loadBookEntries()
        assertEquals(4, shelf.size)
        assertTrue(books.resolve("Position only/bookmark.json").isFile)
    }

    @Test fun damagedBackupsCannotReplaceCompleteBooksEvenWithValidMetadata() = runBlocking {
        for (manga in listOf(true, false)) {
            val files = temp.newFolder()
            val repo = BookRepository(files)
            val root = if (manga) SyncCorpus.importManga(repo, "Trial", 2) else SyncCorpus.importNovel(repo, "Trial")
            val page = root.resolve(if (manga) "images/0002.jpg" else "OEBPS/chapter.xhtml")
            val original = page.readBytes()
            val entries = root.walkTopDown().filter { it.isFile && it != page }.map {
                it.relativeTo(repo.booksDirectory.canonicalFile).invariantSeparatorsPath to it.readBytes()
            }.toList()
            val key = page.relativeTo(repo.booksDirectory.canonicalFile).invariantSeparatorsPath
            val backup = HoshiBackupRepository(files)
            for (broken in listOf(entries, entries + (key to ByteArray(0)))) {
                val report = backup.restoreBooks(archive(*broken.toTypedArray(), *epub("good-id", "Good")).inputStream())
                assertEquals(BackupRestoreReport(kept = listOf("Trial")), report)
                assertArrayEquals(original, page.readBytes())
                assertTrue(text(repo.booksDirectory, "Good").contains("Good"))
            }
            assertTrue(page.delete())
            val complete = archive(*entries.toTypedArray(), key to original)
            assertEquals(BackupRestoreReport(), backup.restoreBooks(complete.inputStream()))
            assertArrayEquals(original, page.readBytes())
        }
    }

    @Test fun restoreRetainsBothBooksWhenTheLiveFolderNameIsTaken() = runBlocking {
        val files = temp.newFolder()
        val backup = HoshiBackupRepository(files)
        backup.restoreBooks(archive(*epub("a", "Old", "first local book")).inputStream())
        val report = backup.restoreBooks(archive(
            *epub("b", "Old", "different incoming book"), "Moved/metadata.json" to record("a", "Moved"),
        ).inputStream())
        assertEquals(listOf("Old"), report.kept)
        val books = files.resolve("Books")
        assertTrue(text(books, "Moved").contains("first local book"))
        assertTrue(text(books, "Old").contains("different incoming book"))
        assertEquals("Moved", BookRepository(files).loadMetadata(books.resolve("Moved"))?.folder)
    }

    @Test fun unrelatedFolderCannotDisplaceABackupPositionAndMatchingSyncKeysKeepTheBackupShelf() = runBlocking {
        for (sameBook in listOf(false, true)) {
            val files = temp.newFolder()
            val backup = HoshiBackupRepository(files)
            val repo = BookRepository(files)
            val label = if (sameBook) "alpha" else "beta"
            backup.restoreBooks(archive(*epub("local", "Trial", "intact chapter")).inputStream())
            val folder = repo.booksDirectory.resolve("Trial")
            repo.saveMetadata(folder, repo.loadMetadata(folder)!!.copy(syncId = label))
            val metadata = """{"id":"remote","syncId":"alpha","title":"Trial","folder":"Trial","lastAccess":1.0}"""
            val position = """{"page":42}"""
            val report = backup.restoreBooks(archive(
                *epub("other", "Other"),
                "Trial/metadata.json" to metadata.toByteArray(),
                "Trial/bookmark.json" to position.toByteArray(),
                "shelves.json" to """[{"name":"Reading","bookIds":["remote"]}]""".toByteArray(),
            ).inputStream())
            val book = repo.loadMetadata(folder)!!
            assertEquals("alpha", book.syncId)
            assertEquals("remote", book.id)
            assertEquals(book.id, repo.loadShelves().single().bookIds.single())
            if (sameBook) {
                assertEquals(listOf("Trial"), report.kept)
                assertTrue(text(repo.booksDirectory, "Trial").contains("intact chapter"))
            } else {
                assertEquals(listOf("Trial"), report.lost)
                assertEquals(position, folder.resolve("bookmark.json").readText())
                assertFalse(folder.resolve("OEBPS/chapter.xhtml").exists())
            }
        }
    }

    @Test fun aBrokenLibraryCannotReplaceTheOnlyReadableBook() = runBlocking {
        val files = temp.newFolder()
        val backup = HoshiBackupRepository(files)
        backup.restoreBooks(archive(*epub("a", "Local", "saved chapter")).inputStream())
        val broken = archive(
            "Other/metadata.json" to record("b", "Other"),
            "Other/META-INF/container.xml" to "<container/>".toByteArray(),
        )
        val failure = runCatching { backup.restoreBooks(broken.inputStream()) }.exceptionOrNull()
        assertTrue(failure is CorruptBackupException)
        assertTrue(text(files.resolve("Books"), "Local").contains("saved chapter"))
        assertFalse(files.resolve("Books/Other").exists())
    }

    @Test fun blankAndInvalidSyncKeysCannotMatchAnotherTitleThroughItsDerivedKey() = runBlocking {
        for (key in listOf("", "not/valid")) {
            val files = temp.newFolder()
            val backup = HoshiBackupRepository(files)
            backup.restoreBooks(archive(*epub("a", "Trial")).inputStream())
            val metadata = """{"id":"b","syncId":"$key","title":"Trial!","folder":"Trial!","lastAccess":1.0}"""
            val report = backup.restoreBooks(archive(
                *epub("other", "Other"), "Trial!/metadata.json" to metadata.toByteArray(),
                "Trial!/bookmark.json" to """{"page":23}""".toByteArray(),
            ).inputStream())
            assertEquals(listOf("Trial!"), report.lost)
            assertEquals("""{"page":23}""", files.resolve("Books/Trial!/bookmark.json").readText())
        }
    }

    @Test fun matchingALegacyCopyBySyncKeyCannotDuplicateItsOriginalId() = runBlocking {
        val files = temp.newFolder()
        val backup = HoshiBackupRepository(files)
        val original = epub("a", "Trial")
        backup.restoreBooks(archive(*original).inputStream())
        val moved = """{"id":"b","syncId":"trial","title":"Trial","folder":"Moved","lastAccess":1.0}"""
        backup.restoreBooks(archive(*original, "Moved/metadata.json" to moved.toByteArray()).inputStream())
        assertTrue(files.resolve("Books/Trial/OEBPS/chapter.xhtml").isFile)
        assertFalse(files.resolve("Books/Moved").exists())
    }

    @Test fun aDifferentBooksSyncKeyCannotMaskTheLocalIdOfADamagedBook() = runBlocking {
        val files = temp.newFolder()
        val backup = HoshiBackupRepository(files)
        backup.restoreBooks(archive(*epub("sun", "Moon", "kept local book")).inputStream())
        // Sun's derived sync key is "sun", which is Moon's local ID.
        val report = backup.restoreBooks(archive(
            *epub("other", "Sun", "new book"), "Moon/metadata.json" to record("sun", "Moon"),
        ).inputStream())
        assertEquals(listOf("Moon"), report.kept)
        val books = files.resolve("Books")
        assertTrue(text(books, "Moon").contains("kept local book"))
        assertTrue(text(books, "Sun").contains("new book"))
    }

    @Test fun aDamagedCopyNeverDoublesABookTheBackupAlsoHoldsIntact() = runBlocking {
        val files = temp.newFolder()
        HoshiBackupRepository(files).restoreBooks(archive(*epub("same-id", "Old folder")).inputStream())
        val report = HoshiBackupRepository(files).restoreBooks(archive(
            *epub("same-id", "New folder"), "Old folder/metadata.json" to "damaged".toByteArray(),
        ).inputStream())
        assertEquals(BackupRestoreReport(), report)
        assertEquals(listOf("New folder"), files.resolve("Books").listFiles()!!.filter { it.isDirectory }.map { it.name })
    }

    @Test fun damagedDictionariesDoNotBlockTheOthers() = runBlocking {
        val files = temp.newFolder()
        val index = { title: String -> """{"title":"$title","format":3,"revision":"1"}""".toByteArray() }
        HoshiBackupRepository(files).restoreDictionaries(archive("Term/Kept/index.json" to index("Kept"), "Term/Kept/bank" to "mine".toByteArray()).inputStream())
        val report = HoshiBackupRepository(files).restoreDictionaries(archive(
            "Term/Good/index.json" to index("Good"), "Pitch/Lost/bank" to "x".toByteArray(),
            "Term/Kept/index.json" to "damaged".toByteArray(), "__MACOSX/Term/._Good" to ByteArray(4),
        ).inputStream())
        assertEquals(BackupRestoreReport(kept = listOf("Kept"), lost = listOf("Lost")), report)
        assertEquals("mine", files.resolve("Dictionaries/Term/Kept/bank").readText())
        assertTrue(files.resolve("Dictionaries/Term/Good/index.json").isFile)
        assertFalse(files.resolve("Dictionaries/Pitch/Lost").exists())
    }

    @Test fun aBackupLeavesOutUnfinishedFoldersAndABookDeletedMeanwhile() = runBlocking {
        val files = temp.newFolder()
        HoshiBackupRepository(files).restoreBooks(archive(*epub("a-id", "A"), *epub("z-id", "Z")).inputStream())
        val books = files.resolve("Books")
        books.resolve("Half unpacked/OEBPS").mkdirs()
        books.resolve("Half unpacked/OEBPS/page.xhtml").writeText("half")
        books.resolve("A/pad.bin").writeBytes(java.util.Random(1).let { r -> ByteArray(100_000).also(r::nextBytes) })
        val bytes = ByteArrayOutputStream()
        HoshiBackupRepository(files).exportBooks(object : OutputStream() {
            override fun write(b: Int) = bytes.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                // The first bytes are written: the user deletes a book the walk already listed.
                books.resolve("Z").deleteRecursively()
                bytes.write(b, off, len)
            }
        })
        val target = temp.newFolder()
        assertEquals(BackupRestoreReport(), HoshiBackupRepository(target).restoreBooks(bytes.toByteArray().inputStream()))
        assertEquals(listOf("A"), BookRepository(target).loadBookEntries().map { it.metadata.title })
    }

    @Test fun aBookThatLosesAFileMeanwhileFailsTheBackupInsteadOfDamagingIt() = runBlocking {
        val files = temp.newFolder()
        HoshiBackupRepository(files).restoreBooks(archive(*epub("a-id", "A"), *epub("z-id", "Z")).inputStream())
        files.resolve("Books/A/pad.bin").writeBytes(java.util.Random(1).let { r -> ByteArray(100_000).also(r::nextBytes) })
        val failure = runCatching {
            HoshiBackupRepository(files).exportBooks(object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun write(b: ByteArray, off: Int, len: Int) {
                    files.resolve("Books/Z/OEBPS/content.opf").delete()
                }
            })
        }.exceptionOrNull()
        assertTrue("$failure", failure is java.io.IOException)
    }

    /** A pass transferring books holds the library for as long as it runs. */
    @Test fun aRestoreStopsARunningSyncInsteadOfWaitingForIt() = runBlocking {
        val files = temp.newFolder()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val runner = HttpSyncFullCycleRunner(scope)
            val transferring = CompletableDeferred<Unit>()
            scope.launch {
                runner.run {
                    BookCollectionAccess.use {
                        transferring.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            transferring.await()
            withTimeout(10_000) {
                HoshiBackupRepository(files, stopSync = { runner.cancelActive() }).restoreBooks(archive(*epub("a", "A")).inputStream())
            }
            assertEquals("A", BookRepository(files).loadBookEntries().single().metadata.title)
        } finally {
            scope.cancel()
        }
    }

    /** Reading time and positions go to the server on their own, and a slow one can take minutes over them. */
    @Test fun aRestoreEndsAWaitingExchangeOfPositionsAndReadingTime() = runBlocking {
        val files = temp.newFolder()
        val answering = CompletableDeferred<Unit>()
        val slow = object : HttpSyncKvTransport {
            var asked = CompletableDeferred<Unit>()
            override val cacheIdentity = "test"
            private suspend fun answer() {
                asked.complete(Unit)
                answering.await()
            }
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
                answer()
                return HttpSyncKvList()
            }
            override suspend fun get(key: String): HttpSyncKvFetched? = answer().let { null }
            override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse {
                answer()
                return HttpSyncKvWriteResponse(key, "2026-12-22T00:00:00Z", "sha256:2", body.size.toLong(), contentType)
            }
            override suspend fun delete(key: String) = Unit
        }
        val state = HttpSyncBatchState(BookRepository(files))
        val readElsewhere = listOf(HttpSyncKvKeyMeta("books/elsewhere/statistics", "2026-12-22T00:00:00Z", "sha256:1", 10, "application/json"))
        for (exchange in listOf<suspend () -> Unit>({ state.syncMaps(slow) }, { state.runStatistics(slow, readElsewhere) })) {
            slow.asked = CompletableDeferred()
            val running = async(Dispatchers.IO) { runCatching { exchange() }.exceptionOrNull() }
            withTimeout(10_000) {
                slow.asked.await()
                HoshiBackupRepository(files).restoreBooks(archive(*epub("a", "A")).inputStream())
            }
            assertTrue(running.await() is java.io.IOException)
        }
        assertEquals("A", BookRepository(files).loadBookEntries().single().metadata.title)
    }

    /** The screen takes its Cancel button away in this step, so a tap comes before it or not at all. */
    @Test fun aRestoreCancelledBeforeItReplacesTheLibraryLeavesTheOldOne() = runBlocking {
        val files = temp.newFolder()
        val library = HoshiBackupRepository(files)
        library.restoreBooks(archive(*epub("kept", "Kept")).inputStream())
        val before = files.walkTopDown().map { it.relativeTo(files).path }.toSet()
        val restore = launch(Dispatchers.IO) {
            val job = coroutineContext.job
            library.restoreBooks(archive(*epub("new", "New")).inputStream()) {
                job.cancel()
                yield()
            }
        }
        restore.join()
        assertTrue(restore.isCancelled)
        assertEquals("nothing is replaced or left behind", before, files.walkTopDown().map { it.relativeTo(files).path }.toSet())
        assertEquals("Kept", BookRepository(files).loadBookEntries().single().metadata.title)
    }

    /** What the ZIP library says ("zip END header not found") is neither plain nor translated. */
    @Test fun aCutOffOrEmptyFileIsRefusedInTheAppsOwnWords() = runBlocking {
        val files = temp.newFolder()
        val library = HoshiBackupRepository(files)
        library.restoreBooks(archive(*epub("kept", "Kept")).inputStream())
        val whole = archive(*epub("new", "New"), "New/picture.jpg" to ByteArray(50_000).also(java.util.Random(3)::nextBytes))
        val damaged = listOf(0, 1, 30, 1_000, whole.size / 2, whole.size - 22, whole.size - 1).associate { "first $it bytes" to whole.copyOf(it) } +
            mapOf("not a ZIP" to "just text, no archive".toByteArray(), "flipped" to whole.copyOf().also { it[whole.size / 2] = (it[whole.size / 2] + 1).toByte() })
        for ((name, bytes) in damaged) {
            for (restore in listOf<suspend () -> BackupRestoreReport>(
                { library.restoreBooks(bytes.inputStream()) }, { library.restoreDictionaries(bytes.inputStream()) },
            )) {
                val failure = runCatching { restore() }.exceptionOrNull()
                assertEquals("$name: $failure", R.string.backup_unusable, failure?.importMessageResource)
            }
        }
        assertEquals("Kept", BookRepository(files).loadBookEntries().single().metadata.title)
        assertEquals("nothing is left behind", listOf("Books"), files.list()!!.toList())
    }

    @Test fun withoutBooksOrDictionariesTheBackupSaysThereIsNothingToSave() = runBlocking {
        val files = temp.newFolder()
        val backup = HoshiBackupRepository(files)
        for (attempt in 0..1) {
            for (failure in listOf(
                runCatching { backup.exportBooks(ByteArrayOutputStream()) }.exceptionOrNull(),
                runCatching { backup.exportDictionaries(ByteArrayOutputStream()) }.exceptionOrNull(),
            )) assertEquals("$failure", R.string.backup_nothing_to_save, failure?.importMessageResource)
            files.resolve("Books").mkdirs()
            files.resolve("Dictionaries/Term").mkdirs()
        }
    }
}
