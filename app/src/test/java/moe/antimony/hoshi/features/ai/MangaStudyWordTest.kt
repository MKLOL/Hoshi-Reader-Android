package moe.antimony.hoshi.features.ai

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.PretranslationEntryBlob
import moe.antimony.hoshi.features.sync.http.PretranslationsBlob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MangaStudyWordTest {
    @get:Rule val folder = TemporaryFolder()

    private val text = "𠮷野は、アー\nニャとアーニャ。"
    private val explanation = """
        | Word | Furigana | Romaji | Meaning |
        | --- | --- | --- | --- |
        | 𠮷野 | よしの | Yoshino | surname |
        | は | は | wa | topic |
        | アーニャ | あーにゃ | Ānya | first name |
        | と | と | to | and |
        | アーニャ | あーにゃ | Ānya | the other name |

        **Grammar**
        Example notes.
    """.trimIndent()

    @Test fun mapsOnlyExactStartsAcrossPunctuationRepeatedWordsAndColumnBreaks() {
        val words = mangaStudyWords(text, explanation)
        assertEquals(setOf(0, 3, 5, 10, 11), words.keys)
        assertEquals(MangaStudyWord("アーニャ", "あーにゃ", "first name"), words[5])
        assertEquals("the other name", words[11]?.meaning)
        assertNull(words[8])
    }

    @Test fun incompleteOrAmbiguousTablesCannotChangeAnyWord() {
        assertTrue(mangaStudyWords(text + "は", explanation).isEmpty())
        assertTrue(mangaStudyWords(text, explanation.replace("と | と", "も | も")).isEmpty())
        assertTrue(mangaStudyWords(text, explanation.replace("Word", "Example")).isEmpty())
        assertTrue(mangaStudyWords(text, explanation + "\n\n" + explanation).isEmpty())
        assertTrue(mangaStudyWords(text, explanation.replace("topic", "<b>topic</b>")).isEmpty())
        assertTrue(mangaStudyWords(text, "No vocabulary table.").isEmpty())
    }

    @Test fun olderBulletListsSupplyBoundariesWithoutUsingRomajiAsTheReading() {
        val lesson = """
            **Word by word**
            - 最近（さいきん, saikin）: recently
            - よつば【よつば; Yotsuba】: given name
            - は (wa): topic

            **Grammar**
            A different example.
        """.trimIndent()
        val words = mangaStudyWords("最近、よつばは", lesson)
        assertEquals(MangaStudyWord("最近", "さいきん", "recently"), words[0])
        assertEquals(MangaStudyWord("よつば", "よつば", "given name"), words[3])
        assertEquals(MangaStudyWord("は", null, "topic"), words[6])
        assertTrue(mangaStudyWords("最近、よつばは", lesson.replace("Word by word", "Grammar")).isEmpty())
        assertTrue(mangaStudyWords("最近、よつばは？ね", lesson).isEmpty())
        assertEquals(3, mangaStudyWords("最近、よつばは", lesson.replace("**Word by word**", "Words")).size)
    }

    @Test fun olderInlineListsKeepReadingLabelsTogetherAndIgnoreGrammar() {
        val lesson = "Words: 本【ほん; hon】: book; を (o): object\nGrammar: a separate note."
        val words = mangaStudyWords("本を", lesson)
        assertEquals(MangaStudyWord("本", "ほん", "book"), words[0])
        assertEquals(MangaStudyWord("を", null, "object"), words[1])
        assertTrue(mangaStudyWords("本を", lesson.replace("object", "object; uncertain")).isEmpty())
    }

    @Test fun onlyExactCurrentBlockCanSupplyAStudyRowAndRefreshDiscardsIt() {
        val root = folder.newFolder()
        fun install(lesson: String) {
            val entry = PretranslationEntryBlob(text, PretranslationStore.textHash(text), "translation", lesson)
            val blob = PretranslationsBlob(entries = mapOf("p4b7" to entry))
            root.resolve(PRETRANSLATIONS_FILENAME).writeText(Json.encodeToString(PretranslationsBlob.serializer(), blob))
        }
        install(explanation)
        val blocks = mapOf("p4b7" to text, "p4b6" to text)
        try {
            val lookup = requireNotNull(PretranslationStore.prepareStudyWords(root, blocks))
            assertEquals("first name", lookup("p4b7", text, 5)?.meaning)
            assertNull(lookup("p4b6", text, 5))
            assertNull(lookup("p4b7", text.replace("\n", ""), 5))
            assertNull(lookup("p4b7", text, 6))
            install(explanation.replace("first name", "updated"))
            PretranslationStore.refreshIfLoaded(root)
            assertNull(lookup("p4b7", text, 5))
            val refreshed = requireNotNull(PretranslationStore.prepareStudyWords(root, blocks))
            assertEquals("updated", refreshed("p4b7", text, 5)?.meaning)
        } finally {
            PretranslationStore.invalidate(root)
        }
    }

    @Test fun wrappedWordsKeepTheirOriginalOffsetsWithCrLfOrCr() {
        for (wrap in listOf("\r\n", "\r", "\n")) {
            val wrapped = text.replace("\n", wrap)
            val words = mangaStudyWords(wrapped, explanation)
            assertEquals("アーニャ", words[5]?.surface)
            assertEquals("the other name", words[wrapped.lastIndexOf("アーニャ")]?.meaning)
        }
    }

    @Test fun normalizedKanaDoNotMoveTheFollowingWordOrAcceptDifferentText() {
        val lesson = "Words: タイプ【たいぷ】: type; は: topic"
        val words = mangaStudyWords("ﾀｲ\r\nﾌﾟは", lesson)
        assertEquals("タイプ", words[0]?.surface)
        assertEquals("は", words[6]?.surface)
        assertTrue(mangaStudyWords("ﾀｲﾌは", lesson).isEmpty())
    }
}
