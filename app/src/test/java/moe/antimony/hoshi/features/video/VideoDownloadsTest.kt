package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncDownloadSpool
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFileFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoDownloadsTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = ContentAddressedKv(OWNER)
    private val files by lazy { temp.newFolder("files") }
    private val cache by lazy { temp.newFolder("cache") }
    private val library by lazy { VideoRepository(temp.newFolder("library")) }
    private val spool by lazy { File(files, HttpSyncDownloadSpool.DIRECTORY) }
    private var account: String? = OWNER
    private var clock = 1_798_000_000_000L
    private var starts = 0

    /** Part numbers in the order they were asked for. */
    private val asked = mutableListOf<Int>()
    private var fault: suspend (part: Int) -> Unit = {}
    private val flaky = object : HttpSyncKvTransport by server {
        override suspend fun downloadToFile(
            key: String, targetFile: File, onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
        ): HttpSyncKvFileFetched? {
            if (key.endsWith(".part")) {
                val part = key.substringAfterLast('/').removeSuffix(".part").toInt()
                asked += part
                fault(part)
            }
            return server.downloadToFile(key, targetFile, onByteProgress)
        }
    }

    private suspend fun publish(name: String = "Lesson", parts: Int = 3): CloudVideo {
        val dir = temp.newFolder()
        val video = File(dir, "lesson.mkv").apply { writeText(name) }
        if (parts > 1) RandomAccessFile(video, "rw").use { it.seek(PART * (parts - 1)); it.writeBytes("tail of $name") }
        val text = "1\n00:00:00,000 --> 00:00:02,000\n"
        VideoBookSyncStore(server, cache).upload(VideoMovie(VideoFormats.movieId(video), name, video,
            File(dir, "a.ja.srt").apply { writeText(text + "食べる\n") },
            File(dir, "a.translated.srt").apply { writeText(text + "Eat\n") })) {}
        return VideoBookSyncStore(server, cache).list().single { it.title == name }
    }

    /** A new instance is what a restarted process sees. */
    private fun downloads(
        transfer: suspend (String, String, File, (Float) -> Unit) -> Unit = ::receive,
    ) = VideoDownloads(files, File(files, "video-downloads.json"), { account }, transfer, { starts++ }, { clock }, {})

    private suspend fun receive(owner: String, id: String, partial: File, progress: (Float) -> Unit) {
        if (account != owner) throw VideoSyncNotConfigured()
        val store = VideoBookSyncStore(flaky, cache)
        val item = store.current(id)
        library.checkDownload(id)
        store.download(item, progress, partial) { file, source, translation ->
            library.adopt(item.title, file, source, translation, item.series)
        }
    }

    private fun partials() = spool.list().orEmpty().toList()

    @Test fun droppedConnectionContinuesWithTheMissingPartByItself() = runBlocking {
        val item = publish()
        var drops = 2
        fault = { if (it == 2 && drops-- > 0) throw HttpSyncException("connection lost") }
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        assertFalse(downloads.run())
        assertEquals(listOf(0, 1, 2, 2, 2), asked)
        assertEquals(item.id, library.list().single().id)
        assertEquals(VideoDownloadState(installed = 1), downloads.state.value)
        assertTrue(partials().isEmpty())
        assertEquals(1, starts)
    }

    @Test fun killedProcessContinuesWithTheMissingPart() = runBlocking {
        val item = publish()
        val reached = CompletableDeferred<Unit>()
        fault = { if (it == 2) { reached.complete(Unit); awaitCancellation() } }
        val first = downloads()
        first.add(OWNER, item.id)
        val job = launch(Dispatchers.Default) { first.run() }
        reached.await()
        // Android stops a job the same way. The list and the finished parts stay.
        job.cancelAndJoin()
        val episode = spool.walk().single { it.name == "episode.mkv" }
        assertEquals(2 * PART, episode.length())
        // The process may also die halfway through adding a part.
        episode.appendText("torn")

        fault = {}
        asked.clear()
        // The library clears interrupted imports whenever it is listed. This data is not one of them.
        assertTrue(library.list().isEmpty())
        val restarted = downloads()
        restarted.reconnect()
        assertEquals(setOf(item.id), restarted.state.value.items.keys)
        assertEquals(2, starts)
        assertFalse(restarted.run())
        assertEquals(listOf(2), asked)
        assertEquals(item.id, library.list().single().id)
    }

    @Test fun continuingOnlyNeedsRoomForWhatIsMissing() = runBlocking {
        val item = publish()
        val partial = File(spool, "video-${item.id}")
        val segment = File(partial, "${item.digest}/segment")
        val tail = item.bytes - 2 * PART
        // The last part is needed twice for a moment: as it is received, and in the finished file.
        var free = 2 * PART + 2 * tail
        val space = VideoTransferSpace { free - segment.length() }
        val dropping = object : HttpSyncKvTransport by flaky {
            override suspend fun downloadToFile(
                key: String, targetFile: File, onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
            ): HttpSyncKvFileFetched? {
                if (!key.endsWith("/2.part")) return flaky.downloadToFile(key, targetFile, onByteProgress)
                targetFile.writeBytes(ByteArray(4))
                throw HttpSyncException("connection lost")
            }
        }
        suspend fun download(transport: HttpSyncKvTransport) = runCatching {
            VideoBookSyncStore(transport, cache, space = space).download(item, {}, partial) { file, _, _ -> file.length() }
        }
        assertEquals("Three whole parts do not fit", VideoProblem.STORAGE, (download(flaky).exceptionOrNull() as VideoException).problem)
        free = 4 * PART
        assertTrue("A lost connection is not a full disk", download(dropping).exceptionOrNull() is HttpSyncException)
        free = 2 * tail - 1
        assertEquals(VideoProblem.STORAGE, (download(flaky).exceptionOrNull() as VideoException).problem)
        free = 2 * tail
        assertTrue(download(dropping).exceptionOrNull() is HttpSyncException)
        assertEquals("The four bytes of the last part count as well", 4L, segment.length())
        assertEquals(item.bytes, download(flaky).getOrThrow())
    }

    @Test fun damagedPartIsTheOnlyOneFetchedAgain() = runBlocking {
        val item = publish()
        var damage = true
        val damaging = object : HttpSyncKvTransport by flaky {
            override suspend fun downloadToFile(
                key: String, targetFile: File, onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
            ) = flaky.downloadToFile(key, targetFile, onByteProgress).also {
                if (key.endsWith("/1.part") && damage) {
                    damage = false
                    RandomAccessFile(targetFile, "rw").use { it.write(1) }
                }
            }
        }
        val downloads = downloads { _, id, partial, progress ->
            val store = VideoBookSyncStore(damaging, cache)
            store.download(checkNotNull(store.fetch(id)), progress, partial) { file, source, translation ->
                library.adopt(item.title, file, source, translation)
            }
        }
        downloads.add(OWNER, item.id)
        assertFalse(downloads.run())
        assertEquals(listOf(0, 1, 1, 2), asked)
        assertEquals(item.id, library.list().single().id)
    }

    @Test fun cancelledDownloadStaysCancelledAndLeavesNoData() = runBlocking {
        val item = publish()
        val reached = CompletableDeferred<Unit>()
        fault = { if (it == 1) { reached.complete(Unit); awaitCancellation() } }
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        val run = async(Dispatchers.Default) { downloads.run() }
        reached.await()
        assertEquals(1, partials().size)
        downloads.cancel(item.id)
        assertFalse(run.await())
        assertEquals(VideoDownloadState(), downloads.state.value)
        assertTrue(partials().isEmpty())
        fault = {}
        asked.clear()
        val restarted = downloads()
        restarted.reconnect()
        assertFalse(restarted.run())
        assertTrue(asked.isEmpty())
        assertTrue(library.list().isEmpty())
        assertEquals(1, starts)
    }

    @Test fun anotherLibraryEndsTheDownloadAndRemovesItsData() = runBlocking {
        val item = publish()
        fault = { if (it == 1) throw HttpSyncException("connection lost") }
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        assertTrue(downloads.run())
        assertEquals(1, partials().size)
        account = "another"
        downloads.reconnect()
        assertEquals(VideoDownloadState(), downloads.state.value)
        assertTrue(partials().isEmpty())
        // The same happens when only the transfer itself notices.
        account = OWNER
        downloads.add(OWNER, item.id)
        fault = { if (it == 1) { account = null; throw HttpSyncException("Sync account changed") } }
        assertFalse(downloads.run())
        assertEquals(VideoDownloadState(), downloads.state.value)
        assertTrue(partials().isEmpty())
        assertTrue(library.list().isEmpty())
    }

    @Test fun newUploadOfTheSameVideoNeverContinuesTheOldOne() = runBlocking {
        val item = publish()
        fault = { if (it == 2) throw HttpSyncException("connection lost") }
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        assertTrue(downloads.run())
        assertEquals(listOf(item.digest), File(spool, "video-${item.id}").list()!!.toList())
        val changed = item.copy(digest = "a".repeat(64))
        server.put(changed.key, "application/json", """{"id":"${item.id}","title":"Lesson","container":"mkv",
            "bytes":${item.bytes},"digest":"${changed.digest}","japanese":"${item.japanese}",
            "translated":"${item.translated}"}""".encodeToByteArray())
        fault = { assertEquals(listOf(changed.digest), File(spool, "video-${item.id}").list()!!.toList()) }
        // The new entry names parts that do not exist. That is final, and its data goes too.
        assertFalse(downloads.run())
        assertEquals(R.string.video_sync_failed, downloads.state.value.items.getValue(item.id).error)
        assertTrue(partials().isEmpty())
    }

    @Test fun longOutageGivesUpVisiblyButRetryContinuesForAWeek() = runBlocking {
        val item = publish()
        fault = { if (it == 2) throw HttpSyncException("Server error", 503) }
        var downloads = downloads()
        downloads.add(OWNER, item.id)
        // The first run brings two parts, so it does not count as a stall.
        repeat(8) { assertTrue("run $it", downloads.run()); downloads = downloads() }
        assertFalse(downloads.run())
        assertEquals(R.string.video_sync_failed, downloads.state.value.items.getValue(item.id).error)
        assertEquals(1, partials().size)
        val before = starts
        clock += 6 * DAY
        downloads.reconnect()
        assertEquals("A failed download waits for the person", before, starts)
        assertEquals(1, partials().size)

        fault = {}
        asked.clear()
        val retry = downloads()
        retry.add(OWNER, item.id)
        assertNull(retry.state.value.items.getValue(item.id).error)
        assertFalse(retry.run())
        assertEquals(listOf(2), asked)
        assertEquals(item.id, library.list().single().id)
    }

    @Test fun abandonedFailureIsForgottenWithItsDataAfterAWeek() = runBlocking {
        val item = publish()
        fault = { throw HttpSyncException("Server error", 503) }
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        repeat(8) { downloads.run() }
        assertEquals(1, partials().size)
        clock += 7 * DAY
        downloads.reconnect()
        assertEquals(VideoDownloadState(), downloads.state.value)
        assertTrue(partials().isEmpty())
    }

    @Test fun signInPageInsteadOfTheEntryIsNotARemovedVideo() = runBlocking {
        val item = publish()
        fault = { if (it == 2) throw HttpSyncException("connection lost") }
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        assertTrue(downloads.run())
        val entry = server.body(item.key)
        server.put(item.key, "text/html", "<html>Sign in to the hotel</html>".encodeToByteArray())
        assertTrue(downloads.run())
        assertNull(downloads.state.value.items.getValue(item.id).error)
        assertEquals(1, partials().size)
        server.put(item.key, "application/json", entry)
        fault = {}
        asked.clear()
        assertFalse(downloads.run())
        assertEquals(listOf(2), asked)
        // Once the library really has no such entry, there is nothing to keep.
        library.remove(item.id)
        fault = { throw HttpSyncException("connection lost") }
        downloads.add(OWNER, item.id)
        assertTrue(downloads.run())
        server.delete(item.key)
        assertFalse(downloads.run())
        assertEquals(R.string.video_sync_failed, downloads.state.value.items.getValue(item.id).error)
        assertTrue(partials().isEmpty())
    }

    @Test fun refusalsAndFullStorageFailAtOnce() = runBlocking {
        val item = publish(parts = 1)
        for ((error, text, kept) in listOf(
            Triple(HttpSyncException("Invalid token", 401), R.string.video_sync_failed, 1),
            Triple(VideoTransferRejected(), R.string.video_sync_failed, 0),
            Triple(VideoException(VideoProblem.TRANSLATION), R.string.video_sync_failed, 0),
            Triple(VideoException(VideoProblem.STORAGE), R.string.video_bad_storage, 0),
        )) {
            var tries = 0
            val downloads = downloads { _, _, partial, _ ->
                partial.mkdirs()
                File(partial, "data").writeText("x")
                tries++
                throw error
            }
            downloads.add(OWNER, item.id)
            assertFalse(downloads.run())
            assertEquals(1, tries)
            assertEquals(text, downloads.state.value.items.getValue(item.id).error)
            assertEquals(kept, partials().size)
        }
    }

    @Test fun oneBrokenEpisodeDoesNotHoldUpTheOthersAndLateRequestsJoinTheRun() = runBlocking {
        val broken = publish("Broken", 1)
        val second = publish("Second", 1)
        val late = publish("Late", 1)
        lateinit var downloads: VideoDownloads
        downloads = downloads { owner, id, partial, progress ->
            if (id == broken.id) throw IOException()
            if (id == second.id) downloads.add(OWNER, late.id)
            receive(owner, id, partial, progress)
        }
        downloads.add(OWNER, broken.id)
        downloads.add(OWNER, second.id)
        assertEquals(2, starts)
        assertTrue(downloads.run())
        assertEquals(setOf(second.id, late.id), library.list().map { it.id }.toSet())
        assertEquals(setOf(broken.id), downloads.state.value.items.keys)
        assertEquals("A running queue picks up a new request itself", 2, starts)
    }

    @Test fun jobStoppedBeforeItsFirstTransferBeginsDoesNotBlockTheNextOne() = runBlocking {
        val item = publish(parts = 1)
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        val queue = LinkedBlockingQueue<Runnable>()
        val thread = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue)
        val begin = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val busy = CountDownLatch(1)
        try {
            thread.execute(begin::await)
            val stopped = launch(thread.asCoroutineDispatcher()) { downloads.run() }
            // The transfer gets started, but its thread has no time for it until the job is stopped.
            thread.execute { blocked.countDown(); busy.await() }
            begin.countDown()
            blocked.await()
            while (queue.isEmpty()) Thread.sleep(1)
            stopped.cancel()
            busy.countDown()
            stopped.join()
            assertTrue(asked.isEmpty())
            assertFalse(withTimeout(20_000) { downloads.run() })
            assertEquals(item.id, library.list().single().id)
        } finally {
            begin.countDown()
            busy.countDown()
            thread.shutdownNow()
        }
    }

    @Test fun repeatedTapsAndCopiesAddedMeanwhileNeedNoTransfer() = runBlocking {
        val item = publish(parts = 1)
        val downloads = downloads()
        downloads.add(OWNER, item.id)
        downloads.add(OWNER, item.id)
        assertFalse(downloads.run())
        assertEquals(listOf(0), asked)
        downloads.add(OWNER, item.id)
        assertFalse(downloads.run())
        assertEquals(listOf(0), asked)
        assertEquals(VideoDownloadState(installed = 2), downloads.state.value)
    }

    private companion object {
        const val OWNER = "account-a"
        const val PART = 32L * 1024 * 1024
        const val DAY = 86_400_000L
    }
}
