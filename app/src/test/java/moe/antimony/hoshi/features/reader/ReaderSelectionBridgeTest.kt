package moe.antimony.hoshi.features.reader

import moe.antimony.hoshi.features.ai.MangaStudyWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderSelectionBridgeTest {
    private val mangaMessage = """
        {"text":"アー", "sentence":"アー", "sentenceOffset":0,
         "mangaBlockId":"p4b7", "mangaBubbleText":"𠮷野\nアー\nニャだ。", "mangaOffset":4,
         "mangaJoinedText":"アーニャだ", "studyMeaning":"untrusted content",
         "rect":{"x":12,"y":30,"width":24,"height":24}}
    """.trimIndent()

    @Test fun aVerifiedStudyWordMayContinueAcrossColumnsWithoutLosingTheSuffix() {
        val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson(mangaMessage) { id, text, offset ->
            assertEquals("p4b7", id)
            assertEquals("𠮷野\nアー\nニャだ。", text)
            assertEquals(4, offset)
            MangaStudyWord("アーニャ", "あーにゃ", "given name")
        })
        assertEquals("アーニャ", tap.studySurface)
        assertEquals("あーにゃ", tap.studyReading)
        assertEquals("given name", tap.studyMeaning)
        assertEquals("アーニャだ", tap.text)
        assertEquals("𠮷野アーニャだ。", tap.sentence)
        assertEquals(3, tap.sentenceOffset)
        assertEquals("𠮷野", tap.precedingContext())
    }

    @Test fun sameLineStudyWordPreservesTheOriginalQueryAndContext() {
        val message = mangaMessage.replace("アー\\nニャ", "アーニャ").replace("\"アー\"", "\"アーニャだ\"")
        val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson(message) { _, _, _ ->
            MangaStudyWord("アーニャ", "あーにゃ", "given name")
        })
        assertEquals("アーニャ", tap.studySurface)
        assertEquals("アーニャだ", tap.text)
        assertEquals("アーニャだ", tap.sentence)
        assertEquals(0, tap.sentenceOffset)
    }

    @Test fun missingOrMismatchedLessonKeepsTheOriginalLineAndIgnoresWebSuppliedGlosses() {
        val ordinary = requireNotNull(ReaderSelectionBridgePayload.fromJson(mangaMessage))
        assertEquals("アー", ordinary.text)
        assertNull(ordinary.studyMeaning)
        assertEquals("𠮷野", ordinary.precedingContext())
        assertEquals(ordinary, ReaderSelectionBridgePayload.fromJson(mangaMessage) { _, _, _ -> null })
        val forged = mangaMessage.replace("アーニャだ", "アーニャね")
        assertEquals(ordinary, ReaderSelectionBridgePayload.fromJson(forged) { _, _, _ ->
            MangaStudyWord("アーニャ", "あーにゃ", "given name")
        })
    }

    @Test fun mangaContextCanCrossVerifiedPrintedLinesWithoutUsingALesson() {
        fun tap(bubble: String, offset: Int) = requireNotNull(ReaderSelectionBridgePayload.fromJson("""
            {"text":"読む", "sentence":"を読む。", "sentenceOffset":1,
             "mangaBlockId":"b1", "mangaBubbleText":"$bubble", "mangaOffset":$offset,
             "rect":{"x":4,"y":8,"width":16,"height":16}}
        """))
        val ordinary = tap("新\\n聞\\nを読む。", 5)
        assertEquals("新聞を", ordinary.precedingContext())
        assertEquals("を読む。", ordinary.sentence)
        assertEquals(1, ordinary.sentenceOffset)
        assertNull(ordinary.studySurface)
        assertEquals("を", tap("新聞。\\nを読む。", 5).precedingContext())
        assertEquals("を", tap("新聞\\n\\nを読む。", 5).precedingContext())
        assertEquals("を", tap("新聞\\nに読む。", 4).precedingContext())
        assertEquals("を", tap("新聞\\nを読む。", Int.MAX_VALUE).precedingContext())
    }

    @Test fun epubContextUsesTheTappedOccurrenceAndIgnoresChapterPosition() {
        val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson("""
            {"text":"読む", "sentence":"本を読む、新聞を読む。", "sentenceOffset":8,
             "normalizedOffset":3001, "rect":{"x":4,"y":8,"width":16,"height":16}}
        """))
        assertEquals("新聞を", tap.precedingContext())
        assertEquals("本を", tap.copy(sentenceOffset = 2).precedingContext())
        assertEquals("読む、", tap.copy(sentenceOffset = 5, text = "新聞を読む").precedingContext())
        assertNull(tap.studySurface)
    }

    @Test fun contextUsesAtMostThreeUtf16UnitsWithoutSplittingSupplementaryCharacters() {
        fun before(prefix: String) = ReaderSelectionData(
            "読む", prefix + "読む。", ReaderSelectionRect(0.0, 0.0, 1.0, 1.0), null, prefix.length,
        ).precedingContext()
        assertEquals("𠮷が", before("昨日𠮷が"))
        assertEquals("野が", before("𠮷野が"))
        assertEquals("は𠮷", before("私は𠮷"))
        assertEquals("が ", before("が "))
        assertEquals("", before("本\uD842"))
        assertEquals("", before("\uDFB7が"))
    }

    @Test fun uncertainTapOffsetsCannotProvideContext() {
        val tap = ReaderSelectionData("読む", "𠮷野が読む。", ReaderSelectionRect(0.0, 0.0, 1.0, 1.0), 4)
        for (offset in listOf(null, -1, 0, 1, 2, 3, 5, Int.MAX_VALUE)) {
            assertEquals("", tap.copy(sentenceOffset = offset).precedingContext())
        }
        assertEquals("", tap.copy(text = "", sentenceOffset = 4).precedingContext())
        assertEquals("", tap.copy(text = "読まない", sentenceOffset = 4).precedingContext())
        assertEquals("", tap.copy(text = tap.sentence.substring(1), sentenceOffset = 1).precedingContext())
    }

    @Test
    fun parsesTextSelectionPayloadLikeIosMessageBody() {
        val payload = """
            {
                "text": "食べる",
                "sentence": "私は食べる。",
                "rect": {
                    "x": 12.5,
                    "y": 24.25,
                    "width": 40.0,
                    "height": 18.0
                },
                "normalizedOffset": 42,
                "futureField": "ignored"
            }
        """.trimIndent()

        assertEquals(
            ReaderSelectionData(
                text = "食べる",
                sentence = "私は食べる。",
                rect = ReaderSelectionRect(
                    x = 12.5,
                    y = 24.25,
                    width = 40.0,
                    height = 18.0,
                ),
                normalizedOffset = 42,
            ),
            ReaderSelectionBridgePayload.fromJson(payload),
        )
    }
}
