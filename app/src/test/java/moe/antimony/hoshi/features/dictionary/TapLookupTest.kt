package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import de.manhhao.hoshi.TransformGroup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.features.reader.ReaderSelectionBridgePayload
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TapLookupTest {
    private fun selection(text: String, hint: String? = null) = ReaderSelectionData(
        text = text,
        sentence = text,
        rect = ReaderSelectionRect(0.0, 0.0, 1.0, 1.0),
        normalizedOffset = null,
        studySurface = hint,
    )

    // Supply the native rows in dictionary order. Selection, grammar and popup serialization are real.
    private fun hit(matched: String, term: String, reading: String, vararg trace: String) = LookupResult(
        matched, term, trace.map { TransformGroup(it, "Dictionary explanation for $it") }.toTypedArray(),
        TermResult(
            term, reading, "", arrayOf(GlossaryEntry("Fixture", "[\"$term\"]", "", "")),
            emptyArray(), emptyArray(),
        ),
        0,
    )

    @Test
    fun unannotatedColumnWrapKeepsTheVerbAndStopsBeforeTheNextParticleWithOneLookup() {
        val selection = requireNotNull(ReaderSelectionBridgePayload.fromJson("""
            {"text":"しない", "sentence":"しない", "sentenceOffset":0,
             "mangaBlockId":"b1", "mangaBubbleText":"しない\nでくださいね。", "mangaOffset":0,
             "mangaJoinedText":"しないでくださいね", "rect":{"x":1,"y":2,"width":3,"height":4}}
        """))
        val verb = hit("しない", "する", "する", "negative")
        val calls = mutableListOf<String>()
        val (popup, count) = requireNotNull(
            createLookupPopupItem(selection, LookupPopupOptions(isVertical = true), emptyMap()) { query, _, _ ->
                calls += query
                listOf(verb)
            },
        )
        assertEquals(listOf("しないでくださいね"), calls)
        val result = popup.state.results.first()
        assertEquals("しないでください".length, count)
        assertEquals("しないでください", result.matched)
        assertEquals("する", result.term.expression)
        assertEquals(listOf("〜ないでください", "negative"), result.process.map { it.name })
        assertEquals("しないでくださいね。", popup.state.ankiContext.sentence)
    }

    @Test
    fun negativeRequestUsesTheVerbGlossAndHighlightsOnlyThroughTheRequest() {
        val noun = hit("しない", "市内", "しない")
        val verb = hit("しない", "する", "する", "negative")
        val (popup, count) = requireNotNull(
            createLookupPopupItem(
                selection("しないでくださいね。"),
                LookupPopupOptions(isVertical = true),
                emptyMap(),
            ) { _, _, _ -> listOf(noun, verb) },
        )
        val results = popup.state.results
        assertEquals("しないでください".length, count)
        assertEquals(2, results.size)
        val winner = results.first()
        assertSame(verb.term, winner.term)
        assertEquals("する", winner.deinflected)
        assertSame(noun, results.last())
        assertEquals("しない", verb.matched)
        val entry = Json.parseToJsonElement(LookupPopupHtml.entryJsonString(winner)).jsonObject
        assertEquals("しないでください", entry.getValue("matched").jsonPrimitive.content)
        val steps = entry.getValue("deinflectionTrace").jsonArray.map { it.jsonObject }
        assertEquals(listOf("negative", "〜ないでください"), steps.map { it.getValue("name").jsonPrimitive.content })
        assertEquals(verb.process.single().description, steps.first().getValue("description").jsonPrimitive.content)
        assertTrue(steps.last().getValue("description").jsonPrimitive.content.contains("request"))
    }

    @Test
    fun spokenObligationFindsTheProductiveVerbBelowTheLiteralPhrase() {
        val phrase = hit("行かなくちゃ", "行かなくちゃ", "いかなくちゃ")
        val verb = hit("行かなく", "行く", "いく", "-く", "negative")
        val results = lookupTap(selection("行かなくちゃならないよ"), DictionarySettings(), null) { _, _, _ ->
            listOf(phrase, verb)
        }
        assertEquals("行かなくちゃならない", results.first().matched)
        assertSame(verb.term, results.first().term)
        assertEquals(listOf("〜ならない", "〜なくちゃ", "negative"), results.first().process.map { it.name })
        assertSame(phrase, results.last())
    }

    @Test
    fun copulasAndContrastiveParticlesDoNotTurnNegativesIntoRequests() {
        val negative = hit("食べない", "食べる", "たべる", "negative")
        for (ending in listOf("です", "でした", "でしょう", "でも", "では")) {
            val result = lookupTap(selection("食べない$ending"), DictionarySettings(), null) { _, _, _ -> listOf(negative) }
            assertSame(ending, negative, result.single())
        }
    }

    @Test
    fun vocabularyCanSplitALiteralButCannotCutOffAnInflectedVerb() {
        val phrase = hit("である", "である", "である")
        val particle = hit("で", "で", "で")
        val hits = listOf(phrase, particle)
        val settings = DictionarySettings()
        val split = lookupTap(selection("である人", "で"), settings, "Study") { _, _, _ -> hits }
        assertEquals("で", split.first().matched)
        assertSame(particle.term, split.first().term)
        assertSame(phrase, split.last())
        assertEquals(hits, lookupTap(selection("である人"), settings, null) { _, _, _ -> hits })

        val past = hit("読んでいた", "読む", "よむ", "-た", "-いる", "-て")
        val result = lookupTap(selection("読んでいたよ", "読ん"), settings, "Study") { _, _, _ -> listOf(past) }
        assertSame(past, result.single())
    }

    @Test
    fun politePastLeavesShitaForTheNextTapWhenTheLessonIdentifiesTheParticle() {
        val particle = hit("で", "で", "で")
        val copula = hit("です", "です", "です")
        val verb = hit("した", "する", "する", "-た")
        val rows = mapOf("でした" to particle, "です" to copula, "した" to verb)
        fun tap(text: String, hint: String?) =
            lookupTap(selection(text, hint), DictionarySettings(), null) { query, _, _ ->
                listOf(rows.getValue(query))
            }.first()

        val text = "でした"
        val whole = tap(text, null)
        assertEquals(text, whole.matched)
        assertSame(copula.term, whole.term)
        assertEquals("〜でした", whole.process.single().name)
        val first = tap(text, "で")
        assertSame(particle, first)
        assertSame(verb, tap(text.removePrefix(first.matched), "した"))
    }

    @Test
    fun verbalNounRequiresBothTheStudySpanAndAnExactSuruDerivation() {
        val noun = hit("練習", "練習", "れんしゅう")
        val verb = hit("しました", "する", "する", "-た", "-ます")
        val text = "練習しましたよ"
        val settings = DictionarySettings(maxResults = 4, scanLength = 10)
        val queries = mutableListOf<Triple<String, Int, Int>>()
        fun resolve(hint: String?, suffix: LookupResult) =
            lookupTap(selection(text, hint), settings, "Study") { query, limit, length ->
                queries.add(Triple(query, limit, length))
                listOf(if (query == text) noun else suffix)
            }.single()

        assertSame(noun, resolve(null, verb))
        assertEquals(listOf(Triple(text, 4, 10)), queries)
        queries.clear()
        val result = resolve("練習しました", verb)
        assertEquals(listOf(Triple(text, 4, 10), Triple("しました", 4, 10)), queries)
        assertEquals("練習しました", result.matched)
        assertSame(noun.term, result.term)
        assertEquals(listOf("-た", "-ます", "〜する"), result.process.map { it.name })
        assertSame(noun, resolve("練習しました", hit("しま", "島", "しま")))
        assertSame(noun, resolve("練習しました", hit("しました", "占む", "しむ", "-た", "short causative")))
    }

    @Test
    fun clippedVolitionalUsesTheVerifiedFullVerbWithoutInventingATrailingKana() {
        val partial = hit("行", "行", "ぎょう")
        val verb = hit("行こう", "行く", "いく", "volitional")
        val result = lookupTap(selection("行こ！", "行こ"), DictionarySettings(maxResults = 1), "Study") { text, _, _ ->
            if (text == "行こう") listOf(verb) else listOf(partial)
        }.single()
        assertEquals("行こ", result.matched)
        assertSame(verb.term, result.term)
        assertEquals(listOf("〜う省略", "volitional"), result.process.map { it.name })
    }

    @Test
    fun namesWorkWithoutStudyAndKeepTheSuffixAndOriginalDictionaryAlternative() {
        val prefix = hit("のび", "伸び", "のび")
        var queries = 0
        val hits = lookupTap(selection("のび太くん！"), DictionarySettings(), null) { _, _, _ ->
            queries++
            listOf(prefix)
        }
        assertEquals(1, queries)
        assertEquals("のび太くん", hits.first().matched)
        assertEquals("のび太", hits.first().term.expression)
        assertEquals("のびた", hits.first().term.reading)
        assertEquals("HoshiNames", hits.first().term.glossaries.single().dictName)
        assertEquals("〜くん", hits.first().process.single().name)
        assertSame(prefix, hits.last())
        val full = hit("のび太くん", "のび太くん", "のびたくん")
        assertSame(full, lookupTap(selection("のび太くん"), DictionarySettings(), null) { _, _, _ -> listOf(full) }.first())
        val partial = lookupTap(selection("のび太くん"), DictionarySettings(scanLength = 2), null) { _, _, _ ->
            listOf(prefix)
        }
        assertSame(prefix, partial.first())
    }

    @Test
    fun noLessonExtensionsUseTheRealLemmaAndKeepTheDictionaryTrace() {
        val verb = hit("読んだ", "読む", "よむ", "-た")
        val result = lookupTap(selection("読んだことがある"), DictionarySettings(), null) { _, _, _ -> listOf(verb) }.first()
        assertSame(verb.term, result.term)
        assertEquals("読んだこと", result.matched)
        assertEquals(listOf("〜こと", "-た"), result.process.map { it.name })
        assertSame(verb.process.single(), result.process.last())
        assertSame(verb, lookupTap(selection("読んだことば"), DictionarySettings(), null) { _, _, _ -> listOf(verb) }.first())
        val word = hit("んだ", "んだ", "んだ")
        val tentative = lookupTap(selection("んだろう"), DictionarySettings(), null) { _, _, _ -> listOf(word) }.first()
        assertEquals("んだろう", tentative.matched)
        assertTrue(tentative.process.isNotEmpty())
    }

    @Test
    fun studyNameKeepsTheWholePlainTextMeaningAndTheDictionaryAlternative() {
        val partial = hit("順", "順", "じゅん")
        val meaning = """[{"tag":"span","content":"Junpei"}]"""
        val word = selection("順平が", "順平").copy(studyReading = "じゅんぺい", studyMeaning = meaning)
        val settings = DictionarySettings()
        val results = lookupTap(word, settings, "Lesson") { _, _, _ -> listOf(partial) }
        val name = results.first()
        assertEquals("順平", name.matched)
        assertEquals("順平", name.term.expression)
        assertEquals("じゅんぺい", name.term.reading)
        val gloss = name.term.glossaries.single()
        assertEquals("Lesson", gloss.dictName)
        assertEquals(JsonPrimitive(meaning), Json.parseToJsonElement(gloss.glossary))
        assertSame(partial, results.last())
        assertSame(partial, lookupTap(word, settings, null) { _, _, _ -> listOf(partial) }.single())
        assertSame(partial, lookupTap(word, DictionarySettings(scanLength = 1), "Lesson") { _, _, _ -> listOf(partial) }.single())
        val full = hit("順平", "順平", "じゅんぺい")
        assertSame(full, lookupTap(word, settings, "Lesson") { _, _, _ -> listOf(full) }.single())
    }

    @Test
    fun exactLessonSeparatesAnUnrelatedInflectionButKeepsRealVerbs() {
        fun resolve(text: String, hint: String, vararg rows: LookupResult) =
            lookupTap(selection(text, hint), DictionarySettings(), "Study") { _, _, _ -> rows.toList() }.first()
        val literal = hit("そんな", "そんな", "そんな")
        assertSame(literal.term, resolve("そんな気持ち", "そんな",
            hit("そんな気", "反る", "そる", "-げ", "n-slang", "negative"), literal).term)
        val verb = hit("いない", "いる", "いる", "negative")
        val selected = resolve("いないよ", "い", hit("いない", "以内", "いない"), verb, hit("い", "胃", "い"))
        assertSame(verb.term, selected.term)
        assertEquals("いない", selected.matched)
        assertEquals("negative", selected.process.single().name)
        val obligation = hit("ならない", "ならない", "ならない")
        assertSame(obligation.term, resolve("ならないよ", "なら", obligation, hit("なら", "なら", "なら")).term)
    }

    @Test
    fun capsOnlyTriggerAnExtraQueryWhenTheExactParticleIsMissing() {
        val truncated = List(16) { hit("はいろ", "廃炉", "はいろ") }
        val calls = mutableListOf<String>()
        val split = lookupTap(selection("はいろいろ", "は"), DictionarySettings(), "Study") { query, _, _ ->
            calls.add(query)
            if (query == "は") listOf(hit("は", "は", "は")) else truncated
        }
        assertEquals(listOf("はいろいろ", "は"), calls)
        assertEquals("は", split.first().matched)
        assertEquals(16, split.size)
    }

    @Test
    fun compoundKeepsSuffixInflectionAndExplanations() {
        val stem = hit("食べ", "食べる", "たべる", "continuative")
        val suffix = hit("終わった", "終わる", "おわる", "-た")
        val result = lookupTap(selection("食べ終わったね", "食べ終わった"), DictionarySettings(), null) { text, _, _ ->
            listOf(if (text == "終わった") suffix else stem)
        }.first()
        assertSame(stem.term, result.term)
        assertEquals("食べ終わった", result.matched)
        assertEquals(listOf("-た", "〜終わる", "continuative"), result.process.map { it.name })
        assertEquals(suffix.process.single().description, result.process.first().description)
    }

    @Test
    fun noPlaceholderMeaningsAndNoReplacementOfATrueInflection() {
        val partial = hit("ふ", "賻", "ふ")
        fun resolve(text: String, gloss: String, base: LookupResult) =
            lookupTap(selection(text, text).copy(studyReading = text, studyMeaning = gloss),
                DictionarySettings(), "Study") { _, _, _ -> listOf(base) }.first()
        assertSame(partial, resolve("ふぅ", "gloss unavailable", partial))
        assertEquals("ふぅ", resolve("ふぅ", "phew", partial).matched)
        val verb = hit("やってる", "やる", "やる", "-いる", "-て")
        assertSame(verb, resolve("やってるから", "because I am doing", verb))
        val drawn = resolve("やってるー", "doing", verb)
        assertEquals(listOf("〜ー", "-いる", "-て"), drawn.process.map { it.name })
    }
}
