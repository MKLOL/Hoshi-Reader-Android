package moe.antimony.hoshi.features.video

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import moe.antimony.hoshi.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringWriter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class VideoStudyTest {
    private class Player(
        start: String = "2026-07-02T09:00:00Z",
        var zone: ZoneId = ZoneId.of("UTC"),
    ) {
        private val origin = Instant.parse(start).toEpochMilli()
        var now = 0L
        var revision = 0L
        private var ids = 0
        val batches = mutableListOf<VideoStudyBatch>()
        val study = VideoStudy(
            VideoMovie("a", "A", File("private.mp4"), series = VideoSeries("Show", 1, 2)),
            write = { batches.add(it) },
            currentRevision = { revision },
            clock = { now },
            wallClock = { origin + now },
            zone = { zone },
            sessionId = { (++ids).toString() },
        )
        val last get() = batches.last().session
        val events get() = batches.flatMap { it.actions }
        fun sample(
            playing: Boolean = true, waiting: Boolean = false, position: Long = now,
            cues: List<VideoCue> = emptyList(), delay: Long = 0,
        ) = study.sample(position, 120_000, 2f, playing, waiting, cues, delay)

        fun dashboard(resetHour: Int = 0): VideoDashboard {
            val sessions = batches.associate { it.session.id to it.session }.values
            val days = mutableMapOf<LocalDate, VideoStudyDay>()
            for (batch in batches) for ((key, increment) in batch.hourly) {
                val date = LocalDate.ofEpochDay(Math.floorDiv(key, 24L))
                val day = days.getOrPut(date) { VideoStudyDay(VideoStudyMetrics(), 10) }
                val hours = day.byHour.toMutableMap()
                hours.getOrPut(Math.floorMod(key, 24L).toInt()) { VideoStudyMetrics() } += increment
                days[date] = day.copy(byHour = hours)
            }
            return VideoDashboard.build(LocalDate.parse("2026-07-03"), videoStudyDays(days, resetHour), 10,
                sessions.toList(), true, 0, false)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSlowPeriodicReadDoesNotDisableOrOverwriteTheGoalEdit() = runTest {
        var stored = 10
        var delayRead = false
        val resume = CompletableDeferred<Unit>()
        val state = MediaStatisticsState {
            val goal = stored
            if (delayRead) resume.await()
            VideoDashboard.build(LocalDate.parse("2027-01-03"), emptyMap(), goal, emptyList(), true, 0, false)
        }
        state.refresh(R.string.video_stats_load_error)
        delayRead = true
        launch { state.refresh(R.string.video_stats_load_error) }
        runCurrent()
        assertFalse(state.busy)
        assertEquals(10, state.data?.goal)
        launch { state.refresh(R.string.video_stats_save_error) { stored = 45 } }
        runCurrent()
        assertTrue(state.busy)
        resume.complete(Unit)
        runCurrent()
        assertFalse(state.busy)
        assertEquals(45, stored)
        assertEquals(45, state.data?.goal)
    }

    @Test fun videoTranscriptReplaysKeepTheirExistingClassification() {
        val p = Player()
        p.sample()
        p.study.record(VideoStudyEvent.subtitleJump, VideoCue(0, 500, "Line"), "transcript")
        p.study.finish()
        assertEquals(1L, p.last.metrics.replays)
    }

    @Test fun studyingTheFinalCaptionAfterCompletionDoesNotCountIdleTimeOrASecondFinish() {
        val p = Player()
        p.sample()
        p.now = 10_000
        p.study.complete()
        val first = p.last
        p.now += 120_000
        p.sample(playing = false)
        p.study.record(VideoStudyEvent.wordTap)
        p.study.record(VideoStudyEvent.frameSelection)
        p.now += 3_000
        p.study.finish()
        assertEquals(1L, first.metrics.completions)
        assertFalse(first.id == p.last.id)
        assertEquals(0L, p.last.metrics.completions)
        assertEquals(1L, p.last.metrics.wordTaps)
        assertEquals(1L, p.last.metrics.frames)
        assertEquals(3000L, p.last.metrics.pausedMs)
    }

    @Test fun foregroundPauseSeparatesElapsedFromFocusAndNewInputRenewsTheWindow() {
        val p = Player()
        p.sample()
        p.now = 500
        p.study.record(VideoStudyEvent.pauseRequest)
        p.sample(playing = false)
        p.now += 40_000
        p.study.record(VideoStudyEvent.wordTap)
        p.now += 1000
        p.study.record(VideoStudyEvent.lookupResult, value = 1.0)
        p.now += 19_000
        p.study.finish()
        val m = p.last.metrics
        assertEquals(500L, m.watchedMs)
        assertEquals(60_000L, m.pausedMs)
        assertEquals(60_500L, m.elapsedMs)
        assertEquals(30_500L, m.focusedMs)
        assertEquals(1L, m.pauses)
        assertEquals(1L, m.lookups)
        assertEquals(m, p.dashboard().totals)
    }

    @Test fun bufferingBackgroundAndSeekDistanceDoNotInflateWatchTime() {
        val p = Player()
        p.sample(waiting = true)
        assertTrue(p.batches.isEmpty())
        p.now += 10_000
        p.sample(position = 30_000)
        p.now += 250
        p.study.record(VideoStudyEvent.seek, value = 91.0)
        p.sample(position = 91_000, waiting = true)
        p.now += 10_000
        p.study.suspendTracking()
        p.study.suspendTracking()
        p.study.record(VideoStudyEvent.input)
        p.study.record(VideoStudyEvent.cardSent)
        p.now += 3600_000
        p.sample(position = 91_000)
        p.now += 750
        p.study.finish()
        assertEquals(1000L, p.last.metrics.elapsedMs)
        assertEquals(1L, p.last.metrics.seeks)
        assertEquals(0L, p.last.metrics.inputs)
        assertEquals(1L, p.last.metrics.cards)
        assertEquals(1, p.events.count { it.kind == VideoStudyEvent.suspend })
        assertEquals(1, p.events.count { it.kind == VideoStudyEvent.resume })
    }

    @Test fun legacyWatchCanMoveOnlyWhenItsRetainedSessionProvesTheHour() {
        val p = Player("2026-07-03T02:10:00Z")
        p.sample()
        p.now += 1000
        p.study.finish()
        val date = LocalDate.parse("2026-07-03")
        val legacy = VideoStudyMetrics(watchedMs = 2_000, focusedMs = 2_090, wordTaps = 2)
        val hour = VideoStudyMetrics(watchedMs = 300, focusedMs = 300)
        val input = mapOf(date to VideoStudyDay(legacy, 10, mapOf(2 to hour)))
        val shifted = videoStudyDays(input, 3, listOf(p.last))
        val cleared = recoverVideoHours(input, listOf(p.last))
        assertEquals(shifted, videoStudyDays(cleared, 3))
        assertEquals(cleared, recoverVideoHours(cleared, listOf(p.last)))
        assertEquals(videoStudyDays(input, 0), videoStudyDays(cleared, 0))
        assertEquals(300L, hour.watchedMs)
        assertEquals(1_000L, shifted.getValue(date.minusDays(1)).metrics.watchedMs)
        assertEquals(legacy.copy(watchedMs = 1_300, focusedMs = 1_390), shifted.getValue(date).metrics)
        assertEquals(legacy, videoStudyDays(input, 3).getValue(date).metrics)
        assertEquals(2_300L, videoStudyDays(input, 0, listOf(p.last)).getValue(date).metrics.watchedMs)
        assertEquals(2_000L, legacy.watchedMs)
    }

    @Test fun stalledTickAndClockChangesAreBounded() {
        val p = Player()
        p.sample()
        p.now += 60_000
        p.sample()
        p.study.finish()
        assertEquals(1000L, p.last.metrics.watchedMs)
        assertEquals(1000L, p.last.hours.sumOf { it.watchedMs })
    }

    @Test fun overlappingCuesCanBeCountedAgainButLingeringAndPausedCuesAreExcluded() {
        val p = Player()
        val tracks = listOf(VideoCue(10, 500, "first"), VideoCue(10, 500, "second"))
        p.sample(position = 200, cues = tracks, delay = 200)
        p.sample(position = 215, cues = tracks, delay = 200)
        p.sample(position = 230, cues = tracks, delay = 200)
        p.sample(playing = false, position = 230, cues = tracks, delay = 200)
        p.sample(position = 280, cues = tracks, delay = 200)
        p.sample(position = 700, cues = tracks, delay = 200)
        p.sample(position = 300, cues = tracks, delay = 200)
        p.study.resetCues()
        p.sample(position = 300, cues = tracks, delay = 200)
        p.study.finish()
        assertEquals(6L, p.last.metrics.cues)
        assertEquals(6, p.events.count { it.kind == VideoStudyEvent.cue })
    }

    @Test fun streakBoundaryReassignsTimeAndEventsWithoutChangingCalendarHoursOrTotals() {
        val p = Player("2026-07-03T02:59:59.750Z")
        p.sample()
        p.study.record(VideoStudyEvent.wordTap)
        p.now = 1_000
        p.study.record(VideoStudyEvent.translationView)
        p.study.finish()
        val days = p.dashboard(3).days
        val yesterday = days.getValue(LocalDate.parse("2026-07-02")).metrics
        val today = days.getValue(LocalDate.parse("2026-07-03")).metrics
        assertEquals(250L, yesterday.watchedMs)
        assertEquals(1L, yesterday.wordTaps)
        assertEquals(750L, today.watchedMs)
        assertEquals(1L, today.translations)
        assertEquals(listOf(2L, 3L), p.last.hours.map { it.key % 24 })
        assertEquals(1_000L, p.dashboard(0).days.values.single().metrics.watchedMs)
        assertEquals(p.dashboard(0).totals, p.dashboard(3).totals)
    }

    @Test fun splitsPlaybackAndPauseAtLocalMidnight() {
        val p = Player("2026-07-02T23:59:59.750Z")
        p.sample()
        p.now += 750
        p.sample(playing = false)
        p.now += 500
        p.study.finish()
        val days = p.dashboard().days
        assertEquals(250L, days[LocalDate.parse("2026-07-02")]!!.metrics.watchedMs)
        assertEquals(500L, days[LocalDate.parse("2026-07-03")]!!.metrics.watchedMs)
        assertEquals(500L, days[LocalDate.parse("2026-07-03")]!!.metrics.pausedMs)
        assertEquals(listOf(250L, 500L), p.last.hours.map { it.watchedMs })

        val paused = Player("2026-07-02T23:59:49Z")
        paused.sample(playing = false)
        paused.now += 40_000
        paused.study.finish()
        val later = paused.dashboard().days[LocalDate.parse("2026-07-03")]!!.metrics
        assertEquals(29_000L, later.pausedMs)
        assertEquals(4000L, later.focusedMs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anOpenDashboardWakesAtResetRatherThanTheNextPoll() = runTest {
        val origin = Instant.parse("2027-03-14T06:59:59.500Z")
        val zone = ZoneId.of("America/New_York")
        val ticks = mediaStatisticsTicks(3) {
            origin.plusMillis(testScheduler.currentTime).atZone(zone)
        }.take(2).toList()
        assertEquals(listOf(LocalDate.parse("2027-03-13") to zone, LocalDate.parse("2027-03-14") to zone), ticks)
        assertEquals(500L, testScheduler.currentTime)
    }

    @Test fun studyDayResetsAtTheLocalHourAcrossBothDaylightSavingChanges() {
        val zone = ZoneId.of("America/New_York")
        for ((date, hours) in listOf("2027-03-13" to 23L, "2027-11-06" to 25L)) {
            val day = LocalDate.parse(date)
            val start = mediaReset(day, 3, zone)
            val end = mediaReset(day.plusDays(1), 3, zone)
            assertEquals(hours * 3600L, end.epochSecond - start.epochSecond)
            assertEquals(3, end.atZone(zone).hour)
        }
    }

    @Test fun travelChangesTheTimelineImmediatelyWithoutMovingEarlierDailyTotals() {
        val p = Player("2026-07-02T23:15:00Z")
        p.sample()
        p.now += 500
        p.sample()
        p.zone = ZoneId.of("Asia/Tokyo")
        p.now += 500
        p.study.record(VideoStudyEvent.wordTap)
        p.study.finish()
        val dashboard = p.dashboard(3).copy(zone = p.zone, resetHour = 3)
        assertEquals(500L, dashboard.days.getValue(dashboard.today.minusDays(1)).metrics.watchedMs)
        assertEquals(500L, dashboard.days.getValue(dashboard.today).metrics.watchedMs)
        assertEquals(1L, dashboard.days.getValue(dashboard.today).metrics.wordTaps)
        val timeline = dashboard.timeline().getValue("A")
        assertEquals(1_000L, timeline[8 - 3]) // both instants are in the current Tokyo morning
        assertEquals(1_000L, timeline.sum())
    }

    @Test fun resetSplitsOnlyElapsedPlaybackAcrossTheBoundary() {
        val p = Player("2026-07-03T02:59:59.250Z")
        p.sample()
        p.now += 1_000
        p.sample()
        p.study.record(VideoStudyEvent.translationView)
        p.study.finish()
        val dashboard = p.dashboard(3).copy(zone = p.zone, resetHour = 3)
        assertEquals(750L, dashboard.days.getValue(dashboard.today.minusDays(1)).metrics.watchedMs)
        assertEquals(250L, dashboard.days.getValue(dashboard.today).metrics.watchedMs)
        assertEquals(1L, dashboard.days.getValue(dashboard.today).metrics.translations)
        assertEquals(250L, dashboard.timeline().getValue("A").sum())
        assertEquals(1_000L, dashboard.totals.watchedMs)
    }

    @Test fun repeatedFallHourExportsActualInstantsEvenAfterTravel() {
        val p = Player("2026-11-01T05:59:59.500Z", ZoneId.of("America/New_York"))
        p.sample()
        p.now += 1000
        p.study.finish()
        val row = VideoHistoryExport.session(p.last)["data"]!!.jsonObject
        val instants = row["hours"]!!.jsonArray.map { it.jsonObject["start"]!!.jsonPrimitive.long }
        assertEquals(2, instants.size)
        assertEquals(3600_000L, instants.last() - instants.first())
        assertEquals(1, p.last.hours.distinctBy { it.key }.size)
    }

    @Test fun firstFinishIncludesEarlierSessionsButExcludesRewatchAndDuplicateEndTicks() {
        val p = Player()
        p.sample(playing = false)
        p.now += 30_000
        p.study.finish()
        p.study.finish()
        p.sample()
        p.now += 1000
        p.study.complete()
        p.study.complete()
        p.sample(playing = false)
        p.sample()
        p.now += 400
        p.study.finish()
        val episode = p.dashboard().episodes.single()
        assertEquals(31_000L, episode.firstFinishMs)
        assertEquals(31_400L, episode.metrics.elapsedMs)
        assertEquals(1L, episode.metrics.completions)
        assertEquals(listOf("3", "2", "1"), episode.sessions.map { it.id })
        assertEquals(episode.metrics, p.dashboard().totals)
    }

    @Test fun clearingOrOptingOutNeverResurrectsOldSessionOrInteractionData() {
        val p = Player()
        p.sample()
        p.study.record(VideoStudyEvent.wordTap)
        p.now += 300
        p.revision++
        p.sample()
        p.study.record(VideoStudyEvent.translationView)
        p.study.finish()
        val current = p.batches.filter { it.revision == p.revision }
        assertFalse(current.any { it.session.id == "1" })
        assertFalse(current.flatMap { it.actions }.any { it.kind == VideoStudyEvent.wordTap })
        assertEquals(0L, p.last.metrics.wordTaps)
        assertEquals(1L, p.last.metrics.translations)
        assertEquals(1L, p.dashboard().totals.wordTaps)
    }

    @Test fun streakUsesHistoricalGoalsAndDailySummaryOutlivesHistory() {
        val today = LocalDate.parse("2026-07-03")
        val rows = (1L..420L).associate { n ->
            today.minusDays(n) to VideoStudyDay(VideoStudyMetrics(watchedMs = 60_000L), if (n == 5L) 2 else 1)
        }
        val dashboard = VideoDashboard.build(today, rows, 20, emptyList(), false, 0L, true)
        assertEquals(365, dashboard.days.size)
        assertEquals(420 * 60_000L, dashboard.totals.watchedMs)
        assertEquals(VideoStudyStreak(4, 415, 419), dashboard.streak)
        assertTrue(dashboard.episodes.isEmpty())
    }

    @Test fun successfulActivitiesCountOnceAndRawInputsStayOutOfExport() {
        val p = Player()
        val cue = VideoCue(200, 900, "先生", "teacher")
        p.sample()
        p.study.record(VideoStudyEvent.wordTap, cue, "先生")
        p.study.record(VideoStudyEvent.lookupResult, cue, "content://files", 0.0)
        p.study.record(VideoStudyEvent.lookupResult, cue, value = 1.0)
        p.study.record(VideoStudyEvent.translationRequest)
        p.study.record(VideoStudyEvent.translationResult, value = 1.0)
        p.study.record(VideoStudyEvent.translationView)
        p.study.record(VideoStudyEvent.translationSaved, value = 54.0)
        p.study.record(VideoStudyEvent.translationSaved, value = 2.5)
        p.study.record(VideoStudyEvent.cardAttempt)
        p.study.record(VideoStudyEvent.cardFailure)
        p.study.record(VideoStudyEvent.cardSent)
        p.study.record(VideoStudyEvent.subtitleJump, source = "keyboardPrevious")
        p.study.record(VideoStudyEvent.speed, value = Double.NaN)
        p.study.finish()
        val m = p.last.metrics
        assertEquals(1L, m.wordTaps)
        assertEquals(1L, m.lookups)
        assertEquals(1L, m.translationRequests)
        assertEquals(1L, m.translations)
        assertEquals(54L, m.linesSaved)
        assertEquals(1L, m.cards)
        assertEquals(1L, m.replays)
        assertNull(p.events.first { it.kind == VideoStudyEvent.speed }.value)
        val export = StringWriter()
        val raw = VideoHistoryExport.compressed(p.last.id, p.events)
        VideoHistoryExport.expand(raw, export)
        val data = export.toString().trim()
        assertTrue(raw.size < data.length)
        assertEquals(p.events.size, data.lines().size)
        assertTrue(data.lines().all { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content == "event" })
        for (text in listOf("先生", "teacher", "private.mp4", "content://files")) assertFalse(data.contains(text))
        assertEquals(p.last, Json.decodeFromString<VideoStudySession>(Json.encodeToString(p.last)))
    }

    @Test fun sustainedTapsFlushBoundedCheckpointsWithoutRecounting() {
        val p = Player()
        p.sample()
        repeat(1000) { p.study.record(VideoStudyEvent.wordTap) }
        p.study.finish()
        assertTrue(p.batches.all { it.actions.size <= 64 })
        assertEquals(1000L, p.last.metrics.wordTaps)
        assertEquals(1000L, p.dashboard().totals.wordTaps)
        assertEquals(0L, p.batches.first().session.metrics.wordTaps)
    }
}
