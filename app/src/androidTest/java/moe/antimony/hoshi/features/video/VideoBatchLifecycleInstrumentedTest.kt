package moe.antimony.hoshi.features.video

import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@SdkSuppress(minSdkVersion = 29)
class VideoBatchLifecycleInstrumentedTest {
    @Test fun rotationKeepsRunningAndTheProgressDialogAloneKeepsTheScreenOn() = exercise(recreate = true)
    @Test fun goingIntoTheBackgroundStopsAfterTheCurrentCard() = exercise(recreate = false)

    private fun exercise(recreate: Boolean) = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = app.cacheDir.resolve("batch-test-" + UUID.randomUUID())
        val owner = SupervisorJob()
        val queue = VideoSavedStudy(folder, CoroutineScope(owner + Dispatchers.IO))
        val paused = AtomicInteger()
        val attempts = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val words = (1..3).map { id ->
            val line = SavedSubtitle("movie-$id", "Lesson", VideoCue(200, 1400, "駅です"), 0, 2000, 0, 1, "ja")
            VideoMark(line, SavedWord("駅", "えき", "駅", 0, "station"))
        }
        fun View.awake(): Boolean = keepScreenOn || this is ViewGroup && (0 until childCount).any { getChildAt(it).awake() }
        try {
            withTimeout(5000) { queue.state.filterNotNull().first() }
            words.forEach {
                assertTrue(queue.add(it, """{"expression":"駅","reading":"えき","matched":"駅"}"""))
            }
            ActivityScenario.launch(ComponentActivity::class.java).use { host ->
                fun showPanel() = host.onActivity { activity ->
                    activity.setContent {
                        val batch by queue.batch.collectAsStateWithLifecycle()
                        MaterialTheme { VideoBatchProgress(queue, batch) { paused.incrementAndGet() } }
                    }
                }
                suspend fun awaitScreenOn(expected: Boolean) = withTimeout(5000) {
                    var active = !expected
                    while (active != expected) {
                        delay(30)
                        host.onActivity { activity ->
                            active = WindowInspector.getGlobalWindowViews().any { root ->
                                root !== activity.window.decorView && root.awake()
                            }
                        }
                    }
                }
                showPanel()
                awaitScreenOn(false)
                queue.send(words, 3) { _, _ ->
                    attempts.incrementAndGet()
                    entered.complete(Unit)
                    release.await()
                    VideoCardResult.Accepted(true)
                }
                withTimeout(5000) { entered.await() }
                awaitScreenOn(true)
                if (recreate) {
                    host.recreate()
                    showPanel()
                    awaitScreenOn(true)
                } else {
                    host.moveToState(Lifecycle.State.CREATED)
                }
                assertTrue(paused.get() > 0)
                assertEquals(!recreate, queue.batch.value?.stopping)
                release.complete(Unit)
                val result = withTimeout(5000) { queue.batch.filterNotNull().first { it.finished } }
                assertEquals(if (recreate) 3 else 1, attempts.get())
                assertEquals(3 - attempts.get(), result.remaining)
                host.moveToState(Lifecycle.State.RESUMED)
                awaitScreenOn(false)
            }
        } finally {
            release.complete(Unit)
            owner.cancelAndJoin()
            folder.deleteRecursively()
        }
    }
}
