package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessTextPopupTest {
    private val words = listOf("待って", "そう", "タイプ", "円", "笑", "2.5次元", "食べられなかった", "ice", "ice cream", "〇")

    /** Like the engine: every entry that begins the text, longest first. */
    private fun lookup(text: String, maxResults: Int, scanLength: Int): List<LookupResult> =
        words.filter { it.length <= scanLength && text.startsWith(it) }.sortedByDescending { it.length }.take(maxResults).map { word ->
            val term = TermResult(word, "", "", arrayOf(GlossaryEntry("Test", "\"$word\"", "", "")), emptyArray(), emptyArray())
            LookupResult(word, word, emptyArray(), term, 0)
        }

    private fun popup(text: String) = processTextPopup(text, LookupPopupOptions(isVertical = false), ::lookup)

    private fun word(text: String) = popup(text)?.state?.results?.first()?.term?.expression

    @Test
    fun selectionIsLookedUpFromItsFirstWord() {
        assertEquals("待って", word("「待って！」"))
        assertEquals("そう", word("…そうだね"))
        assertEquals("笑", word("(笑)"))
        assertEquals("タイプ", word("ﾀｲﾌﾟのｶﾞﾗｽ"))
        assertEquals("円", word("1,000円"))
    }

    @Test
    fun selectionsThatAlreadyWorkedKeepTheirEntry() {
        assertEquals("食べられなかった", word("食べられなかった"))
        assertEquals("2.5次元", word("2.5次元"))
        assertEquals("〇", word("〇"))
        assertEquals("ice cream", word("ice cream"))
    }

    @Test
    fun aNoteKeepsTheWholeSelectionAndTheWordsPlaceInIt() {
        val note = requireNotNull(popup("「待って！」")).state.ankiContext
        assertEquals("「待って！」", note.sentence)
        assertEquals(1, note.sentenceOffset)
    }

    @Test
    fun aSelectionWithoutAnEntryHasNoCard() {
        assertNull(popup("！？"))
        assertNull(popup("「」 …"))
        assertNull(popup("猫"))
        assertNull(popup("\uD842"))
    }
}
