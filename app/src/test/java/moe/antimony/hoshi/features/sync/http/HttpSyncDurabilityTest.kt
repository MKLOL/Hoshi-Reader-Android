package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSidecarDataSource
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.bookshelf.openBookshelfBook
import moe.antimony.hoshi.features.bookshelf.writeMokuroSidecars
import moe.antimony.hoshi.features.sync.v3.V3SyncEngine
import moe.antimony.hoshi.mokuro.MokuroBookParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

class HttpSyncDurabilityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val settings = HttpSyncSettings("https://example.invalid", "test")
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun BookRepository.book(): File {
        val root = createBookDirectory("Book")
        saveMetadata(root, BookMetadata(
            id = UUID.randomUUID().toString(), title = "Book", cover = null,
            folder = root.name, lastAccess = 0.0, syncId = "book",
        ))
        SyncCorpus.writeContainer(root)
        return root
    }

    @Test
    fun anIdenticalReimportNeedsAnIntactArchiveBeforeAcknowledgement() = runBlocking {
        val root = BookRepository(tmp.newFolder()).book()
        val codec = HttpSyncPayloadCodec()
        val server = ContentAddressedKv()
        suspend fun upload(transport: HttpSyncKvTransport = server) =
            codec.uploadIfChanged(transport, "book", root, "Book", HttpSyncContentType.Epub)
        assertTrue(upload())
        val key = epubZipKey("book")
        val original = server.body(key)
        server.put("$key.other", "application/zip", original)
        codec.markPayloadContentDirty(root)
        for (bytes in listOf(null, original.copyOf(2), ByteArray(original.size))) {
            if (bytes == null) server.delete(key) else server.put(key, "application/zip", bytes)
            server.resetCounts()
            val error = runCatching { upload() }.exceptionOrNull() as? HttpSyncException
            assertEquals(moe.antimony.hoshi.R.string.http_sync_incomplete_archive, error?.messageResource)
            assertTrue(codec.hasPayloadContentDirty(root))
            assertEquals(0, server.puts)
        }
        server.put(key, "application/zip", original)
        server.resetCounts()
        val delayed = object : HttpSyncKvTransport by server {
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
                assertEquals(key, prefix)
                val listing = server.list(prefix, since, cursor, limit)
                codec.markPayloadContentDirty(root)
                return listing
            }
        }
        assertFalse(upload(delayed))
        assertTrue(codec.hasPayloadContentDirty(root))
        assertFalse(upload())
        assertFalse(codec.hasPayloadContentDirty(root))
        assertEquals(0, server.puts)
        assertEquals("Only the manifest, before and after each listing", 4, server.gets)
    }

    @Test
    fun reselectCannotOverwriteAZipStillWaitingForItsManifest() = runBlocking {
        val root = BookRepository(tmp.newFolder()).book()
        val codec = HttpSyncPayloadCodec()
        val server = ContentAddressedKv()
        suspend fun upload() = codec.uploadIfChanged(server, "book", root, "Book", HttpSyncContentType.Epub)
        assertTrue(upload())
        codec.requestPayloadVerification(root)
        server.delete(epubManifestKey("book"))
        server.put(epubZipKey("book"), "application/zip", "another edition".toByteArray())
        server.resetCounts()
        val error = runCatching { upload() }.exceptionOrNull() as? HttpSyncException
        assertEquals(moe.antimony.hoshi.R.string.http_sync_incomplete_archive, error?.messageResource)
        assertEquals(0, server.puts)
        assertTrue(codec.hasPendingVerification(root))
        assertFalse(codec.hasPayloadContentDirty(root))

        server.delete(epubZipKey("book"))
        assertTrue("An empty account still receives the book", upload())
        assertFalse(codec.hasPendingVerification(root))
    }

    @Test
    fun splitReimportChecksEveryPartBeforeClearingTheImport() = runBlocking {
        for (format in HttpSyncContentType.entries) {
            val repo = BookRepository(tmp.newFolder())
            val root = when (format) {
                HttpSyncContentType.Epub -> SyncCorpus.importNovel(repo, "Book")
                HttpSyncContentType.Mokuro -> SyncCorpus.importManga(repo, "Book")
            }
            val codec = HttpSyncPayloadCodec(parts = HttpSyncBookParts(thresholdBytes = 1, partBytes = 1000))
            val server = ContentAddressedKv()
            suspend fun upload() = codec.uploadIfChanged(server, "book", root, "Book", format)
            assertTrue(upload())
            val parts = server.keys().filter { it.endsWith(".part") }
            assertTrue(parts.size >= 3)
            codec.markPayloadContentDirty(root)
            for (key in listOf(parts.first(), parts[1], parts.last())) {
                val original = server.body(key)
                for (bad in listOf(null, original.copyOf(original.size - 1))) {
                    if (bad == null) server.delete(key) else server.put(key, "application/octet-stream", bad)
                    server.resetCounts()
                    val error = runCatching { upload() }.exceptionOrNull() as? HttpSyncException
                    assertEquals("$format $key", moe.antimony.hoshi.R.string.http_sync_incomplete_archive, error?.messageResource)
                    assertTrue(codec.hasPayloadContentDirty(root))
                    assertEquals(0, server.puts)
                    assertEquals("Only the two manifest keys", 2, server.gets)
                }
                server.put(key, "application/octet-stream", original)
            }
            assertFalse(upload())
            assertFalse(codec.hasPayloadContentDirty(root))
        }
    }

    private suspend fun BookRepository.turn(root: File, page: Int) {
        val bookmark = Bookmark(page - 1, 0.0, page, 800_000_000.0 + page)
        recordReadingPosition(root, openReadingPosition(root).navigate(bookmark)!!)
    }

    private fun CoroutineScope.scheduler(state: HttpSyncBatchState, server: HttpSyncKvTransport) =
        HttpSyncBookmarkScheduler(state, { settings }, { _, _, _ -> error("Unexpected full sync") },
            HttpSyncFullCycleRunner(this), this, { server }, initiallyForeground = false)

    @Test
    fun oldAccountCannotUploadATurnMadeAfterDisconnectDuringListing() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.book()
        val server = ContentAddressedKv()
        var current = true
        val state = HttpSyncBatchState(repo, accountIsCurrent = { current })
        state.publishMaps(server)
        server.resetCounts()
        val disconnected = object : HttpSyncKvTransport by server {
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
                val response = server.list(prefix, since, cursor, limit)
                // The full scan writes an opaque server-time checkpoint before its first GET.
                assertTrue(server.putKeys.all { it == SYNC_MAP_PREFIX + "checkpoint.json" })
                server.resetCounts()
                current = false
                repo.turn(root, 36)
                return response
            }
        }
        assertTrue(runCatching { state.syncMaps(disconnected) }.isFailure)
        assertFalse(current)
        assertTrue(server.putKeys.isEmpty())
        // A new pass with these obsolete credentials cannot even start its checkpoint.
        assertTrue(runCatching { state.syncMaps(server) }.isFailure)
        assertTrue(server.putKeys.isEmpty())
        assertTrue(state.hasPendingBookmarks())
    }

    @Test
    fun disconnectDuringMapPutCannotClearQueueOrProceedToJournal() = disconnectDuringPut(BOOKMARKS_MAP_PREFIX)

    @Test
    fun disconnectDuringJournalPutCannotAcknowledgePages() = disconnectDuringPut(READING_POSITION_PREFIX)

    private fun disconnectDuringPut(prefix: String) = runBlocking<Unit> {
        val files = tmp.newFolder()
        val repo = BookRepository(files)
        val root = repo.book()
        val server = ContentAddressedKv()
        var current = true
        val state = HttpSyncBatchState(repo, accountIsCurrent = { current })
        state.publishMaps(server)
        repo.turn(root, 36)
        state.queueBookmark(root, "Book", "book")
        val switched = object : HttpSyncKvTransport by server {
            override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse =
                server.put(key, contentType, body).also { if (key.startsWith(prefix)) current = false }
        }
        val pass = runCatching { state.syncMaps(switched) }
        assertFalse(current)
        assertTrue(pass.isFailure || pass.getOrThrow().positionErrors.isNotEmpty())
        if (prefix == BOOKMARKS_MAP_PREFIX) {
            assertTrue(state.hasPending())
            assertFalse(server.keys().any { it.startsWith(READING_POSITION_PREFIX) })
        }
        assertTrue(HttpSyncBatchState(BookRepository(files)).hasPendingBookmarks())
    }

    @Test
    fun journalSuccessAloneCannotLoseAMapRetryAfterProcessDeath() = runBlocking<Unit> {
        val files = tmp.newFolder()
        val repo = BookRepository(files)
        val root = repo.book()
        val server = ContentAddressedKv()
        repo.turn(root, 29)
        HttpSyncBatchState(repo).publishMaps(server)
        repo.turn(root, 36)
        // Simulate a crash between the journal commit and projection write.
        BookSidecarDataSource().saveBookmark(root, Bookmark(28, 0.0, 29, 800_000_029.0))
        server.failPuts = { it.startsWith(BOOKMARKS_MAP_PREFIX) }
        assertTrue(runCatching { HttpSyncBatchState(BookRepository(files)).syncMaps(server) }.isFailure)
        assertTrue(server.keys().any { it.startsWith(READING_POSITION_PREFIX) })
        server.failPuts = { false }
        val restarted = HttpSyncBatchState(BookRepository(files))
        assertTrue(restarted.hasPendingBookmarks())
        assertTrue(scheduler(restarted, server).recoverPendingBookmarks())
        assertFalse(restarted.hasPendingBookmarks())
        val map = server.keys().single { it.startsWith(BOOKMARKS_MAP_PREFIX) }
        assertTrue(server.body(map).decodeToString().contains(""""chapterIndex":35"""))
        assertEquals(35, BookRepository(files).loadBookmark(root)?.chapterIndex)
    }

    @Test
    fun missingMapsKeepRecoveryScheduledUntilBootstrapPublishesTheMap() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        repo.turn(repo.book(), 36)
        val server = ContentAddressedKv()
        val state = HttpSyncBatchState(repo)
        val worker = scheduler(state, server)
        assertFalse(worker.recoverPendingBookmarks())
        assertTrue(server.keys().any { it.startsWith(READING_POSITION_PREFIX) })
        state.publishMaps(server)
        assertTrue(worker.recoverPendingBookmarks())
        assertFalse(state.hasPendingBookmarks())
    }

    @Test
    fun mapQueueIoFailureStillSchedulesCommittedJournalForRecovery() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.book()
        repo.turn(root, 36)
        val state = HttpSyncBatchState(repo)
        assertTrue(repo.booksDirectory.resolve(".http_sync_pending_bookmarks.json").mkdir())
        val scope = CoroutineScope(SupervisorJob()).also { it.cancel() }
        var requested = false
        val hooks = HttpSyncBookmarkScheduler(state, { settings }, { _, _, _ -> error("Unexpected sync") },
            HttpSyncFullCycleRunner(scope), scope, { ContentAddressedKv() },
            scheduleBackgroundFlush = { requested = true })
        hooks.onBookmarkChanged(root, "Book", "book")
        assertTrue(requested)
        assertTrue(state.hasPendingBookmarks())
    }

    @Test
    fun aBrokenMapOfAnotherDeviceHoldsUpNoOpenButAFailedRequestDoes() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        val id = repo.loadMetadata(repo.book())!!.id
        val state = HttpSyncBatchState(repo)
        val server = ContentAddressedKv()
        state.publishMaps(server)
        val key = BOOKMARKS_MAP_PREFIX + "tablet.json"
        var reachable = true
        val reader = scheduler(state, object : HttpSyncKvTransport by server {
            override suspend fun get(key: String): HttpSyncKvFetched? =
                if (reachable) server.get(key) else throw HttpSyncException("Network error.")
        })
        for (bad in listOf("{", """{"book":{"etag":"a","lastModified":"bad","value":{
            "chapterIndex":35,"progress":0.0,"characterCount":36,"lastModified":"bad"}}}""")) {
            server.put(key, "application/json", bad.toByteArray())
            // Whether it is readable is not known until it is here. Retry can help with that.
            reachable = false
            assertFalse(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
            reachable = true
            assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
            state.syncMaps(server)
            assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
            assertEquals(null, repo.loadBookmark(repo.loadBookEntries().single().root)?.chapterIndex)
        }
        // Once the other device writes it again, its place arrives as before.
        val place = HttpSyncBookmarkBlob(35, 0.0, 36, appleSecondsToRfc3339(800_000_000.0))
        server.put(key, "application/json",
            json.encodeToString(mapOf("book" to HttpSyncBookmarkMapEntry("a", place.lastModified, place))).toByteArray())
        assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
        assertEquals(35, repo.loadBookmark(repo.loadBookEntries().single().root)?.chapterIndex)
    }

    @Test
    fun anUnreadableLegacyBookmarkHoldsUpNoOpenBeforeBootstrap() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        val id = repo.loadMetadata(repo.book())!!.id
        val server = ContentAddressedKv()
        val reader = scheduler(HttpSyncBatchState(repo), server)
        val bad = HttpSyncBookmarkBlob(35, 0.0, 36, "invalid")
        server.put(bookmarkKey("book"), "application/json",
            json.encodeToString(HttpSyncBookmarkBlob.serializer(), bad).toByteArray())
        assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
    }

    @Test
    fun aCorruptJournalHoldsUpNoOpen() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        val id = repo.loadMetadata(repo.book())!!.id
        val state = HttpSyncBatchState(repo)
        val server = ContentAddressedKv()
        state.publishMaps(server)
        val reader = scheduler(state, server)
        val key = READING_POSITION_PREFIX + "book/tablet.json"
        server.put(key, "application/json", "{".toByteArray())
        assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
        state.syncMaps(server)
        assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
        server.delete(key)
        assertTrue(reader.refreshBeforeOpen(id, timeoutMillis = 5000))
    }

    private suspend fun ContentAddressedKv.metadata(blob: HttpSyncMetadataBlob) {
        put(metadataKey("book"), "application/json", json.encodeToString(HttpSyncMetadataBlob.serializer(), blob).toByteArray())
    }

    private fun ContentAddressedKv.metadata(): HttpSyncMetadataBlob =
        json.decodeFromString(HttpSyncMetadataBlob.serializer(), body(metadataKey("book")).decodeToString())

    @Test
    fun offlineShelfMoveRetriesAfterRestartWithoutRemoteChanges() = runBlocking<Unit> {
        val files = tmp.newFolder()
        val repo = BookRepository(files)
        val root = repo.book()
        val server = ContentAddressedKv()
        root.resolve("content.html").writeText("Text")
        HttpSyncPayloadCodec().uploadIfChanged(server, "book", root, "Book", HttpSyncContentType.Epub)
        server.metadata(HttpSyncMetadataBlob("Book", HttpSyncContentType.Epub))
        val state = HttpSyncBatchState(repo)
        state.publishMaps(server, state.observeLegacyEtags(server))
        repo.saveShelves(listOf(BookShelf("Reading", listOf(repo.loadMetadata(root)!!.id))))
        server.resetCounts()
        server.failPuts = { it == metadataKey("book") }
        coroutineScope {
            val hooks = HttpSyncAutoPush(repo, HttpSyncPusher(repo, transportFactory = { server }),
                HttpSyncReconciler(repo), { settings }, this)
            hooks.onShelfPlacementChanged("Book", ContentType.Epub, null, "Reading", "book")
        }
        assertTrue(metadataKey("book") in server.putKeys)
        assertNull(server.metadata().shelfName)
        server.failPuts = { false }
        val restarted = BookRepository(files)
        val fast = HttpSyncFastSync(HttpSyncBatchState(restarted), HttpSyncFullCycleRunner(this)) { server }
        val result = fast.syncNow(settings) { options, transport, progress ->
            HttpSyncEngineDispatcher.syncOnce(HttpSyncReconciler(restarted), V3SyncEngine(restarted),
                options, transport, progress)
        }
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("Reading", server.metadata().shelfName)
        fast.syncNow(settings) { _, _, _ -> error("The successful pass should have cleared the pending edit") }
    }

    /** Every request waits for its turn at the paced rate, so a book opened now would wait for all of these. */
    @Test
    fun movingManyBooksAtOnceKeepsOnlyAFewRequestsInFrontOfTheOthers() = runBlocking<Unit> {
        val server = ContentAddressedKv()
        val running = AtomicInteger()
        val most = AtomicInteger()
        val crowded = object : HttpSyncKvTransport by server {
            private val storage = Mutex()
            private suspend fun <T> counted(request: suspend () -> T): T {
                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                delay(5)
                return storage.withLock { request() }.also { running.decrementAndGet() }
            }
            override suspend fun get(key: String) = counted { server.get(key) }
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ) = counted { server.putIfUnchanged(key, contentType, body, expectedEtag) }
        }
        val repo = BookRepository(tmp.newFolder())
        val books = List(60) { "book_$it" }
        coroutineScope {
            val hooks = HttpSyncAutoPush(repo, HttpSyncPusher(repo, transportFactory = { crowded }), HttpSyncReconciler(repo), { settings }, this)
            for (book in books) hooks.onShelfPlacementChanged(book, ContentType.Epub, null, "Reading", book)
        }
        assertTrue("${most.get()} requests at once", most.get() <= 4)
        assertEquals("every move arrives", books.toSet(), books.filterTo(mutableSetOf()) { book ->
            json.decodeFromString(HttpSyncMetadataBlob.serializer(), server.body(metadataKey(book)).decodeToString()).shelfName == "Reading"
        })
    }

    @Test
    fun pushesThatWaitedKeepTheOrderOfTheEditsToOneBook() = runBlocking<Unit> {
        val server = ContentAddressedKv()
        val sent = CopyOnWriteArrayList<String>()
        val open = CompletableDeferred<Unit>()
        val held = object : HttpSyncKvTransport by server {
            private val storage = Mutex()
            override suspend fun get(key: String): HttpSyncKvFetched? {
                open.await()
                return storage.withLock { server.get(key) }
            }
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse = storage.withLock {
                sent += key
                server.putIfUnchanged(key, contentType, body, expectedEtag)
            }
        }
        val repo = BookRepository(tmp.newFolder())
        val root = repo.book()
        val past = "2026-12-20T00:00:00Z"
        coroutineScope {
            val hooks = HttpSyncAutoPush(repo, HttpSyncPusher(repo, transportFactory = { held }), HttpSyncReconciler(repo), { settings }, this)
            repeat(20) { hooks.onShelfPlacementChanged("other_$it", ContentType.Epub, null, "Reading", "other_$it") }
            // Deleted and imported again; the other one moved, then deleted.
            val store = HttpSyncDeletedBookStateStore(json)
            for (id in listOf("book", "gone")) {
                store.recordDeletedBook(repo.booksDirectory, settings.account, id,
                    HttpSyncDeletedBookRecord(id.replaceFirstChar { it.uppercaseChar() }, HttpSyncContentType.Epub, past))
            }
            hooks.onBookDeleted("book", "Book", HttpSyncContentType.Epub, past)
            hooks.onBookImported(root, "Book", ContentType.Epub, "2026-12-21T00:00:00Z", "book")
            hooks.onShelfPlacementChanged("Gone", ContentType.Epub, null, "Reading", "gone")
            hooks.onBookDeleted("gone", "Gone", HttpSyncContentType.Epub, past)
            open.complete(Unit)
        }
        assertNull("the import stands", server.metadata().deletedAt)
        assertEquals("the deletion stands", past,
            json.decodeFromString(HttpSyncMetadataBlob.serializer(), server.body(metadataKey("gone")).decodeToString()).deletedAt)
        assertEquals("each book ends with its last edit, and nothing older is sent after it",
            listOf(1, 1), listOf("book", "gone").map { id -> sent.count { it == metadataKey(id) } })
    }

    @Test
    fun offlineChatAndAiEditsSurviveAnOverlappingReconciliation() = runBlocking<Unit> {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.book()
        val state = HttpSyncBatchState(repo)
        val server = ContentAddressedKv()
        state.publishMaps(server)
        assertFalse(state.syncMaps(server).otherChanged)
        coroutineScope {
            val hooks = HttpSyncReaderHooks(root, "Book", { _, _, _ -> }, { _, _, _ -> }, { null }, this,
                markChatEdited = { LocalReconcileEdits.mark(repo.booksDirectory) })
            hooks.onChatEntryPersisted(AiChatEntry("bubble", "p", "m", "r", 100.0))
        }
        val work = state.syncMaps(server)
        assertTrue(work.otherChanged)
        coroutineScope {
            HttpSyncAutoPush(repo, HttpSyncPusher(repo), HttpSyncReconciler(repo), { null }, this)
                .onAiSettingsChanged()
        }
        state.publishMaps(server, reconciledLocalGeneration = work.localGeneration)
        assertTrue(state.syncMaps(server).otherChanged)
        state.publishMaps(server)
        assertFalse(state.syncMaps(server).otherChanged)
    }

    @Test
    fun passiveDownloadCannotResurrectDeletedMangaV2() = passiveDownload(useV3 = false)

    @Test
    fun passiveDownloadCannotResurrectDeletedMangaV3() = passiveDownload(useV3 = true)

    private fun passiveDownload(useV3: Boolean) = runBlocking<Unit> {
        for (stamp in listOf(null, "2024-01-01T00:00:00Z")) {
            val server = ContentAddressedKv()
            val source = tmp.newFolder()
            source.resolve("mokuro.json").writeText(
                """{"version":"1.0","title":"Book","pages":[{"img_path":"p.jpg","img_width":1,"img_height":1,"blocks":[]}]}""",
            )
            source.resolve("p.jpg").writeBytes(byteArrayOf(1))
            HttpSyncPayloadCodec().uploadIfChanged(server, "book", source, "Book", HttpSyncContentType.Mokuro)
            val metadata = HttpSyncMetadataBlob("Book", HttpSyncContentType.Mokuro, importedAt = stamp)
            server.metadata(metadata)
            val repo = BookRepository(tmp.newFolder())
            suspend fun reconcile() {
                val result = HttpSyncEngineDispatcher.syncOnce(HttpSyncReconciler(repo), V3SyncEngine(repo),
                    settings.copy(useV3Sync = useV3), server)
                assertTrue(result.errors.toString(), result.errors.isEmpty())
            }
            reconcile()
            val entry = repo.loadBookEntries().single()
            assertEquals(stamp, entry.metadata.importedAt)
            openBookshelfBook(repo, entry) { root ->
                repo.writeMokuroSidecars(root, MokuroBookParser())
            }
            assertEquals(stamp, repo.loadMetadata(entry.root)?.importedAt)
            assertEquals(1, repo.loadBookInfo(entry.root)?.characterCount)
            val deletedAt = "2025-01-01T00:00:00Z"
            server.metadata(metadata.copy(deletedAt = deletedAt, rev = 2))
            reconcile()
            assertTrue(repo.loadBookEntries().isEmpty())
            assertEquals(deletedAt, server.metadata().deletedAt)
        }
    }

    @Test
    fun replacingAnEpubWhileUploadingCannotClearTheNewEdit() = runBlocking<Unit> {
        val files = tmp.newFolder()
        val repo = BookRepository(files)
        val root = repo.book()
        val codec = HttpSyncPayloadCodec()
        val server = ContentAddressedKv()
        root.resolve("content.html").writeText("first")
        codec.markPayloadContentDirty(root)
        val midUpload = object : HttpSyncKvTransport by server {
            override suspend fun putFile(
                key: String, contentType: String, file: File, onByteProgress: ((Long, Long) -> Unit)?,
            ): HttpSyncKvWriteResponse {
                val replacement = files.resolve("replacement").apply { mkdirs() }
                replacement.resolve("content.html").writeText("second")
                SyncCorpus.writeContainer(replacement)
                codec.markPayloadContentDirty(replacement)
                codec.installReplacement(root, replacement, codec.computePayloadContentSha(replacement))
                return server.putFile(key, contentType, file, onByteProgress)
            }
        }
        codec.uploadIfChanged(midUpload, "book", root, "Book", HttpSyncContentType.Epub)
        assertTrue(codec.hasPayloadContentDirty(root))
        assertNull(codec.cachedZipSha(root))
        assertTrue(codec.uploadIfChanged(server, "book", root, "Book", HttpSyncContentType.Epub))
        val zip = server.keys().single { it.endsWith(".zip") }
        val text = ZipInputStream(server.body(zip).inputStream()).use { input ->
            while (requireNotNull(input.nextEntry).name.substringAfterLast('/') != "content.html") input.closeEntry()
            input.readBytes().decodeToString()
        }
        assertEquals("second", text)
        assertFalse(codec.hasPayloadContentDirty(root))
    }
}
