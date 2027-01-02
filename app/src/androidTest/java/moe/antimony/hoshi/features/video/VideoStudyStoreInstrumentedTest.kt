package moe.antimony.hoshi.features.video

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Never read or clear the app's real history. Use an isolated directory per test. */
@RunWith(AndroidJUnit4::class)
class VideoStudyStoreInstrumentedTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(app.cacheDir, UUID.randomUUID().toString())
    private val isolated = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = directory
    }
    private val movie = VideoMovie("episode", "Lesson", File("lesson.mp4"), series = VideoSeries("Course", 1, 1))

    @Test fun persistenceOptOutAndClearAreIndependentOfDailyTotals() = runBlocking {
        check(directory.mkdir())
        var store = VideoStudyStore(isolated)
        try {
            var clock = 0L
            store.goal(1)
            val study = VideoStudy(movie, store::enqueue, { store.revision }, clock = { clock })
            study.sample(0, 4500, 1f, true, false)
            study.record(VideoStudyEvent.wordTap, VideoCue(0, 400, "private"))
            clock += 500
            study.sample(500, 4500, 1f, false, false)
            clock += 20_000
            study.suspendTracking()
            val recorded = store.load()
            assertEquals(20_500L, recorded.episodes.single().metrics.elapsedMs)
            assertEquals(15_500L, recorded.totals.focusedMs)
            assertEquals(1, recorded.episodes.single().sessions.size)
            assertTrue(recorded.bytes > 0)
            store.close()
            store = VideoStudyStore(isolated)
            val restored = store.load()
            assertEquals(recorded.episodes, restored.episodes)
            assertEquals(1, restored.goal)
            val export = File(directory, "export.jsonl")
            store.export(Uri.fromFile(export))
            val records = export.readLines().map { Json.parseToJsonElement(it).jsonObject }
            val types = records.map { it.getValue("type").jsonPrimitive.content }
            assertEquals("format", types.first())
            assertEquals(1, types.count { it == "session" })
            assertTrue(types.count { it == "event" } >= 4)
            assertFalse(export.readText().contains("private"))
            store.recording(false)
            val off = VideoStudy(movie, store::enqueue, { store.revision }, clock = { clock })
            off.sample(500, 4500, 1f, true, false)
            off.record(VideoStudyEvent.wordTap)
            clock += 500
            off.suspendTracking()
            val hidden = store.load()
            assertEquals(recorded.episodes, hidden.episodes)
            assertEquals(2L, hidden.totals.wordTaps)
            assertEquals(1000L, hidden.totals.watchedMs)
            store.clear()
            off.finish()
            val cleared = store.load()
            assertTrue(cleared.episodes.isEmpty())
            assertFalse(cleared.recording)
            assertEquals(hidden.totals, cleared.totals)
            assertEquals(1, cleared.goal)
            assertTrue(export.exists())
            store.recording(true)
            val following = VideoStudy(movie, store::enqueue, { store.revision }, clock = { clock })
            following.sample(1000, 4500, 1f, true, false)
            following.complete()
            val clean = store.load()
            assertEquals(0L, clean.episodes.single().metrics.wordTaps)
            assertEquals(2L, clean.totals.wordTaps)
        } finally {
            store.close()
            directory.deleteRecursively()
        }
    }

    @Test fun aNewGoalCannotChangeYesterdayWhenOnlyEarlyHoursWereWatched() = runBlocking {
        check(directory.mkdir())
        val time = java.time.ZonedDateTime.parse("2027-01-02T01:00:00Z")
        val store = VideoStudyStore(isolated, clock = { time.withHour(4) })
        try {
            var elapsed = 0L
            val study = VideoStudy(movie, store::enqueue, { store.revision }, clock = { elapsed },
                wallClock = { time.toInstant().toEpochMilli() + elapsed }, zone = { time.zone })
            study.sample(0, 1_000_000, 1f, true, false)
            repeat(600) {
                elapsed += 1000
                study.sample(elapsed, 1_000_000, 1f, true, false)
            }
            study.finish()
            val previous = time.toLocalDate().minusDays(1)
            val before = store.load(3)
            assertEquals(1, before.streak.current)
            assertEquals(10, before.days.getValue(previous).goal)
            store.goal(20, 3)
            val updated = store.load(3)
            assertEquals(20, updated.goal)
            assertEquals(10, updated.days.getValue(previous).goal)
            assertEquals(before.streak, updated.streak)
            store.clear()
            assertEquals(updated.days, store.load(3).days)
        } finally {
            store.close()
            directory.deleteRecursively()
        }
    }

    @Test fun retentionDropsOnlyEventBlocksAndClearRejectsLateWriters() = runBlocking {
        check(directory.mkdir())
        val store = VideoStudyStore(isolated, eventLimit = 1000)
        try {
            var clock = 0L
            val study = VideoStudy(movie, store::enqueue, { store.revision }, clock = { clock })
            study.sample(0, 60_000, 1f, true, false)
            repeat(512) {
                clock += 100
                study.record(VideoStudyEvent.wordTap)
            }
            val before = store.load()
            assertTrue(before.incomplete)
            assertEquals(512L, before.episodes.single().metrics.wordTaps)
            study.record(VideoStudyEvent.wordTap)
            store.clear()
            study.finish()
            val after = store.load()
            assertTrue(after.episodes.isEmpty())
            assertEquals(513L, after.totals.wordTaps)
            assertFalse(after.incomplete)
        } finally {
            store.close()
            directory.deleteRecursively()
        }
    }
}
