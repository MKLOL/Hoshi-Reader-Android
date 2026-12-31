package moe.antimony.hoshi.features.sync.integration

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.backup.HoshiBackupRepository
import moe.antimony.hoshi.features.sync.http.BOOKS_MAP_KEY
import moe.antimony.hoshi.features.sync.http.HttpSyncContentType
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvList
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFileFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.antimony.hoshi.features.sync.http.HttpSyncMetadataBlob
import moe.antimony.hoshi.features.sync.http.epubZipKey
import moe.antimony.hoshi.features.sync.http.metadataKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Sync deletes and replaces books, so these state what must never happen to a library: production
 * engines, map exchange and hooks of several installs over real HTTP. The iOS app keeps the same
 * rules in `SyncReconcileRaceTests`.
 */
class LibraryProtectionIntegrationTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
    }

    @get:Rule val temp = TemporaryFolder()
    private val server get() = serverRule.server
    private val devices = mutableListOf<SyncDevice>()
    private val directories = mutableMapOf<String, File>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before fun reset() = server.reset()
    @After fun close() = devices.forEach(SyncDevice::close)

    private fun files(name: String): File = directories.getOrPut(name) { temp.newFolder(name) }

    private fun device(
        name: String,
        cloudCatalogue: Boolean = false,
        decorate: (HttpSyncKvTransport) -> HttpSyncKvTransport = { it },
    ): SyncDevice = SyncDevice(
        name, SyncEngine.V3, files(name), server,
        installationId = UUID.nameUUIDFromBytes(name.toByteArray()).toString(),
        decorateTransport = decorate, cloudCatalogue = cloudCatalogue,
    ).also { devices += it }

    private suspend fun remoteMetadata(syncId: String): HttpSyncMetadataBlob =
        json.decodeFromString(server.client().get(metadataKey(syncId))!!.body.toString(Charsets.UTF_8))

    @Test
    fun aBookBroughtBackByABackupSurvivesTheNextSyncAndReturnsToOtherDevices() = runBlocking {
        val phone = device("phone")
        phone.importNovel()
        phone.sync()
        val tablet = device("tablet")
        tablet.sync()
        val backup = HoshiBackupRepository(files("phone"))
        val archive = ByteArrayOutputStream().also { backup.exportBooks(it) }.toByteArray()
        phone.deleteBook(phone.books().single())
        phone.sync()
        tablet.sync()
        assertEquals("the deletion reached the tablet", 0, tablet.books().size)
        assertNotNull(remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)

        backup.restoreBooks(archive.inputStream())
        assertEquals(emptyList<String>(), phone.sync().errors)

        assertEquals(SyncCorpus.NOVEL_SYNC_ID, phone.books().single().metadata.syncId)
        assertNull(remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
        tablet.sync()
        assertEquals(SyncCorpus.NOVEL_SYNC_ID, tablet.books().single().metadata.syncId)
    }

    @Test
    fun aBookDeletedWithoutAnAccountStaysInTheAccountConnectedLater() = runBlocking {
        val tablet = device("tablet")
        tablet.importNovel()
        tablet.sync()
        // The phone has its own copy and no sync token; the user deletes it to free space.
        val phone = device("phone").apply { connected = false }
        phone.importNovel()
        phone.deleteBook(phone.books().single())
        assertEquals(emptySet<String>(), phone.stagedDeletions())

        phone.connected = true
        assertEquals(emptyList<String>(), phone.sync().errors)
        tablet.sync()

        assertNull(remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
        assertEquals("the tablet keeps its book", 1, tablet.books().size)
        assertEquals("the phone gets the account's copy", 1, phone.books().size)
    }

    @Test
    fun aDeletionStaysWithTheAccountItWasMadeIn() = runBlocking {
        SyncTestServer.start().use { other ->
            val owner = device("owner")
            owner.importNovel()
            owner.sync()
            val phone = device("phone")
            phone.sync()
            val id = SyncCorpus.NOVEL_SYNC_ID
            val elsewhere = SyncDevice("other-owner", SyncEngine.V3, files("other-owner"), other).also { devices += it }
            elsewhere.importNovel()
            elsewhere.sync()

            // Deleted while the first account cannot be reached; then the second one is entered.
            phone.repo.deleteBookOffline(phone)
            val switched = SyncDevice("phone", SyncEngine.V3, files("phone"), other).also { devices += it }
            assertEquals(emptyList<String>(), switched.sync().errors)

            val blob = other.client().get(metadataKey(id))!!.body.toString(Charsets.UTF_8)
            assertNull("another account keeps its copy", json.decodeFromString<HttpSyncMetadataBlob>(blob).deletedAt)
            assertEquals("it still waits for its own account", setOf(id), switched.stagedDeletions(phone.settings.account))
            switched.books().forEach { switched.repo.deleteBook(it.root) }

            assertEquals(emptyList<String>(), phone.sync().errors)
            assertNotNull(remoteMetadata(id).deletedAt)
            assertEquals(emptySet<String>(), phone.stagedDeletions())
        }
    }

    /** Builds up to 1.2.5 staged deletions in one list for whichever account came next. */
    @Test
    fun deletionsStagedByAnOlderBuildAreNeverPublished() = runBlocking {
        val tablet = device("tablet")
        tablet.importNovel()
        tablet.sync()
        val phone = device("phone")
        phone.repo.booksDirectory.mkdirs()
        phone.repo.booksDirectory.resolve(".http_sync_deleted_books.json").writeText(
            """{"${SyncCorpus.NOVEL_SYNC_ID}":{"title":"${SyncCorpus.NOVEL_TITLE}","contentType":"epub","deletedAt":"${Instant.now()}"}}""",
        )
        assertEquals(emptyList<String>(), phone.sync().errors)
        tablet.sync()
        assertEquals(1, tablet.books().size)
        assertEquals(1, phone.books().size)
        // The old list does not get in the way of a new deletion.
        phone.deleteBook(phone.books().single())
        phone.sync()
        tablet.sync()
        assertEquals("a deletion made now is one", 0, tablet.books().size)
    }

    @Test
    fun anEpubThatSyncAlreadyInstalledIsTheSameBookWhenItsFileIsImported() = runBlocking {
        for (title in listOf("Plain Title", "物語", "物語 1")) {
            server.reset()
            val phone = device("phone-$title")
            val id = phone.repo.loadMetadata(phone.importEpubFile(title).root)!!.syncId!!
            phone.sync()
            val tablet = device("tablet-$title")
            tablet.sync()
            val synced = tablet.books().single()
            tablet.repo.saveBookmark(synced.root, SyncCorpus.bookmark(0, 800_000_000.0))

            val again = tablet.importEpubFile(title)

            assertTrue(title, again.alreadyInstalled)
            assertEquals(synced.root.canonicalFile, again.root.canonicalFile)
            assertEquals(id, tablet.books().single().metadata.syncId)
            assertEquals(800_000_000.0, tablet.repo.loadBookmark(synced.root)!!.lastModified!!, 0.0)
            val outcome = tablet.sync()
            assertEquals(emptyList<String>(), outcome.errors)
            assertEquals("$title: nothing is uploaded again", 0, outcome.transferredPayloads)
            phone.sync()
            assertEquals(listOf(id), phone.books().map { it.metadata.syncId })
        }
    }

    @Test
    fun reselectingAnEpubVerifiesTheArchiveWithoutReplacingAnotherDevicesEdition() = runBlocking {
        for (engine in SyncEngine.entries) {
            server.reset()
            val phone = device("phone-$engine")
            val title = "Trial"
            val id = phone.repo.loadMetadata(phone.importEpubFile(title).root)!!.syncId!!
            assertEquals(1, phone.sync().uploadedPayloads)
            val key = epubZipKey(id)
            var onArchiveListing: suspend () -> Unit = {}
            val tablet = SyncDevice("tablet", engine, files("tablet-$engine"), server, decorateTransport = { base ->
                object : HttpSyncKvTransport by base {
                    override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList =
                        base.list(prefix, since, cursor, limit).also { if (prefix == key) onArchiveListing() }
                }
            }).also { devices += it }
            assertEquals(1, tablet.sync().downloadedPayloads)
            val client = server.client()
            val original = client.get(key)!!.body
            client.delete(key)
            val same = tablet.importEpubFile(title)
            assertTrue(same.alreadyInstalled)
            assertFalse(tablet.codec.hasPayloadContentDirty(same.root))
            server.clearRequests()
            repeat(2) {
                val result = tablet.sync()
                assertTrue("$engine must report the missing ZIP", result.errors.isNotEmpty())
                assertEquals(0, result.transferredPayloads)
                assertTrue(tablet.codec.hasPendingVerification(same.root))
            }
            assertFalse(server.requests().any { it.isPayloadUpload || it.isPayloadDownload || it.isManifestWrite })

            client.put(key, "application/zip", original)
            assertEquals(emptyList<String>(), tablet.sync().errors)
            assertFalse(tablet.codec.hasPendingVerification(same.root))

            // The publisher switches editions after the server has listed the old ZIP.
            assertTrue(tablet.importEpubFile(title).alreadyInstalled)
            val revised = phone.importEpubFile(title, "Revised")
            onArchiveListing = {
                onArchiveListing = {}
                assertTrue(phone.codec.uploadIfChanged(client, id, revised.root, title, HttpSyncContentType.Epub))
            }
            assertTrue("$engine must retry a changed manifest", tablet.sync().errors.isNotEmpty())
            assertTrue(tablet.codec.hasPendingVerification(same.root))
            val updated = server.etags().getValue(key)
            val retry = tablet.sync()
            assertEquals("$engine", emptyList<String>(), retry.errors)
            assertEquals(1, retry.downloadedPayloads)
            assertEquals(0, retry.uploadedPayloads)
            assertEquals(updated, server.etags().getValue(key))
            assertTrue(same.root.resolve("OEBPS/chapter.xhtml").readText().contains("Revised"))
            assertFalse(tablet.codec.hasPendingVerification(same.root))
        }
    }

    @Test
    fun anotherEditionOfASyncedBookIsAddedBesideItAndCanBeDeletedAlone() = runBlocking {
        val title = "物語 1"
        val phone = device("phone")
        phone.importEpubFile(title, "First edition")
        phone.sync()
        val tablet = device("tablet")
        tablet.sync()
        val synced = tablet.books().single()

        val second = tablet.importEpubFile(title, "Second edition")

        assertEquals("two books, two identities", 2, tablet.books().map { it.metadata.syncId }.toSet().size)
        assertTrue(synced.root.resolve("OEBPS/chapter.xhtml").readText().contains("First edition"))
        tablet.sync()
        phone.sync()
        assertEquals(2, phone.books().size)
        assertTrue("the phone keeps its edition", phone.books().any { it.root.resolve("OEBPS/chapter.xhtml").readText().contains("First edition") })

        tablet.deleteBook(tablet.books().single { it.root.canonicalFile == second.root.canonicalFile })
        tablet.sync()
        phone.sync()
        assertEquals(listOf(synced.metadata.syncId), tablet.books().map { it.metadata.syncId })
        assertEquals(listOf(synced.metadata.syncId), phone.books().map { it.metadata.syncId })
    }

    /** Builds up to 1.2.5 could leave two folders with one identity. */
    @Test
    fun deletingOneOfTwoCopiesWithOneIdentityKeepsTheOtherEverywhere() = runBlocking {
        val phone = device("phone")
        phone.importEpubFile("物語 1")
        phone.sync()
        val tablet = device("tablet")
        tablet.sync()
        val synced = tablet.books().single()
        val copy = synced.root.parentFile!!.resolve("物語 1")
        synced.root.copyRecursively(copy)
        tablet.repo.saveMetadata(copy, synced.metadata.copy(id = UUID.randomUUID().toString(), folder = copy.name))
        assertEquals(2, tablet.books().size)

        tablet.deleteBook(tablet.books().single { it.root.canonicalFile == copy.canonicalFile })
        assertEquals(emptySet<String>(), tablet.stagedDeletions())
        assertEquals(emptyList<String>(), tablet.sync().errors)
        phone.sync()
        assertEquals(listOf(synced.metadata.id), tablet.books().map { it.metadata.id })
        assertEquals(1, phone.books().size)

        tablet.deleteBook(tablet.books().single())
        phone.sync()
        assertEquals("deleting the last copy is a deletion", 0, phone.books().size)
    }

    @Test
    fun aBookImportedWhileItsDownloadRunsIsNotAddedTwice() = runBlocking {
        val title = "Integration Novel"
        val phone = device("phone")
        phone.importEpubFile(title)
        phone.sync()
        var onDownload: suspend () -> Unit = {}
        val tablet = device("tablet") { base ->
            object : HttpSyncKvTransport by base {
                override suspend fun downloadToFile(key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?): HttpSyncKvFileFetched? =
                    base.downloadToFile(key, targetFile, onByteProgress).also { onDownload() }
            }
        }
        // The hook's push shares the running sync's scope, so nothing here waits for it.
        onDownload = { tablet.importEpubFile(title, waitForPush = false) }
        assertEquals(emptyList<String>(), tablet.sync().errors)
        assertEquals("only the user's own copy", listOf(title), tablet.books().map { it.root.name })
        tablet.awaitPushes()

        onDownload = {}
        assertEquals(emptyList<String>(), tablet.sync().errors)
        phone.sync()
        assertEquals(1, tablet.books().size)
        assertEquals(phone.books().map { it.metadata.syncId }, tablet.books().map { it.metadata.syncId })
    }

    @Test
    fun aStoppedUploadLeavesNothingInTheLibraryOrItsBackups() = runBlocking {
        val packed = mutableListOf<File>()
        val phone = device("phone") { base ->
            object : HttpSyncKvTransport by base {
                override suspend fun putFile(key: String, contentType: String, file: File, onByteProgress: ((Long, Long) -> Unit)?): HttpSyncKvWriteResponse {
                    packed += file
                    return base.putFile(key, contentType, file, onByteProgress)
                }
            }
        }
        phone.importNovel()
        // What a build up to 1.2.5 left when it was stopped while sending.
        val leftover = phone.repo.booksDirectory.resolve("hoshi-sync-upload-123.zip").apply { writeBytes(ByteArray(1000)) }
        val archive = ByteArrayOutputStream().also { HoshiBackupRepository(files("phone")).exportBooks(it) }.toByteArray()
        val names = ZipInputStream(archive.inputStream()).use { zip -> generateSequence { zip.nextEntry?.name }.toList() }
        assertTrue("$names", names.isNotEmpty() && names.none { it.startsWith("hoshi-sync") })

        assertEquals(emptyList<String>(), phone.sync().errors)
        assertFalse("gone with the first upload", leftover.exists())
        val upload = packed.single()
        assertFalse("${upload.path} is outside the library", upload.startsWith(phone.repo.booksDirectory))
        assertFalse(upload.exists())
    }

    @Test
    fun aBookCanBeDeletedWhenItsDeletionCannotBeRecorded() = runBlocking {
        val phone = device("phone")
        phone.importNovel()
        phone.sync()
        // The file the pending deletions are kept in cannot be written, as on a full disk.
        val record = phone.repo.booksDirectory.resolve(".http_sync_deleted_books.json").apply { resolve("in the way").mkdirs() }
        phone.deleteBook(phone.books().single())
        assertEquals(0, phone.books().size)
        record.deleteRecursively()
        assertEquals(emptyList<String>(), phone.sync().errors)
        assertNull("no other device lost it", remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
    }

    @Test
    fun aMangaDeletedWhileItsChatsDownloadDoesNotComeBackUntitled() = runBlocking {
        val phone = device("phone")
        phone.importManga()
        phone.sync()
        var onChat: suspend () -> Unit = {}
        val tablet = device("tablet") { base ->
            object : HttpSyncKvTransport by base {
                override suspend fun get(key: String): HttpSyncKvFetched? = base.get(key).also { if ("/chat/" in key) onChat() }
            }
        }
        tablet.sync()
        phone.authorChat(phone.books().single(), AiChatEntry("bubble", "prompt", "model", "reply", 800_000_000.0))
        val entry = tablet.books().single()
        var deleted = false
        // Its push shares the running sync's scope, so nothing here waits for it.
        onChat = { if (!deleted) { deleted = true; tablet.deleteBook(entry, waitForPush = false) } }
        tablet.sync()
        assertTrue(deleted)
        assertEquals(emptyList<String>(), tablet.books().map { it.root.name })
    }

    /** The iOS app's `testABookImportedElsewhereAfterItsDeletionHereComesBack`. */
    @Test
    fun anOfflineDeletionDoesNotReplaceALaterImportOnAnotherDevice() = runBlocking {
        for (engine in SyncEngine.entries) {
            server.reset()
            val phone = SyncDevice("phone$engine", engine, files("phone$engine"), server).also { devices += it }
            val tablet = device("tablet$engine")
            val laptop = device("laptop$engine")
            val title = "Integration Novel"
            val id = phone.repo.loadMetadata(phone.importEpubFile(title, "First").root)!!.syncId!!
            for (device in listOf(phone, tablet, laptop)) device.sync()

            phone.repo.deleteBookOffline(phone)
            Thread.sleep(20)
            tablet.deleteBook(tablet.books().single())
            laptop.sync()
            assertEquals(0, laptop.books().size)
            Thread.sleep(20)
            tablet.importEpubFile(title, "Second")
            tablet.sync()
            laptop.sync()

            repeat(2) { assertEquals("$engine", emptyList<String>(), phone.sync().errors) }
            assertNull("$engine", remoteMetadata(id).deletedAt)
            assertEquals(emptySet<String>(), phone.stagedDeletions())
            laptop.sync()
            tablet.sync()
            for (device in listOf(phone, tablet, laptop)) assertEquals("$engine ${device.name}", 1, device.books().size)
        }
    }

    /** Every new part of a long upload used to make each open app read its whole library. */
    /** The first pass over a large library is saved on the way. What it leaves is not a finished pass. */
    @Test
    fun aPassTheEndOfTheProcessInterruptsChangesNothingAndTheNextOneFinishesIt() = runBlocking {
        val client = server.client()
        suspend fun upload(id: String) {
            client.put(metadataKey(id), "application/json",
                """{"title":"$id","contentType":"mokuro","importedAt":"2026-12-20T00:00:00.000Z"}""".toByteArray())
            client.put("books/$id/payload.parts.v1", "application/json",
                """{"sha256":"sha256:${"a".repeat(64)}","sizeBytes":1000000000,"originalName":"$id","format":"mokuro","contentSha256":"sha256:${"b".repeat(64)}"}""".toByteArray())
        }
        upload("known_manga")
        val before = device("tablet", cloudCatalogue = true)
        before.importNovel()
        assertEquals(emptyList<String>(), before.sync().errors)
        assertEquals(listOf("known_manga"), before.cloudBooks!!.records().map { it.syncId })

        suspend fun map(): Map<String, String> = json.decodeFromString(client.get(BOOKS_MAP_KEY)!!.body.toString(Charsets.UTF_8))
        val more = List(130) { "manga_%03d".format(it) }
        for (id in more) upload(id)
        val complete = map() + (more + "known_manga").associateWith { "sha256:${"b".repeat(64)}" }
        client.put(BOOKS_MAP_KEY, "application/json", json.encodeToString(complete).toByteArray())
        val stored = server.etags()
        val reached = CompletableDeferred<Unit>()
        val interrupted = device("tablet", cloudCatalogue = true) { base ->
            object : HttpSyncKvTransport by base {
                private var reads = 0
                override suspend fun get(key: String): HttpSyncKvFetched? {
                    if (key.startsWith("books/") && ++reads == 230) {
                        reached.complete(Unit)
                        awaitCancellation()
                    }
                    return base.get(key)
                }
            }
        }
        val pass = launch { interrupted.sync() }
        reached.await()
        // The process ends here: only what is on the disk goes on.
        directories["tablet"] = temp.newFolder("tablet after the restart").also { files("tablet").copyRecursively(it, overwrite = true) }
        pass.cancelAndJoin()
        assertEquals("nothing was sent or deleted", stored, server.etags())

        val tablet = device("tablet", cloudCatalogue = true)
        assertEquals("the library is as it was", listOf(SyncCorpus.NOVEL_SYNC_ID), tablet.books().map { it.metadata.syncId })
        assertEquals(listOf("known_manga"), tablet.cloudBooks!!.records().map { it.syncId })
        assertTrue(files("tablet").resolve("Books/.http_sync_v3_remote_cache.json").readText().contains("manga_050"))
        val handled = json.parseToJsonElement(files("tablet").resolve("Books/.http_sync_exchange_cache.json").readText()).jsonObject.getValue("legacyEtags").jsonObject
        assertEquals("nothing new counts as handled yet", emptyList<String>(), handled.keys.filter { "/manga_" in it })

        server.clearRequests()
        assertEquals(emptyList<String>(), tablet.sync().errors)
        assertEquals((more + "known_manga").toSet(), tablet.cloudBooks!!.records().map { it.syncId }.toSet())
        assertEquals(more.size, tablet.lastResult!!.newCloudBooks)
        val again = server.requests().count { it.method == "GET" && (it.path.endsWith("/metadata") || it.path.endsWith(".parts.v1")) }
        assertTrue("$again of 260 were read again", again <= 160)
        assertEquals("the shared map keeps them all", complete, map())
        assertEquals("and no book was changed or deleted", stored.filterKeys { it.startsWith("books/") }, server.etags().filterKeys { it.startsWith("books/") })
    }

    @Test
    fun uploadedVideoAndBookPartsDoNotStartFullSyncs() = runBlocking {
        val phone = device("phone")
        phone.importNovel()
        phone.sync()
        val client = server.client()
        for (key in listOf("videos/v1/files/movie/0.part", "book-parts/v1/manga/${"a".repeat(64)}/0.part")) {
            client.put(key, "application/octet-stream", ByteArray(10))
            assertFalse(key, phone.batchState.syncMaps(client).let { it.otherChanged || it.booksChanged || it.needsBootstrap })
        }
        client.put("books/other/metadata", "application/json", """{"title":"Other","contentType":"epub"}""".toByteArray())
        assertTrue(phone.batchState.syncMaps(client).otherChanged)
    }

    /** The staged record alone, as when the immediate push finds no network. */
    private suspend fun moe.antimony.hoshi.epub.BookRepository.deleteBookOffline(device: SyncDevice) {
        val entry = device.books().single()
        device.autoPush.stageBookDeletion(entry.metadata.syncId!!, entry.metadata.title!!, moe.antimony.hoshi.features.sync.http.HttpSyncContentType.Epub)
        deleteBook(entry.root)
    }
}
