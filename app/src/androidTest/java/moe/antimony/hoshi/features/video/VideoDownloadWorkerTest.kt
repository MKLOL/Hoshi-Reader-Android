package moe.antimony.hoshi.features.video

import android.app.job.JobScheduler
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.features.sync.http.HttpSyncKvClient
import moe.antimony.hoshi.features.sync.v3.BehaviorAction
import moe.antimony.hoshi.features.sync.v3.StubKvBehavior
import moe.antimony.hoshi.features.sync.v3.StubKvServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import kotlin.random.Random

/** Opt in with -e disposableVideoGate true only on a newly created, empty test AVD. */
@RunWith(AndroidJUnit4::class)
class VideoDownloadWorkerTest {
    @get:Rule val temporary = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<HoshiApplication>()
    private val container get() = app.appContainer
    private val repository get() = container.videoProgress.repository
    private val downloads get() = container.videoDownloads

    /** The app itself, connected to a server of its own. */
    private inner class Library(val server: StubKvServer, val client: HttpSyncKvClient) {
        val owner = client.cacheIdentity
        // Only the production transfer and verifier read these bytes. There is no live player.
        private val source = temporary.newFile("jp.srt").apply { writeText("1\n00:00:00,000 --> 00:00:02,000\n近い\n") }
        private val english = temporary.newFile("en.srt").apply { writeText("1\n00:00:00,000 --> 00:00:02,000\nNear\n") }
        private val store = VideoBookSyncStore(client, temporary.newFolder())

        suspend fun publish(number: Int): VideoMovie {
            val video = temporary.newFile("$number.mp4").apply { writeBytes(Random.nextBytes(1024 * 1024)) }
            val item = VideoMovie(VideoFormats.movieId(video), "Clip $number", video, source, english,
                series = VideoSeries("Test show", 1, number))
            store.upload(item) {}
            return item
        }

        suspend fun tablet(id: String, positionMs: Long) {
            val record = VideoProgress(positionMs, 1_400_000, System.currentTimeMillis())
            client.put("$VIDEO_PROGRESS_PREFIX$id/${"b".repeat(32)}.json", "application/json",
                Json.encodeToString(record).encodeToByteArray())
        }

        suspend fun awaitPosition(id: String, positionMs: Long) = withTimeout(60_000) {
            while (repository.list(owner).none { it.id == id && it.positionMs == positionMs }) delay(50)
        }
    }

    private fun connected(test: suspend Library.() -> Unit) = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableVideoGate") == "true")
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val settings = container.httpSyncSettingsRepository
        val original = settings.settings.first()
        assumeTrue(original.bearerToken.isBlank() && original.lastSyncedAt == null)
        assumeTrue(repository.list().isEmpty())
        StubKvServer().use { server ->
            server.start()
            try {
                settings.update {
                    check(it == original)
                    it.copy(baseUrl = server.baseUrl, bearerToken = server.token)
                }
                Library(server, HttpSyncKvClient(server.baseUrl, server.token)).test()
            } finally {
                try {
                    downloads.state.value.items.keys.forEach { downloads.cancel(it) }
                    repository.list().forEach { repository.remove(it.id) }
                } finally {
                    settings.update {
                        if (it.baseUrl == server.baseUrl && it.bearerToken == server.token) original else it
                    }
                }
            }
        }
        assertEquals(original, settings.settings.first())
    }

    private fun slowParts() = StubKvBehavior { method, path ->
        if (method == "GET" && path.endsWith(".part")) BehaviorAction.Throttle(8192, 20) else BehaviorAction.Passthrough
    }

    @Test
    fun backgroundTransferCanBeCancelledAndRetriedWithoutOpeningAPlayer() = connected {
        val selected = publish(13)
        val other = publish(14)
        server.setBehavior(slowParts())
        val previousRequests = server.requests().size
        val installed = downloads.state.value.installed
        downloads.add(owner, selected.id)
        withTimeout(60_000) {
            downloads.state.first { (it.items[selected.id]?.progress ?: 0f) in 0.01f..0.95f }
        }
        assertNull(repository.movie(selected.id))
        downloads.cancel(selected.id)
        assertTrue(downloads.state.value.items.isEmpty())
        assertNull(repository.movie(selected.id))

        downloads.add(owner, selected.id)
        withTimeout(120_000) { downloads.state.first { it.installed == installed + 1 } }
        assertTrue(downloads.state.value.items.isEmpty())
        val movie = repository.list().single()
        assertEquals(selected.id, movie.id)
        assertEquals(selected.series, movie.series)
        assertArrayEquals(selected.file.readBytes(), movie.file.readBytes())
        val cue = VideoSubtitles.read(requireNotNull(movie.source), requireNotNull(movie.translation)).single()
        assertEquals("近い", cue.text)
        assertEquals("Near", cue.translation)
        val reads = server.requests().drop(previousRequests).filter { it.method == "GET" }
        assertTrue(reads.any { it.path.endsWith("/videos/v1/index/${selected.id}/entry.json") })
        assertTrue(reads.none { it.path.contains(other.id) })
    }

    /** Fails when the app no longer fetches positions around a download or with its regular sync. */
    @Test
    fun placesFromAnotherDeviceComeWithADownloadAndWithTheRegularSync() = connected {
        val selected = publish(15)
        tablet(selected.id, 300_000)
        server.setBehavior(slowParts())
        downloads.add(owner, selected.id)
        withTimeout(60_000) { downloads.state.first { (it.items[selected.id]?.progress ?: 0f) in 0.01f..0.95f } }
        assertEquals("Known before the first byte", 300_000L, repository.savedProgress(selected.id, owner)?.positionMs)
        tablet(selected.id, 600_000)
        awaitPosition(selected.id, 600_000)
        tablet(selected.id, 900_000)
        container.httpSyncBookmarkScheduler.refreshNow()
        awaitPosition(selected.id, 900_000)
    }

    @Test
    fun workQueuedByVersion125IsTakenOver() = connected {
        val selected = publish(16)
        val installed = downloads.state.value.installed
        val manager = WorkManager.getInstance(app)
        val old = OneTimeWorkRequestBuilder<VideoDownloadWorker>()
            .addTag("video:${selected.id}").addTag("video-account:$owner").setInitialDelay(1, TimeUnit.HOURS).build()
        manager.enqueue(old).result.get()
        VideoDownloadHost.prepared = false
        VideoDownloadHost.resume(app, downloads)
        withTimeout(120_000) { downloads.state.first { it.installed == installed + 1 } }
        assertEquals(selected.id, repository.list().single().id)
        assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(old.id).get()?.state)
    }

    @Test
    fun onlyAWaitingDownloadIsContinuedAfterARestart() = connected {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val boot = Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(app.packageName)
        val receivers = app.packageManager.queryBroadcastReceivers(boot, 0).map { it.activityInfo.name }
        assertTrue(VideoDownloadRestart::class.java.name in receivers)
        val manager = WorkManager.getInstance(app)
        val jobs = app.getSystemService(JobScheduler::class.java)
        fun started() = jobs.allPendingJobs.any { it.service.className == VideoDownloadJob::class.java.name } ||
            manager.getWorkInfosForUniqueWork("video-downloads").get().any { !it.state.isFinished }
        val list = VideoDownloadHost.list(app)
        assertTrue(!list.exists() && !started())
        VideoDownloadRestart().onReceive(app, boot)
        assertTrue("There is nothing to download", !started())
        // As a stopped process left it. This one does not know about it.
        list.writeText("""[{"owner":"$owner","id":"${"a".repeat(64)}"}]""")
        try {
            VideoDownloadRestart().onReceive(app, boot)
            assertTrue(started())
        } finally {
            list.delete()
        }
    }
}
