package moe.antimony.hoshi.features.video

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** What is kept of the records other devices wrote, and which requests that saves. */
class VideoProgressRecordsTest {
    @get:Rule val temp = TemporaryFolder()
    /** A regression here can wait for ever. It must fail, not hold up the release check. */
    @get:Rule val limit: Timeout = Timeout.seconds(120)
    private val server = ContentAddressedKv(A)
    private var client: HttpSyncKvTransport? = server
    private var clock = 1_798_000_000_000L
    private val root by lazy { temp.newFolder("library") }
    private val library by lazy { VideoRepository(root) }
    private val sync by lazy { restarted() }

    private fun restarted() = VideoProgressSync(VideoRepository(root), { clock }) { client }

    private suspend fun install(name: String = "Lesson"): VideoMovie {
        val dir = temp.newFolder()
        val text = "1\n00:00:00,000 --> 00:00:02,000\n"
        return library.adopt(name, File(dir, "e.mkv").apply { writeText(name) },
            File(dir, "a.srt").apply { writeText(text + "食べる\n") }, File(dir, "b.srt").apply { writeText(text + "Eat\n") })
    }

    private suspend fun tablet(id: String, positionMs: Long, at: Long = clock - 9, device: String = "b") {
        server.put("$VIDEO_PROGRESS_PREFIX$id/${device.repeat(32)}.json", "application/json",
            Json.encodeToString(VideoProgress(positionMs, LENGTH, at)).encodeToByteArray())
    }

    private suspend fun watch(id: String, positionMs: Long) =
        sync.save(id, VideoCheckpoint(positionMs, LENGTH, 0, A, clock++, true))

    @Test fun watchedAndRemovedEpisodesCostNothingOnLaterStarts() = runBlocking {
        val movies = List(50) { install("Show e$it") }
        for (movie in movies) {
            watch(movie.id, 1_000)
            tablet(movie.id, 1, clock - 1_000)
            library.remove(movie.id)
        }
        restarted().sync()
        server.resetCounts()
        restarted().sync()
        assertEquals(0, server.gets + server.puts)
        // Their place still follows the other devices, for a later download.
        tablet(movies.first().id, 60_000, clock)
        restarted().sync()
        assertEquals(1, server.gets)
        assertEquals(60_000L, library.savedProgress(movies.first().id, A)?.positionMs)
    }

    @Test fun unchangedRecordsAreDownloadedOnceAcrossRestarts() = runBlocking {
        val movies = List(10) { install("Show e$it") }
        val entries = movies.map { CloudVideo(it.id, it.title, 5, "mkv", it.id, it.id, it.id, account = A) }
        movies.forEach { tablet(it.id, 5_000) }
        server.resetCounts()
        sync.sync()
        assertEquals(10, server.gets)
        assertEquals(List(10) { 5_000L }, restarted().catalogue(entries).map { it.positionMs })
        assertEquals(10, server.gets)
        tablet(movies[3].id, 7_000, clock)
        val again = restarted()
        again.sync()
        assertEquals("A changed record is read again", 11, server.gets)
        assertEquals(7_000L, again.catalogue(entries)[3].positionMs)
        // Damage only costs the requests it would have saved.
        root.listFiles()!!.single { it.name == ".progress-records.json" }.writeText("{")
        assertEquals(7_000L, restarted().catalogue(entries)[3].positionMs)
    }

    /** Sixty episodes watched on two devices, and a server that takes its time. */
    private suspend fun largeLibrary(read: suspend () -> Unit) {
        for (movie in List(60) { install("Show e$it") }) for (device in listOf("b", "c")) tablet(movie.id, 5_000, device = device)
        client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                delay(1)
                read()
                return server.getBounded(key, maxBytes)
            }
        }
    }

    @Test fun startOfTheAppAndTheRegularSyncReadEachRecordOnce() = runBlocking {
        for (pollFirst in listOf(false, true)) {
            var reads = 0
            largeLibrary { reads++ }
            val device = VideoProgressSync(library, { clock }) { client }
            val listing = server.listing()
            val both = listOf<suspend () -> Unit>({ device.sync() }, { device.poll(A, listing) })
            (if (pollFirst) both.reversed() else both).map { launch { it() } }.joinAll()
            assertEquals(120, reads)
            device.poll(A, listing)
            assertEquals(120, reads)
            assertEquals(List(60) { 5_000L }, device.movies().map { it.positionMs })
            library.saveProgressRecords(emptyMap())
            library.list().forEach { library.remove(it.id) }
            root.listFiles().orEmpty().filter { it.name.startsWith(".resume-") }.forEach { it.delete() }
        }
    }

    @Test fun startThatEndsEarlyIsContinuedByTheNextOne() = runBlocking {
        var left = 0
        largeLibrary { if (left-- == 0) throw CancellationException("The process ends") }
        suspend fun start(): Boolean {
            left = 60
            return runCatching { coroutineScope { restarted().sync() } }.isSuccess
        }
        assertEquals("Fifty records are kept each time", listOf(false, false, true), List(3) { start() })
        server.resetCounts()
        assertTrue(start())
        assertEquals(0, server.gets)
    }

    @Test fun regularSyncDeliversChangesBothWaysWithoutExtraRequests() = runBlocking {
        val movie = install()
        sync.poll(A, server.listing())
        server.failPuts = { true }
        watch(movie.id, 10_000)
        assertTrue(server.keys().isEmpty())
        // The connection returns while the app stays open.
        server.failPuts = { false }
        server.resetCounts()
        val lists = server.lists
        sync.poll(A, server.listing())
        assertEquals(1, server.keys().size)
        tablet(movie.id, 40_000, clock)
        sync.poll(A, server.listing())
        assertEquals(40_000L, sync.movies().single().positionMs)
        val gets = server.gets
        repeat(5) { sync.poll(A, server.listing()) }
        assertEquals("Its listing is reused", lists, server.lists)
        assertEquals(gets, server.gets)
        // A video added later still finds its place.
        val other = install("Second")
        tablet(other.id, 77_000)
        sync.poll(A, server.listing())
        assertEquals(77_000L, library.movie(other.id, A)?.positionMs)
        // A listing read before the library was switched is not used.
        client = ContentAddressedKv(B)
        sync.poll(A, server.listing())
        assertEquals(0L, sync.movies().first { it.id == movie.id }.positionMs)
    }

    @Test fun failingUploadIsNotRepeatedWithEveryPoll() = runBlocking {
        val movie = install()
        server.failPuts = { true }
        watch(movie.id, 10_000)
        server.resetCounts()
        repeat(5) { runCatching { sync.poll(A, server.listing()) } }
        assertEquals(1, server.puts)
        clock += 30_000
        runCatching { sync.poll(A, server.listing()) }
        assertEquals(2, server.puts)
    }

    private companion object {
        const val A = "account-a"
        const val B = "account-b"
        const val LENGTH = 1_400_000L
    }
}
