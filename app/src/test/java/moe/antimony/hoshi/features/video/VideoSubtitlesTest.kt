package moe.antimony.hoshi.features.video

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoSubtitlesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sub(body: String, extension: String = "srt"): File =
        temp.newFile("${java.util.UUID.randomUUID()}.$extension").apply { writeText(body) }

    private fun invalid(problem: VideoProblem, block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertEquals(problem, (error as? VideoException)?.problem)
    }

    @Test fun acceptsRenamedSourceAndPartialTranslationsInEitherOrder() {
        val source = sub(
            "1\n00:00:01,000 --> 00:00:07,000\n長い\n\n" +
                "2\n00:00:01,000 --> 00:00:04,000\n短い\n\n" +
                "3\n00:00:09,000 --> 00:00:12,000\n次",
        )
        for (number in listOf(1, 2)) {
            val sidecar = sub("\uFEFF$number\r\n00:00:01,000 --> 00:00:07,000\r\nLong\r\n(Explanation)\r\n")
            val cues = VideoSubtitles.read(source, sidecar)
            assertEquals(listOf("短い", "長い", "次"), cues.map { it.text })
            assertEquals(listOf(null, "Long\n(Explanation)", null), cues.map { it.translation })
            val rendered = VideoSubtitles.export(cues, translated = true)
            assertEquals("2\n00:00:01,000 --> 00:00:07,000\nLong\n(Explanation)\n", rendered.decodeToString())
            assertEquals(cues, VideoSubtitles.read(source, sub(rendered.decodeToString())))
        }
    }

    @Test fun mergingPartialTranslationsRetainsPreviouslyImportedLinesAndReplacesOnlyMatches() {
        val timeA = "00:00:01,000 --> 00:00:02,000"
        val timeB = "00:00:03,000 --> 00:00:04,000"
        val source = sub("1\n$timeA\n猫\n\n2\n$timeB\n犬")
        val old = sub("1\n$timeA\nCat\n\n2\n$timeB\nPuppy")
        val selected = sub("2\n$timeB\nDog")
        val rendered = VideoSubtitles.mergeTranslation(source, old, selected)
        val cues = VideoSubtitles.read(source, sub(rendered.decodeToString()))
        assertEquals(listOf("Cat", "Dog"), cues.map { it.translation })
        assertTrue(old.readText().endsWith("Puppy"))
    }

    @Test fun notesFollowOriginalNumberingWhenAnEquivalentSourceIsReordered() {
        val early = "00:00:01,000 --> 00:00:03,000"
        val late = "00:00:02,000 --> 00:00:04,000"
        val source = sub("1\n$late\n犬\n\n2\n$early\n猫")
        val sorted = sub("1\n$early\n猫\n\n2\n$late\n犬")
        val old = sub("1\n$late\nDog")
        val incoming = sub("1\n$early\nCat")
        val merged = sub(VideoSubtitles.mergeTranslation(sorted, old, incoming, source).decodeToString())
        assertEquals(listOf("Cat", "Dog"), VideoSubtitles.read(source, merged).map { it.translation })
    }

    @Test fun keepsTwoIdenticalCuesDistinct() {
        val time = "00:00:00,012 --> 00:00:02,030"
        val source = sub("1\n$time\n誰\n\n2\n$time\n誰")
        val translation = sub("1\n$time\nWho?\n\n2\n$time\nWho is it?")
        val cues = VideoSubtitles.read(source, translation)
        assertEquals(listOf("Who?", "Who is it?"), cues.map { it.translation })
    }

    @Test fun rejectsMixedOrderMismatchesDuplicateNumbersAndBrokenBlocks() {
        val a = "00:00:01,000 --> 00:00:02,000"
        val b = "00:00:03,000 --> 00:00:04,000"
        val source = sub("1\n$b\n二\n\n2\n$a\n一")
        val bad = listOf(
            "1\n$a\nOne\n\n2\n$a\nOne",
            "1\n$a\nOne\n\n1\n$a\nOne",
            "1\n${a.replace("02,000", "02,001")}\nOne",
            "1\n$a\nOne\n2\n$b\nTwo",
            "1\n$a\n```\nOne",
            "3\n$a\nOne",
            "1\n$a\n ",
            "",
        )
        for (body in bad) invalid(VideoProblem.TRANSLATION) { VideoSubtitles.read(source, sub(body)) }
        val malformed = sub("1\n$a\nOne").apply { appendBytes(byteArrayOf(0xff.toByte())) }
        invalid(VideoProblem.TRANSLATION) { VideoSubtitles.read(source, malformed) }
    }

    @Test fun overlapsGapsAndSeekingDoNotResurrectShortLines() {
        val cues = VideoSubtitles.read(sub(
            "1\n00:01.000 --> 00:10.000\n長い\n2\n00:02.000 --> 00:03.000\n短い\n\n" +
                "3\n00:04.000 --> 00:10.000\n同時\n\n4\n00:20.000 --> 00:21.000\n次",
        ))
        assertEquals(4, cues.size)
        assertEquals(listOf(0, 1), VideoSubtitles.activeIndices(cues, 2500, true))
        assertEquals(listOf(0), VideoSubtitles.activeIndices(cues, 3000, true))
        assertEquals(listOf(0, 2), VideoSubtitles.activeIndices(cues, 15000, true))
        assertEquals(3, VideoSubtitles.activeIndex(cues, 20000, true))
        assertEquals(-1, VideoSubtitles.activeIndex(cues, 15000, false))
        assertEquals(-1, VideoSubtitles.activeIndex(cues, 999, true))
        assertEquals(1, VideoSubtitles.previousIndex(cues, 3500))
        assertEquals(1, VideoSubtitles.previousIndex(cues, 4000))
        assertEquals(3, VideoSubtitles.nextIndex(cues, 4000))
        assertEquals(-1, VideoSubtitles.nextIndex(cues, 23000))
    }

    @Test fun vttRubyKeepsUtf16OffsetsAndEscapedTextThroughBookSync() {
        val file = sub(
            "WEBVTT\n\n00:00.000 --> 00:01.001 align:center\n" +
                "   🌙<ruby>食べ物<rp>(</rp><rt>たべもの</rt><rp>)</rp></ruby> &amp; &lt;猫&gt; ",
            "vtt",
        )
        val cues = VideoSubtitles.read(file)
        assertEquals("🌙食べ物 & <猫>", cues.single().text)
        assertEquals(listOf(VideoReading(2, "食べ物", "たべもの")), cues.single().readings)
        val srt = sub(VideoSubtitles.export(cues, translated = false).decodeToString())
        assertEquals(cues, VideoSubtitles.read(srt))
    }

    @Test fun assRemovesDrawingCommandsAndKeepsCommasAndLiteralAngles() {
        val body = "[Events]\nFormat: Layer,Start,End,Text\n" +
            "Dialogue: 0,0:00:01.00,0:00:04.00,{\\i1}<テレビの声>\\N食べる,よ\n" +
            "Dialogue: 1,0:00:02.00,0:00:03.00,{\\p1}m 0 0"
        for (ext in listOf("ass", "SSA")) {
            val cues = VideoSubtitles.read(sub(body, ext))
            assertEquals(VideoCue(1000L, 4000L, "<テレビの声>\n食べる,よ"), cues.single())
            assertEquals(cues, VideoSubtitles.read(sub(VideoSubtitles.export(cues, false).decodeToString())))
        }
    }

    @Test fun readsUtf16AndShiftJisAndRejectsInvalidOrOversizeFiles() {
        val body = "1\r\n00:00:01,111 --> 00:00:02,222\r\n<i>言葉</i>"
        val file = sub("")
        for (encoding in listOf("UTF-16", "Shift_JIS")) {
            file.writeBytes(body.toByteArray(charset(encoding)))
            assertEquals(VideoCue(1111, 2222, "言葉"), VideoSubtitles.read(file).single())
        }
        invalid(VideoProblem.SOURCE) { VideoSubtitles.read(sub("00:61.0 --> 01:62.0\n不正")) }
        RandomAccessFile(file, "rw").use { it.setLength(VideoSubtitles.MAX_BYTES + 1L) }
        invalid(VideoProblem.SOURCE) { VideoSubtitles.read(file) }
    }

    @Test fun classifiesMovieAndSidecarWithoutMatchingArbitrarySubstrings() {
        assertTrue(VideoFormats.isVideo("映画.MKV"))
        assertTrue(VideoFormats.isSubtitle("台詞.SSA"))
        assertFalse(VideoFormats.isSubtitle("台詞.srt.bak"))
        for (separator in listOf(".", "_", " ", "-")) {
            assertTrue(VideoFormats.isTranslation("Episode${separator}TRANSLATED.srt"))
        }
        assertFalse(VideoFormats.isTranslation("untranslated.srt"))
        assertFalse(VideoFormats.isTranslation("episode.translated.mkv"))
    }

    @Test fun crossPlatformSampleIdUsesOffsetLabelsAndFlooredMiddleBlock() {
        val movie = temp.newFile("映画.webm")
        movie.writeBytes(ByteArray(3 * 1_048_576 + 31) { (it * 3 + it / 1003).toByte() })
        val expected = "2a28b20db7a56e7811077935b90d4eaa24b8de9488b94fdb3b171313eb8a9dc8"
        assertEquals(expected, VideoFormats.movieId(movie))
    }
}
