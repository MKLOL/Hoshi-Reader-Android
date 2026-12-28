package moe.antimony.hoshi.features.video

import moe.antimony.hoshi.features.anki.ankiVideoText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoMiningTest {
    @Test fun selectsOnlyTheTappedSpeakerAfterStrippingReadings() {
        val one = VideoCue(0, 2300, "僕(ぼく)は")
        val two = VideoCue(700, 2100, "君(きみ)の\n名前", "Your name")
        val lines = listOf(one, two)
        assertEquals(one, miningCue(lines, 1))
        assertNull(miningCue(lines, 2)) // joining newline
        assertEquals(two, miningCue(lines, 3))
        assertEquals(two, miningCue(lines, 7))
        assertNull(miningCue(lines, 8))
        assertNull(miningCue(lines, null))
        assertNull(miningCue(lines, -1))
        assertEquals(two, miningCue(listOf(two), null))
    }

    @Test fun readingsAndCaptionTextAreSafeForAnkiHtml() {
        val cue = VideoCue(0, 1, "僕(ぼく)と\n<犬> & 鳥", readings = listOf(VideoReading(13, "鳥", "<bad>")))
        val sentence = videoCaptionSentence(cue)
        assertEquals(
            "<ruby>僕<rt>ぼく</rt></ruby>と<br>&lt;犬&gt; &amp; <ruby>鳥<rt>&lt;bad&gt;</rt></ruby>",
            sentence.ankiReadings(),
        )
        assertEquals("&quot;&amp;&lt;&gt;&#39;<br>", "\"&<>'\r\n".ankiVideoText())
    }

    @Test fun clipUsesSourceTimeAndClipsOnlyAtTheEndsOfTheMovie() {
        val cue = VideoCue(1000, 2000, "彼女")
        assertEquals(VideoMiningRange(500, 2500), videoMiningRange(cue, 0, 0))
        assertEquals(VideoMiningRange(1100, 3100), videoMiningRange(cue, 600, 4000))
        assertEquals(VideoMiningRange(0, 700), videoMiningRange(cue, -1800, 4000))
        assertEquals(VideoMiningRange(2600, 4000), videoMiningRange(cue, 2100, 4000))
        assertNull(videoMiningRange(cue, -2000, 4000))
        assertNull(videoMiningRange(cue, 3000, 4000))
    }

    @Test fun translationKeepsFormattingAndTablesButNoActiveLinksOrRawMedia() {
        val html = ankiTranslation(
            "**Note** [link](https://example.org) ![image](https://example.org/a.png)\n" +
                "<script>bad</script>\n\n| Word | Meaning |\n| --- | --- |\n| 水 | water |\n\n[sound:secret.mp3]",
        )
        assertTrue(html, "<strong>Note</strong>" in html)
        assertTrue(html, "<table>" in html)
        assertTrue(html, "link" in html)
        assertFalse(html, "example.org" in html)
        assertFalse(html, "<img" in html)
        assertFalse(html, "<script>" in html)
        assertFalse(html, "[sound:" in html)
    }

    @Test fun skipsBrokenOrOversizedCuesRatherThanExportingAnEpisode() {
        assertNull(videoMiningRange(VideoCue(500, 500, ""), 0, 0))
        assertNull(videoMiningRange(VideoCue(5, 4, ""), 0, 0))
        assertNull(videoMiningRange(VideoCue(500, 60_000, ""), 0, 0))
        assertNull(videoMiningRange(VideoCue(500, Long.MAX_VALUE, ""), 0, 0))
        assertNull(videoMiningRange(VideoCue(1, 5, ""), Long.MAX_VALUE, 0))
        assertNull(videoMiningRange(VideoCue(1, 5, ""), Long.MIN_VALUE, 0))
        assertEquals(VideoMiningRange(0, 60_000), videoMiningRange(VideoCue(500, 59_500, ""), 0, 0))
    }
}
