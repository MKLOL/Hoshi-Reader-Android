package moe.antimony.hoshi.features.podcasts

import moe.antimony.hoshi.features.video.MediaStudyItem
import moe.antimony.hoshi.features.video.VideoHistoryExport
import moe.antimony.hoshi.features.video.VideoStudy
import moe.antimony.hoshi.features.video.VideoStudyBatch
import moe.antimony.hoshi.features.video.VideoStudyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class PodcastStudyTest {
    private val original = podcastMediaId("a".repeat(64), "b".repeat(64), original = true)
    private val lesson = podcastMediaId("a".repeat(64), "b".repeat(64))
    private val screen = Any()
    private val batches = mutableListOf<VideoStudyBatch>()
    private var now = 0L
    private val origin = Instant.parse("2027-01-02T02:59:59.250Z").toEpochMilli()
    private val study = PodcastStudy { item ->
        VideoStudy(item, { batches += it }, clock = { now }, wallClock = { origin + now }, zone = { ZoneOffset.UTC })
    }

    private fun podcastStudyId(id: String) = requireNotNull(parsePodcastMediaId(id)).studyId()

    private fun open(id: String = original) {
        study.open(id, MediaStudyItem(podcastStudyId(id), "Episode"))
        study.show(screen, id)
    }

    private fun tick(position: Long, playing: Boolean = true, buffering: Boolean = false, ended: Boolean = false) {
        study.sample(position, 33_000, 2f, playing, buffering, ended)
    }

    @Test fun onlyAdvancingPlaybackCountsEvenWhenTheScreenIsHidden() {
        open()
        tick(0, playing = false, buffering = true)
        now += 5_000
        tick(0)
        now += 500
        tick(1_000)
        now += 500
        tick(1_000) // position stalled despite the previous play request
        now += 500
        study.seek(original, 1_000)
        tick(30_000)
        now += 500
        tick(31_000, playing = false)
        now += 10_000
        study.input(original, "touch")
        now += 10_000
        tick(31_000, playing = false)
        study.hide(screen)
        study.input(original, "keyboard")
        now += 60_000
        tick(31_000)
        now += 500
        tick(32_000)
        now += 500
        tick(33_000, playing = false, ended = true)
        tick(33_000, playing = false, ended = true)
        study.close()
        val totals = batches.last().session.metrics
        assertEquals(2_000L, totals.watchedMs)
        assertEquals(20_000L, totals.pausedMs)
        assertEquals(22_000L, totals.focusedMs)
        assertEquals(1L, totals.inputs)
        assertEquals(1L, totals.seeks)
        assertEquals(1L, totals.completions)
    }

    @Test fun lookupAfterCompletionIgnoresThePauseCallbacksAtEnd() {
        open()
        tick(32_000)
        now += 500
        tick(33_000, playing = false, buffering = true, ended = true)
        val target = requireNotNull(study.target(original))
        now += 3_000
        target.record(VideoStudyEvent.wordTap)
        now += 50
        tick(33_000, playing = false, ended = true)
        now += 150
        target.record(VideoStudyEvent.lookupResult, value = 1.0)
        study.close()

        val sessions = batches.associate { it.session.id to it.session.metrics }.values
        assertEquals(2, sessions.size)
        assertEquals(1L, sessions.sumOf { it.completions })
        assertEquals(1L, sessions.sumOf { it.wordTaps })
        assertEquals(1L, sessions.sumOf { it.lookups })
        assertEquals(200L, sessions.sumOf { it.pausedMs })
    }

    @Test fun aFinishedTranscriptResumesOnlyWhenTheUserReopenedStudy() {
        open()
        tick(32_000)
        now += 500
        tick(33_000, playing = false, buffering = true, ended = true)
        val target = requireNotNull(study.target(original))
        study.hide(screen)
        study.show(screen, original)
        assertFalse(target.hasSession)
        target.record(VideoStudyEvent.translationOpen)
        now += 300
        study.hide(screen)
        now += 60_000
        study.show(screen, original)
        target.record(VideoStudyEvent.wordTap)
        now += 200
        study.close()
        val reopened = batches.last().session.metrics
        assertEquals(1L, reopened.wordTaps)
        assertEquals(500L, reopened.pausedMs)
        assertEquals(0L, reopened.completions)
    }

    @Test fun onlyBackwardTranscriptJumpsAreReplays() {
        open()
        tick(1_000)
        study.transcriptJump(original, 1_000, 15_000)
        study.seek(original, 1_000)
        tick(15_000)
        study.transcriptJump(original, 15_000, 3_000)
        study.seek(original, 15_000)
        tick(3_000)
        study.close()
        val jumps = batches.flatMap { it.actions }.filter { it.kind == VideoStudyEvent.subtitleJump }
        assertEquals(listOf("transcript", "transcriptReplay"), jumps.map { it.source })
        assertEquals(2L, batches.last().session.metrics.seeks)
        assertEquals(1L, batches.last().session.metrics.replays)
        assertEquals(1L, batches.sumOf { batch -> batch.hourly.values.sumOf { it.replays } })
    }

    @Test fun anIdleOrFailedPlayerDoesNotKeepAccumulatingStudyTime() {
        open()
        tick(0, playing = false)
        now += 1_000
        study.idle()
        now += 120_000
        tick(0)
        now += 500
        tick(1_000)
        study.hide(screen)
        now += 500
        tick(1_000, playing = false, buffering = true)
        study.close()
        val metrics = batches.last().session.metrics
        assertEquals(1_000L, metrics.pausedMs)
        assertEquals(500L, metrics.watchedMs)
    }

    @Test fun backgroundListeningKeepsTimingsWithoutRecordingTranscriptOrAccount() {
        open()
        study.transcript(original, listOf(
            PodcastTranscriptLine(0.0, 0.6, "非公開", "private"),
            PodcastTranscriptLine(0.6, 2.0, "秘密"),
        ))
        tick(0)
        study.hide(screen)
        now += 500
        tick(1_000)
        now += 500
        tick(1_900)
        study.close()
        val row = batches.last().session
        assertEquals(2L, row.metrics.cues)
        assertEquals(1_000L, row.metrics.watchedMs)
        val firstHour = LocalDate.parse("2027-01-02").toEpochDay() * 24 + 2
        assertEquals(listOf(firstHour, firstHour + 1), row.hours.map { it.key })
        assertEquals(listOf(750L, 250L), row.hours.map { it.watchedMs })
        val exported = VideoHistoryExport.session(row).toString() + batches.flatMap { it.actions }
        for (text in listOf("非公開", "private", "秘密", "a".repeat(64), "b".repeat(64))) {
            assertFalse(exported.contains(text))
        }
    }

    @Test fun switchingToLessonRetiresLookupsForTheOriginal() {
        open()
        tick(0, playing = false)
        val target = requireNotNull(study.target(original))
        target.record(VideoStudyEvent.wordTap)
        target.record(VideoStudyEvent.translationView)
        now += 100
        open(lesson)
        assertNull(study.target(original))
        assertNotEquals(podcastStudyId(original), study.currentId)
        tick(0)
        target.record(VideoStudyEvent.lookupResult, value = 1.0)
        now += 500
        tick(1_000)
        study.close()
        val episodes = batches.associate { it.session.movieId to it.session.metrics }
        assertEquals(2, episodes.size)
        assertEquals(1L, episodes.getValue(podcastStudyId(original)).wordTaps)
        assertEquals(1L, episodes.getValue(podcastStudyId(original)).translations)
        assertEquals(0L, episodes.values.sumOf { it.lookups })
        assertEquals(500L, episodes.getValue(podcastStudyId(lesson)).watchedMs)
    }
}
