package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.DeviceIdentity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis

/**
 * The reader's pre-open map refresh must never hold a book on its loading spinner: a slow or
 * unreachable sync server used to add seconds to every manga open. No real network here — the
 * refresh is stalled inside the `currentSettings` callback, which runs before any request.
 */
class HttpSyncBookmarkSchedulerTest {
    private companion object { const val BOOK_ID = "3019c5d7-aa48-49c1-af34-2185c93ed92d" }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newScheduler(currentSettings: suspend () -> HttpSyncSettings?) = HttpSyncBookmarkScheduler(
        state = HttpSyncBatchState(BookRepository(temporaryFolder.newFolder())),
        currentSettings = currentSettings,
        syncBooksNow = { _, _, _ -> error("no full sync expected") },
        fullCycleRunner = HttpSyncFullCycleRunner(scope),
        scope = scope,
    )

    @Test
    fun refreshBeforeOpenReturnsAtOnceWhenSyncIsNotConfigured() = runBlocking<Unit> {
        val scheduler = newScheduler { HttpSyncSettings(baseUrl = "", bearerToken = "") }

        var completed = false
        val elapsed = measureTimeMillis { completed = scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 10_000) }

        assertTrue(completed)
        assertTrue("took ${elapsed}ms", elapsed < 5_000)
    }

    @Test
    fun refreshBeforeOpenStopsWaitingAfterTheTimeout() = runBlocking<Unit> {
        val stall = CompletableDeferred<Unit>()
        val scheduler = newScheduler { stall.await(); null }

        var completed = true
        val elapsed = measureTimeMillis { completed = scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 200) }

        assertFalse("reader must open on the local bookmark once the timeout passes", completed)
        assertTrue("took ${elapsed}ms", elapsed < 5_000)
        stall.complete(Unit)
    }

    @Test
    fun aTimedOutRefreshKeepsRunningAndFinishesLater() = runBlocking<Unit> {
        val stall = CompletableDeferred<Unit>()
        val settingsReads = CompletableDeferred<Unit>()
        val scheduler = newScheduler {
            stall.await()
            settingsReads.complete(Unit)
            null
        }

        assertFalse(scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 100))
        assertFalse("the refresh is still parked on the stall", settingsReads.isCompleted)

        // Giving up on the wait must not cancel the refresh itself: it is the background job
        // whose late result reloads the reader through remoteBookmarkUpdates.
        stall.complete(Unit)
        withTimeout(5_000) { settingsReads.await() }
        assertTrue(scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 10_000))
    }

    @Test
    fun reopeningAfterBackChecksForNewerTurnsWhileThePreviousOpenIsStillWaiting() = runBlocking<Unit> {
        val server = ContentAddressedKv()
        publishPage(server, 29, 800_000_000.0)
        val phone = BookRepository(temporaryFolder.newFolder())
        val root = phone.installedBook()
        val delayed = DelayedBookmarkResponses(server)
        val nextTransport = AtomicReference<HttpSyncKvTransport>(delayed)
        val scheduler = HttpSyncBookmarkScheduler(HttpSyncBatchState(phone), { configured }, { _, _, _ -> emptyResult() },
            HttpSyncFullCycleRunner(scope), scope, { nextTransport.get() })
        val first = scheduler.readerBookmarkPull(BOOK_ID)
        try {
            delayed.awaitResponses()
            publishPage(server, 36, 800_000_100.0)
            nextTransport.set(server)
            assertTrue(scheduler.refreshBeforeOpen(BOOK_ID, 5_000))
            assertEquals(35, phone.openReadingPosition(root).initialBookmark?.chapterIndex)
        } finally {
            delayed.release.complete(Unit)
        }
        assertTrue(withTimeout(5_000) { first.await() })
        assertEquals(35, phone.openReadingPosition(root).initialBookmark?.chapterIndex)
    }

    @Test fun switchingAccountWhileCheckingRejectsLateMapAndHistory() = runBlocking {
        changeAccountDuringCheck(disable = false)
    }

    @Test fun disablingSyncWhileCheckingRejectsLateMapAndHistory() = runBlocking {
        changeAccountDuringCheck(disable = true)
    }

    private suspend fun changeAccountDuringCheck(disable: Boolean) {
        val accountA = ContentAddressedKv(cacheIdentity = "A")
        val accountB = ContentAddressedKv(cacheIdentity = "B")
        // A has a later clock. Its stale response would supersede B even after B finished.
        publishPage(accountA, 29, 800_000_200.0)
        publishPage(accountB, 36, 800_000_100.0)
        val delayed = DelayedBookmarkResponses(accountA)
        val active = AtomicReference(configured.copy(bearerToken = "A"))
        val phone = BookRepository(temporaryFolder.newFolder())
        val root = phone.installedBook()
        phone.saveBookmark(root, Bookmark(10, 0.0, 11, 800_000_000.0))
        val state = HttpSyncBatchState(phone, accountIsCurrent = { it.cacheIdentity == active.get().bearerToken })
        val scheduler = HttpSyncBookmarkScheduler(state, active::get, { _, _, _ -> emptyResult() },
            HttpSyncFullCycleRunner(scope), scope, { if (it.bearerToken == "A") delayed else accountB })
        val first = scheduler.readerBookmarkPull(BOOK_ID)
        val expected = if (disable) 10 else 35
        try {
            delayed.awaitResponses()
            active.set(configured.copy(bearerToken = if (disable) "" else "B"))
            assertTrue(scheduler.refreshBeforeOpen(BOOK_ID, 5_000))
            assertEquals(expected, phone.loadBookmark(root)?.chapterIndex)
            if (disable) assertEquals(0, accountB.lists)
        } finally {
            delayed.release.complete(Unit)
        }
        assertFalse(withTimeout(5_000) { first.await() })
        assertEquals(expected, phone.openReadingPosition(root).initialBookmark?.chapterIndex)
        assertFalse(phone.readingPositions.snapshot(root).events.any { it.position.chapterIndex == 28 })
    }

    @Test fun identicalOpaqueEtagsOnAnotherAccountStillFetchItsPageAndHistory() = runBlocking<Unit> {
        val accountA = ContentAddressedKv(cacheIdentity = "A", opaqueEtags = true)
        val accountB = ContentAddressedKv(cacheIdentity = "B", opaqueEtags = true)
        publishPage(accountA, 29, 800_000_000.0)
        publishPage(accountB, 36, 800_000_100.0)
        val shard = "${BOOKMARKS_MAP_PREFIX}11111111-1111-1111-1111-111111111111.json"
        val history = "${READING_POSITION_PREFIX}book/tablet.json"
        for (key in listOf(shard, history)) {
            assertEquals(accountA.get(key)!!.etag, accountB.get(key)!!.etag)
        }
        val phone = BookRepository(temporaryFolder.newFolder())
        val root = phone.installedBook()
        val state = HttpSyncBatchState(phone)
        state.syncMaps(accountA)
        assertEquals(28, phone.openReadingPosition(root).initialBookmark?.chapterIndex)
        accountB.resetCounts()
        state.pullReaderBookmark(accountB, BOOK_ID)
        assertEquals(2, accountB.gets)
        assertEquals(35, phone.openReadingPosition(root).initialBookmark?.chapterIndex)
        assertTrue(phone.readingPositions.snapshot(root).events.any {
            it.deviceId == "tablet" && it.position.chapterIndex == 35
        })
    }

    @Test fun upgradingAnInitializedAccountRefreshesItsMapsWithoutAnotherLibraryBootstrap() = runBlocking<Unit> {
        val server = ContentAddressedKv(cacheIdentity = "existing-account")
        val repo = BookRepository(temporaryFolder.newFolder())
        repo.installedBook()
        val state = HttpSyncBatchState(repo)
        state.publishMaps(server)
        state.syncMaps(server)
        val cache = repo.booksDirectory.resolve(".http_sync_exchange_cache.json")
        val oldCache = Json.parseToJsonElement(cache.readText()).jsonObject - "account"
        cache.writeText(JsonObject(oldCache).toString())
        val upgraded = HttpSyncBatchState(repo).syncMaps(server)
        assertFalse(upgraded.needsBootstrap)
        assertFalse(upgraded.otherChanged)
        assertEquals("existing-account", Json.parseToJsonElement(cache.readText()).jsonObject["account"]
            ?.let { Json.decodeFromJsonElement(String.serializer(), it) })
    }

    @Test fun mapOnlyTabletPageArrivesWhileAnOlderWriterIsStalled() = runBlocking {
        checkStalledMap(
            delayedPage = 29, delayedTime = 800_000_000.0, readyPage = 36, readyTime = 800_000_100.0,
            expectedAfterRelease = 36,
        )
    }

    @Test fun streamedMapUpdatesKeepTheirOriginalEtagWhenResolvingATie() = runBlocking {
        checkStalledMap(
            delayedPage = 35, delayedTime = 800_000_100.0, readyPage = 36, readyTime = 800_000_100.0,
            expectedAfterRelease = 35,
        )
    }

    private suspend fun checkStalledMap(
        delayedPage: Int, delayedTime: Double, readyPage: Int, readyTime: Double, expectedAfterRelease: Int,
    ) {
        val server = ContentAddressedKv()
        suspend fun shard(writer: String, page: Int, time: Double, etag: String) {
            val blob = HttpSyncBookmarkBlob(page - 1, 0.0, page, appleSecondsToRfc3339(time), 1)
            server.put("${BOOKMARKS_MAP_PREFIX}$writer.json", "application/json", kotlinx.serialization.json.Json.encodeToString(
                MapSerializer(String.serializer(), HttpSyncBookmarkMapEntry.serializer()),
                mapOf("book" to HttpSyncBookmarkMapEntry(etag, blob.lastModified, blob)),
            ).toByteArray())
        }
        shard("a", delayedPage, delayedTime, "002")
        for (writer in listOf("b", "c", "d")) {
            server.put("${BOOKMARKS_MAP_PREFIX}$writer.json", "application/json", "{}".toByteArray())
        }
        // The healthy tablet is beyond the first four sorted keys.
        shard("tablet", readyPage, readyTime, "001")
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : HttpSyncKvTransport by server {
            override suspend fun get(key: String): HttpSyncKvFetched? {
                if (key == "${BOOKMARKS_MAP_PREFIX}a.json") {
                    held.complete(Unit)
                    release.await()
                }
                return server.get(key)
            }
        }
        val phone = BookRepository(temporaryFolder.newFolder())
        val root = phone.installedBook()
        phone.saveBookmark(root, Bookmark(28, 0.0, 29, 799_999_990.0))
        val state = HttpSyncBatchState(phone)
        val moved = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { state.remoteBookmarkUpdates.first() }
        val pull = scope.async { state.pullReaderBookmark(slow, BOOK_ID) }
        try {
            withTimeout(5_000) { held.await(); assertEquals("book", moved.await()) }
            assertEquals(readyPage - 1, phone.loadBookmark(root)?.chapterIndex)
            assertFalse(pull.isCompleted)
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { pull.await() }
        assertEquals(expectedAfterRelease - 1, phone.openReadingPosition(root).initialBookmark?.chapterIndex)
    }

    private suspend fun publishPage(server: ContentAddressedKv, page: Int, time: Double) {
        val tablet = BookRepository(temporaryFolder.newFolder(), deviceIdentity = DeviceIdentity("tablet", "Tablet"))
        val root = tablet.installedBook()
        val position = requireNotNull(tablet.openReadingPosition(root).navigate(Bookmark(page - 1, 0.0, page, time)))
        tablet.recordReadingPosition(root, position)
        HttpSyncBatchState(tablet, installationId = "11111111-1111-1111-1111-111111111111").publishMaps(server)
        ReadingPositionSync(tablet).exchange(server, server.listing(), tablet.loadBookEntries())
    }

    private class DelayedBookmarkResponses(private val server: HttpSyncKvTransport) : HttpSyncKvTransport by server {
        private val mapFetched = CompletableDeferred<Unit>()
        private val historyFetched = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitResponses() = withTimeout(5_000) { mapFetched.await(); historyFetched.await() }

        override suspend fun get(key: String): HttpSyncKvFetched? =
            server.get(key).also { if (key.startsWith(BOOKMARKS_MAP_PREFIX)) { mapFetched.complete(Unit); release.await() } }

        override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? =
            server.getBounded(key, maxBytes).also {
                if (key.startsWith(READING_POSITION_PREFIX)) { historyFetched.complete(Unit); release.await() }
            }
    }

    @Test
    fun defaultTimeoutKeepsTheOpenPathWellUnderTheOldWorstCase() {
        // HttpSyncKvClient alone allows 15 s to connect plus 30 s to read per request; the reader
        // must not inherit that budget.
        assertTrue(HttpSyncBookmarkScheduler.REFRESH_BEFORE_OPEN_TIMEOUT_MS in 500L..2_000L)
    }

    private val configured = HttpSyncSettings(baseUrl = "https://example.invalid", bearerToken = "token")

    private fun backgroundScheduler(state: HttpSyncBatchState, server: ContentAddressedKv) = HttpSyncBookmarkScheduler(
        state = state,
        currentSettings = { configured },
        syncBooksNow = { _, _, _ ->
            HttpSyncResult(
                uploadedBookmarks = 0, uploadedChatEntries = 0, uploadedMetadata = 0,
                downloadedBookmarks = 0, downloadedChatEntries = 0, remoteOnlyBooks = 0, errors = emptyList(),
            )
        },
        fullCycleRunner = HttpSyncFullCycleRunner(scope),
        scope = scope,
        transportFactory = { server },
        initiallyForeground = false,
    )

    @Test
    fun aProcessStartedInTheBackgroundDoesNotPollUntilAScreenIsShown() = runBlocking<Unit> {
        val server = ContentAddressedKv()
        val scheduler = backgroundScheduler(HttpSyncBatchState(BookRepository(temporaryFolder.newFolder())), server)

        scheduler.start()
        kotlinx.coroutines.delay(300)
        assertEquals("a background job's process must not start syncing books", 0, server.lists)

        scheduler.setForeground(true)
        withTimeout(5_000) { while (server.lists == 0) kotlinx.coroutines.delay(20) }
    }

    @Test
    fun aPageTurnSavedAfterTheAppWasLeftIsPublishedRightAway() = runBlocking<Unit> {
        val repository = BookRepository(temporaryFolder.newFolder())
        val root = repository.createBookDirectory("book")
        repository.saveMetadata(root, moe.antimony.hoshi.epub.BookMetadata(
            id = BOOK_ID, title = "Book", cover = null, folder = "book", lastAccess = 0.0, syncId = "book",
        ))
        val installation = "11111111-1111-1111-1111-111111111111"
        val state = HttpSyncBatchState(repository, installationId = installation)
        val server = ContentAddressedKv()
        state.publishMaps(server)
        val scheduler = backgroundScheduler(state, server)

        // The app is in the background; the manga reader's debounced save lands now.
        repository.saveBookmark(root, moe.antimony.hoshi.epub.Bookmark(3, 0.3, 30, 800_000_000.0))
        scheduler.onBookmarkChanged(root, "Book", "book")

        val shard = "sync/maps/bookmarks/$installation.json"
        withTimeout(5_000) {
            while (!server.body(shard).toString(Charsets.UTF_8).contains("\"chapterIndex\":3")) kotlinx.coroutines.delay(20)
        }
    }
    @Test
    fun queuedPageSchedulesOneDurableUploadAndAFreshProcessCanDeliverItAfterExtendedFailure() = runBlocking<Unit> {
        val files = temporaryFolder.newFolder()
        val repo = BookRepository(files)
        val root = repo.installedBook()
        val server = ContentAddressedKv()
        val state = HttpSyncBatchState(repo)
        state.publishMaps(server)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val offline = object : HttpSyncKvTransport by server {
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList =
                throw java.io.IOException("offline")
        }
        val firstProcess = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = HttpSyncBookmarkScheduler(state, { configured }, { _, _, _ -> emptyResult() },
            HttpSyncFullCycleRunner(firstProcess), firstProcess, { offline }, initiallyForeground = false,
            scheduleBackgroundFlush = { requests.incrementAndGet() })
        try {
            val session = repo.openReadingPosition(root)
            for (page in 29..36) {
                val event = session.navigate(moe.antimony.hoshi.epub.Bookmark(page - 1, 0.0, page, 800_000_000.0 + page))!!
                repo.recordReadingPosition(root, event)
                scheduler.onBookmarkChanged(root, null, "book")
            }
            assertEquals(1, requests.get())
        } finally {
            firstProcess.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            firstProcess.coroutineContext[kotlinx.coroutines.Job]!!.join()
        }
        val restarted = HttpSyncBatchState(BookRepository(files))
        assertTrue(shouldRetryFlush(true, 20) { restarted.hasPendingBookmarks() })
        val worker = backgroundScheduler(restarted, server)
        assertTrue(worker.flushInBackground()!!.errors.isEmpty())
        assertFalse(restarted.hasPendingBookmarks())
        assertFalse(shouldRetryFlush(true, 20) { restarted.hasPendingBookmarks() })
        val receiver = BookRepository(temporaryFolder.newFolder())
        val other = receiver.installedBook()
        HttpSyncBatchState(receiver).pullReaderBookmark(server, BOOK_ID)
        assertEquals(35, receiver.openReadingPosition(other).initialBookmark?.chapterIndex)
    }

    private fun emptyResult() = HttpSyncResult(
        uploadedBookmarks = 0, uploadedChatEntries = 0, uploadedMetadata = 0,
        downloadedBookmarks = 0, downloadedChatEntries = 0, remoteOnlyBooks = 0, errors = emptyList(),
    )

    @Test
    fun periodicRecoverySendsPageCommittedBeforeOneShotEnqueueAndSkipsIdleNetwork() = runBlocking<Unit> {
        val files = temporaryFolder.newFolder()
        val first = BookRepository(files)
        val root = first.installedBook()
        val server = ContentAddressedKv()
        HttpSyncBatchState(first).publishMaps(server)
        val event = first.openReadingPosition(root).navigate(
            moe.antimony.hoshi.epub.Bookmark(35, 0.0, 36, 800_000_000.0),
        )!!
        first.recordReadingPosition(root, event)
        // Crash after writing the journal, before replacing the projection or submitting work.
        moe.antimony.hoshi.epub.BookSidecarDataSource().saveBookmark(root,
            moe.antimony.hoshi.epub.Bookmark(28, 0.0, 29, 799_999_990.0))
        val restarted = HttpSyncBatchState(BookRepository(files))
        assertFalse(restarted.hasPending())
        assertTrue(restarted.hasPendingBookmarks())
        var settings = configured.copy(bearerToken = "")
        var transports = 0
        val recovery = HttpSyncBookmarkScheduler(restarted, { settings }, { _, _, _ -> error("unexpected full sync") },
            HttpSyncFullCycleRunner(scope), scope, { transports++; server }, initiallyForeground = false)
        assertTrue(recovery.recoverPendingBookmarks())
        assertEquals(0, transports)
        settings = configured
        assertTrue(recovery.recoverPendingBookmarks())
        assertFalse(restarted.hasPendingBookmarks())
        assertTrue(recovery.recoverPendingBookmarks())
        assertEquals("an empty recovery pass never connects", 1, transports)
        val shard = server.keys().single { it.startsWith(BOOKMARKS_MAP_PREFIX) }
        assertTrue(server.body(shard).toString(Charsets.UTF_8).contains("\"chapterIndex\":35"))
        val other = BookRepository(temporaryFolder.newFolder())
        val otherRoot = other.installedBook()
        HttpSyncBatchState(other).pullReaderBookmark(server, BOOK_ID)
        assertEquals(35, other.loadBookmark(otherRoot)?.chapterIndex)
    }

    private suspend fun BookRepository.installedBook(): java.io.File {
        val root = createBookDirectory("book")
        saveMetadata(root, moe.antimony.hoshi.epub.BookMetadata(
            id = BOOK_ID, title = "Book", cover = null, folder = "book", lastAccess = 0.0, syncId = "book",
        ))
        moe.antimony.hoshi.features.sync.integration.SyncCorpus.writeContainer(root)
        return root
    }

    /** Each failed pass of a first sync over a bad connection still brought another book. */
    @Test
    fun aFullPassThatDownloadedSomethingIsTriedAgainAfterAMinute() = runBlocking<Unit> {
        val phone = BookRepository(temporaryFolder.newFolder())
        phone.installedBook()
        val server = ContentAddressedKv()
        for (book in 0..9) server.put("books/b$book/epub.zip", "application/zip", byteArrayOf(book.toByte()))
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000)
        val passes = java.util.concurrent.atomic.AtomicInteger()
        val downloads = temporaryFolder.newFolder()
        val scheduler = HttpSyncBookmarkScheduler(
            state = HttpSyncBatchState(phone),
            currentSettings = { configured },
            syncBooksNow = { _, transport, _ ->
                val pass = passes.getAndIncrement()
                transport.downloadToFile("books/b${minOf(pass, 3)}/epub.zip", downloads.resolve("$pass"))
                throw HttpSyncException("Network error.")
            },
            fullCycleRunner = HttpSyncFullCycleRunner(scope),
            scope = scope,
            transportFactory = { server },
            fullRetry = FullSyncRetry(now::get),
        )
        suspend fun passesAfterAnotherMinute(): Int {
            now.addAndGet(60_000)
            repeat(3) { scheduler.refreshNow(); kotlinx.coroutines.delay(100) }
            return passes.get()
        }
        // The fifth pass downloads the fourth's book again, so the sixth waits for two minutes.
        assertEquals(listOf(1, 2, 3, 4, 5, 5, 6), (1..7).map { passesAfterAnotherMinute() })
    }

    @Test
    fun nothingIsQueuedOrSentWhileSyncIsOffAndTheFirstPassAfterSetupSendsIt() = runBlocking<Unit> {
        val repository = BookRepository(temporaryFolder.newFolder())
        val root = repository.installedBook()
        val installation = "22222222-2222-2222-2222-222222222222"
        val state = HttpSyncBatchState(repository, installationId = installation)
        val server = ContentAddressedKv()
        state.publishMaps(server)
        server.resetCounts()
        val listsBefore = server.lists
        val settings = java.util.concurrent.atomic.AtomicReference(HttpSyncSettings(baseUrl = "https://example.invalid", bearerToken = ""))
        val transports = java.util.concurrent.atomic.AtomicInteger()
        val scheduler = HttpSyncBookmarkScheduler(
            state = state,
            currentSettings = { settings.get() },
            syncBooksNow = { _, _, _ -> emptyResult() },
            fullCycleRunner = HttpSyncFullCycleRunner(scope),
            scope = scope,
            transportFactory = { transports.incrementAndGet(); server },
        )

        // Reading with sync off: the position is kept on this device only.
        scheduler.start()
        val session = repository.openReadingPosition(root)
        repository.recordReadingPosition(root, session.navigate(moe.antimony.hoshi.epub.Bookmark(3, 0.3, 30, 800_000_000.0))!!)
        scheduler.onBookmarkChanged(root, "Book", "book")
        assertTrue(scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 5_000))
        kotlinx.coroutines.delay(200)
        assertFalse("nothing is queued while sync is off", state.hasPending())
        assertEquals("no request is made or prepared", 0, transports.get())
        assertEquals(listsBefore, server.lists)

        // Setting sync up again: the next pass sends the map position and the history.
        settings.set(settings.get().copy(bearerToken = "token"))
        val shard = "sync/maps/bookmarks/$installation.json"
        withTimeout(10_000) {
            // A poll that read the old setting may still be finishing; the next pass is set up.
            while (shard !in server.keys() || !server.body(shard).toString(Charsets.UTF_8).contains("\"chapterIndex\":3") ||
                repository.readingPositions.snapshot(root).pending.isNotEmpty()) {
                scheduler.refreshNow()
                kotlinx.coroutines.delay(50)
            }
        }
        assertTrue(server.keys().any { it.startsWith(READING_POSITION_PREFIX) })
    }

    @Test
    fun bookTransfersStartWithoutWaitingForPositionHistories() = runBlocking<Unit> {
        val tablet = BookRepository(temporaryFolder.newFolder(), deviceIdentity = moe.antimony.hoshi.epub.DeviceIdentity("tablet", "Tablet"))
        val tabletRoot = tablet.installedBook()
        val server = ContentAddressedKv()
        tablet.recordReadingPosition(tabletRoot, tablet.openReadingPosition(tabletRoot)
            .navigate(moe.antimony.hoshi.epub.Bookmark(3, 0.3, 30, 800_000_000.0))!!)
        ReadingPositionSync(tablet).exchange(server, server.listing(), tablet.loadBookEntries())

        val phone = BookRepository(temporaryFolder.newFolder())
        phone.installedBook()
        val release = CompletableDeferred<Unit>()
        val stalling = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                if (key.startsWith(READING_POSITION_PREFIX)) release.await()
                return server.getBounded(key, maxBytes)
            }
        }
        val transfers = CompletableDeferred<Unit>()
        val scheduler = HttpSyncBookmarkScheduler(
            state = HttpSyncBatchState(phone),
            currentSettings = { configured },
            syncBooksNow = { _, _, _ -> transfers.complete(Unit); emptyResult() },
            fullCycleRunner = HttpSyncFullCycleRunner(scope),
            scope = scope,
            transportFactory = { stalling },
        )

        // A new install: the full reconcile starts while the tablet's history is still being read.
        scheduler.refreshNow()
        withTimeout(5_000) { transfers.await() }
        release.complete(Unit)
        assertTrue(scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 10_000))
    }
    @Test
    fun aTimedOutOpenAppliesTheMapAndDeliversTheLaterHistory() = runBlocking<Unit> {
        val server = ContentAddressedKv()
        val phone = BookRepository(temporaryFolder.newFolder())
        val root = phone.installedBook()
        val state = HttpSyncBatchState(phone)
        state.publishMaps(server)
        // An older build's position in the maps, and a newer one in the tablet's history.
        val mapped = HttpSyncBookmarkBlob(5, 0.0, 6, appleSecondsToRfc3339(800_000_000.0), 1)
        server.put("${BOOKMARKS_MAP_PREFIX}older.json", "application/json", kotlinx.serialization.json.Json.encodeToString(
            MapSerializer(String.serializer(), HttpSyncBookmarkMapEntry.serializer()),
            mapOf("book" to HttpSyncBookmarkMapEntry("older", mapped.lastModified, mapped)),
        ).toByteArray())
        val tablet = BookRepository(temporaryFolder.newFolder(), deviceIdentity = moe.antimony.hoshi.epub.DeviceIdentity("tablet", "Tablet"))
        val tabletRoot = tablet.installedBook()
        tablet.recordReadingPosition(tabletRoot, tablet.openReadingPosition(tabletRoot)
            .navigate(moe.antimony.hoshi.epub.Bookmark(7, 0.0, 8, 800_000_100.0))!!)
        ReadingPositionSync(tablet).exchange(server, server.listing(), tablet.loadBookEntries())
        val release = CompletableDeferred<Unit>()
        val stalling = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                if (key.startsWith(READING_POSITION_PREFIX)) release.await()
                return server.getBounded(key, maxBytes)
            }
        }
        val scheduler = HttpSyncBookmarkScheduler(
            state = state,
            currentSettings = { configured },
            syncBooksNow = { _, _, _ -> emptyResult() },
            fullCycleRunner = HttpSyncFullCycleRunner(scope),
            scope = scope,
            transportFactory = { stalling },
        )

        scheduler.refreshNow()
        assertFalse(scheduler.refreshBeforeOpen(BOOK_ID, timeoutMillis = 300))
        withTimeout(5_000) { while (phone.loadBookmark(root)?.chapterIndex != 5) kotlinx.coroutines.delay(10) }
        // The history lane finishes in the background and reloads the reader with its move.
        val update = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            state.remoteBookmarkUpdates.first { it == "book" }
        }
        release.complete(Unit)
        withTimeout(5_000) { update.await() }
        assertEquals(7, phone.loadBookmark(root)!!.chapterIndex)
    }
}
