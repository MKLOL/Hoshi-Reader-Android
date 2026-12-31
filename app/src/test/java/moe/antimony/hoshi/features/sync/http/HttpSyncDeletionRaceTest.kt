package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookUnavailableException
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.SasayakiPlaybackData
import moe.antimony.hoshi.features.bookshelf.deleteBookFromShelf
import moe.antimony.hoshi.features.bookshelf.deleteBooksFromShelf
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import moe.antimony.hoshi.features.sync.v3.V3SyncEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/** A delete that waited in a local queue belongs to the old copy of the book. */
class HttpSyncDeletionRaceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val settings = HttpSyncSettings("https://example.invalid", "test")
    private val json = Json { ignoreUnknownKeys = true }
    private val store = HttpSyncDeletedBookStateStore(json)
    private val key = metadataKey("book")
    private val deleted = HttpSyncDeletedBookRecord(
        "Book", HttpSyncContentType.Epub, "2025-01-02T00:00:00Z", "2025-01-01T00:00:00Z",
    )
    private val restored = HttpSyncMetadataBlob(
        "Book", HttpSyncContentType.Epub, importedAt = "2025-01-03T00:00:00Z", rev = 1,
    )

    private fun BookRepository.stage(record: HttpSyncDeletedBookRecord) =
        store.recordDeletedBook(booksDirectory, settings.account, "book", record)

    private fun BookRepository.pending() = store.load(booksDirectory, settings.account)["book"]

    private suspend fun ContentAddressedKv.save(blob: HttpSyncMetadataBlob) {
        put(key, "application/json", json.encodeToString(HttpSyncMetadataBlob.serializer(), blob).encodeToByteArray())
    }

    private fun ContentAddressedKv.metadata() =
        json.decodeFromString(HttpSyncMetadataBlob.serializer(), body(key).decodeToString())

    private suspend fun BookRepository.retry(v3: Boolean, transport: HttpSyncKvTransport): HttpSyncResult =
        HttpSyncEngineDispatcher.syncOnce(
            HttpSyncReconciler(this), V3SyncEngine(this), settings.copy(useV3Sync = v3), transport,
        )

    private suspend fun BookRepository.push(transport: HttpSyncKvTransport) = coroutineScope {
        stage(deleted)
        val hooks = HttpSyncAutoPush(
            this@push, HttpSyncPusher(this@push, transportFactory = { transport }),
            HttpSyncReconciler(this@push), { settings }, this,
        )
        hooks.onBookDeleted("book", deleted.title, deleted.contentType, deleted.deletedAt)
    }

    @Test
    fun listedMetadataMustRemainReadableUntilInstallationButLegacyArchivesStillImport() = runBlocking {
        for (v3 in listOf(true, false)) for (missingRead in listOf(1, 2)) {
            val repo = BookRepository(tmp.newFolder())
            val source = BookRepository(tmp.newFolder())
            val server = ContentAddressedKv()
            val manga = HttpSyncContentType.Mokuro
            val codec = HttpSyncPayloadCodec()
            for (title in listOf("Book", "Legacy")) {
                val root = SyncCorpus.importManga(source, title, 2)
                codec.uploadIfChanged(server, title.lowercase(), root, title, manga)
            }
            val original = restored.copy(contentType = manga)
            server.save(original)
            server.resetCounts()
            var reads = 0
            val racing = object : HttpSyncKvTransport by server {
                override suspend fun get(key: String): HttpSyncKvFetched? {
                    if (key == this@HttpSyncDeletionRaceTest.key && ++reads == missingRead) {
                        server.delete(key)
                    }
                    return server.get(key)
                }
            }

            val first = repo.retry(v3, racing)
            assertTrue("v3=$v3 missingRead=$missingRead", first.errors.isNotEmpty())
            assertEquals("legacy", repo.loadBookEntries().single().metadata.syncId)
            assertEquals(1, first.downloadedPayloads)
            assertFalse(key in server.keys())
            assertFalse(key in server.putKeys)

            server.save(original)
            val second = repo.retry(v3, server)
            assertTrue(second.errors.toString(), second.errors.isEmpty())
            assertEquals(1, second.downloadedPayloads)
            assertEquals(original.importedAt, repo.loadBookEntries().single { it.metadata.syncId == "book" }.metadata.importedAt)
        }
    }

    @Test
    fun existingCopyDoesNotRepublishWhenListedMetadataIsMissing() = runBlocking {
        for (v3 in listOf(true, false)) {
            val repo = BookRepository(tmp.newFolder())
            val root = SyncCorpus.importManga(repo, "Book", 2)
            val server = ContentAddressedKv()
            server.listGhost(key)

            val first = repo.retry(v3, server)
            assertTrue(first.errors.isNotEmpty())
            assertEquals(root.canonicalFile, repo.loadBookEntries().single().root.canonicalFile)
            assertTrue(server.putKeys.toString(), server.putKeys.none { it.startsWith("books/book/") })
        }
    }

    @Test
    fun aDeleteWhileDownloadingPreventsPublicationAndSurvivesAnotherSync() = runBlocking {
        for (v3 in listOf(true, false)) for (local in listOf(true, false)) {
            val repo = BookRepository(tmp.newFolder())
            val server = ContentAddressedKv()
            val manga = HttpSyncContentType.Mokuro
            val source = SyncCorpus.importManga(BookRepository(tmp.newFolder()), "Book", 2)
            HttpSyncPayloadCodec().uploadIfChanged(server, "book", source, "Book", manga)
            val original = restored.copy(contentType = manga, importedAt = deleted.importedAt)
            server.save(original)
            var interrupted = false
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun downloadToFile(
                    key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?,
                ): HttpSyncKvFileFetched? {
                    val file = server.downloadToFile(key, targetFile, onByteProgress)
                    if (key == payloadZipKey("book")) {
                        interrupted = true
                        if (local) {
                            val root = SyncCorpus.importManga(repo, "Book", 2)
                            repo.stage(deleted.copy(contentType = manga))
                            repo.deleteBook(root)
                        } else {
                            server.save(original.copy(deletedAt = deleted.deletedAt))
                        }
                    }
                    return file
                }
            }
            val first = repo.retry(v3, delayed)
            assertTrue(first.errors.toString(), first.errors.isEmpty())
            assertTrue(interrupted)
            assertTrue("v3=$v3 local=$local", repo.loadBookEntries().isEmpty())
            assertEquals(0, first.downloadedPayloads)
            val second = repo.retry(v3, server)
            assertTrue(second.errors.toString(), second.errors.isEmpty())
            assertTrue(repo.loadBookEntries().isEmpty())
            assertEquals(deleted.deletedAt, server.metadata().deletedAt)
            assertNull(repo.pending())

            // A later import belongs to the new edition. A different account's deletion is private.
            store.recordDeletedBook(repo.booksDirectory, "other", "book", deleted.copy(contentType = manga))
            server.save(restored.copy(contentType = manga))
            val recovered = repo.retry(v3, server)
            assertTrue(recovered.errors.toString(), recovered.errors.isEmpty())
            assertEquals(restored.importedAt, repo.loadBookEntries().single().metadata.importedAt)
            assertTrue("book" in store.load(repo.booksDirectory, "other"))
        }
    }

    @Test
    fun movesMadeWhileReadingMetadataRemainVisibleAndReachTheServer() = runBlocking {
        for (v3 in listOf(true, false)) for (name in listOf("Local", null)) {
            val repo = BookRepository(tmp.newFolder())
            val root = SyncCorpus.importNovel(repo, "Book")
            val bookId = repo.loadMetadata(root)!!.id
            val shelves = HttpSyncShelfStateStore(json)
            val initial = HttpSyncShelfPlacementRecord("Old", "2025-01-01T00:00:00Z")
            val newest = HttpSyncShelfPlacementRecord(name, "2025-01-03T00:00:00Z")
            suspend fun place(record: HttpSyncShelfPlacementRecord) {
                repo.saveShelves(listOfNotNull(record.shelfName?.let { BookShelf(it, listOf(bookId)) }))
                shelves.recordPlacement(repo.booksDirectory, "book", record)
            }
            place(initial)
            val server = ContentAddressedKv()
            server.save(restored.copy(shelfName = "Remote", shelfUpdatedAt = "2025-01-02T00:00:00Z"))
            var moved = false
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun get(key: String): HttpSyncKvFetched? {
                    val result = server.get(key)
                    if (!moved && key == this@HttpSyncDeletionRaceTest.key) {
                        moved = true
                        place(newest)
                    }
                    return result
                }
            }
            for (transport in listOf(delayed, server)) {
                val sync = repo.retry(v3, transport)
                assertTrue(sync.errors.toString(), sync.errors.isEmpty())
                assertTrue(moved)
                assertEquals(name, repo.loadShelves().singleOrNull { bookId in it.bookIds }?.name)
                assertEquals(newest, shelves.load(repo.booksDirectory)["book"])
            }
            assertEquals(name, server.metadata().shelfName)
            assertEquals(newest.updatedAt, server.metadata().shelfUpdatedAt)
        }
    }

    @Test
    fun v3SnapshotDuringShelfRemovalCannotDropThePendingDelete() = runBlocking {
        snapshotDuringShelfRemoval(v3 = true)
    }

    @Test
    fun legacySnapshotDuringShelfRemovalCannotDropThePendingDelete() = runBlocking {
        snapshotDuringShelfRemoval(v3 = false)
    }

    private suspend fun snapshotDuringShelfRemoval(v3: Boolean) {
        val repo = BookRepository(tmp.newFolder(), ioDispatcher = Dispatchers.Unconfined)
        val root = repo.createBookDirectory("Book")
        repo.saveMetadata(root, BookMetadata(
            id = UUID.randomUUID().toString(), title = "Book", cover = null,
            folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = deleted.importedAt,
        ))
        SyncCorpus.writeContainer(root)
        repo.saveSasayakiPlayback(root, SasayakiPlaybackData(lastPosition = 1.0, audioUri = "content://example/audio"))
        val entry = repo.loadBookEntries().single()
        val server = ContentAddressedKv()
        server.save(restored.copy(importedAt = deleted.importedAt))
        lateinit var overlap: Deferred<HttpSyncResult>
        coroutineScope {
            val hooks = HttpSyncAutoPush(
                repo, HttpSyncPusher(repo, transportFactory = { server }),
                HttpSyncReconciler(repo), { settings }, this,
            )
            repo.deleteBookFromShelf(entry, hooks) {
                // Releasing the last linked audiobook happens after staging but before
                // moving the folder. Start the sync here, with no sleeps or scheduling race.
                overlap = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    val codec = HttpSyncPayloadCodec(Dispatchers.Unconfined)
                    HttpSyncEngineDispatcher.syncOnce(
                        HttpSyncReconciler(repo, ioDispatcher = Dispatchers.Unconfined, payloadCodec = codec),
                        V3SyncEngine(repo, ioDispatcher = Dispatchers.Unconfined, payloadCodec = codec),
                        settings.copy(useV3Sync = v3), server,
                    )
                }
            }
            overlap.await()
        }
        assertFalse(root.exists())
        assertTrue("The staged deletion disappeared", server.metadata().deletedAt != null || repo.pending() != null)
        val retry = repo.retry(v3, server)
        assertTrue(retry.errors.toString(), retry.errors.isEmpty())
        assertTrue(server.metadata().deletedAt != null)
        assertNull(repo.pending())
        assertTrue(repo.loadBookEntries().isEmpty())
    }

    @Test
    fun aFailedLocalRemovalOrNewerImportCancelsAnOldMarker() = runBlocking {
        for (v3 in listOf(true, false)) {
            for (reimported in listOf(true, false)) {
                val repo = BookRepository(tmp.newFolder())
                val root = repo.createBookDirectory("Book")
                val original = BookMetadata(
                    id = UUID.randomUUID().toString(), title = "Book", cover = null,
                    folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = deleted.importedAt,
                )
                repo.saveMetadata(root, original)
                SyncCorpus.writeContainer(root)
                // A failed removal can leave the original folder untouched after staging.
                // A deliberate reimport can also retain the folder and its id.
                repo.stage(deleted)
                val current = if (reimported) original.copy(importedAt = restored.importedAt) else original
                repo.saveMetadata(root, current)
                val server = ContentAddressedKv()
                server.save(restored.copy(importedAt = deleted.importedAt))
                val result = repo.retry(v3, server)
                assertTrue(result.errors.toString(), result.errors.isEmpty())
                assertEquals(current.importedAt, repo.loadMetadata(root)?.importedAt)
                assertEquals(current.id, repo.loadMetadata(root)?.id)
                assertNull(server.metadata().deletedAt)
                assertNull(repo.pending())
            }
        }
    }

    @Test
    fun staleShelfConfirmationDoesNotDeleteOrStageAReplacement() = runBlocking {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.createBookDirectory("Book")
        val original = BookMetadata(
            id = UUID.randomUUID().toString(), title = "Book", cover = null,
            folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = deleted.importedAt,
        )
        repo.saveMetadata(root, original)
        SyncCorpus.writeContainer(root)
        val selected = repo.loadBookEntries().single()
        val server = ContentAddressedKv()
        server.save(restored.copy(importedAt = deleted.importedAt))
        server.resetCounts()
        for (replacement in listOf(
            original.copy(importedAt = restored.importedAt),
            original.copy(id = UUID.randomUUID().toString()),
            original.copy(syncId = "another"),
        )) {
            repo.saveMetadata(root, replacement)
            coroutineScope {
                val hooks = HttpSyncAutoPush(
                    repo, HttpSyncPusher(repo, transportFactory = { server }),
                    HttpSyncReconciler(repo), { settings }, this,
                )
                val error = runCatching { repo.deleteBookFromShelf(selected, hooks) }.exceptionOrNull()
                assertTrue(error is BookUnavailableException)
            }
            assertEquals(replacement, repo.loadMetadata(root))
            assertTrue(root.resolve("META-INF/container.xml").isFile)
            assertNull(repo.pending())
            assertFalse(key in server.putKeys)
        }
    }

    @Test
    fun staleMiddleEntryInBulkConfirmationProtectsOnlyItsReplacement() = runBlocking {
        val repo = BookRepository(tmp.newFolder())
        for (id in listOf("a", "b", "c")) {
            val folder = repo.createBookDirectory(id)
            SyncCorpus.writeContainer(folder)
            repo.saveMetadata(folder, BookMetadata(id, id, null, folder.name, 0.0,
                syncId = id, importedAt = deleted.importedAt))
        }
        val selected = repo.loadBookEntries().sortedBy { it.metadata.id }
        val middle = selected[1]
        repo.saveMetadata(middle.root, middle.metadata.copy(importedAt = restored.importedAt))
        val failure = runCatching { repo.deleteBooksFromShelf(selected, null) }.exceptionOrNull()
        assertTrue(failure is BookUnavailableException)
        assertEquals(middle.root, repo.loadBookEntries().single().root)
        assertEquals(restored.importedAt, repo.loadMetadata(middle.root)?.importedAt)
    }

    @Test
    fun immediateImportRestoresADeletedBookWithoutRegressingItsRevision() = runBlocking {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.createBookDirectory("Book")
        SyncCorpus.writeContainer(root)
        repo.saveMetadata(root, BookMetadata(
            id = UUID.randomUUID().toString(), title = "Book", cover = null,
            folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = restored.importedAt,
        ))
        val server = ContentAddressedKv()
        val previous = restored.copy(importedAt = "2099-01-01T00:00:00Z", deletedAt = deleted.deletedAt, rev = 9)
        server.save(previous)
        coroutineScope {
            val hooks = HttpSyncAutoPush(
                repo, HttpSyncPusher(repo, transportFactory = { server }),
                HttpSyncReconciler(repo), { settings }, this,
            )
            hooks.onBookImported(root, "Book", ContentType.Epub, restored.importedAt, "book")
        }
        assertEquals(restored.copy(rev = 9), server.metadata())
        assertEquals(9, HttpSyncRevisionStore(json).current(repo.booksDirectory, key).baseRev)
    }

    @Test
    fun selectingTheSameBytesPublishesTheImportWithoutOverwritingThePayloadOrShelf() = runBlocking {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.createBookDirectory("Book")
        SyncCorpus.writeContainer(root)
        val server = ContentAddressedKv()
        val previous = restored.copy(importedAt = deleted.importedAt, rev = 9,
            shelfName = "Reading", shelfUpdatedAt = "2025-01-04T00:00:00Z")
        server.save(previous)
        coroutineScope {
            val hooks = HttpSyncAutoPush(repo, HttpSyncPusher(repo, transportFactory = { server }),
                HttpSyncReconciler(repo), { settings }, this)
            hooks.onBookImported(root, "Book", ContentType.Epub, restored.importedAt, "book", payloadChanged = false)
        }
        assertEquals(previous.copy(importedAt = restored.importedAt), server.metadata())
        assertFalse(HttpSyncPayloadCodec().hasPayloadContentDirty(root))
    }

    @Test
    fun reselectingAFileCarriesThePendingShelfMove() = runBlocking {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.createBookDirectory("Book")
        SyncCorpus.writeContainer(root)
        val server = ContentAddressedKv()
        server.save(restored.copy(importedAt = deleted.importedAt, shelfName = "Old", shelfUpdatedAt = deleted.importedAt))
        val placement = HttpSyncShelfPlacementRecord("Reading", "2025-01-04T00:00:00Z")
        HttpSyncShelfStateStore(json).recordPlacement(repo.booksDirectory, "book", placement)
        coroutineScope {
            val hooks = HttpSyncAutoPush(repo, HttpSyncPusher(repo, transportFactory = { server }),
                HttpSyncReconciler(repo), { settings }, this)
            hooks.onBookImported(root, "Book", ContentType.Epub, restored.importedAt, "book", payloadChanged = false)
        }
        assertEquals("Reading", server.metadata().shelfName)
        assertEquals(placement.updatedAt, server.metadata().shelfUpdatedAt)
        assertEquals(restored.importedAt, server.metadata().importedAt)
    }

    @Test
    fun aShelfMoveOfTheDeletedEditionDoesNotRewriteTheTombstone() = runBlocking {
        val repo = BookRepository(tmp.newFolder())
        val server = ContentAddressedKv()
        val previous = restored.copy(importedAt = null, deletedAt = deleted.deletedAt, rev = 9)
        server.save(previous)
        server.resetCounts()
        coroutineScope {
            val hooks = HttpSyncAutoPush(
                repo, HttpSyncPusher(repo, transportFactory = { server }),
                HttpSyncReconciler(repo), { settings }, this,
            )
            hooks.onShelfPlacementChanged("Book", ContentType.Epub, deleted.importedAt, "Reading", "book")
        }
        assertEquals(previous, server.metadata())
        assertFalse(key in server.putKeys)
    }

    @Test
    fun localReimportDuringTheDeletionGetCancelsPublication() = runBlocking {
        for (v3 in listOf(true, false, null)) {
            val repo = BookRepository(tmp.newFolder())
            val server = ContentAddressedKv()
            repo.stage(deleted)
            var installed = false
            // Legacy sync checks outdated deletions before listing. Target the later
            // publication GET, when both engines have already scanned the library.
            var listed = v3 == null
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
                    listed = true
                    return server.list(prefix, since, cursor, limit)
                }
                override suspend fun get(key: String): HttpSyncKvFetched? {
                    val previous = server.get(key)
                    if (listed && key == this@HttpSyncDeletionRaceTest.key && !installed) {
                        installed = true
                        val root = repo.createBookDirectory("Book")
                        SyncCorpus.writeContainer(root)
                        repo.saveMetadata(root, BookMetadata(
                            id = UUID.randomUUID().toString(), title = "Book", cover = null,
                            folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = restored.importedAt,
                        ))
                    }
                    return previous
                }
            }
            if (v3 == null) repo.push(delayed) else {
                val result = repo.retry(v3, delayed)
                assertTrue(result.errors.toString(), result.errors.isEmpty())
                assertNull(repo.pending())
            }
            assertTrue("v3=$v3", installed)
            assertFalse("v3=$v3", key in server.putKeys)
            assertEquals(restored.importedAt, repo.loadBookEntries().single().metadata.importedAt)
        }
    }

    @Test
    fun immediateDeleteRespectsANewerImportWithoutAShelfTimestamp() = runBlocking {
        val server = ContentAddressedKv()
        server.save(restored)
        server.resetCounts()
        val repo = BookRepository(tmp.newFolder())
        repo.push(server)
        assertEquals(restored, server.metadata())
        assertEquals(0, server.puts)
        assertEquals(1, HttpSyncRevisionStore(json).current(repo.booksDirectory, key).baseRev)
    }

    @Test
    fun bothEnginesRecheckImportsThatArrivedAfterListing() = runBlocking {
        for (v3 in listOf(true, false)) {
            val repo = BookRepository(tmp.newFolder())
            repo.stage(deleted)
            val server = ContentAddressedKv()
            var changed = false
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
                    val snapshot = server.list(prefix, since, cursor, limit)
                    if (!changed) {
                        changed = true
                        server.save(restored)
                        server.resetCounts()
                    }
                    return snapshot
                }
            }
            val result = repo.retry(v3, delayed)
            assertTrue(result.errors.toString(), result.errors.isEmpty())
            assertTrue(changed)
            assertEquals(restored, server.metadata())
            assertFalse(key in server.putKeys)
            assertNull(repo.pending())
        }
    }

    @Test
    fun anImportBetweenGetAndPutWinsEvenOverAHigherRevisionDelete() = runBlocking {
        for (v3 in listOf(true, false, null)) {
            val repo = BookRepository(tmp.newFolder())
            repo.stage(deleted)
            val server = ContentAddressedKv()
            server.save(restored.copy(importedAt = deleted.importedAt))
            val revisions = HttpSyncRevisionStore(json)
            repeat(2) { revisions.bumpForLocalEdit(repo.booksDirectory, key) }
            var raced = false
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun putIfUnchanged(
                    key: String, contentType: String, body: ByteArray, expectedEtag: String?,
                ): HttpSyncKvWriteResponse {
                    if (key == this@HttpSyncDeletionRaceTest.key) {
                        raced = true
                        server.save(restored)
                    }
                    return server.putIfUnchanged(key, contentType, body, expectedEtag)
                }
            }
            if (v3 == null) repo.push(delayed) else {
                val result = repo.retry(v3, delayed)
                assertTrue(result.errors.toString(), result.errors.isEmpty())
                assertNull(repo.pending())
            }
            assertTrue("The write must be conditional", raced)
            assertEquals(restored, server.metadata())
        }
    }

    @Test
    fun aShelfUpdateCannotUndoDeletionAfterItsRead() = runBlocking {
        for (v3 in listOf(true, false, null)) {
            val repo = BookRepository(tmp.newFolder())
            val root = repo.createBookDirectory("Book")
            repo.saveMetadata(root, BookMetadata(
                id = UUID.randomUUID().toString(), title = "Book", cover = null,
                folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = deleted.importedAt,
            ))
            SyncCorpus.writeContainer(root)
            val server = ContentAddressedKv()
            server.save(restored.copy(importedAt = null))
            val tombstone = restored.copy(importedAt = null, deletedAt = deleted.deletedAt, rev = 2)
            var changed = false
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun get(key: String): HttpSyncKvFetched? {
                    val snapshot = server.get(key)
                    if (key == this@HttpSyncDeletionRaceTest.key && !changed) {
                        changed = true
                        server.save(tombstone)
                    }
                    return snapshot
                }
            }
            if (v3 == null) coroutineScope {
                val hooks = HttpSyncAutoPush(
                    repo, HttpSyncPusher(repo, transportFactory = { delayed }),
                    HttpSyncReconciler(repo), { settings }, this,
                )
                hooks.onShelfPlacementChanged("Book", ContentType.Epub, deleted.importedAt, "Reading", "book")
            } else {
                repo.retry(v3, delayed)
            }
            assertTrue(changed)
            assertEquals("v3=$v3", tombstone, server.metadata())
        }
    }

    @Test
    fun v3IncomingDeleteCannotRemoveAFreshLocalImport() = runBlocking {
        reimportDuringIncomingDelete(v3 = true)
    }

    @Test
    fun legacyIncomingDeleteCannotRemoveAFreshLocalImport() = runBlocking {
        reimportDuringIncomingDelete(v3 = false)
    }

    private suspend fun reimportDuringIncomingDelete(v3: Boolean) {
        for (newOwner in listOf(false, true)) {
            val repo = BookRepository(tmp.newFolder())
            val root = repo.createBookDirectory("Book")
            val original = BookMetadata(
                id = UUID.randomUUID().toString(), title = "Book", cover = null,
                folder = root.name, lastAccess = 0.0, syncId = "book", importedAt = deleted.importedAt,
            )
            repo.saveMetadata(root, original)
            SyncCorpus.writeContainer(root)
            // Picking the same file again retains its id and updates importedAt. A different
            // book can also occupy the old path before the network request comes back.
            val fresh = if (newOwner) original.copy(id = UUID.randomUUID().toString(), syncId = "other")
                else original.copy(importedAt = restored.importedAt)
            val server = ContentAddressedKv()
            server.save(restored.copy(importedAt = null, deletedAt = deleted.deletedAt))
            var changed = false
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun get(key: String): HttpSyncKvFetched? {
                    val snapshot = server.get(key)
                    if (key == this@HttpSyncDeletionRaceTest.key && !changed) {
                        changed = true
                        repo.saveMetadata(root, fresh)
                    }
                    return snapshot
                }
            }
            repo.retry(v3, delayed)
            assertTrue(changed)
            assertEquals("newOwner=$newOwner", fresh.id, repo.loadMetadata(root)?.id)
            assertEquals(fresh.importedAt, repo.loadMetadata(root)?.importedAt)
            assertTrue(root.resolve("META-INF/container.xml").isFile)
            val next = repo.retry(v3, server)
            assertTrue(next.errors.toString(), next.errors.isEmpty())
            assertEquals(fresh.id, repo.loadMetadata(root)?.id)
            assertEquals(if (newOwner) deleted.deletedAt else null, server.metadata().deletedAt)
        }
    }

    @Test
    fun unreadableMetadataLeavesTheDeleteForRetry() = runBlocking {
        for (v3 in listOf(true, false, null)) {
            val repo = BookRepository(tmp.newFolder())
            repo.stage(deleted)
            val server = ContentAddressedKv()
            server.put(key, "application/json", "{".encodeToByteArray())
            server.resetCounts()
            if (v3 == null) repo.push(server) else assertTrue(repo.retry(v3, server).hasErrors)
            assertFalse(key in server.putKeys)
            assertEquals(deleted, repo.pending())
        }
    }

    @Test
    fun deletingTheOriginalCopyKeepsTheLatestRevisionEvenWithClockSkew() = runBlocking {
        for (v3 in listOf(true, false)) {
            val repo = BookRepository(tmp.newFolder())
            repo.stage(deleted.copy(importedAt = restored.importedAt))
            val server = ContentAddressedKv()
            server.save(restored.copy(rev = 9))
            val result = repo.retry(v3, server)
            assertTrue(result.errors.toString(), result.errors.isEmpty())
            assertEquals(deleted.deletedAt, server.metadata().deletedAt)
            assertEquals(9, server.metadata().rev)
            assertNull(repo.pending())
        }
    }

    @Test
    fun aSecondDeleteOfTheSameTitleDuringPutStaysQueued() = runBlocking {
        for (v3 in listOf(true, false)) {
            val repo = BookRepository(tmp.newFolder())
            repo.stage(deleted)
            val second = deleted.copy(deletedAt = "2025-01-04T00:00:00Z", importedAt = restored.importedAt)
            val server = ContentAddressedKv()
            val delayed = object : HttpSyncKvTransport by server {
                override suspend fun putIfUnchanged(
                    key: String, contentType: String, body: ByteArray, expectedEtag: String?,
                ): HttpSyncKvWriteResponse {
                    if (key == this@HttpSyncDeletionRaceTest.key) repo.stage(second)
                    return server.putIfUnchanged(key, contentType, body, expectedEtag)
                }
            }
            val result = repo.retry(v3, delayed)
            assertTrue(result.errors.toString(), result.errors.isEmpty())
            assertEquals(deleted.deletedAt, server.metadata().deletedAt)
            assertEquals(second, repo.pending())
        }
    }
}
