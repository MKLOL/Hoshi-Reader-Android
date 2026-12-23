package moe.antimony.hoshi.features.sync.integration

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookImport
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.features.backup.HoshiBackupRepository
import moe.antimony.hoshi.features.sync.http.HttpSyncContentType
import moe.antimony.hoshi.features.sync.http.HttpSyncMetadataBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadKeys
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadManifest
import moe.antimony.hoshi.features.sync.http.READING_POSITION_PREFIX
import moe.antimony.hoshi.features.sync.http.metadataKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Libraries that are not in order: records without files, two books with one identity, dates from
 * a wrong clock, a damaged shelf file. Sync must neither spread the damage nor run without end.
 */
class DamagedAndDuplicateBooksIntegrationTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
        private const val MIXED_TITLE = "物語 1"
    }

    @get:Rule val temp = TemporaryFolder()
    private val server get() = serverRule.server
    private val devices = mutableListOf<SyncDevice>()
    private val directories = mutableMapOf<String, File>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before fun reset() = server.reset()
    @After fun close() = devices.forEach(SyncDevice::close)

    private fun files(name: String): File = directories.getOrPut(name) { temp.newFolder(name) }

    private fun device(name: String, engine: SyncEngine = SyncEngine.V3): SyncDevice = SyncDevice(
        name, engine, files(name), server, installationId = UUID.nameUUIDFromBytes(name.toByteArray()).toString(),
    ).also { devices += it }

    private fun forEachEngine(test: suspend (SyncEngine) -> Unit) = runBlocking {
        for (engine in SyncEngine.entries) {
            server.reset()
            test(engine)
        }
    }

    private suspend fun remoteMetadata(syncId: String): HttpSyncMetadataBlob =
        json.decodeFromString(server.client().get(metadataKey(syncId))!!.body.toString(Charsets.UTF_8))

    private suspend fun SyncDevice.syncWithoutErrors() = assertEquals(name, emptyList<String>(), sync().errors)

    /** The full passes that [open] apps start by themselves in six polls each. */
    private suspend fun fullPasses(vararg open: SyncDevice): List<String> = buildList {
        repeat(6) {
            for (device in open) {
                val changes = device.batchState.syncMaps(server.client())
                if (changes.booksChanged || changes.otherChanged || changes.needsBootstrap) {
                    add(device.name)
                    device.syncWithoutErrors()
                }
            }
        }
    }

    /** What is left to exchange takes a pass or two; after that nothing may start another one. */
    private suspend fun assertSettles(vararg open: SyncDevice) {
        fullPasses(*open)
        assertEquals(open.first().engine.name, emptyList<String>(), fullPasses(*open))
    }

    private fun text(root: File): String = root.resolve("OEBPS/chapter.xhtml").readText()

    /** Restores a backup with one whole book and the record of another whose files are gone. */
    private suspend fun SyncDevice.restoreRecordWithoutFiles(title: String) {
        val book = temp.newFolder()
        SyncCorpus.writeEpub(book, "Whole", "text")
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            for (file in book.walkTopDown().filter(File::isFile)) add("Whole/${file.relativeTo(book).invariantSeparatorsPath}", file.readBytes())
            for (name in listOf("Whole", title)) {
                add("$name/metadata.json", """{"id":"${UUID.randomUUID()}","title":"$name","folder":"$name","lastAccess":1.0}""".toByteArray())
            }
        }
        val report = HoshiBackupRepository(files(name)).restoreBooks(archive.toByteArray().inputStream())
        assertEquals(listOf(title), report.lost)
    }

    /** The reader used to stop at "Couldn't check your bookmark" on every open while such a key existed. */
    @Test
    fun aKeyThatCannotBeReadNeverStandsBetweenTheUserAndTheBook() = runBlocking {
        val phone = device("phone")
        phone.importNovel()
        phone.syncWithoutErrors()
        val id = phone.books().single().metadata.id
        val own = server.client().list("sync/maps/bookmarks/").keys.single().key
        val positions = "$READING_POSITION_PREFIX${SyncCorpus.NOVEL_SYNC_ID}/other-device.json"
        for ((key, body) in listOf(
            "sync/maps/bookmarks/broken-device.json" to "not json",
            positions to """{"version":2,"bookId":"${SyncCorpus.NOVEL_SYNC_ID}","deviceId":"other-device"}""",
            own to "not json",
        )) {
            server.client().put(key, "application/json", body.toByteArray())
            phone.beforeOpen(id)
            phone.poll()
            phone.beforeOpen(id)
            assertEquals(body, server.client().get(key)!!.body.toString(Charsets.UTF_8))
        }
        // The rest of the library still syncs, and the user hears once what is wrong.
        assertEquals(1, phone.sync().errors.size)
        assertEquals("not json", server.client().get(own)!!.body.toString(Charsets.UTF_8))
    }

    @Test
    fun aRecordWithoutItsFilesIsNotPublishedAndComesBackFromAnotherDevice() = forEachEngine { engine ->
        val phone = device("phone$engine", engine)
        phone.restoreRecordWithoutFiles("Lost")
        phone.syncWithoutErrors()
        val tablet = device("tablet$engine", engine)
        tablet.syncWithoutErrors()
        assertEquals("$engine", listOf("Whole"), tablet.books().map { it.metadata.title })
        assertEquals("$engine", emptyList<String>(), server.client().list("books/lost/").keys.map { it.key })
        assertSettles(phone, tablet)
        val record = phone.book("lost")

        tablet.importEpubFile("Lost", "the whole text")
        tablet.syncWithoutErrors()
        assertEquals("$engine", phone.name, fullPasses(phone, tablet).first())
        assertSettles(phone, tablet)

        val filled = phone.book("lost")
        assertEquals("$engine: the same book on the shelf", record.metadata.id, filled.metadata.id)
        assertTrue("$engine", "the whole text" in text(filled.root))
    }

    /** The hashes and the upload mark beside a lost book used to say that nothing had to be done. */
    @Test
    fun aBookWhoseFilesGotLostComesBackFromTheServer() = forEachEngine { engine ->
        val phone = device("phone$engine", engine)
        phone.importManga()
        phone.syncWithoutErrors()
        val book = phone.books().single()
        val files = phone.payloadFiles(book.root).keys
        for (dirty in listOf(false, true)) {
            val lost = temp.newFolder()
            for (name in listOf("mokuro.json", "images")) assertTrue(book.root.resolve(name).renameTo(lost.resolve(name)))
            if (dirty) phone.codec.markPayloadContentDirty(book.root)
            assertTrue("$engine", phone.batchState.syncMaps(server.client()).booksChanged)

            phone.syncWithoutErrors()

            assertEquals("$engine", files, phone.payloadFiles(phone.books().single().root).keys)
            assertEquals("$engine", book.metadata.id, phone.books().single().metadata.id)
            assertEquals("$engine", emptyList<String>(), fullPasses(phone))
        }
    }

    /** What a build up to 1.2.5 left on the server after such a restore. */
    @Test
    fun anEmptyArchiveAnOlderBuildUploadedDoesNotTroubleTheDeviceThatHasTheRecord() = forEachEngine { engine ->
        val phone = device("phone$engine", engine)
        phone.restoreRecordWithoutFiles("Lost")
        val root = phone.books().single { it.metadata.title == "Lost" }.root
        val empty = ByteArrayOutputStream().also { ZipOutputStream(it).close() }.toByteArray()
        val keys = HttpSyncPayloadKeys.forFormat(HttpSyncContentType.Epub, "lost")
        val manifest = HttpSyncPayloadManifest(
            sha256 = "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(empty).joinToString("") { "%02x".format(it) },
            sizeBytes = empty.size.toLong(), originalName = "Lost", format = HttpSyncContentType.Epub,
            contentSha256 = phone.codec.computePayloadContentSha(root),
        )
        val client = server.client()
        client.put(keys.zip, "application/zip", empty)
        client.put(keys.manifest, "application/json", json.encodeToString(HttpSyncPayloadManifest.serializer(), manifest).toByteArray())

        phone.syncWithoutErrors()
        assertEquals("$engine", emptyList<String>(), fullPasses(phone))
        phone.deleteBook(phone.book("lost"))
        phone.syncWithoutErrors()
        assertNotNull("deleting the record is the way out", remoteMetadata("lost").deletedAt)
        val tablet = device("tablet$engine", engine)
        tablet.syncWithoutErrors()
        assertEquals("$engine", listOf("Whole"), tablet.books().map { it.metadata.title })
    }

    /** "Want to read" in News, on a second device after sync brought the article there. */
    @Test
    fun anArticleThatSyncAlreadyBroughtIsNotAddedTwice() = runBlocking<Unit> {
        suspend fun SyncDevice.save(text: String): BookImport {
            val staged = files(name).resolve("ImportTemp/${UUID.randomUUID()}")
            SyncCorpus.writeEpub(staged, "ニュース 1", text)
            val book = repo.installWrittenEpub(staged, "ニュース 1-0123abcd", EpubBookParser().parse(staged))
            // What AndroidBookshelfRepository does with it.
            if (!book.alreadyInstalled) {
                val metadata = repo.loadMetadata(book.root)!!
                autoPush.onBookImported(book.root, metadata.title, bookContentType(book.root), metadata.importedAt, metadata.syncId)
                awaitPushes()
            }
            return book
        }
        val phone = device("phone")
        assertFalse(phone.save("fetched on the phone").alreadyInstalled)
        phone.syncWithoutErrors()
        val tablet = device("tablet")
        tablet.syncWithoutErrors()
        val synced = tablet.books().single()
        // The phone's user removed it meanwhile; the tablet's wants it now, which is later.
        phone.deleteBook(phone.books().single())
        phone.syncWithoutErrors()
        Thread.sleep(20)

        val saved = tablet.save("fetched on the tablet")

        assertTrue(saved.alreadyInstalled)
        assertEquals(synced.metadata.id, tablet.books().single().metadata.id)
        assertEquals(synced.root.canonicalFile, saved.root.canonicalFile)
        tablet.syncWithoutErrors()
        phone.syncWithoutErrors()
        for (device in listOf(phone, tablet)) assertTrue(device.name, "on the phone" in text(device.books().single().root))
        assertSettles(phone, tablet)
    }

    /** 1.2.5 left two editions under one identity. Two open devices then ran full passes without end. */
    @Test
    fun twoBooksWithOneIdentitySettleAndBothStay() = forEachEngine { engine ->
        for (uploaded in listOf(true, false)) {
            server.reset()
            val phone = device("phone$engine$uploaded", engine)
            phone.importEpubFile(MIXED_TITLE, "First edition")
            if (uploaded) phone.syncWithoutErrors()
            val tablet = device("tablet$engine$uploaded", engine)
            if (uploaded) tablet.syncWithoutErrors() else tablet.importEpubFile(MIXED_TITLE, "First edition")
            val synced = tablet.books().single()
            // Its folder comes first and it was read last, so any order would prefer it.
            val copy = synced.root.resolveSibling("!$MIXED_TITLE")
            SyncCorpus.writeEpub(copy, MIXED_TITLE, "Second edition")
            tablet.repo.saveMetadata(copy, synced.metadata.copy(id = UUID.randomUUID().toString(), folder = copy.name, lastAccess = 900_000_000.0))
            tablet.autoPush.onBookImported(copy, MIXED_TITLE, bookContentType(copy), Instant.now().toString(), synced.metadata.syncId)
            tablet.awaitPushes()

            repeat(3) { tablet.syncWithoutErrors(); phone.syncWithoutErrors() }
            assertEquals("$engine $uploaded", emptyList<String>(), fullPasses(tablet, phone))
            // Reading the other copy must not make that one the synced book.
            for (root in listOf(synced.root, copy)) {
                tablet.repo.saveMetadata(root, tablet.repo.loadMetadata(root)!!.copy(lastAccess = 950_000_000.0))
                assertEquals("$engine $uploaded", emptyList<String>(), fullPasses(tablet, phone))
            }

            assertEquals("$engine $uploaded: nothing is deleted", 2, tablet.books().size)
            assertTrue("$engine $uploaded", "Second edition" in text(copy))
            if (uploaded) {
                assertTrue("$engine", "First edition" in text(synced.root))
                assertTrue("$engine: other devices keep the edition they had", "First edition" in text(phone.books().single().root))
            }
            assertEquals("$engine $uploaded", 1, phone.books().size)

            tablet.deleteBook(tablet.books().first())
            tablet.syncWithoutErrors()
            phone.syncWithoutErrors()
            assertEquals("$engine $uploaded", 1, tablet.books().size)
            assertEquals("$engine $uploaded", 1, phone.books().size)
        }
    }

    /** Imported while the clock was days or hours ahead, deleted after it was set right. */
    @Test
    fun anImportDateInTheFutureDoesNotUndoADeletion() = forEachEngine { engine ->
        for (offline in listOf(true, false)) {
            server.reset()
            val phone = device("phone$engine$offline", engine)
            val root = phone.importNovel()
            val ahead = Instant.now().plusSeconds(3 * 86_400).toString()
            phone.repo.saveMetadata(root, phone.repo.loadMetadata(root)!!.copy(importedAt = ahead))
            phone.autoPush.onBookImported(root, SyncCorpus.NOVEL_TITLE, bookContentType(root), ahead, SyncCorpus.NOVEL_SYNC_ID)
            phone.awaitPushes()
            phone.syncWithoutErrors()
            val tablet = device("tablet$engine$offline", engine)
            tablet.syncWithoutErrors()
            assertEquals(ahead, tablet.books().single().metadata.importedAt)

            if (offline) {
                phone.autoPush.stageBookDeletion(SyncCorpus.NOVEL_SYNC_ID, SyncCorpus.NOVEL_TITLE, HttpSyncContentType.Epub)
                phone.repo.deleteBook(phone.books().single().root)
            } else {
                phone.deleteBook(phone.books().single())
            }
            phone.syncWithoutErrors()
            tablet.syncWithoutErrors()
            phone.syncWithoutErrors()

            assertNotNull("$engine $offline", remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
            for (device in listOf(phone, tablet)) assertEquals("$engine $offline ${device.name}", 0, device.books().size)
            // Choosing the file again is still a new import.
            Thread.sleep(20)
            tablet.importEpubFile(SyncCorpus.NOVEL_TITLE)
            tablet.syncWithoutErrors()
            phone.syncWithoutErrors()
            assertEquals("$engine $offline", 1, phone.books().size)
        }
    }

    /** The clock was a few hours ahead, and the deletion waited longer than that for the network. */
    @Test
    fun theDeletedCopysOwnImportDateNeverUndoesItsDeletion() = forEachEngine { engine ->
        val phone = device("phone$engine", engine)
        val root = phone.importNovel()
        val imported = Instant.now().minusSeconds(3_600)
        phone.repo.saveMetadata(root, phone.repo.loadMetadata(root)!!.copy(importedAt = imported.toString()))
        phone.syncWithoutErrors()
        val client = server.client()
        val key = metadataKey(SyncCorpus.NOVEL_SYNC_ID)
        client.put(key, "application/json", json.encodeToString(
            HttpSyncMetadataBlob.serializer(), remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).copy(importedAt = imported.toString()),
        ).toByteArray())
        phone.autoPush.stageBookDeletion(SyncCorpus.NOVEL_SYNC_ID, SyncCorpus.NOVEL_TITLE, HttpSyncContentType.Epub, imported.toString())
        val state = phone.repo.booksDirectory.resolve(".http_sync_deleted_books.json")
        val stamp = Regex("\"deletedAt\":\\s*\"[^\"]*\"")
        assertTrue(stamp.containsMatchIn(state.readText()))
        state.writeText(state.readText().replace(stamp, "\"deletedAt\":\"${imported.minusSeconds(3_600)}\""))
        phone.repo.deleteBook(phone.books().single().root)

        phone.syncWithoutErrors()

        assertEquals("$engine", 0, phone.books().size)
        assertNotNull("$engine", remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
    }

    /** Reading days of a book read and deleted without an account reach the account later. */
    @Test
    fun readingHistoryAloneIsNotReportedAsABookWithoutItsFile() = runBlocking {
        val phone = device("phone").apply { connected = false }
        phone.importNovel()
        val book = phone.books().single()
        phone.repo.saveStatistics(book.root, listOf(ReadingStatistics(
            title = SyncCorpus.NOVEL_TITLE, dateKey = "2026-12-01", charactersRead = 100, readingTime = 600.0,
            minReadingSpeed = 1, altMinReadingSpeed = 1, lastReadingSpeed = 1, maxReadingSpeed = 1, lastStatisticModified = 1_780_000_000_000L,
        )))
        phone.deleteBook(book)
        phone.connected = true
        phone.sync()
        phone.poll()
        assertEquals(listOf("books/${SyncCorpus.NOVEL_SYNC_ID}/statistics"), server.client().list("books/").keys.map { it.key })
        val tablet = device("tablet")
        tablet.syncWithoutErrors()
        assertEquals(emptySet<String>(), tablet.lastResult!!.unavailableBooks)
        assertEquals(emptyList<String>(), fullPasses(tablet))
    }

    @Test
    fun aDamagedShelfFileDoesNotEmptyTheShelvesOnOtherDevices() = forEachEngine { engine ->
        val phone = device("phone$engine", engine)
        phone.importNovel()
        phone.placeOnShelf(phone.books().single(), "Favourites")
        phone.syncWithoutErrors()
        val tablet = device("tablet$engine", engine)
        tablet.syncWithoutErrors()
        assertEquals("Favourites", tablet.shelfNameOf(SyncCorpus.NOVEL_SYNC_ID))
        Thread.sleep(1_100)
        val damaged = """[{"name":"Favourites","bookIds":["a"""
        phone.repo.booksDirectory.resolve("shelves.json").writeText(damaged)
        phone.importNovel(title = "Another Novel")

        phone.syncWithoutErrors()
        tablet.syncWithoutErrors()

        assertEquals("$engine", "Favourites", remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).shelfName)
        assertEquals("$engine", "Favourites", tablet.shelfNameOf(SyncCorpus.NOVEL_SYNC_ID))
        assertEquals("$engine: the server's placement repairs this device", "Favourites", phone.shelfNameOf(SyncCorpus.NOVEL_SYNC_ID))
        assertTrue("$engine: the damaged file is set aside", phone.repo.booksDirectory.walkTopDown().any { it.isFile && it.readText() == damaged })
    }
}
