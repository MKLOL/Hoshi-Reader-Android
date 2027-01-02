package moe.antimony.hoshi.features.video

import de.manhhao.hoshi.*
import moe.antimony.hoshi.features.ai.parseMarkdown
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import org.junit.Assert.*
import org.junit.Test

class VideoVocabularyTest {
    private fun hit(expression: String, reading: String, matched: String = expression): LookupResult =
        LookupResult(matched, expression, if (expression == matched) emptyArray() else arrayOf(TransformGroup("verb", "")),
            TermResult(expression, reading, "", arrayOf(GlossaryEntry("dict", "verb", "v5u", "")),
                emptyArray(), emptyArray()), 0)

    @Test fun nativeVerbBeatsLiteralNegativeWithoutReplacingTheOriginalSentence() {
        val sentence = "姉ちゃんうちも鍵なんて閉めないよね?"
        val row = VocabularyRow("閉めない", "しめない", "do not lock", sentence.indexOf("閉"))
        val word = requireNotNull(videoWordHit(sentence, null, row, DictionarySettings()) { _, _, _ ->
            listOf(hit("閉めない", "しめない"), hit("閉める", "しめる", "閉めない"))
        })
        assertEquals("閉める", word.hit.term.expression)
        assertEquals("しめる", word.hit.term.reading)
        assertEquals("閉めない", word.hit.matched)
        assertEquals(sentence.indexOf("閉"), word.offset)
    }

    @Test fun contractedProgressiveCanUseVerifiedHeadwordWhenOnlyTheStemMatched() {
        val sentence = "（小鞠） タヌキ 飼ってるの？"
        val row = VocabularyRow("飼ってる", "かってる", "keep as a pet", sentence.indexOf("飼"))
        fun search(text: String, count: Int, scan: Int) = when {
            text == "飼う" -> listOf(hit("飼う", "かう"))
            text.startsWith("飼っ") -> listOf(hit("飼う", "かう", "飼って"))
            else -> emptyList()
        }
        val chosen = requireNotNull(videoWordHit(sentence, null, row, DictionarySettings(), ::search))
        assertEquals("飼う", chosen.hit.term.expression)
        assertEquals("飼ってる", chosen.hit.matched)
        assertNull(videoWordHit(sentence, null, row.copy(reading = "まってる"), DictionarySettings(), ::search))
        assertNull(videoWordHit(sentence, null, row.copy(surface = "飼ってるの"), DictionarySettings(), ::search))
    }

    @Test fun replaceOnlyVerifiedConjugationsWithPlainDictionaryFieldsAndKeepTheOriginalRange() = kotlinx.coroutines.runBlocking {
        val text = "鍵を閉めないよ"
        val original = """
            | Word | Reading | Romaji | Meaning |
            | --- | --- | --- | --- |
            | 閉めない | しめない | shimenai | do not lock |
            | よ | よ | yo | emphasis |
        """.trimIndent()
        val rows = parseMarkdown(original).videoVocabulary(text)
        val native = hit("閉める", "しめる", "閉めない")
        native.term.glossaries[0] = GlossaryEntry("dict", """["to close","to lock"]""", "v1", "")
        val replacements = rows.videoDictionaryForms(text, DictionarySettings(), { input, _, _ ->
            if (input == "閉めない") listOf(native) else listOf(hit("閉める", "しめる", "閉めないよ"))
        }, { "shimeru" })
        assertEquals(mapOf(1 to mapOf(0 to "閉める", 1 to "しめる", 2 to "shimeru", 3 to "to close · to lock")), replacements)
        assertEquals("閉めない", rows.getValue(1).surface)
        assertEquals("do not lock", rows.getValue(1).meaning)
        assertEquals(2, rows.getValue(1).offset)
    }

    @Test fun tableUsesVisibleUtf16AndDistinctOccurrences() {
        val markdown = """
            Who?

            |Word|Reading|Romaji|Meaning|
            |---|---|---|---|
            |**私**|わたし|watashi|I|
            |私|わたし|watashi|I|
        """.trimIndent()
        val rows = parseMarkdown(markdown).videoVocabulary("🌕私？私！")
        assertEquals(2, rows.getValue(1).offset)
        assertEquals(4, rows.getValue(2).offset)
        assertEquals("わたし", rows.getValue(2).reading)
        assertTrue(parseMarkdown(markdown + "\n\n" + markdown).videoVocabulary("私").isEmpty())
    }
}
