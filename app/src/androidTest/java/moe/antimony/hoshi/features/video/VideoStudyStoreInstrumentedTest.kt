package moe.antimony.hoshi.features.video

import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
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

    @Test fun aNewGoalCannotChangeYesterdayWhenOnlyEarlyHoursWereWatched() = verifyEarlyHoursGoal(3)

    @Test fun historicalGoalSurvivesATemporaryMidnightReset() = verifyEarlyHoursGoal(0)

    private fun verifyEarlyHoursGoal(hourAtEdit: Int) = runBlocking {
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
            store.goal(20, hourAtEdit)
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

    @Test fun changingGoalAfterFlyingWestUpdatesAnAlreadyRecordedTomorrow() = runBlocking {
        check(directory.mkdir())
        var time = java.time.ZonedDateTime.parse("2027-01-03T08:00:00+09:00[Asia/Tokyo]")
        val store = VideoStudyStore(isolated, clock = { time })
        try {
            store.goal(2, 3)
            var elapsed = 0L
            val study = VideoStudy(movie, store::enqueue, { store.revision }, clock = { elapsed },
                wallClock = { time.toInstant().toEpochMilli() + elapsed }, zone = { time.zone })
            study.sample(0, 120_000, 1f, true, false)
            repeat(60) {
                elapsed += 1_000
                study.sample(elapsed, 120_000, 1f, true, false)
            }
            study.finish()
            assertEquals(0, store.load(3).streak.current)
            time = time.plusHours(8).withZoneSameInstant(java.time.ZoneId.of("Pacific/Honolulu"))
            assertEquals(2, time.dayOfMonth)
            store.goal(1, 3)
            time = time.plusDays(1)
            val next = store.load(3)
            assertEquals(1, next.goal)
            assertEquals(next.goal, next.days.getValue(next.today).goal)
            assertEquals(1, next.streak.current)
        } finally {
            store.close()
            directory.deleteRecursively()
        }
    }

    @Test fun podcastJournalIsIndependentOfVideoGoalsHistoryAndBatchCards() = runBlocking {
        check(directory.mkdir())
        val video = VideoStudyStore(isolated)
        val podcast = VideoStudyStore(isolated, kind = MediaStudyKind.Podcast)
        try {
            video.goal(5)
            video.recording(false)
            podcast.goal(30)
            var elapsed = 0L
            val tracker = VideoStudy(MediaStudyItem("podcast", "Lesson"), podcast::enqueue, clock = { elapsed })
            tracker.sample(0, 2_000, 1f, true, false)
            elapsed += 500
            tracker.finish()
            val dashboard = podcast.load()
            assertEquals(30, dashboard.goal)
            assertEquals(500L, dashboard.totals.watchedMs)
            assertTrue(dashboard.recording)
            assertEquals(1, dashboard.episodes.size)
            assertEquals(0L, dashboard.includingBatchCards(mapOf(dashboard.today to 5)).totals.cards)
            assertEquals(5, video.load().goal)
            assertFalse(video.load().recording)
            assertEquals(0L, video.load().totals.watchedMs)
            video.clear()
            assertEquals(dashboard.episodes, podcast.load().episodes)
            val export = File(directory, "podcasts.jsonl")
            podcast.export(Uri.fromFile(export))
            val header = Json.parseToJsonElement(export.readLines().first()).jsonObject
            assertEquals("podcast", header.getValue("medium").jsonPrimitive.content)
        } finally {
            video.close()
            podcast.close()
            directory.deleteRecursively()
        }
    }

    @Test fun unreadableSessionKeepsOverviewAndDayResetWorking() = runBlocking {
        check(directory.mkdir())
        var time = java.time.ZonedDateTime.parse("2027-01-02T02:30:00Z")
        val store = VideoStudyStore(isolated, clock = { time })
        try {
            store.goal(3)
            SQLiteDatabase.openDatabase(File(directory, "video-study.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("INSERT INTO sessions(uid, data) VALUES('bad', '{')")
            }
            val before = store.load(3)
            assertTrue(before.historyUnavailable)
            assertEquals(time.toLocalDate().minusDays(1), before.today)
            time = time.withHour(3)
            val after = store.load(3)
            assertTrue(after.historyUnavailable)
            assertEquals(3, after.goal)
            assertEquals(time.toLocalDate(), after.today)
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
