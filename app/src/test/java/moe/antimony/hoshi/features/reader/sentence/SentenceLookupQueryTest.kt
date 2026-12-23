package moe.antimony.hoshi.features.reader.sentence

import moe.antimony.hoshi.features.dictionary.DictionarySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SentenceLookupQueryTest {
    @Test
    fun scanLimitKeepsSupplementaryCharacterWhole() {
        val prefix = "あ".repeat(63)

        val query = requireNotNull(sentenceLookupQuery(prefix + "𠮷野", tapOffset = 0))

        assertEquals(prefix + "𠮷", query.text)
        assertEquals(DictionarySettings.MAX_SCAN_LENGTH, query.text.codePointCount(0, query.text.length))
        assertEquals(0, query.startOffset)
    }

    @Test
    fun tappingEitherSurrogateSelectsTheSameCharacter() {
        val text = "あ𠮷野"

        val firstHalf = sentenceLookupQuery(text, tapOffset = 1)
        val secondHalf = sentenceLookupQuery(text, tapOffset = 2)

        assertEquals(SentenceLookupQuery(startOffset = 1, text = "𠮷野"), secondHalf)
        assertEquals(firstHalf, secondHalf)
    }

    @Test
    fun bmpTextKeepsExistingQueryLimitAndUtf16Start() {
        val query = sentenceLookupQuery("𠮷" + "あ".repeat(65), tapOffset = 2)

        assertEquals(SentenceLookupQuery(startOffset = 2, text = "あ".repeat(64)), query)
    }

    @Test
    fun tappingAVoicingMarkSelectsItsKana() {
        assertEquals(SentenceLookupQuery(1, "ｶﾞﾗｽ"), sentenceLookupQuery("赤ｶﾞﾗｽ", tapOffset = 2))
        assertEquals(SentenceLookupQuery(0, "か\u3099"), sentenceLookupQuery("か\u3099", tapOffset = 1))
        assertEquals("A mark on its own stays where it is", SentenceLookupQuery(1, "ﾞ"), sentenceLookupQuery("赤ﾞ", tapOffset = 1))
    }

    @Test
    fun trailingCaretKeepsFinalSupplementaryCharacterWhole() {
        assertEquals(
            SentenceLookupQuery(startOffset = 1, text = "𠮷"),
            sentenceLookupQuery("あ𠮷", tapOffset = 3),
        )
    }

    @Test
    fun emptySentenceHasNoQuery() {
        assertNull(sentenceLookupQuery("", tapOffset = 0))
    }
    @Test fun sentenceAndPodcastQueriesKeepTheOffsetWhileEndingAtTheFirstDelimiter() {
        for (boundary in listOf("？", "　", "\n", "。", "」")) {
            val text = "𠮷行くのか" + boundary + "次"
            assertEquals(SentenceLookupQuery(2, "行くのか"), sentenceLookupQuery(text, 2))
            assertNull(sentenceLookupQuery(text, 6))
        }
    }
}
