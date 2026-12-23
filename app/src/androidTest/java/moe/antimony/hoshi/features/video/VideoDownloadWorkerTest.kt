package moe.antimony.hoshi.features.video

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Opt in with -e disposableVideoGate true only on a newly created, empty test AVD. */
@RunWith(AndroidJUnit4::class)
class VideoDownloadWorkerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun backgroundTransferCanBeCancelledAndRetriedWithoutOpeningAPlayer() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableVideoGate") == "true")
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val app = ApplicationProvider.getApplicationContext<HoshiApplication>()
        val settings = app.appContainer.httpSyncSettingsRepository
        val original = settings.settings.first()
        assumeTrue(original.bearerToken.isBlank() && original.lastSyncedAt == null)
        val repository = app.appContainer.videoProgress.repository
        assumeTrue(repository.list().isEmpty())
        val manager = WorkManager.getInstance(app)
        StubKvServer().use { server ->
            server.start()
            val client = HttpSyncKvClient(server.baseUrl, server.token)
            val owner = client.cacheIdentity
            val store = VideoBookSyncStore(client, temporary.newFolder())
            // Only the production transfer and verifier read these bytes. There is no live player.
            val source = temporary.newFile("jp.srt").apply { writeText("1\n00:00:00,000 --> 00:00:02,000\n近い\n") }
            val english = temporary.newFile("en.srt").apply { writeText("1\n00:00:00,000 --> 00:00:02,000\nNear\n") }
            suspend fun publish(number: Int): VideoMovie {
                val video = temporary.newFile("$number.mp4").apply { writeBytes(Random.nextBytes(1024 * 1024)) }
                val item = VideoMovie(VideoFormats.movieId(video), "Clip $number", video, source, english,
                    series = VideoSeries("Test show", 1, number))
                store.upload(item) {}
                return item
            }
            val selected = publish(13)
            val other = publish(14)
            val key = videoDownloadKey(owner, selected.id)
            server.setBehavior(StubKvBehavior { method, path ->
                if (method == "GET" && path.endsWith(".part")) BehaviorAction.Throttle(8192, 20)
                else BehaviorAction.Passthrough
            })
            val previousRequests = server.requests().size
            try {
                settings.update {
                    check(it == original)
                    it.copy(baseUrl = server.baseUrl, bearerToken = server.token)
                }
                manager.enqueueVideo(owner, selected.id)
                val running = withTimeout(60_000) {
                    manager.videoTransfers(owner).first { jobs ->
                        jobs.any { job ->
                            val fraction = job.videoTransfer()?.second?.progress ?: 0f
                            fraction > 0f && fraction < 0.95f
                        }
                    }.single()
                }
                assertEquals(selected.id, running.videoTransfer()?.first)
                assertNull(repository.movie(selected.id))
                manager.cancelUniqueWork(key).result.get(10, TimeUnit.SECONDS)
                assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(running.id).get(10, TimeUnit.SECONDS)?.state)
                assertNull(repository.movie(selected.id))

                manager.enqueueVideo(owner, selected.id)
                val completed = withTimeout(60_000) {
                    manager.videoTransfers(owner).first { jobs ->
                        jobs.any { it.id != running.id && it.state.isFinished }
                    }.single { it.id != running.id }
                }
                assertEquals(WorkInfo.State.SUCCEEDED, completed.state)
                assertNull(completed.videoTransfer())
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
            } finally {
                try {
                    manager.cancelUniqueWork(key).result.get(10, TimeUnit.SECONDS)
                    repository.remove(selected.id)
                } finally {
                    settings.update { if (it.baseUrl == server.baseUrl && it.bearerToken == server.token) original else it }
                }
            }
            assertEquals(original, settings.settings.first())
        }
    }
}
