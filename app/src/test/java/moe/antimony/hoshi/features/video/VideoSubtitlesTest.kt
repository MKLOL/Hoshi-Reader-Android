package moe.antimony.hoshi.features.video

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    private fun line(number: Int, second: Int, body: String, seconds: Int = 1) =
        "$number\n00:00:%02d,000 --> 00:00:%02d,000\n$body\n".format(second, second + seconds)

    private fun notes(source: File, vararg blocks: String, imported: Boolean = false) =
        VideoSubtitles.read(source, sub(blocks.joinToString("\n")), imported).associate { it.text to it.translation }

    @Test fun positioningTagsAndDirectionMarksAreNotShown() {
        val cues = VideoSubtitles.read(sub(
            """
            1
            00:00:01,000 --> 00:00:02,000
            {\an8}上の字幕

            2
            00:00:03,000 --> 00:00:04,000
            &lrm;（男）はい&rlm;
            {\an8\pos(10,20)}<i>斜体</i>です{\r}

            3
            00:00:05,000 --> 00:00:06,000
            {\an8}彼は<ruby>食べ物<rt>たべもの</rt></ruby>と

            4
            00:00:07,000 --> 00:00:08,000
            {笑} &amp;lrm; {\an8
            """.trimIndent(),
        ))
        assertEquals(listOf("上の字幕", "（男）はい\n斜体です", "彼は食べ物と", "{笑} &lrm; {\\an8"), cues.map { it.text })
        assertEquals(listOf(VideoReading(2, "食べ物", "たべもの")), cues[2].readings)
        invalid(VideoProblem.SOURCE) { VideoSubtitles.read(sub(line(1, 1, "{\\an8}"))) }
    }

    // Releases up to 1.2.5 showed such a line as text, counted it, and could store a translation for it.
    @Test fun hiddenLineKeepsItsNumberInStoredAndExportedTranslations() {
        val source = sub(line(1, 1, "一") + "\n" + line(2, 3, "{\\an8}") + "\n" + line(3, 5, "{\\an8}三"))
        val third = line(3, 5, "Three")
        for (stored in listOf(third, line(2, 3, "Tags") + "\n" + third)) {
            val cues = VideoSubtitles.read(source, sub(stored))
            assertEquals(listOf("一" to null, "三" to "Three"), cues.map { it.text to it.translation })
            assertTrue(VideoSubtitles.activeIndices(cues, 3500, false).isEmpty())
            assertEquals(third, VideoSubtitles.export(cues, translated = true).decodeToString())
        }
        val merged = VideoSubtitles.mergeTranslation(source, sub(third), sub(line(1, 1, "One")))
        assertEquals(line(1, 1, "One") + "\n" + third, merged.decodeToString())
        // The same visible lines with another count must not take over a stored translation.
        assertNotEquals(VideoSubtitles.read(source), VideoSubtitles.read(sub(line(1, 1, "一") + "\n" + line(2, 5, "三"))))
    }

    @Test fun ownNumbersMatchWhenTheFileHasEmptyCuesOrStartsAtZero() {
        val blank = sub(listOf(line(1, 1, "一"), line(2, 3, ""), line(3, 5, "三"), line(4, 7, "長さなし", 0), line(5, 8, "五")).joinToString("\n"))
        val expected = mapOf("一" to "One", "三" to "Three", "五" to "Five")
        assertEquals(expected, notes(blank, line(1, 1, "One"), line(3, 5, "Three"), line(5, 8, "Five")))
        assertEquals(expected, notes(blank, line(1, 1, "One"), line(2, 3, ""), line(3, 5, "Three"), line(4, 7, "None", 0), line(5, 8, "Five")))
        assertEquals("Five", notes(blank, line(5, 8, "Five"), imported = true)["五"])
        for (bad in listOf(
            listOf(line(1, 1, "One"), line(2, 3, "Not blank"), line(3, 5, "Three")),
            listOf(line(1, 1, ""), line(3, 5, "Three")), listOf(line(2, 3, "")),
        )) invalid(VideoProblem.TRANSLATION) { notes(blank, *bad.toTypedArray()) }

        val zero = sub(listOf(line(0, 1, "零"), line(1, 3, "一"), line(2, 5, "二")).joinToString("\n"))
        assertEquals(mapOf("零" to "Zero", "一" to "One", "二" to "Two"), notes(zero, line(0, 1, "Zero"), line(1, 3, "One"), line(2, 5, "Two")))
        invalid(VideoProblem.TRANSLATION) { notes(zero, line(0, 1, "Zero"), line(1, 4, "Wrong time")) }
        // The app still numbers its own files from 1, as earlier releases and iOS read them.
        assertEquals(line(2, 3, "One"), VideoSubtitles.export(VideoSubtitles.read(zero, sub(line(1, 3, "One"))), true).decodeToString())
        assertEquals("One", notes(zero, line(2, 3, "One"))["一"])

        val restarted = sub(listOf(line(1, 1, "一"), line(2, 3, "二"), line(1, 5, "三")).joinToString("\n"))
        invalid(VideoProblem.TRANSLATION) { notes(restarted, line(1, 5, "Three")) }
        assertEquals("Three", notes(restarted, line(3, 5, "Three"))["三"])
    }

    @Test fun importedPartialTranslationThatFitsTwoSimultaneousLinesIsRefusedInsteadOfGuessed() {
        val source = sub(listOf(line(1, 0, "甲", 5), line(2, 0, "乙", 3), line(3, 0, "丙", 3)).joinToString("\n"))
        assertEquals(listOf("乙", "丙", "甲"), VideoSubtitles.read(source).map { it.text })
        // Line 2 is 乙 in the file and 丙 in playback order. Both share these timestamps.
        val second = line(2, 0, "Second", 3)
        invalid(VideoProblem.TRANSLATION) { notes(source, second, imported = true) }
        invalid(VideoProblem.TRANSLATION) { VideoSubtitles.mergeTranslation(source, sub(line(3, 0, "First", 5)), sub(second)) }
        // A number or timestamp that fits one order settles it for the whole file.
        for (other in listOf(line(3, 0, "Third", 3), line(1, 0, "First", 5))) {
            assertEquals("Second", notes(source, second, other, imported = true)["乙"])
        }
        // Stored and downloaded files use playback order, and keep loading that way.
        assertEquals("Second", notes(source, second)["丙"])
        val exported = VideoSubtitles.export(VideoSubtitles.read(source, sub(second)), translated = true)
        assertEquals(second, exported.decodeToString())
    }

    @Test fun anOverlongDrawingDoesNotHideTheDialogue() {
        val body = "[Events]\nFormat: Layer,Start,End,Text\nDialogue: 0,0:00:01.00,0:00:04.00,こんにちは\n" +
            "Dialogue: 1,0:00:01.00,0:00:04.00,{\\p1}m 0 0" + " l 100 100".repeat(7_000)
        assertEquals(VideoCue(1000, 4000, "こんにちは"), VideoSubtitles.read(sub(body, "ass")).single())
    }

    @Test fun uploadedJapaneseKeepsWholeLinesAroundABlankOne() {
        val ass = sub("[Events]\nFormat: Start, End, Text\nDialogue: 0:00:01.00,0:00:02.00,上\\N\\N\\h\\N下\nDialogue: 0:00:03.00,0:00:04.00,次", "ass")
        val vtt = sub(
            "WEBVTT\n\n00:01.000 --> 00:02.000\n<ruby>星<rt>ほし</rt></ruby>\n&nbsp;\nと<ruby>雲<rt>くも</rt></ruby>\n\n" +
                "00:02.500 --> 00:02.700\n&lrm;\n\n00:03.000 --> 00:04.000\n次\n",
            "vtt",
        )
        for ((source, number, expected) in listOf(Triple(ass, 2, "上\n下"), Triple(vtt, 3, "星\nと雲"))) {
            assertTrue("The player still shows the gap", VideoSubtitles.read(source)[0].text.lines().any(String::isBlank))
            val upload = VideoSubtitles.forUpload(source, sub(line(number, 3, "Next")))
            assertEquals(listOf(expected, "次"), upload.map { it.text })
            val received = VideoSubtitles.read(
                sub(VideoSubtitles.export(upload, translated = false).decodeToString()),
                sub(VideoSubtitles.export(upload, translated = true).decodeToString()),
            )
            assertEquals(upload, received.toList())
            assertEquals(listOf(null, "Next"), received.map { it.translation })
        }
        assertEquals(
            listOf(VideoReading(0, "星", "ほし"), VideoReading(3, "雲", "くも")),
            VideoSubtitles.forUpload(vtt, sub(line(3, 3, "Next")))[0].readings,
        )
    }

    @Test fun nearbyLinesCoverTheScreenAndBothStepButtonsWithoutTheWholeTrack() {
        val sign = "1\n00:00:00,000 --> 01:00:00,000\n看板\n\n"
        val cues = VideoSubtitles.read(sub(sign + (2..500).joinToString("\n") { "$it\n${"00:%02d:%02d,000".format(it / 60, it % 60)} --> ${"00:%02d:%02d,500".format(it / 60, it % 60)}\n$it 行\n" }))
        assertEquals(listOf(0, 299) + listOf(297, 298) + (300..307), VideoSubtitles.nearby(cues, 300_200))
        assertEquals((0..7).toList(), VideoSubtitles.nearby(cues, -1))
        assertEquals(cues.lastIndex, VideoSubtitles.nearby(cues, 499_100).max())
        assertTrue(VideoSubtitles.nearby(emptyList(), 0).isEmpty())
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
