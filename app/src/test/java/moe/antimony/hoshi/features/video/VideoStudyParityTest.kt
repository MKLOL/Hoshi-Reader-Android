package moe.antimony.hoshi.features.video

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoStudyParityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun snapshotIsBoundedAndReplaysWithTheOriginalDelay() {
        val lines = List(100) { VideoCue(it * 1000L, it * 1000L + 850L, "Line $it") }
        assertNull(VideoRecent.snapshot(lines, emptyList(), 199, 200))
        val page = requireNotNull(VideoRecent.snapshot(lines, listOf(lines[75]), 75_300, 200))
        assertEquals(lines.subList(40, 76), page.recent)
        assertSame(lines[75], page.selected(page.origin))
        assertEquals(40_200L, page.time(page.selected(0)))
        assertEquals(75_300L, page.position)
    }

    @Test fun aGapKeepsSimultaneousLinesAndTheLastSignNotAnExpiredShortCue() {
        val cues = listOf(VideoCue(50, 500, "sign"), VideoCue(150, 500, "speaker"), VideoCue(200, 220, "short"))
        val page = requireNotNull(VideoRecent.snapshot(cues, emptyList(), 550, 0))
        assertEquals(cues.take(2), page.opened)
        assertEquals(cues[2], page.selected(page.origin - 1))
        assertEquals(0L, requireNotNull(VideoRecent.snapshot(cues, cues, 10, -250)).time(cues.first()))
    }

    @Test fun capOnlyTheOverlayNeverTheTranscript() {
        val cues = List(100) { VideoCue(it.toLong(), 1000, "Line $it") }
        for (time in listOf(500L, 1001L)) {
            assertEquals((92..99).toList(), VideoSubtitles.activeIndices(cues, time, true, VideoSubtitles.DISPLAY_LIMIT))
            assertEquals(100, VideoSubtitles.activeIndices(cues, time, true).size)
            assertTrue(VideoSubtitles.activeIndices(cues, time, true, 0).isEmpty())
        }
    }

    @Test fun modestAutoFitNeverShrinksLongOrAlreadySmallCaptions() {
        assertEquals(28f, videoCaptionSize(28f, 200, 250), .001f)
        assertEquals(25.2f, videoCaptionSize(28f, 300, 272), .001f)
        assertEquals(28f, videoCaptionSize(28f, 500, 272), .001f)
        assertEquals(18f, videoCaptionSize(18f, 300, 272), .001f)
    }

    @Test fun frameSelectionAcceptsReverseDragsAndClipsAtThePictureEdge() {
        assertNull(frameSelection(Offset.Zero, Offset(1f, 30f), 100, 40))
        assertEquals(Rect(.1f, 0f, 1f, .5f), frameSelection(Offset(120f, 20f), Offset(10f, -2f), 100, 40))
    }

    @Test fun shortAudioCannotBeMistakenForTheFullSentence() {
        val range = VideoMiningRange(1000, 4000)
        assertTrue(coversVideoSentence(2510, range, 2500))
        assertTrue(coversVideoSentence(2450, range, 2500))
        assertFalse(coversVideoSentence(2000, range, 2500))
        assertFalse(coversVideoSentence(1, range, 2500))
    }

    @Test fun importedArchiveSearchAndFullExportKeepOverlapsAndDoNotExposePaths() = runBlocking {
        val track = "1\n00:00:01,000 --> 00:00:03,000\n駅\n\n2\n00:00:01,000 --> 00:00:03,000\n列車\n"
        val source = temp.newFile("source.srt").apply { writeText(track) }
        val notes = temp.newFile("translated.srt").apply { writeText(track.replace("駅", "Station").replace("列車", "train")) }
        val movie = VideoMovie("movie", "Chapter one", File("private-drive/secret.mp4"), source, notes)
        suspend fun dump(): List<VideoTranslationRow> {
            val data = ByteArrayOutputStream()
            exportVideoTranslations(listOf(movie), data)
            val text = data.toString("UTF-8")
            assertFalse(text.contains("private-drive"))
            return Json.decodeFromString(text)
        }
        val rows = dump()
        assertEquals(2, rows.size)
        assertEquals(1, rows.count { it.matches("列") })
        assertEquals(1, rows.count { it.matches("TRAIN") })
        assertEquals(2, rows.count { it.matches("chapter") })
        assertNotEquals(rows[0].cueID, rows[1].cueID)
        source.writeText("\uFEFF" + track.replace("\n", "\r\n"))
        assertEquals(rows, dump())
    }
}
