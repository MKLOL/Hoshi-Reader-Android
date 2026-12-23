package moe.antimony.hoshi.features.sync.http

import moe.antimony.hoshi.features.storage.StorageCleanupRepository
import moe.antimony.hoshi.storage.STORAGE_RESERVE_BYTES
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class HttpSyncDownloadSpoolTest {
    @get:Rule val temporary = TemporaryFolder()

    private val codec = HttpSyncPayloadCodec(ioDispatcher = Dispatchers.Unconfined)
    private val day = TimeUnit.DAYS.toMillis(1)

    @Test
    fun manualAndAutomaticCleanupKeepAnOldActiveArchiveAndItsStagingThroughPublication() = runBlocking {
        val files = temporary.newFolder("files")
        val books = files.resolve("Books")
        val future = System.currentTimeMillis() + 30 * day
        val cleanup = StorageCleanupRepository(files, temporary.newFolder("cache"), now = { future })
        val source = FakeKvTransport()
        codec.uploadIfChanged(source, "paused", book("source"), "Paused", HttpSyncContentType.Mokuro)
        var inspectedDownload = false
        val transport = object : HttpSyncKvTransport by source {
            override suspend fun downloadToFile(
                key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?,
            ): HttpSyncKvFileFetched? {
                val result = source.downloadToFile(key, targetFile, onByteProgress)
                val preview = cleanup.scan()
                assertFalse(preview.hasCleanableItems)
                cleanup.clean(preview)
                HttpSyncDownloadSpool.pruneAbandoned(files, future)
                assertTrue(targetFile.isFile)
                inspectedDownload = true
                return result
            }
        }
        val published = withSyncImportStagingDirectory(books) { staging ->
            codec.downloadAndUnpack(transport, "paused", staging)
            // The download has released its archive. Parsing and publishing still own staging.
            assertFalse(cleanup.scan().hasCleanableItems)
            HttpSyncDownloadSpool.pruneAbandoned(files, future)
            publishSyncImportDirectory(staging, books)
        }
        assertTrue(inspectedDownload)
        assertTrue(published.resolve("mokuro.json").isFile)
    }

    @Test
    fun aCleanSyncRemovesArchivesNobodyRetriedForAWeek() = runBlocking {
        val spool = temporary.newFolder("files")
        val now = System.currentTimeMillis()
        // A book deleted on another device, or an account replaced mid-download.
        val abandoned = partialArchive(spool, "abandoned", ageMillis = 8 * day, now = now)
        val recent = partialArchive(spool, "recent", ageMillis = 2 * day, now = now)
        val transport = FakeKvTransport()
        codec.uploadIfChanged(transport, "next", book("next-source"), "Next", HttpSyncContentType.Mokuro)

        codec.downloadAndUnpack(transport, "next", spool.resolve("${HttpSyncDownloadSpool.IMPORT_STAGING_PREFIX}next").apply { mkdirs() })
        // A download only cleans up after itself; it must not decide what other books still need.
        assertEquals(setOf("abandoned", "recent"), spool.resolve(HttpSyncDownloadSpool.DIRECTORY).list()!!.toSet())

        HttpSyncDownloadSpool.pruneAfterSync(spool.resolve("Books"))

        assertFalse(abandoned.exists())
        assertTrue("A partial archive retried recently must stay resumable", recent.exists())
    }

    @Test
    fun aFailedAttemptRestartsTheAbandonmentClock() = runBlocking {
        val spool = temporary.newFolder("files")
        val transport = FakeKvTransport()
        codec.uploadIfChanged(transport, "flaky", book("flaky-source"), "Flaky", HttpSyncContentType.Mokuro)
        transport.kv.remove(payloadZipKey("flaky"))
        val target = spool.resolve("${HttpSyncDownloadSpool.IMPORT_STAGING_PREFIX}flaky").apply { mkdirs() }

        assertThrows(HttpSyncException::class.java) {
            runBlocking { codec.downloadAndUnpack(transport, "flaky", target) }
        }
        val attempt = spool.resolve(HttpSyncDownloadSpool.DIRECTORY).listFiles()!!.single()
        age(attempt, 6 * day, System.currentTimeMillis())
        assertThrows(HttpSyncException::class.java) {
            runBlocking { codec.downloadAndUnpack(transport, "flaky", target) }
        }

        HttpSyncDownloadSpool.pruneAbandoned(spool, System.currentTimeMillis() + 2 * day)
        assertTrue("The retry a moment ago keeps the archive for another week", attempt.exists())
    }

    @Test
    fun anArchiveADownloadIsUsingIsNeverRemoved() = runBlocking {
        val spool = temporary.newFolder("files")
        val now = System.currentTimeMillis()
        val held = partialArchive(spool, "held", ageMillis = 30 * day, now = now)
        val lock = HttpSyncDownloadSpool.lockFor("held")

        lock.lock()
        try {
            HttpSyncDownloadSpool.pruneAbandoned(spool, now)
            assertTrue(held.exists())
        } finally {
            lock.unlock()
        }
        HttpSyncDownloadSpool.pruneAbandoned(spool, now)
        assertFalse(held.exists())
    }

    @Test
    fun videoDownloadsAreLeftToTheirOwnListUnlessThisEditionHasNone() {
        val spool = temporary.newFolder("files")
        val now = System.currentTimeMillis()
        // It may be continued right now, or wait for its turn behind two others.
        val video = partialArchive(spool, "video-" + "a".repeat(64), ageMillis = 30 * day, now = now)
        val book = partialArchive(spool, "book", ageMillis = 8 * day, now = now)
        HttpSyncDownloadSpool.pruneAbandoned(spool, now, videos = true)
        assertTrue(video.exists())
        assertFalse(book.exists())
        HttpSyncDownloadSpool.pruneAbandoned(spool, now, videos = false)
        assertFalse(video.exists())
    }

    @Test
    fun strandedImportStagingIsRemovedAfterADayWhileFreshStagingStays() {
        val spool = temporary.newFolder("files")
        val now = System.currentTimeMillis()
        val stranded = staging(spool, "stranded", ageMillis = day + 1, now = now)
        val unpacking = staging(spool, "unpacking", ageMillis = TimeUnit.MINUTES.toMillis(5), now = now)
        val unrelated = spool.resolve(".books-restore-keep").apply { mkdirs() }
        age(unrelated, 30 * day, now)

        HttpSyncDownloadSpool.pruneAbandoned(spool, now)

        assertFalse(stranded.exists())
        assertTrue(unpacking.exists())
        assertTrue(unrelated.exists())
    }

    @Test
    fun activityCountsTheNewestFileAnywhereInsideADirectory() {
        val now = System.currentTimeMillis()
        val directory = temporary.newFolder("activity")
        val pages = directory.resolve("pages").apply { mkdirs() }
        val file = pages.resolve("p1.png").apply { writeBytes(byteArrayOf(1)) }
        file.setLastModified(now - 1_000)
        pages.setLastModified(now - 10 * day)
        directory.setLastModified(now - 10 * day)
        assertEquals(now - 1_000, directory.lastActivityMillis())
    }

    @Test
    fun stagingStillUnpackingDeepFilesIsKept() {
        val spool = temporary.newFolder("files")
        val now = System.currentTimeMillis()
        val staging = staging(spool, "deep", ageMillis = 2 * day, now = now)
        staging.resolve("pages").apply { mkdirs() }.resolve("p9.png").writeBytes(byteArrayOf(1))
        staging.resolve("pages").setLastModified(now - 2 * day)
        staging.setLastModified(now - 2 * day)

        HttpSyncDownloadSpool.pruneAbandoned(spool, now)

        assertTrue(staging.exists())
    }

    private fun partialArchive(spool: File, identity: String, ageMillis: Long, now: Long): File {
        val directory = spool.resolve(HttpSyncDownloadSpool.DIRECTORY).resolve(identity).apply { mkdirs() }
        directory.resolve("0123-42.zip").writeBytes(ByteArray(42))
        directory.resolve("0123-42.zip.resume").writeText("{}")
        return age(directory, ageMillis, now)
    }

    private fun staging(spool: File, name: String, ageMillis: Long, now: Long): File {
        val directory = spool.resolve("${HttpSyncDownloadSpool.IMPORT_STAGING_PREFIX}$name").apply { mkdirs() }
        directory.resolve("mokuro.json").writeText("{}")
        return age(directory, ageMillis, now)
    }

    private fun age(directory: File, ageMillis: Long, now: Long): File {
        directory.listFiles()?.forEach { it.setLastModified(now - ageMillis) }
        directory.setLastModified(now - ageMillis)
        return directory
    }

    private fun book(name: String): File = temporary.newFolder(name).apply {
        resolve("mokuro.json").writeText("""{"book":"$name"}""")
    }

    /** Packing it filled the storage on every attempt, and page turns failed to save meanwhile. */
    @Test
    fun aBookThatWouldFillTheStorageIsNotPacked() = runBlocking {
        val server = FakeKvTransport()
        val root = book("packed")
        root.resolve("page.jpg").writeBytes(ByteArray(5_000))
        root.resolve("ai_chat_log.json").writeBytes(ByteArray(9_000)) // Does not travel in the archive.
        val needed = 5_000L + root.resolve("mokuro.json").length() + STORAGE_RESERVE_BYTES
        var free = needed - 1
        val codec = HttpSyncPayloadCodec(usableSpace = { free })
        suspend fun upload() = runCatching { codec.uploadIfChanged(server, "packed", root, "Packed", HttpSyncContentType.Mokuro) }

        val error = upload().exceptionOrNull() as HttpSyncException
        assertEquals(moe.antimony.hoshi.R.string.http_sync_no_space_to_upload, error.messageResource)
        assertEquals("nothing was sent", emptySet<String>(), server.kv.keys.toSet())
        // It is not remembered as refused: the next sync after some cleaning up sends it.
        free = needed
        assertEquals(true, upload().getOrThrow())
    }

    /** Like the iOS app: three times the archive, less what an earlier attempt left. */
    @Test
    fun aBookThatWouldFillTheStorageIsNotDownloaded() = runBlocking {
        val server = FakeKvTransport()
        val source = HttpSyncPayloadCodec()
        source.uploadIfChanged(server, "big", book("big-source"), "Big", HttpSyncContentType.Mokuro)
        val size = server.kv.getValue(payloadZipKey("big")).body.size.toLong()
        val downloads = mutableListOf<String>()
        var broken = false
        val transport = object : HttpSyncKvTransport by server {
            override suspend fun downloadToFile(key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?): HttpSyncKvFileFetched? {
                downloads += key
                if (broken) {
                    targetFile.writeBytes(server.get(key)!!.body.copyOf(100))
                    throw HttpSyncException("Network error.")
                }
                return server.downloadToFile(key, targetFile, onByteProgress)
            }
        }
        val spool = temporary.newFolder("space")
        var free = size * 3 - 1
        val codec = HttpSyncPayloadCodec(usableSpace = { free })
        suspend fun download(name: String): Throwable? = runCatching {
            codec.downloadAndUnpack(transport, "big", spool.resolve("${HttpSyncDownloadSpool.IMPORT_STAGING_PREFIX}$name").apply { mkdirs() })
        }.exceptionOrNull()

        assertEquals(moe.antimony.hoshi.R.string.http_sync_no_space, (download("refused") as HttpSyncException).messageResource)
        assertEquals("nothing was requested", emptyList<String>(), downloads)

        free += 1
        broken = true
        assertEquals("Network error.", download("stopped")!!.message)
        // The 100 bytes that arrived take their space already.
        free -= 100
        broken = false
        assertEquals(null, download("resumed"))
        assertEquals(2, downloads.size)
    }

    @Test
    fun anImpossibleArchiveSizeIsRefusedBeforeAnyDownload() = runBlocking {
        for (size in listOf(Long.MAX_VALUE, Long.MAX_VALUE / 3 + 1, -1L)) {
            val server = FakeKvTransport()
            val manifest = HttpSyncPayloadManifest("sha256:" + "0".repeat(64), size, "Bad", HttpSyncContentType.Mokuro)
            server.putJson(payloadManifestKey("bad"), HttpSyncPayloadManifest.serializer(), manifest, kotlinx.serialization.json.Json, "2026-12-20T00:00:00Z")
            val spool = temporary.newFolder("size$size")
            val failure = runCatching {
                HttpSyncPayloadCodec(usableSpace = { Long.MAX_VALUE }).downloadAndUnpack(server, "bad", spool.resolve("staging").apply { mkdirs() })
            }.exceptionOrNull()
            assertEquals("$size", moe.antimony.hoshi.R.string.http_sync_download_failed, (failure as HttpSyncException).messageResource)
        }
    }
}
