package moe.antimony.hoshi.features.video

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
        assertEquals("🍣\n本", caption.text)
        assertEquals(3, caption.readings.single().offset)
        assertEquals("Sushi\n\nBook", caption.translation)
        assertSame(second, captionFor(cues, listOf(1)))
        assertNull(captionFor(cues, emptyList()))
    }

    @Test fun steppingCountsDelayAndSkipsJustEnteredCue() {
        assertEquals(1820L, adjacentPosition(cues, 750, 250, true))
        assertEquals(770L, adjacentPosition(cues, 1820, 250, false))
        assertEquals(0L, adjacentPosition(cues, 200, -800, false))
        assertNull(adjacentPosition(cues, 2000, 0, true))
        assertEquals("1:00:05", videoTime(3605000))
    }
}
