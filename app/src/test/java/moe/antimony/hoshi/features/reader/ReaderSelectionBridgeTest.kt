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

    @Test fun sameLineStudyWordKeepsItsQueryAndTheEarlierPartOfTheSentence() {
        val message = mangaMessage.replace("アー\\nニャ", "アーニャ").replace("\"アー\"", "\"アーニャだ\"")
        val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson(message) { _, _, _ ->
            MangaStudyWord("アーニャ", "あーにゃ", "given name")
        })
        assertEquals("アーニャ", tap.studySurface)
        assertEquals("アーニャだ", tap.text)
        assertEquals("𠮷野アーニャだ。", tap.sentence)
        assertEquals(3, tap.sentenceOffset)
    }

    @Test fun offlineLookupCanUseVerifiedBubbleTextButNeverWebSuppliedGlosses() {
        val ordinary = requireNotNull(ReaderSelectionBridgePayload.fromJson(mangaMessage))
        assertEquals("アーニャだ", ordinary.text)
        assertEquals("𠮷野アーニャだ。", ordinary.sentence)
        assertEquals(3, ordinary.sentenceOffset)
        assertNull(ordinary.studySurface)
        assertNull(ordinary.studyMeaning)
        assertEquals("𠮷野", ordinary.precedingContext())
        assertEquals(ordinary, ReaderSelectionBridgePayload.fromJson(mangaMessage) { _, _, _ -> null })
        val forged = mangaMessage.replace("アーニャだ", "アーニャね")
        val originalLine = ordinary.copy(text = "アー", sentence = "アー", sentenceOffset = 0, mangaContext = "𠮷野")
        assertEquals(originalLine, ReaderSelectionBridgePayload.fromJson(forged))
        assertEquals(originalLine, ReaderSelectionBridgePayload.fromJson(forged) { _, _, _ ->
            MangaStudyWord("アーニャ", "あーにゃ", "given name")
        })
    }

    @Test fun lookupCanCrossPrintedLinesButStopsAtParagraphAndBubbleBoundaries() {
        val split = mangaMessage.replace("アー\\nニャだ。", "アー\\nニ\\nャだ。\\n\\n別の段落")
        val selection = requireNotNull(ReaderSelectionBridgePayload.fromJson(split))
        assertEquals("アーニャだ", selection.text)
        assertEquals("𠮷野アーニャだ。", selection.sentence)
        val blank = mangaMessage.replace("アー\\nニャ", "アー\\n\\nニャ")
        val noBlock = mangaMessage.replace("mangaBlockId", "ignored")
        val shifted = mangaMessage.replace("Offset\":4", "Offset\":1")
        val wrongEnd = mangaMessage.replace("アー\\nニャ", "アーニャ")
        val missing = mangaMessage.replace("mangaJoinedText", "ignored")
        for (message in listOf(blank, noBlock, shifted, wrongEnd, missing)) {
            assertEquals("アー", ReaderSelectionBridgePayload.fromJson(message)?.text)
        }
    }

    @Test fun mangaContextCanCrossVerifiedPrintedLinesWithoutUsingALesson() {
        fun tap(bubble: String, offset: Int) = requireNotNull(ReaderSelectionBridgePayload.fromJson("""
            {"text":"読む", "sentence":"を読む。", "sentenceOffset":1,
             "mangaBlockId":"b1", "mangaBubbleText":"$bubble", "mangaOffset":$offset,
             "rect":{"x":4,"y":8,"width":16,"height":16}}
        """))
        val ordinary = tap("新\\n聞\\nを読む。", 5)
        assertEquals("新聞を", ordinary.precedingContext())
        assertEquals("新聞を読む。", ordinary.sentence)
        assertEquals(3, ordinary.sentenceOffset)
        assertNull(ordinary.studySurface)
        assertEquals("聞。を", tap("新聞。\\nを読む。", 5).precedingContext())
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
        assertEquals("ガギグ", before("ｶﾞｷﾞｸﾞ"))
        assertEquals("野が", before("𠮷野が"))
        assertEquals("は𠮷", before("私は𠮷"))
        assertEquals("が ", before("が "))
        assertEquals("本。を", before("本。を"))
        assertEquals("！？を", before("前！？を"))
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

    @Test fun joinedLookupUsesOnlyTheTappedSentenceEvenWhenAHintFitsOnOneLine() {
        for (newline in listOf("\\n", "\\r\\n")) {
            val text = """
                {"text":"勉", "sentence":"𠮷勉", "sentenceOffset":2, "mangaBlockId":"b",
                 "mangaBubbleText":"前。𠮷勉${newline}強しよう。次！", "mangaOffset":4,
                 "mangaJoinedText":"勉強しよう","rect":{"x":1,"y":2,"width":1,"height":2}}
            """
            val joined = requireNotNull(ReaderSelectionBridgePayload.fromJson(text))
            assertEquals("勉強しよう", joined.text)
            val inline = requireNotNull(ReaderSelectionBridgePayload.fromJson(text) { _, _, _ ->
                MangaStudyWord("勉", "べん", "diligence")
            })
            assertEquals("勉", inline.text)
            for (selection in listOf(joined, inline)) {
                assertEquals("𠮷勉強しよう。", selection.sentence)
                assertEquals(2, selection.sentenceOffset)
            }
        }
    }

    @Test fun joinedSentenceRecoversEarlierPrintedLinesAfterTheTapMovesToTheNextWord() {
        val text = """
            {"text":"読む", "sentence":"を読む。", "sentenceOffset":1, "mangaBlockId":"b",
             "mangaBubbleText":"前。新\n聞\nを読む。次", "mangaOffset":7,
             "rect":{"x":1,"y":2,"width":1,"height":2}}
        """
        val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson(text))
        assertEquals("新聞を読む。", tap.sentence)
        assertEquals(3, tap.sentenceOffset)
        assertEquals("新聞を", tap.precedingContext())
    }

    @Test fun forgedOrCrossParagraphJoinCannotWidenTheMiningSentence() {
        for (separator in listOf("\\r\\n\\r\\n", "\\n\\n")) {
            val text = """
                {"text":"勉", "sentence":"勉", "sentenceOffset":0, "mangaBlockId":"b",
                 "mangaBubbleText":"前。勉${separator}強しよう。次！", "mangaOffset":2,
                 "mangaJoinedText":"勉強しよう","rect":{"x":1,"y":2,"width":1,"height":2}}
            """
            val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson(text))
            assertEquals("勉", tap.text)
            assertEquals("勉", tap.sentence)
        }
    }

    @Test fun decimalsStayInTheTappedMangaSentenceAcrossColumns() {
        fun tap(text: String, bubble: String, offset: Int, joined: String = text) =
            requireNotNull(ReaderSelectionBridgePayload.fromJson("""
                {"text":"$text", "sentence":"$text", "sentenceOffset":0,
                 "mangaBlockId":"p4b7", "mangaBubbleText":"$bubble", "mangaOffset":$offset,
                 "mangaJoinedText":"$joined", "rect":{"x":12,"y":30,"width":24,"height":24}}
            """))
        val left = tap("2.5次元", "前。2.5次元\\nだよ。後。", 2, "2.5次元だよ")
        assertEquals("2.5次元だよ。", left.sentence)
        assertEquals("2.5次元だよ", left.text)
        for (digits in listOf("3.5", "３．５")) {
            val right = tap("次元", "前。$digits\\n次元。後。", 6)
            assertEquals("${digits}次元。", right.sentence)
            assertEquals(3, right.sentenceOffset)
        }
    }

    @Test fun fallbackPreservesVerifiedContextWhenLessonOrSentenceDoesNotFit() {
        val mismatch = requireNotNull(ReaderSelectionBridgePayload.fromJson(mangaMessage) { _, _, _ ->
            MangaStudyWord("関係ない", "かんけいない", "unrelated")
        })
        assertEquals("𠮷野", mismatch.precedingContext())
        assertNull(mismatch.studySurface)
        val longQuery = mangaMessage.replace("ニャだ", "ニ。だ")
        val fallback = requireNotNull(ReaderSelectionBridgePayload.fromJson(longQuery))
        assertEquals("𠮷野", fallback.precedingContext())
        assertEquals("アー", fallback.text)
    }

    @Test fun plainSelectionsDoNotInheritSpeakerLabelsOrOtherLines() {
        for (prefix in listOf("太郎\r", "太郎\n", "名\u0085", "名\u2028", "名\u2029", "— ", "－", "- ")) {
            val tap = ReaderSelectionData("なのか", prefix + "なのか", ReaderSelectionRect(0.0, 0.0, 1.0, 1.0),
                null, prefix.length)
            assertEquals("", tap.precedingContext())
        }
    }

    @Test fun joinedColumnsPreserveSourceWhenVerifiedLessonHasNormalizedKana() {
        val message = """
            {"text":"ﾀｲ", "sentence":"ﾀｲ", "sentenceOffset":0,
             "mangaBlockId":"b1", "mangaBubbleText":"ﾀｲ\r\nﾌﾟは", "mangaOffset":0, "mangaJoinedText":"ﾀｲﾌﾟは",
             "rect":{"x":12,"y":30,"width":24,"height":24}}
        """
        val tap = requireNotNull(ReaderSelectionBridgePayload.fromJson(message) { _, _, _ ->
            MangaStudyWord("タイプ", "たいぷ", "type")
        })
        assertEquals("タイプ", tap.studySurface)
        assertEquals("ﾀｲﾌﾟは", tap.text)
        assertEquals("ﾀｲﾌﾟは", tap.sentence)
    }
}
