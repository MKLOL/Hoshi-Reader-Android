package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.DeviceIdentity
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.epub.BookClock
import moe.antimony.hoshi.epub.BookInfo
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.features.bookshelf.BookshelfSettings
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.features.bookshelf.loadBookshelfResult
import moe.antimony.hoshi.features.bookshelf.openBookshelfBook
import moe.antimony.hoshi.features.bookshelf.bookshelfSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class HttpSyncBatchExchangeTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun readerChecksTheLegacyBookmarkBeforeMigrationAndIgnoresItAfterMapsExist() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val root = createBook(repository, "Book", "book")
        val bookId = requireNotNull(repository.loadMetadata(root)).id
        val server = ContentAddressedKv()
        suspend fun legacy(index: Int, time: Double) {
            val blob = HttpSyncBookmarkBlob(index, 0.0, index + 1, appleSecondsToRfc3339(time))
            server.put(bookmarkKey("book"), "application/json", json.encodeToString(HttpSyncBookmarkBlob.serializer(), blob).toByteArray())
        }
        legacy(35, 800_000_000.0)
        state.pullReaderBookmark(server, bookId)
        assertEquals(35, repository.openReadingPosition(root).initialBookmark?.chapterIndex)
        state.publishMaps(server)
        legacy(28, 800_000_100.0)
        state.pullReaderBookmark(server, bookId)
        assertEquals(35, repository.openReadingPosition(root).initialBookmark?.chapterIndex)
    }

    @Test
    fun noChangeUsesOneMetadataCall() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        state.publishMaps(transport)
        transport.resetCounts()

        val result = state.syncMaps(transport)

        assertFalse(result.needsBootstrap)
        assertFalse(result.booksChanged)
        assertEquals(1, transport.listCalls)
        assertEquals(0, transport.getCalls)
        assertEquals(0, transport.putCalls)
    }

    @Test
    fun unchangedPollsDoNotRewriteDurableStateOrOutbox() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Book", "book")
        root.resolve(PAYLOAD_SHA_CACHE_FILENAME).writeText("sha256:" + "a".repeat(64))
        state.publishMaps(transport)
        repository.saveBookmark(root, Bookmark(0, 0.2, 20, 800_000_000.0))
        state.queueBookmark(root, "Book", "book")
        state.syncMaps(transport)
        val files = listOf(".http_sync_exchange_cache.json", ".http_sync_pending_bookmarks.json")
            .map { repository.booksDirectory.resolve(it) }
        files.forEach {
            assertTrue(it.isFile)
            assertTrue(it.setLastModified(1_700_000_000_000L))
        }
        val stamps = files.map { it.lastModified() }
        transport.resetCounts()

        repeat(3) { state.syncMaps(transport) }

        assertEquals(stamps, files.map { it.lastModified() })
        assertEquals(3, transport.listCalls)
        assertEquals(0, transport.putCalls)
        assertEquals(0, transport.getCalls)
    }

    @Test
    fun previousVersionOutboxStillUploadsItsPendingBookmark() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Book", "book")
        state.publishMaps(transport)
        repository.saveBookmark(root, Bookmark(0, 0.7, 70, 800_000_000.0))
        repository.booksDirectory.resolve(".http_sync_pending_bookmarks.json").writeText(
            """[{"key":"books/book/bookmark","mutationId":"old-write","bodyBase64":"legacy-unused-body"}]""",
        )

        assertTrue(state.hasPending())
        state.syncMaps(transport)

        assertEquals(0.7, transport.bookmarks().getValue("book").value!!.progress, 0.0)
        assertFalse(state.hasPending())
    }

    @Test
    fun pageTurnsAcrossBooksUseOneBatchedPut() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val first = createBook(repository, "First", "first")
        val second = createBook(repository, "Second", "second")
        state.publishMaps(transport)

        repository.saveBookmark(first, Bookmark(0, 0.2, 20, 100.0))
        state.queueBookmark(first, "First", "first")
        repository.saveBookmark(first, Bookmark(0, 0.4, 40, 101.0))
        state.queueBookmark(first, "First", "first")
        repository.saveBookmark(second, Bookmark(2, 0.8, 80, 102.0))
        state.queueBookmark(second, "Second", "second")
        transport.resetCounts()

        state.syncMaps(transport)

        assertEquals(1, transport.listCalls)
        assertEquals(0, transport.getCalls)
        assertEquals(1, transport.putCalls)
        assertFalse(state.hasPending())
        val map = transport.bookmarks()
        assertEquals(2, map.size)
        assertEquals(0.4, map.getValue("first").value!!.progress, 0.0)
        assertEquals(0.8, map.getValue("second").value!!.progress, 0.0)
    }

    @Test
    fun simultaneousDevicesWriteDifferentShardsWithoutLosingEitherBookmark() = runBlocking {
        val firstRepository = BookRepository(temporaryFolder.newFolder("device-a"))
        val secondRepository = BookRepository(temporaryFolder.newFolder("device-b"))
        val firstState = HttpSyncBatchState(firstRepository)
        val secondState = HttpSyncBatchState(secondRepository)
        val transport = CountingMapTransport()
        val firstA = createBook(firstRepository, "First", "first")
        createBook(firstRepository, "Second", "second")
        createBook(secondRepository, "First", "first")
        val secondB = createBook(secondRepository, "Second", "second")
        firstState.publishMaps(transport)
        secondState.publishMaps(transport)

        firstRepository.saveBookmark(firstA, Bookmark(0, 0.7, 70, 800_000_000.0))
        firstState.queueBookmark(firstA, "First", "first")
        secondRepository.saveBookmark(secondB, Bookmark(0, 0.8, 80, 800_000_001.0))
        secondState.queueBookmark(secondB, "Second", "second")

        listOf(
            async { firstState.syncMaps(transport) },
            async { secondState.syncMaps(transport) },
        ).awaitAll()

        assertEquals(0.7, transport.bookmarks().getValue("first").value!!.progress, 0.0)
        assertEquals(0.8, transport.bookmarks().getValue("second").value!!.progress, 0.0)
        assertEquals(2, transport.bookmarkShardCount())
    }

    @Test
    fun unchangedLegacyKeyIsAcknowledgedButAnotherDevicesMetadataEditTriggersReconcile() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.4, 40, 800_000_000.0))
        transport.put(metadataKey("example"), "application/json; charset=utf-8", """{"title":"Example","contentType":"epub"}""".toByteArray())
        val bootstrap = state.syncMaps(transport)
        state.publishMaps(transport, bootstrap.observedLegacyEtags)
        assertFalse(state.syncMaps(transport).otherChanged)

        transport.put(metadataKey("example"), "application/json; charset=utf-8", """{"title":"Example","contentType":"epub","shelfName":"Done"}""".toByteArray())
        assertTrue(state.syncMaps(transport).otherChanged)
    }

    @Test
    fun perBookBookmarkAndStatisticsWritesNeverStartAFullReconcile() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.4, 40, 800_000_000.0))
        val bootstrap = state.syncMaps(transport)
        state.publishMaps(transport, bootstrap.observedLegacyEtags)
        assertFalse(state.syncMaps(transport).otherChanged)

        // An older build's reconcile rewrites the per-book bookmark key; the maps carry positions.
        transport.put(
            bookmarkKey("example"),
            "application/json; charset=utf-8",
            json.encodeToString(
                HttpSyncBookmarkBlob.serializer(),
                HttpSyncBookmarkBlob(0, 0.9, 90, "2026-08-26T12:30:00Z", 50),
            ).toByteArray(),
        )
        // Another device's reading statistics have their own lane.
        val history = ReadingStatistics("Example", "2026-09-29", readingTime = 600.0, deviceId = "tablet")
        transport.put(statisticsKey("example"), "application/json", json.encodeToString(
            HttpSyncStatisticsBlob.serializer(), HttpSyncStatisticsBlob(syncId = "example", entries = listOf(history)),
        ).toByteArray())
        val changes = state.syncMaps(transport)
        assertFalse("per-book bookmark and statistics writes must not start full reconciles", changes.otherChanged)
        assertTrue("the statistics lane picks the new reading up", changes.statisticsNeeded)
        state.runStatistics(transport, changes.listing)
        assertEquals(listOf(history), repository.loadStatistics(root))
        assertFalse(state.syncMaps(transport).statisticsNeeded)
    }

    @Test
    fun publishAcknowledgesOnlyThePreflightSnapshot() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val legacyKey = "books/example/bookmark.json"
        transport.put(legacyKey, "application/json", byteArrayOf(1))

        val preflight = state.syncMaps(transport)
        transport.put(legacyKey, "application/json", byteArrayOf(2))
        state.publishMaps(transport, preflight.observedLegacyEtags)

        assertTrue(state.syncMaps(transport).otherChanged)
    }

    @Test
    fun fullCycleRunnerCoalescesConcurrentManualAndBackgroundScans() = runBlocking {
        val runner = HttpSyncFullCycleRunner(this)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var invocations = 0
        suspend fun result() = HttpSyncResult(
            uploadedBookmarks = 0,
            uploadedChatEntries = 0,
            uploadedMetadata = 0,
            downloadedBookmarks = 0,
            downloadedChatEntries = 0,
            remoteOnlyBooks = 0,
            errors = emptyList(),
        )

        val manual = async {
            runner.run {
                invocations += 1
                entered.complete(Unit)
                release.await()
                result()
            }
        }
        entered.await()
        val background = async {
            runner.run {
                invocations += 1
                result()
            }
        }
        yield()

        assertEquals(1, invocations)
        release.complete(Unit)
        listOf(manual, background).awaitAll()
        assertEquals(1, invocations)
    }

    @Test
    fun manualSyncUploadsMissedStatisticsAndRecoversAnEmptyTabletWithAlreadyAcknowledgedEtags() = runBlocking {
        val server = CountingMapTransport()
        val phoneRepository = BookRepository(temporaryFolder.newFolder("phone"))
        val tabletRepository = BookRepository(temporaryFolder.newFolder("tablet"))
        val phoneRoot = createBook(phoneRepository, "Book", "book")
        val tabletRoot = createBook(tabletRepository, "Book", "book")
        for (root in listOf(phoneRoot, tabletRoot)) {
            root.resolve(PAYLOAD_SHA_CACHE_FILENAME).writeText("sha256:" + "a".repeat(64))
        }
        val phoneState = HttpSyncBatchState(phoneRepository)
        val tabletState = HttpSyncBatchState(tabletRepository)
        phoneState.publishMaps(server)
        val record = ReadingStatistics("Book", "2026-09-29", readingTime = 600.0, deviceId = "phone")
        phoneRepository.saveStatistics(phoneRoot, listOf(record)) // no reader push, e.g. offline
        val settings = HttpSyncSettings(baseUrl = "https://example.invalid", bearerToken = "test")
        val phoneSync = HttpSyncFastSync(phoneState, HttpSyncFullCycleRunner(this)) { server }
        val phoneResult = phoneSync.syncNow(settings) { _, _, _ ->
            error("Reading history must not start a full book scan")
        }
        assertEquals(1, phoneResult.uploadedStatistics)
        assertTrue(phoneResult.errors.isEmpty())

        // An older build/cache has acknowledged the server's keys, but never materialized stats.
        tabletState.publishMaps(server, tabletState.observeLegacyEtags(server))
        assertTrue(tabletRepository.loadStatistics(tabletRoot).isEmpty())
        val tabletSync = HttpSyncFastSync(tabletState, HttpSyncFullCycleRunner(this)) { server }
        val tabletResult = tabletSync.syncNow(settings) { _, _, _ ->
            error("Reading history recovery must not start a full book scan")
        }
        assertEquals(1, tabletResult.downloadedStatistics)
        assertTrue(tabletResult.errors.isEmpty())
        assertEquals(listOf(record), tabletRepository.loadStatistics(tabletRoot))
        server.resetCounts()
        tabletSync.syncNow(settings) { _, _, _ -> error("Unchanged library must use the fast path") }
        assertEquals(1, server.listCalls)
        assertEquals(0, server.getCalls)
        assertEquals(0, server.putCalls)

        val newer = record.copy(readingTime = 900.0, lastStatisticModified = 1)
        val changedBody = json.encodeToString(
            HttpSyncStatisticsBlob.serializer(), HttpSyncStatisticsBlob(syncId = "book", entries = listOf(newer)),
        ).toByteArray()
        assertEquals(server.body(statisticsKey("book")).size, changedBody.size)
        server.overwriteKeepingTimestamp(statisticsKey("book"), changedBody)
        val sameSecond = tabletSync.syncNow(settings) { _, _, _ ->
            error("Changed statistics should stay on the history-only lane")
        }
        assertEquals(1, sameSecond.downloadedStatistics)
        assertEquals(listOf(newer), tabletRepository.loadStatistics(tabletRoot))
    }

    @Test(timeout = 5_000)
    fun manualSyncTakesNewStatisticsWithoutWaitingForARunningBackgroundPass() = runBlocking {
        val server = CountingMapTransport()
        val repository = BookRepository(temporaryFolder.newFolder())
        val root = createBook(repository, "Book", "book")
        root.resolve(PAYLOAD_SHA_CACHE_FILENAME).writeText("sha256:" + "a".repeat(64))
        val state = HttpSyncBatchState(repository)
        state.publishMaps(server)
        val runner = HttpSyncFullCycleRunner(this)
        val snapshotted = CompletableDeferred<Unit>()
        val finishOldPass = CompletableDeferred<Unit>()
        val oldBackground = async {
            runner.run { report ->
                report(HttpSyncProgress("Old snapshot"))
                snapshotted.complete(Unit)
                finishOldPass.await()
                HttpSyncResult(
                    uploadedBookmarks = 0, uploadedChatEntries = 0, uploadedMetadata = 0,
                    downloadedBookmarks = 0, downloadedChatEntries = 0, remoteOnlyBooks = 0, errors = emptyList(),
                )
            }
        }
        snapshotted.await()
        val history = ReadingStatistics("Book", "2026-09-29", readingTime = 600.0, deviceId = "phone")
        server.put(statisticsKey("book"), "application/json", json.encodeToString(
            HttpSyncStatisticsBlob.serializer(), HttpSyncStatisticsBlob(syncId = "book", entries = listOf(history)),
        ).toByteArray())
        // Reading history has its own lane: a long background pass (a book download) cannot
        // hold it up, and an old snapshot cannot stand in for it.
        val manual = HttpSyncFastSync(state, runner) { server }.syncNow(
            HttpSyncSettings(baseUrl = "https://example.invalid", bearerToken = "test"),
        ) { _, _, _ -> error("Only new reading history needs downloading") }
        assertEquals(1, manual.downloadedStatistics)
        assertEquals(listOf(history), repository.loadStatistics(root))
        assertFalse("the background pass is still running", oldBackground.isCompleted)
        finishOldPass.complete(Unit)
        oldBackground.await()
        Unit
    }

    @Test
    fun thisInstallsOwnBookmarkShardDeletedOnTheServerIsPublishedAgainNotABlockingError() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val installation = "11111111-1111-1111-1111-111111111111"
        val state = HttpSyncBatchState(repository, installationId = installation)
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.6, 60, 800_000_000.0))
        val server = ContentAddressedKv()
        state.publishMaps(server)
        val ownShard = "sync/maps/bookmarks/$installation.json"
        // Deleted on the server; a stale listing still shows it.
        server.delete(ownShard)
        server.listGhost(ownShard)
        repository.saveBookmark(root, Bookmark(0, 0.7, 70, 800_000_100.0))
        state.queueBookmark(root, "Example", "example")

        state.syncMaps(server)

        assertTrue(server.body(ownShard).toString(Charsets.UTF_8).contains("\"progress\":0.7"))
    }

    /** Only this device writes its shard, so nothing else could ever clear the way again. */
    @Test
    fun aDamagedOwnShardIsLeftAloneAndHoldsUpNothing() = runBlocking {
        val installation = "11111111-1111-1111-1111-111111111111"
        val repository = BookRepository(temporaryFolder.newFolder(), deviceIdentity = DeviceIdentity(installation, "Phone"))
        val state = HttpSyncBatchState(repository, installationId = installation)
        val root = createBook(repository, "Example", "example")
        val bookId = requireNotNull(repository.loadMetadata(root)).id
        repository.saveBookmark(root, Bookmark(0, 0.6, 60, 800_000_000.0))
        val server = ContentAddressedKv()
        state.publishMaps(server)
        val ownShard = "sync/maps/bookmarks/$installation.json"
        val damaged = """{"example":"a newer format"}"""
        server.put(ownShard, "application/json", damaged.toByteArray())
        suspend fun peer(progress: Double, time: Double) {
            val blob = HttpSyncBookmarkBlob(0, progress, 70, appleSecondsToRfc3339(time))
            server.put("${BOOKMARKS_MAP_PREFIX}peer.json", "application/json", json.encodeToString(
                MapSerializer(String.serializer(), HttpSyncBookmarkMapEntry.serializer()),
                mapOf("example" to HttpSyncBookmarkMapEntry("peer", blob.lastModified, blob))).toByteArray())
        }

        // Opening a book needs no retry, before the poll has seen the shard and after.
        state.pullReaderBookmark(server, bookId)
        assertEquals(0.6, repository.loadBookmark(root)!!.progress, 0.0)
        peer(0.7, 800_000_100.0)
        val first = state.syncMaps(server)
        assertEquals("the user can hear about it", 1, first.positionErrors.size)
        assertEquals("another device's place still arrives", 0.7, repository.loadBookmark(root)!!.progress, 0.0)
        state.pullReaderBookmark(server, bookId)

        // A page turned here is not lost: it leaves through this device's history.
        val session = repository.openReadingPosition(root)
        repository.recordReadingPosition(root, session.navigate(Bookmark(0, 0.8, 80, 800_000_200.0))!!)
        state.queueBookmark(root, "Example", "example")
        state.syncMaps(server)
        val history = server.keys().single { it == "${READING_POSITION_PREFIX}example/$installation.json" }
        assertTrue(server.body(history).toString(Charsets.UTF_8).contains("\"progress\":0.8"))
        assertFalse("nothing keeps waking the background job", state.hasPendingBookmarks())
        state.publishMaps(server)
        assertEquals("never overwritten", damaged, server.body(ownShard).toString(Charsets.UTF_8))
        server.resetCounts()
        state.syncMaps(server)
        assertEquals("nor fetched on every poll", 0, server.gets)

        // Once the shard is gone, everything this device knows is published there again.
        server.delete(ownShard)
        HttpSyncBatchState(repository, installationId = installation).syncMaps(server)
        assertTrue(server.body(ownShard).toString(Charsets.UTF_8).contains("\"progress\":0.8"))
    }

    @Test
    fun anAppUpdateReadsAKeptOwnShardAgain() = runBlocking {
        val installation = "11111111-1111-1111-1111-111111111111"
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository, installationId = installation)
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.6, 60, 800_000_000.0))
        val server = ContentAddressedKv()
        state.publishMaps(server)
        val ownShard = "sync/maps/bookmarks/$installation.json"
        val readable = server.body(ownShard)
        val etag = server.put(ownShard, "application/json", "not json".toByteArray()).etag
        state.syncMaps(server)
        // The same version of the shard, now understood.
        val updated = object : HttpSyncKvTransport by server {
            override suspend fun get(key: String) = server.get(key)?.let { if (key == ownShard) it.copy(body = readable, etag = etag) else it }
        }
        val changes = HttpSyncBatchState(repository, installationId = installation).syncMaps(updated)
        assertEquals(emptyList<String>(), changes.positionErrors)
    }

    @Test
    fun coldCacheNeverErasesItsExistingServerShard() = runBlocking {
        val files = temporaryFolder.newFolder()
        val repository = BookRepository(files)
        val installationId = "11111111-1111-1111-1111-111111111111"
        val firstState = HttpSyncBatchState(repository, installationId = installationId)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.6, 60, 800_000_000.0))
        firstState.publishMaps(transport)
        repository.booksDirectory.resolve(".http_sync_exchange_cache.json").delete()
        transport.resetCounts()

        val coldState = HttpSyncBatchState(repository, installationId = installationId)
        coldState.syncMaps(transport)

        assertEquals(0, transport.putCalls)
        assertEquals(0.6, transport.bookmarks().getValue("example").value!!.progress, 0.0)
    }

    @Test
    fun metadataPaginationStillFindsMaps() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        state.publishMaps(transport)
        repeat(2_001) { index ->
            transport.put("books/filler-${index.toString().padStart(4, '0')}/chat/x", "text/plain", byteArrayOf(1))
        }
        repository.booksDirectory.resolve(".http_sync_exchange_cache.json").delete()
        transport.resetCounts()

        HttpSyncBatchState(repository).syncMaps(transport)

        assertEquals(2, transport.listCalls)
        assertEquals(2, transport.getCalls)
    }

    @Test
    fun newerTimestampWinsEvenAgainstHigherStaleRevision() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.7, 70, 800_000_000.0))
        state.queueBookmark(root, "Example", "example")
        state.publishMaps(transport)

        val localMap = transport.bookmarks()
        val local = localMap.getValue("example")
        val staleRemote = local.copy(
            etag = "sha256:" + "1".repeat(64),
            lastModified = "2026-01-01T00:00:00Z",
            value = local.value!!.copy(
                progress = 0.1,
                lastModified = "2026-01-01T00:00:00Z",
                rev = 999,
            ),
        )
        transport.storeBookmarkMap(mapOf("example" to staleRemote))

        state.syncMaps(transport)

        assertEquals(0.7, repository.loadBookmark(root)!!.progress, 0.0)
        assertEquals(0.7, transport.bookmarks()
            .getValue("example").value!!.progress, 0.0)
    }

    @Test
    fun newerRemoteIsAppliedAndEmitted() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.2, 20, 100.0))
        state.publishMaps(transport)
        val update = async { state.remoteBookmarkUpdates.first() }
        transport.storeBookmarkMap(
            mapOf(
                "example" to entry(
                    progress = 0.9,
                    timestamp = "2026-08-26T12:05:00Z",
                    rev = 0,
                ),
            ),
        )

        val result = state.syncMaps(transport)

        assertEquals(1, result.downloadedBookmarks)
        assertEquals("example", update.await())
        assertEquals(0.9, repository.loadBookmark(root)!!.progress, 0.0)
    }

    @Test
    fun missingMapsRequireBootstrapWithoutWriting() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val transport = CountingMapTransport()

        val result = state.syncMaps(transport)

        assertTrue(result.needsBootstrap)
        assertEquals(1, transport.listCalls)
        assertEquals(0, transport.putCalls)
    }

    @Test
    fun pageTurnQueuedDuringPutRemainsDurable() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val base = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        state.publishMaps(base)
        repository.saveBookmark(root, Bookmark(0, 0.2, 20, 100.0))
        state.queueBookmark(root, "Example", "example")

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocking = object : HttpSyncKvTransport by base {
            override suspend fun put(
                key: String,
                contentType: String,
                body: ByteArray,
            ): HttpSyncKvWriteResponse {
                if (key.startsWith(BOOKMARKS_MAP_PREFIX)) {
                    entered.complete(Unit)
                    release.await()
                }
                return base.put(key, contentType, body)
            }
        }
        val inFlight = async { state.syncMaps(blocking) }
        entered.await()
        repository.saveBookmark(root, Bookmark(0, 0.8, 80, 101.0))
        state.queueBookmark(root, "Example", "example")
        release.complete(Unit)
        inFlight.await()

        assertTrue(state.hasPending())
        state.syncMaps(base)
        assertFalse(state.hasPending())
        assertEquals(0.8, base.bookmarks()
            .getValue("example").value!!.progress, 0.0)
    }

    @Test
    fun pageTurnQueuedDuringBootstrapPublishRemainsDurable() = runBlocking {
        val repository = BookRepository(temporaryFolder.newFolder())
        val state = HttpSyncBatchState(repository)
        val base = CountingMapTransport()
        val root = createBook(repository, "Example", "example")
        repository.saveBookmark(root, Bookmark(0, 0.2, 20, 100.0))
        state.queueBookmark(root, "Example", "example")

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocking = object : HttpSyncKvTransport by base {
            override suspend fun put(
                key: String,
                contentType: String,
                body: ByteArray,
            ): HttpSyncKvWriteResponse {
                if (key.startsWith(BOOKMARKS_MAP_PREFIX)) {
                    entered.complete(Unit)
                    release.await()
                }
                return base.put(key, contentType, body)
            }
        }
        val inFlight = async { state.publishMaps(blocking) }
        entered.await()
        repository.saveBookmark(root, Bookmark(0, 0.9, 90, 101.0))
        state.queueBookmark(root, "Example", "example")
        release.complete(Unit)
        inFlight.await()

        assertTrue(state.hasPending())
        state.syncMaps(base)
        assertEquals(0.9, base.bookmarks()
            .getValue("example").value!!.progress, 0.0)
    }

    @Test
    fun newTabletShowsTheLastBookReadThenAnOpenWithoutMovingEitherBookmark() = runBlocking {
        val clock = object : BookClock { override fun currentAppleReferenceDateSeconds() = 820_000_000.0 }
        val phone = BookRepository(temporaryFolder.newFolder(), clock = clock)
        val tablet = BookRepository(temporaryFolder.newFolder())
        val transport = CountingMapTransport("tablet-sync-fixture")
        val writer = HttpSyncBatchState(phone)
        val receiver = HttpSyncBatchState(tablet)
        val titles = listOf("Alpha", "Current manga", "Unopened")
        val ids = listOf("alpha", "current", "unopened")
        val source = titles.indices.map { createBook(phone, titles[it], ids[it]) }
        val fresh = titles.indices.reversed().associateWith { i ->
            createBook(tablet, titles[i], ids[i]).also {
                tablet.saveBookInfo(it, BookInfo(100, emptyMap()))
            }
        }
        phone.saveBookmark(source[0], Bookmark(0, 0.8, 80, 700_000_000.0))
        phone.saveBookmark(source[1], Bookmark(0, 0.5, 50, 800_000_000.0))
        writer.publishMaps(transport)
        receiver.syncMaps(transport)

        suspend fun checkOrder(first: String) {
            val result = loadBookshelfResult(tablet,
                BookSortOption.Recent, BookshelfSettings())
            val activity = receiver.shelfRecents.observe(transport.cacheIdentity).first()
            val folder = BookShelf("Novels", result.entries.map { it.metadata.id }.reversed())
            for (shelves in listOf(emptyList(), listOf(folder))) {
                val sections = bookshelfSections(
                    result.entries, shelves, result.progressById, showReading = true, remoteActivity = activity)
                assertEquals("Shelf activity $activity", first, sections.first { it.isReading }.books.first().displayTitle)
                assertEquals(first, sections.last().books.first().displayTitle)
                assertEquals("Unopened", sections.last().books.last().displayTitle)
            }
            assertEquals(0.5, result.progressById.getValue(tablet.loadMetadata(fresh.getValue(1))!!.id), 0.0)
        }
        checkOrder("Current manga")
        val oldBookmark = phone.loadBookmark(source[0])
        val alpha = phone.loadBookEntries().single { it.metadata.syncId == "alpha" }
        openBookshelfBook(phone, alpha) { error("Unexpected repair") }
        // Reopen on the very same page; the original position and timestamps are preserved.
        assertEquals(oldBookmark, phone.loadBookmark(source[0]))
        assertTrue(requireNotNull(phone.loadMetadata(source[0])?.lastOpenedAt) > 800_000_000.0)
        val published = writer.syncMaps(transport)
        assertEquals(emptyList<String>(), published.positionErrors)
        val received = receiver.syncMaps(transport)
        assertEquals(emptyList<String>(), received.positionErrors)
        checkOrder("Alpha")
        assertEquals(oldBookmark, tablet.loadBookmark(fresh.getValue(0)))
        assertTrue(receiver.shelfRecents.observe("another account").first().isEmpty())
        transport.resetCounts()
        receiver.syncMaps(transport)
        assertEquals(0, transport.putCalls)
        assertTrue("unchanged activity downloaded: ${transport.readKeys}", transport.readKeys.none { it.startsWith("sync/maps/opens/") })
    }

    @Test
    fun damagedActivityMapKeepsLastGoodTimesAndDoesNotBlockOtherDevices() = runBlocking {
        val history = HttpSyncShelfRecents(temporaryFolder.newFolder())
        val remote = CountingMapTransport("account")
        val first = "sync/maps/opens/phone.json"
        val second = "sync/maps/opens/tablet.json"
        suspend fun sync() = history.exchange(remote, remote.list().keys, "reader", emptyList(), emptyMap())
        remote.put(first, "application/json", """{"one":100}""".encodeToByteArray())
        sync()
        remote.put(first, "application/json", "{oops".encodeToByteArray())
        remote.put(second, "application/json", """{"two":200}""".encodeToByteArray())
        sync()
        assertEquals(mapOf("one" to 100.0, "two" to 200.0), history.observe("account").first())
        remote.resetCounts()
        sync()
        assertTrue(remote.readKeys.isEmpty())
        remote.put(first, "application/json", """{"one":300}""".encodeToByteArray())
        sync()
        assertEquals(300.0, history.observe("account").first().getValue("one"), 0.0)
    }

    private suspend fun createBook(repository: BookRepository, title: String, syncId: String): File =
        repository.createBookDirectoryForImportedTitle(title).also { root ->
            repository.saveMetadata(
                root,
                BookMetadata(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    cover = null,
                    folder = root.name,
                    lastAccess = 0.0,
                    syncId = syncId,
                ),
            )
        }

    private fun entry(progress: Double, timestamp: String, rev: Int) = HttpSyncBookmarkMapEntry(
        etag = "sha256:" + "2".repeat(64),
        lastModified = timestamp,
        value = HttpSyncBookmarkBlob(0, progress, 20, timestamp, rev),
    )

    private fun decodeBookmarkMap(body: ByteArray): Map<String, HttpSyncBookmarkMapEntry> =
        json.decodeFromString(
            MapSerializer(String.serializer(), HttpSyncBookmarkMapEntry.serializer()),
            body.toString(Charsets.UTF_8),
        )
}

private class CountingMapTransport(override val cacheIdentity: String? = null) : HttpSyncKvTransport {
    private data class Stored(
        val body: ByteArray,
        val contentType: String,
        val lastModified: String,
        val etag: String,
    )

    private val values = linkedMapOf<String, Stored>()
    var listCalls = 0
    var getCalls = 0
    val readKeys = mutableListOf<String>()
    var putCalls = 0
    private var clock = 0

    override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse {
        putCalls += 1
        clock += 1
        val etag = body.etag()
        val timestamp = "2026-08-26T12:00:${clock.toString().padStart(2, '0')}Z"
        values[key] = Stored(body.copyOf(), contentType, timestamp, etag)
        return HttpSyncKvWriteResponse(key, timestamp, etag, body.size.toLong(), contentType)
    }

    override suspend fun get(key: String): HttpSyncKvFetched? {
        getCalls += 1
        readKeys += key
        val stored = values[key] ?: return null
        return HttpSyncKvFetched(
            stored.body.copyOf(),
            stored.contentType,
            stored.lastModified,
            stored.etag,
        )
    }

    override suspend fun list(
        prefix: String?,
        since: String?,
        cursor: String?,
        limit: Int?,
    ): HttpSyncKvList {
        listCalls += 1
        val matching = values.filterKeys { prefix == null || it.startsWith(prefix) }.map { (key, value) ->
                HttpSyncKvKeyMeta(key, value.lastModified, value.etag, value.body.size.toLong(), value.contentType)
            }.sortedBy { it.key }.filter { cursor == null || it.key > cursor }
        val pageSize = limit ?: matching.size
        val page = matching.take(pageSize)
        return HttpSyncKvList(
            keys = page,
            truncated = matching.size > page.size,
            nextCursor = page.lastOrNull()?.key?.takeIf { matching.size > page.size },
        )
    }

    override suspend fun delete(key: String) {
        values.remove(key)
    }

    fun body(key: String): ByteArray = values.getValue(key).body.copyOf()

    fun overwriteKeepingTimestamp(key: String, body: ByteArray) {
        values[key] = values.getValue(key).copy(body = body.copyOf(), etag = body.etag())
    }

    fun storeBookmarkMap(map: Map<String, HttpSyncBookmarkMapEntry>) {
        val json = Json { encodeDefaults = true }
        val body = json.encodeToString(
            MapSerializer(String.serializer(), HttpSyncBookmarkMapEntry.serializer()),
            map.toSortedMap(),
        ).toByteArray()
        clock += 1
        values["${BOOKMARKS_MAP_PREFIX}remote-test-device.json"] = Stored(
            body,
            "application/json; charset=utf-8",
            "2026-08-26T12:10:${clock.toString().padStart(2, '0')}Z",
            body.etag(),
        )
    }

    fun bookmarks(): Map<String, HttpSyncBookmarkMapEntry> {
        val json = Json { ignoreUnknownKeys = true }
        val serializer = MapSerializer(String.serializer(), HttpSyncBookmarkMapEntry.serializer())
        val merged = linkedMapOf<String, HttpSyncBookmarkMapEntry>()
        for ((key, stored) in values) {
            if (key != BOOKMARKS_MAP_KEY && !key.startsWith(BOOKMARKS_MAP_PREFIX)) continue
            val shard = json.decodeFromString(serializer, stored.body.toString(Charsets.UTF_8))
            for ((id, entry) in shard) {
                val old = merged[id]
                if (old == null || entry.lastModified > old.lastModified) merged[id] = entry
            }
        }
        return merged
    }

    fun bookmarkShardCount(): Int = values.keys.count { it.startsWith(BOOKMARKS_MAP_PREFIX) }

    fun bookmarkBody(syncId: String): ByteArray {
        val json = Json { encodeDefaults = true }
        return json.encodeToString(
            HttpSyncBookmarkBlob.serializer(),
            bookmarks().getValue(syncId).value!!,
        ).toByteArray()
    }

    fun resetCounts() {
        listCalls = 0
        getCalls = 0
        readKeys.clear()
        putCalls = 0
    }

    private fun ByteArray.etag(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(this)
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }
    }
}
