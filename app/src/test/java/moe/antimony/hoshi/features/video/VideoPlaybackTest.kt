package moe.antimony.hoshi.features.video

import moe.antimony.hoshi.features.reader.sentence.RubyAnnotation
import org.junit.Assert.*
import org.junit.Test

class VideoPlaybackTest {
    @Test fun mixedPickerOrderKeepsExplicitTranslationAndUnrelatedJapaneseBasename() {
        val selected = videoSelection(listOf("1.translated.srt", "episode.MKV", "alternate.ja.srt")) { it }
        assertEquals("episode.MKV", selected.movie)
        assertEquals("alternate.ja.srt", selected.source)
        assertEquals("1.translated.srt", selected.translation)
        assertFalse(selected.ambiguous)
    }

    @Test fun ambiguousSrtsPromptAndAssIsAlwaysSource() {
        assertTrue(videoSelection(listOf("a.srt", "b.srt", "c.webm")) { it }.ambiguous)
        val selected = videoSelection(listOf("e.srt", "j.ass", "v.mov")) { it }
        assertFalse(selected.ambiguous)
        assertEquals("e.srt", selected.translation)
        assertEquals("j.ass", selected.source)
        assertNull(videoSelection(listOf("film.mp4")) { it }.source)
    }

    @Test fun invalidGroupsNeverFallThroughToMovieOnly() {
        listOf(listOf("x.mp4", "z.avi"), listOf("x.mp4", "x.translated.srt"),
            listOf("a.ass", "b.ass", "v.mp4"), listOf("v.mkv", "photo.png"), emptyList()
        ).forEach { files ->
            assertThrows(VideoException::class.java) { videoSelection(files) { it } }
        }
    }

    private val first = VideoCue(500, 2000, "🍣", "Sushi")
    private val second = VideoCue(1550, 2800, "本", "Book", listOf(VideoReading(0, "本", "ほん")))
    private val cues = listOf(first, second)
    @Test fun overlappingCaptionsKeepBothReadingsAndNotes() {
        val caption = requireNotNull(captionFor(cues, listOf(0, 1)))
        val sentence = requireNotNull(captionSentence(caption.lines) { emptyList() })
        assertEquals("🍣\n本", sentence.text)
        assertEquals(listOf(RubyAnnotation(3, 1, "ほん")), sentence.ruby)
        assertEquals(listOf(first, second), caption.translations)
        val partial = requireNotNull(captionFor(listOf(first.copy(translation = null), second), listOf(0, 1)))
        assertEquals(listOf(second), partial.translations)
        assertEquals(listOf(second), captionFor(cues, listOf(1))?.lines)
        assertNull(captionFor(cues, emptyList()))
    }

    @Test fun completedVideosReopenAtTheBeginning() {
        assertEquals(0L, videoResumePosition(49000, 50000))
        assertEquals(48999L, videoResumePosition(48999, 50000))
        assertEquals(1300L, videoResumePosition(1300, 0))
    }

    @Test fun signedDelayUsesMillisecondsAndLimitsExtremeValues() {
        assertEquals(-1575L, subtitleOffsetMs("-1.575"))
        assertEquals(2300L, subtitleOffsetMs("+2,3"))
        assertEquals(600000L, subtitleOffsetMs("601"))
        assertNull(subtitleOffsetMs("-"))
        assertNull(subtitleOffsetMs("NaN"))
    }

    @Test fun pausedStepsVisitEveryCueInBothDirectionsAtEitherDelay() {
        val lines = listOf(
            VideoCue(1000, 1240, "一"),
            VideoCue(1250, 1800, "二"),
            VideoCue(2000, 2400, "三"),
        )
        for (delay in listOf(250L, -250L)) {
            var position = 600L + delay
            for ((forward, start) in listOf(true to 1000L, true to 1250L, false to 1000L, true to 1250L, true to 2000L)) {
                val target = requireNotNull(adjacentPosition(lines, position, delay, forward))
                assertEquals(start + delay, target)
                position = target
            }
            assertEquals(1250L + delay, adjacentPosition(lines, 1160L + delay, delay, true))
        }
    }

    @Test fun nextAndPreviousStayInsideShortCuesAndGroupSimultaneousStarts() {
        val lines = listOf(
            VideoCue(1000, 1010, "一"),
            VideoCue(1000, 1010, "同時"),
            VideoCue(1010, 1020, "二"),
        )
        assertEquals(1000L, adjacentPosition(lines, 999, 0, true))
        assertEquals(1010L, adjacentPosition(lines, 1000, 0, true))
        assertEquals(1000L, adjacentPosition(lines, 1010, 0, false))
        assertEquals(1010L, adjacentPosition(lines, 1020, 0, false))
        assertNull(adjacentPosition(lines, 1000, 0, false))
        assertNull(adjacentPosition(lines, 1010, 0, true))
    }

    @Test fun aPausedDecoderReportingThePreviousFrameCannotRepeatTheSameStep() {
        val lines = listOf(VideoCue(1000, 1250, "一"), VideoCue(1250, 1500, "二"), VideoCue(1500, 1750, "三"))
        val forward = subtitleCursor(position = 1000, target = 1250, playing = false)
        val backward = subtitleCursor(position = 1500, target = 1250, playing = false)
        assertEquals(1500L, adjacentPosition(lines, forward, 0, true))
        assertEquals(1000L, adjacentPosition(lines, backward, 0, false))
        assertEquals(1250L, subtitleCursor(position = 1246, target = 1250, playing = true))
        assertEquals(1501L, subtitleCursor(position = 1501, target = 1250, playing = true))
        assertEquals(5000L, subtitleCursor(position = 5000, target = 1250, playing = false))
    }

    @Test fun pausedCaptionsAndRecentLinesAgreeWithTheNextStepAcrossDecoderDrift() {
        val lines = listOf(VideoCue(1000, 1250, "一"), VideoCue(1250, 1500, "二"), VideoCue(1500, 1750, "三"))
        for (delay in listOf(-350L, 0L, 250L)) {
            val target = lines[1].playbackStart(delay)
            for (reported in listOf(1000L, 1246L, 1250L, 1500L)) {
                val cursor = subtitleCursor(reported + delay, target, playing = false)
                val indices = VideoSubtitles.activeIndices(lines, cursor - delay, keepLast = false)
                val frame = requireNotNull(captionFor(lines, indices))
                assertEquals(listOf(lines[1]), frame.lines)
                val page = requireNotNull(VideoRecent.snapshot(lines, frame.lines, cursor, delay))
                assertEquals(lines.take(2), page.recent)
                assertEquals(lines[1], page.selected(page.origin))
                assertEquals(1500L + delay, adjacentPosition(lines, cursor, delay, true))
                assertEquals(1000L + delay, adjacentPosition(lines, cursor, delay, false))
            }
            val resumed = subtitleCursor(1501L + delay, target, playing = true)
            assertEquals(listOf(2), VideoSubtitles.activeIndices(lines, resumed - delay, keepLast = false))
        }
    }

    @Test fun steppingCountsDelayAndSkipsJustEnteredCue() {
        assertEquals(1800L, adjacentPosition(cues, 750, 250, true))
        assertEquals(750L, adjacentPosition(cues, 1820, 250, false))
        assertEquals(0L, adjacentPosition(cues, 750, -800, false))
        assertNull(adjacentPosition(cues, 2000, 0, true))
        assertEquals("1:00:05", videoTime(3605000))
    }
}
