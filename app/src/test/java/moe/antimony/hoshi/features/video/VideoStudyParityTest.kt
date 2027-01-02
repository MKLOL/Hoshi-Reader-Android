package moe.antimony.hoshi.features.video

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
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

    @Test fun recentSidebarKeepsThePreferredFractionWhenTheWindowNarrows() {
        val wide = RecentSubtitleWidth(1024f, .55f)
        assertEquals(550f, wide.base, .001f)
        assertEquals(140f, wide.adjusted(-900f), .001f)
        assertEquals(680f, wide.adjusted(900f), .001f)
        val fraction = wide.adjusted(50f) / wide.available
        val context = MemoryPreferences()
        VideoPreferences(context, "episode1").saveRecentWidth(fraction)
        val next = VideoPreferences(context, "episode2")
        assertEquals(176f, RecentSubtitleWidth(520f, next.recentWidth).base, .001f)
        assertEquals(600f, RecentSubtitleWidth(1024f, next.recentWidth).base, .001f)
        next.saveRecentWidth(0f)
        assertEquals(300f, RecentSubtitleWidth(1000f, VideoPreferences(context, "episode1").recentWidth).base, .001f)
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, -1f, 0f, 1f)) {
            assertEquals(300f, RecentSubtitleWidth(1000f, value).base, .001f)
        }
    }

    @Test fun translationAvoidsTheFingerOnPhonesAndTablets() {
        for (w in listOf(320, 385, 760, 1280)) for (h in listOf(290, 360, 800, 1024)) {
            val area = IntSize(w, h)
            val card = IntSize(w * 95 / 100, h * 93 / 100)
            val plain = recentPanelBounds(area, card, null, 8, 240)
            assertEquals(card, plain.size)
            for (x in listOf(0, w / 2, w - 48)) for (y in listOf(0, h / 2, h - 48)) {
                val button = IntRect(x, y, x + 48, y + 48)
                val actual = recentPanelBounds(area, card, button, 8, 240)
                assertFalse(actual.overlaps(button.inflate(8)))
                assertTrue(actual.left >= 0 && actual.top >= 0 && actual.right <= w && actual.bottom <= h)
                assertTrue(actual.width in 1..card.width && actual.height in 1..card.height)
            }
        }
    }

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

    @Test fun aThinSelectionGrowsToWhatTextRecognitionAccepts() {
        assertEquals(IntRect(100, 494, 900, 526), recognizedPixels(Rect(.1f, .5f, .9f, .52f), 1000, 1000))
        assertEquals("grows inwards at an edge", IntRect(0, 968, 32, 1000), recognizedPixels(Rect(0f, .99f, .01f, 1f), 1000, 1000))
        assertEquals("a large selection stays as drawn", IntRect(100, 200, 500, 800), recognizedPixels(Rect(.1f, .2f, .5f, .8f), 1000, 1000))
        assertEquals("a picture that small is used whole", IntRect(0, 0, 32, 20), recognizedPixels(Rect(.4f, .4f, .5f, .5f), 40, 20).let { it.copy(left = 0, right = it.width) })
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
