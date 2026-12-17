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
        assertEquals(ordinary, ReaderSelectionBridgePayload.fromJson(mangaMessage) { _, _, _ -> null })
        val forged = mangaMessage.replace("アーニャだ", "アーニャね")
        assertEquals(ordinary, ReaderSelectionBridgePayload.fromJson(forged) { _, _, _ ->
            MangaStudyWord("アーニャ", "あーにゃ", "given name")
        })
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
