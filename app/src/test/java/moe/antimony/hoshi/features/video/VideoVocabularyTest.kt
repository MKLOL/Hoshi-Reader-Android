package moe.antimony.hoshi.features.video

import de.manhhao.hoshi.*
import moe.antimony.hoshi.features.ai.parseMarkdown
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.reader.sentence.RubyAnnotation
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

    @Test fun irregularKuruInflectionsKeepTheHeadwordAndCheckCompoundReadings() = kotlinx.coroutines.runBlocking {
        for ((surface, reading) in listOf("来た" to "きた", "来て" to "きて", "来ない" to "こない",
                "持って来た" to "もってきた")) {
            val compound = surface.startsWith("持")
            val base = if (compound) "持って来る" else "来る"
            val kana = if (compound) "もってくる" else "くる"
            val row = VocabularyRow(surface, reading, "come", 0, readingColumn = 1)
            val native = hit(base, kana, surface)
            native.term.glossaries[0] = GlossaryEntry("dict", """["to come"]""", "vk", "")
            fun search(text: String, count: Int, scan: Int) =
                if (text == surface) listOf(native) else emptyList()
            val chosen = requireNotNull(videoWordHit(surface, null, row, DictionarySettings(), ::search))
            assertEquals(base, chosen.hit.term.expression)
            assertEquals(surface, chosen.hit.matched)
            val display = mapOf(1 to row).videoDictionaryForms(surface, DictionarySettings(), ::search)
            assertEquals(base, display.getValue(1)[0])
            assertEquals(kana, display.getValue(1)[1])
            val wrong = row.copy(reading = "み" + reading.drop(1))
            assertNull(videoWordHit(surface, null, wrong, DictionarySettings(), ::search))
            assertNull(videoWordHit(surface, null, row.copy(reading = reading + "な"), DictionarySettings(), ::search))
        }
        val row = VocabularyRow("行って", "いって", "go", 0)
        assertNull(videoWordHit(row.surface, null, row, DictionarySettings()) { input, _, _ ->
            if (input == row.surface) listOf(hit("行う", "おこなう", row.surface)) else emptyList()
        })
    }

    @Test fun ambiguousInflectionsKeepTheLessonTextAndAllowRankedTaps() = kotlinx.coroutines.runBlocking {
        fun verb(base: String, kana: String, surface: String) = hit(base, kana, surface).apply {
            term.glossaries[0] = GlossaryEntry("dict", """["dictionary gloss"]""", "v5u", "")
        }
        val settings = DictionarySettings()
        val said = VocabularyRow("いった", "いった", "said", 2, 1, 2)
        val sentence = "そういった"
        fun kana(text: String, count: Int, scan: Int) = listOf(
            verb("行く", "いく", "いった"), verb("言う", "いう", "いった"),
        )
        assertTrue(mapOf(1 to said).videoDictionaryForms(sentence, settings, ::kana).isEmpty())
        assertNotNull(videoWordHit(sentence, null, said, settings, ::kana))
        assertNotNull(videoWordHit(sentence, 2, said, settings, ::kana))

        val row = VocabularyRow("行って", null, "go", 0)
        fun kanji(text: String, count: Int, scan: Int) = listOf(
            verb("行う", "おこなう", text), verb("行く", "いく", text), verb("行く", "イク", text),
        )
        assertTrue(mapOf(1 to row).videoDictionaryForms(row.surface, settings, ::kanji).isEmpty())
        assertNotNull(videoWordHit(row.surface, null, row, settings, ::kanji))
        val known = mapOf(1 to row.copy(reading = "いって")).videoDictionaryForms(row.surface, settings, ::kanji)
        assertEquals("行く", known[1]?.get(0))
        val twoReadings = mapOf(1 to row).videoDictionaryForms(row.surface, settings, { text, _, _ ->
            listOf(verb("行く", "いく", text), verb("行く", "ゆく", text))
        })
        assertTrue(twoReadings.isEmpty())
    }

    @Test fun aSentenceTapCanSelectInsideAPhraseButCellTapsRequireTheFullPhrase() {
        val text = "学校の先生"
        val phrase = VocabularyRow(text, "がっこうのせんせい", "school teacher", 0)
        fun lookup(query: String, count: Int, scan: Int) = when {
            query.startsWith("学校") -> listOf(hit("学校", "がっこう"))
            query.startsWith("先生") -> listOf(hit("先生", "せんせい"))
            else -> emptyList()
        }
        assertNull(videoWordHit(text, null, phrase, DictionarySettings(), ::lookup))
        assertEquals("学校", videoWordHit(text, 0, phrase, DictionarySettings(), ::lookup)?.hit?.term?.expression)
        assertEquals("先生", videoWordHit(text, 3, phrase, DictionarySettings(), ::lookup)?.hit?.term?.expression)
        assertEquals(3, videoWordHit(text, 3, phrase, DictionarySettings(), ::lookup)?.offset)
    }

    @Test fun suppliedRubyMatchesOnlyTheTappedOccurrenceAndNeverWidensTheHit() {
        val text = "橋と橋"
        val ruby = listOf(RubyAnnotation(0, 1, "はし"), RubyAnnotation(2, 1, "キョウ"))
        fun choose(offset: Int) = videoWordHit(text, offset, null, DictionarySettings(), ruby) { _, _, _ ->
            listOf(hit("橋", "はし"), hit("橋", "きょう"))
        }
        assertEquals("はし", choose(0)?.hit?.term?.reading)
        assertEquals("きょう", choose(2)?.hit?.term?.reading)
        assertEquals(2, choose(2)?.offset)
        val compound = videoWordHit("橋本", 0, null, DictionarySettings(), ruby) { _, _, _ ->
            listOf(hit("橋本", "はしもと"), hit("橋", "はし"))
        }
        assertEquals("橋本", compound?.hit?.matched)
        for (offset in listOf(-1, 1, 2, 4, 5, Int.MAX_VALUE)) {
            assertNull(videoWordHit("𠮷 橋。", offset, null, DictionarySettings()) { _, _, _ -> error("Invalid tap") })
        }
    }

    @Test fun aWrongReadingInContextCannotBlockTheExactRowRetry() = kotlinx.coroutines.runBlocking {
        val row = VocabularyRow("行って", "おこなって", "perform", 0)
        fun search(text: String, count: Int, scan: Int) = when (text) {
            "行って" -> listOf(hit("行う", "おこなう", row.surface))
            else -> listOf(hit("行く", "いく", row.surface))
        }
        val form = mapOf(1 to row).videoDictionaryForms("行ってよ", DictionarySettings(), ::search)
        assertEquals("行う", form[1]?.get(0))
    }

    @Test fun aLiteralEntryAndAnInflectionMayCompeteWithoutRewritingTheLesson() = kotlinx.coroutines.runBlocking {
        val row = VocabularyRow("閉めない", "しめない", "do not lock", 0)
        val displayed = mapOf(1 to row).videoDictionaryForms(row.surface, DictionarySettings(), { _, _, _ ->
            listOf(hit("閉める", "しめる", row.surface), hit(row.surface, "しめない"))
        })
        assertTrue(displayed.isEmpty())
    }

    @Test fun structuredGlossesOmitExamplesAndRubyAndKeepSeparateDefinitions() {
        val entry = """[{"type":"structured-content","content":[
            {"tag":"ul","data":{"content":"glossary"},"content":[
                {"tag":"li","content":"to cross"},{"tag":"li","content":["to pass",{"tag":"rt","content":"ruby"},"over"]}]},
            {"tag":"div","content":"Example sentence"}]}]"""
        assertEquals("to cross · to pass over", entry.shortGloss())
        assertEquals("bridge · crossing", """["bridge","crossing"]""".shortGloss())
        assertEquals("Plain meaning", "  Plain   meaning  ".shortGloss())
        assertNull("[]".shortGloss())
        assertEquals("𠮷".repeat(179) + "…", "𠮷".repeat(182).shortGloss())
    }

    @Test fun queuedDictionaryRowMatchesTheHeadwordButSurfaceRowsRespectOccurrence() {
        val word = SavedWord("食べる", "たべる", "食べた", 3, "eat")
        val row = VocabularyRow("食べる", "タベル", "eat", null)
        assertTrue(row.queued(word))
        assertTrue(row.copy(reading = null).queued(word))
        assertFalse(row.copy(reading = "ちがう").queued(word))
        assertFalse(row.copy(surface = "見る").queued(word))
        assertTrue(row.copy(surface = "食べた", offset = 3).queued(word))
        assertFalse(row.copy(surface = "食べた", offset = 0).queued(word))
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
        val quoted = "> | Word | Meaning |\n> |---|---|\n> | 猫 | cat |"
        assertTrue(parseMarkdown(markdown + "\n\n" + quoted).videoVocabulary("私").isEmpty())
    }
}
