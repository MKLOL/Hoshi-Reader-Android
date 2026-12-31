package moe.antimony.hoshi.features.anki

import org.junit.Assert.assertEquals
import org.junit.Test

class AnkiHandlebarRendererTest {
    @Test
    fun customSoundTemplatesKeepOneTagAndOmitUnavailableClips() {
        fun render(word: String, line: String?) = AnkiHandlebarRenderer.render(
            "word [sound:{audio}] | [sound:{sasayaki-audio}] | {audio}",
            AnkiMiningPayload("語", audio = word),
            AnkiMiningContext("語", sasayakiAudioPath = line),
        )
        assertEquals("word [sound:a.mp3] | [sound:b.m4a] | [sound:a.mp3]", render("[sound:a.mp3]", "[sound:b.m4a]"))
        assertEquals("word [sound:a.mp3] | [sound:b.m4a] | a.mp3", render("a.mp3", "b.m4a"))
        assertEquals("word  |  | ", render("", null))
    }

    @Test
    fun textSelectedInACardIsWrittenAsText() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{popup-selection-text}",
            payload = AnkiMiningPayload(expression = "x", popupSelectionText = "a < b & c"),
            context = AnkiMiningContext(sentence = ""),
        )
        assertEquals("a &lt; b &amp; c", rendered)
    }

    @Test
    fun rendersAllIosCoreHandlebars() {
        val payload = AnkiMiningPayload(
            expression = "食べる",
            reading = "たべる",
            matched = "食べる",
            furiganaPlain = "食[た]べる",
            frequenciesHtml = "<span>1139</span>",
            freqHarmonicRank = "1139",
            glossary = "<ol><li>eat</li></ol>",
            glossaryFirst = "<li>eat</li>",
            singleGlossaries = mapOf("JMdict" to "<li>eat</li>"),
            pitchPositions = "<span>2</span>",
            pitchCategories = "heiban",
            popupSelectionText = "食べる",
            audio = "https://audio.example/taberu.mp3",
            selectedDictionary = "JMdict",
            dictionaryMedia = emptyList(),
        )
        val context = AnkiMiningContext(
            sentence = "パンを食べる。",
            documentTitle = "テスト本",
            coverPath = "cover.jpg",
            sasayakiAudioPath = "cue.m4a",
        )

        val rendered = AnkiHandlebarRenderer.render(
            template = "{expression}|{reading}|{furigana-plain}|{audio}|{glossary}|{glossary-first}|" +
                "{selected-glossary}|{popup-selection-text}|{sentence}|{frequencies}|{frequency-harmonic-rank}|" +
                "{pitch-accent-positions}|{pitch-accent-categories}|{document-title}|{book-cover}|{sasayaki-audio}",
            payload = payload,
            context = context,
        )

        assertEquals(
            "食べる|たべる|食[た]べる|https://audio.example/taberu.mp3|<ol><li>eat</li></ol>|<li>eat</li>|" +
                "<li>eat</li>|食べる|パンを<b>食べる</b>。|<span>1139</span>|1139|" +
                "<span>2</span>|heiban|テスト本|cover.jpg|cue.m4a",
            rendered,
        )
    }

    @Test
    fun rendersSingleGlossaryHandlebarsAndUnknownValuesAsEmptyStrings() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{single-glossary-JMdict}|{single-glossary-Unknown}|{unknown}",
            payload = AnkiMiningPayload(
                expression = "読む",
                singleGlossaries = mapOf("JMdict" to "read"),
            ),
            context = AnkiMiningContext(sentence = "本を読む。"),
        )

        assertEquals("read||", rendered)
    }

    @Test
    fun singleGlossaryHandlebarMatchesImportedDictionaryTitleWhenPayloadUsesBaseDictionaryName() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{single-glossary-JMdict [2026-04-27]}",
            payload = AnkiMiningPayload(
                expression = "読む",
                glossaryFirst = "first glossary",
                singleGlossaries = mapOf("JMdict" to "jmdict glossary"),
            ),
            context = AnkiMiningContext(sentence = "本を読む。"),
        )

        assertEquals("jmdict glossary", rendered)
    }

    @Test
    fun sentenceFallsBackToRawContextWhenMatchedPayloadIsBlank() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{sentence}",
            payload = AnkiMiningPayload(expression = "読む", matched = ""),
            context = AnkiMiningContext(sentence = "本を読む。"),
        )

        assertEquals("本を読む。", rendered)
    }

    @Test
    fun sentenceBoldUsesSelectedOccurrenceOnly() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{sentence}",
            payload = AnkiMiningPayload(expression = "僕", matched = "僕"),
            context = AnkiMiningContext(
                sentence = "僕は僕の本を読んだ。",
                sentenceOffset = 2,
            ),
        )

        assertEquals("僕は<b>僕</b>の本を読んだ。", rendered)
    }

    @Test
    fun sentenceBoldFallsBackToFirstOccurrenceOnlyWithoutSelectionOffset() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{sentence}",
            payload = AnkiMiningPayload(expression = "僕", matched = "僕"),
            context = AnkiMiningContext(sentence = "僕は僕の本を読んだ。"),
        )

        assertEquals("<b>僕</b>は僕の本を読んだ。", rendered)
    }

    @Test
    fun plainTextCannotBecomeMarkupAndTheSelectedOccurrenceStaysBold() {
        fun render(matched: String, offset: Int?) = AnkiHandlebarRenderer.render(
            template = "{sentence}|{document-title}|{sentence-furigana}{sentence-translation}{video-screenshot}",
            payload = AnkiMiningPayload(expression = "本", matched = matched),
            context = AnkiMiningContext("本&<b本", "Spice & <Wolf>", sentenceOffset = offset),
        )
        // Without a video there are no readings, only the sentence as it stands.
        val title = "Spice &amp; &lt;Wolf&gt;|本&amp;&lt;b本"
        assertEquals("本&amp;&lt;b<b>本</b>|$title", render("本", 4))
        assertEquals("<b>本</b>&amp;&lt;b本|$title", render("本", null))
        assertEquals("本<b>&amp;&lt;b</b>本|$title", render("&<b", 1))
        assertEquals("本&amp;&lt;b本|$title", render("犬", 99))
        assertEquals("本&amp;&lt;b本|$title", render("", null))
    }

    @Test
    fun selectedGlossaryReturnsEmptyWhenNoDictionaryIsSelected() {
        val rendered = AnkiHandlebarRenderer.render(
            template = "{selected-glossary}",
            payload = AnkiMiningPayload(
                expression = "読む",
                glossaryFirst = "read",
                singleGlossaries = mapOf("JMdict" to "read"),
                selectedDictionary = "",
            ),
            context = AnkiMiningContext(sentence = "本を読む。"),
        )

        assertEquals("", rendered)
    }
}
