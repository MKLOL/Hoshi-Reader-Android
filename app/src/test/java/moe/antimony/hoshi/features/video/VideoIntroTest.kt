package moe.antimony.hoshi.features.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoIntroTest {
    private fun pair(open: String = "♪～", close: String = "～♪") = listOf(
        VideoCue(30_000, 32_000, open), VideoCue(119_000, 120_000, close),
        VideoCue(120_000, 122_000, "ええ。"), VideoCue(1_100_000, 1_102_000, "またね"),
    )

    @Test fun importedSrtPreservesTheMusicMarkersThroughTheSharedDecoder() {
        val srt = kotlin.io.path.createTempFile(suffix = ".srt").toFile()
        try {
            srt.writeBytes(VideoSubtitles.export(pair(), translated = false))
            val parsed = VideoSubtitles.read(srt)
            assertEquals(VideoIntro(30_000, 120_000, 120_000), VideoIntro.detect(parsed))
        } finally { srt.delete() }
    }

    @Test fun matchesBroadcastMarkersAndUsesTheAdjustedClockExactlyOnce() {
        for (note in listOf("♪", "♫", "♬", "♩", "🎵", "🎶", "♪️")) for (wave in listOf("〜", "～", "~", "～～")) {
            val intro = checkNotNull(VideoIntro.detect(pair(" $note $wave ", "$wave　$note")))
            for (delay in listOf(-31_000L, 0L, 500L)) {
                val end = 120_000L + delay
                assertNull(intro.target(29_999 + delay, delay, 1_200_000L))
                assertEquals(end, intro.target(maxOf(30_000L + delay, 0L), delay, 1_200_000L))
                assertEquals(end, intro.target(end - 1, delay, 1_200_000L))
                assertNull(intro.target(end, delay, 1_200_000L))
            }
            assertNull(intro.target(0, -33_000, 1_200_000))
            assertNull(intro.target(30_000, 0, 179_999))
            assertNull(intro.target(35_000, 0, 0))
            assertNull(intro.target(490_000, 460_000, 1_200_000))
        }
    }

    @Test fun neverSkipDialogueOverlappingEitherMarkerOrCreditsOrLyrics() {
        val list = pair()
        for (unsafe in listOf(
            list.take(2), list.drop(1), pair("♪～物音"), pair(close = "♪～"), pair("♪"),
            listOf(VideoCue(0, 31_000, "こんにちは")) + list,
            list.take(1) + VideoCue(60_000, 65_000, "こんにちは") + list.drop(1),
            list.take(2) + VideoCue(119_000, 120_000, "こんにちは") + list.drop(2),
            list.take(3), list.take(2) + VideoCue(800_000, 900_000, "♪"),
            list.take(1) + list[1].copy(startMs = 45_000, endMs = 52_000) + list.drop(2),
        )) assertNull(VideoIntro.detect(unsafe))
    }

    @Test fun lateFramesDoNotReofferASkipButASeekOrNewSubtitleTimingCan() {
        val intro = checkNotNull(VideoIntro.detect(pair()))
        val skipped = VideoIntro.Offer(7, 120_000)
        assertNull(intro.offer(119_900, 0, 1_200_000, 7, skipped))
        assertEquals(VideoIntro.Offer(8, 120_000), intro.offer(45_000, 0, 1_200_000, 8, skipped))
        assertEquals(VideoIntro.Offer(7, 121_000), intro.offer(120_000, 1000, 1_200_000, 7, skipped))
    }

    @Test fun mismatchedMovieCannotOfferAnIntro() {
        val track = pair().take(2) + VideoCue(2_000_000, 2_002_000, "ええ")
        assertNull(checkNotNull(VideoIntro.detect(track)).target(40_000, 0, 1_200_000))
    }
}
