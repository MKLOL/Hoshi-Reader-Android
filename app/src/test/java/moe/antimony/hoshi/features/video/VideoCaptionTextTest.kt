package moe.antimony.hoshi.features.video

import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.sentence.RubyAnnotation
import moe.antimony.hoshi.features.reader.sentence.sentenceLookupQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoCaptionTextTest {
    @Test
    fun japaneseTextNeverIncludesTranslationsOrStudyNotes() {
        val source = VideoCue(0, 1000, "二人の話", "Study text.\n**Grammar:** A noun.")
        assertEquals(videoCaptionSentence(source.copy(translation = null)), videoCaptionSentence(source))
    }

    @Test
    fun inlineReadingsAndPublisherRubyRemainAlignedAfterRemovingParentheses() {
        val text = "𠮷野（よしの）と円谷光彦(つぶらや みつひこ)が学校へ"
        val sentence = videoCaptionSentence(
            VideoCue(0, 1000, text, readings = listOf(VideoReading(text.indexOf("学校"), "学校", "がっこう"))),
        )
        assertEquals("𠮷野と円谷光彦が学校へ", sentence.text)
        assertEquals(
            listOf(RubyAnnotation(0, 3, "よしの"), RubyAnnotation(4, 4, "つぶらやみつひこ"), RubyAnnotation(9, 2, "がっこう")),
            sentence.ruby,
        )
    }

    @Test
    fun automaticReadingsFillGapsWithoutReplacingExplicitPronunciations() {
        val input = VideoCue(0, 1000, "日本語を勉強する。", readings = listOf(VideoReading(0, "日本語", "にっぽんご")))
        val sentence = videoCaptionSentence(input).withVideoReadings()
        assertEquals(
            listOf(RubyAnnotation(0, 3, "にっぽんご"), RubyAnnotation(4, 2, "べんきょう")),
            sentence.ruby,
        )
    }

    @Test
    fun aPartlyAnnotatedWordKeepsTheRestOfItsOwnReading() {
        fun ruby(text: String) = videoCaptionSentence(VideoCue(0, 1000, text)).withVideoReadings().ruby
        assertEquals(listOf(RubyAnnotation(0, 1, "う"), RubyAnnotation(1, 1, "かい")), ruby("迂(う)回でも"))
        assertEquals(listOf(RubyAnnotation(0, 1, "ろう"), RubyAnnotation(1, 1, "ばん")), ruby("牢(ろう)番"))
        // The name says nothing about 家, and 君 needs the name before it to be くん instead of きみ.
        assertEquals(listOf(RubyAnnotation(0, 2, "はたもと")), ruby("籏本(はたもと)家"))
        assertEquals(listOf(RubyAnnotation(0, 1, "かなで"), RubyAnnotation(1, 1, "くん")), ruby("奏(かなで)君っていう"))
    }

    @Test
    fun invalidAndOverlappingReadingsNeverHideDialogueOrSpeakerLabels() {
        val input = VideoCue(
            0, 1000, "（あゆみ）東京（駅）", readings = listOf(
                VideoReading(99, "駅", "えき"),
                VideoReading(5, "東京", "とうきょう"),
                VideoReading(6, "京", "きょう"),
                VideoReading(-1, "東京", "とうきょう"),
            ),
        )
        val sentence = videoCaptionSentence(input)
        assertEquals(input.text, sentence.text)
        assertEquals(listOf(RubyAnnotation(5, 2, "とうきょう")), sentence.ruby)
    }

    @Test
    fun selectionUsesVisibleTextAndDoesNotCrossSpeakersOrSplitSurrogatePairs() {
        val sentence = videoCaptionSentence(VideoCue(0, 1000, "前の人\n— 𠮷野(よしの)さん"))
        val start = sentence.text.indexOf("𠮷")
        val query = requireNotNull(sentenceLookupQuery(sentence.text, start + 1))
        val data = ReaderSelectionData(query.text, sentence.text, ReaderSelectionRect(0.0, 0.0, 1.0, 1.0), null, query.startOffset)
        assertEquals("", data.precedingContext())
        assertEquals("𠮷野さん", query.text)
        assertEquals("𠮷野", sentence.text.substring(requireNotNull(data.videoHighlight(2))))
        assertEquals("𠮷", sentence.text.substring(requireNotNull(data.videoHighlight(0))))
        assertEquals("𠮷野さん", sentence.text.substring(requireNotNull(data.videoHighlight(100))))
        assertNull(data.copy(sentenceOffset = -1).videoHighlight(1))
    }
}
