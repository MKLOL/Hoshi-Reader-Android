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
    private fun mangaTap(offset: Int): ReaderSelectionData {
        val line = "しおりをありがとう"
        return requireNotNull(ReaderSelectionBridgePayload.fromJson("""
            {"text":"${line.drop(offset)}","sentence":"$line。","sentenceOffset":$offset,
             "mangaBlockId":"p0b2","mangaSelectionSequence":1,"mangaLoadSequence":1,
             "mangaBubbleText":"$line。","mangaOffset":$offset,
             "rect":{"x":1,"y":2,"width":3,"height":4}}
        """))
    }

    @Test fun mangaTapsInsideAKanaWordOpenTheWholeWordInOneQuery() {
        val options = LookupPopupOptions(isVertical = true)
        for (offset in 0..2) {
            val calls = mutableListOf<String>()
            val tap = mangaTap(offset)
            val (item, count) = requireNotNull(createLookupPopupItem(tap, options, emptyMap()) { query, _, _ ->
                calls += query
                listOf(hit("しおり", "栞", "しおり"))
            })
            assertEquals(listOf(if (offset == 0) "しおりをありがとう" else "しおり"), calls)
            assertEquals("しおり".take(offset), item.state.mangaPrefix)
            assertEquals(3, count)
            assertEquals(0, item.state.ankiContext.sentenceOffset)
            assertEquals("しおりをありがとう。", item.state.ankiContext.sentence)
            val repeat = popupFromResults(tap, options, emptyMap(), item.state.results, item.state.mangaPrefix)
            assertEquals(item.state.ankiContext, repeat?.first?.state?.ankiContext)
            assertEquals(item.state.mangaPrefix, repeat?.first?.state?.mangaPrefix)
        }
    }

    @Test fun mangaWordExpansionUsesVerifiedParagraphOffsetsAtTheStartOfANewColumn() {
        val options = LookupPopupOptions(isVertical = true)
        fun tap(before: String, joined: String? = null): ReaderSelectionData {
            val source = before + "りをありがとう。"
            return requireNotNull(ReaderSelectionBridgePayload.fromJson("""
                {"text":"りをありがとう","sentence":"りをありがとう。","sentenceOffset":0,
                 "mangaBlockId":"p0b2","mangaSelectionSequence":1,"mangaLoadSequence":1,
                 "mangaBubbleText":${JsonPrimitive(source)},"mangaOffset":${before.length},
                 "mangaJoinedText":${JsonPrimitive(joined)},"rect":{"x":1,"y":2,"width":3,"height":4}}
            """))
        }
        for (wrap in listOf("\n", "\r\n")) {
            val selection = tap("前。し${wrap}お$wrap")
            val (item, count) = requireNotNull(createLookupPopupItem(selection, options, emptyMap()) { query, _, _ ->
                assertEquals("しおり", query)
                listOf(hit("しおり", "栞", "しおり"))
            })
            assertEquals("しお", item.state.mangaPrefix)
            assertEquals(3, count)
            assertEquals(0, item.state.ankiContext.sentenceOffset)
            assertEquals("しおりをありがとう。", item.state.ankiContext.sentence)
            assertEquals(null, tap("しお$wrap$wrap").mangaOcrTap)
            assertEquals(null, tap("しお$wrap", "りをありがとう別").mangaOcrTap)
        }
    }

    @Test fun mangaWordExpansionRequiresAnExactHitAndRespectsLessonsParticlesAndScanLimit() {
        val options = LookupPopupOptions(isVertical = true)
        val tap = mangaTap(2)
        fun queries(selection: ReaderSelectionData, limit: Int = 16): List<String> {
            val calls = mutableListOf<String>()
            val (item, count) = requireNotNull(createLookupPopupItem(
                selection, options.copy(dictionarySettings = DictionarySettings(scanLength = limit)), emptyMap(),
            ) { query, _, _ ->
                calls += query
                val short = query.take(1)
                listOf(hit(short, short, short))
            })
            assertEquals(1, count)
            assertEquals("", item.state.mangaPrefix)
            assertEquals(selection.sentenceOffset, item.state.ankiContext.sentenceOffset)
            return calls
        }
        assertEquals(listOf("しおり", "りをありがとう"), queries(tap))
        assertEquals(listOf("りを"), queries(tap, 2))
        assertEquals(listOf("りをありがとう"), queries(tap.copy(studySurface = "り")))
        assertEquals(listOf("をありがとう"), queries(mangaTap(3)))
        assertEquals(listOf("りをありがとう"), queries(tap.copy(mangaOcrTap = null)))
        assertEquals(listOf("りをありがとう"), queries(tap.copy(sentence = "別のりをありがとう。")))
    }

    @Test
    fun speechRegistersAreNotNameTags() {
        val common = hit("妹", "妹", "いもうと")
        for (register in listOf("fem", "masc")) {
            val speech = TermResult("妹", "いも", "", arrayOf(GlossaryEntry("JMdict", "[]", "n $register", "")),
                emptyArray(), emptyArray())
            val archaic = LookupResult("妹", "妹", emptyArray(), speech, 0)
            val results = lookupTap(selection("妹ちゃん"), DictionarySettings(), null) { _, _, _ ->
                listOf(common, archaic)
            }
            assertSame(common, results.first())
            assertEquals("妹", results.first().matched)
        }
    }

    @Test
    fun decimalAndGroupingMarksDoNotSplitTheDictionaryQuery() {
        for (form in listOf("2.5次元", "1,000円", "３．５")) {
            val row = hit(form, form, "")
            val queries = mutableListOf<String>()
            val results = lookupTap(selection("$form。後"), DictionarySettings(), null) { query, _, _ ->
                queries += query
                listOf(row)
            }
            assertEquals(listOf(form), queries)
            assertSame(row, results.single())
        }
    }

    @Test
    fun aWinnerFromASecondQueryReplacesItsOwnEntry() {
        val imperative = hit("聞いてよ", "聞く", "きく", "imperative", "-いる", "-て")
        val homograph = hit("聞いてよ", "聞く", "かく")
        val results = lookupTap(selection("聞いてよかった"), DictionarySettings(), null) { query, _, _ ->
            if (query == "聞いて") listOf(hit("聞いて", "聞く", "きく", "-て")) else listOf(imperative, homograph)
        }
        assertEquals(listOf("聞いて" to "きく", "聞いてよ" to "かく"), results.map { it.matched to it.term.reading })
    }

    @Test
    fun everyEntryReportsTheHalfWidthCharactersThatWereTapped() {
        val results = lookupTap(selection("ｶﾞﾗｽを"), DictionarySettings(), null) { _, _, _ ->
            listOf(hit("ガラス", "ガラス", "ガラス"), hit("ガラス", "硝子", "ガラス"), hit("ガ", "蛾", "ガ"))
        }
        assertEquals(listOf("ｶﾞﾗｽ", "ｶﾞﾗｽ", "ｶﾞ"), results.map { it.matched })
    }

    private fun selection(text: String, hint: String? = null) = ReaderSelectionData(
        text = text,
        sentence = text,
        rect = ReaderSelectionRect(0.0, 0.0, 1.0, 1.0),
        normalizedOffset = null,
        studySurface = hint,
    )

    @Test
    fun voicingMarksUseComposedQueriesAndHighlightTheOriginalSource() {
        for (word in listOf("なんた\u3099よ", "なんたﾞよ")) {
            val calls = mutableListOf<String>()
            val (popup, count) = requireNotNull(createLookupPopupItem(
                selection("$word。後"), LookupPopupOptions(isVertical = false), emptyMap(),
            ) { query, _, _ ->
                calls += query
                listOf(hit("なんだ", "なんだ", "なんだ"))
            })
            assertEquals(listOf("なんだよ"), calls)
            assertEquals(word.length, count)
            assertEquals(word, popup.state.results.first().matched)
            assertEquals("なんだ＋よ", popup.state.results.first().process.first().name)
        }
    }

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
        assertEquals(listOf(Triple(text, 16, 10)), queries)
        queries.clear()
        val result = resolve("練習しました", verb)
        assertEquals(listOf(Triple(text, 16, 10), Triple("しました", 16, 10)), queries)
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
    fun honorificsUseOnlyNativeNameHitsAndKeepTheOriginalDictionaryAlternative() {
        val prefix = hit("のび", "伸び", "のび")
        val text = selection("のび太くん！")
        fun lookup(vararg rows: LookupResult) = lookupTap(text, DictionarySettings(), null) { _, _, _ -> rows.toList() }
        assertSame(prefix, lookup(prefix).single())
        val plain = hit("のび太", "のび太", "のびた")
        assertSame(plain, lookup(plain).single())
        for (definition in listOf(
            GlossaryEntry("jMneDict [2026]", "[]", "masc", ""),
            GlossaryEntry("Local", "[]", "n given masc", ""),
        )) {
            val term = TermResult("のび太", "のびた", "", arrayOf(definition), emptyArray(), emptyArray())
            val native = LookupResult("のび太", "のび太", emptyArray(), term, 0)
            val results = lookup(plain, native, prefix)
            assertEquals("のび太くん", results.first().matched)
            assertSame(term, results.first().term)
            assertEquals("〜くん", results.first().process.single().name)
            assertSame(plain, results[1])
            assertSame(prefix, results.last())
            val full = hit("のび太くん", "のび太くん", "のびたくん")
            assertSame(full, lookup(full, native).first())
        }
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

    @Test fun dictionaryScansStopAtPunctuationWhileTheMiningSentenceStaysIntact() {
        val word = hit("やめて", "やめる", "やめる", "-て")
        for (ending in listOf("。", "！？", "? next", " 閉じる", "\n次", "　後", "」")) {
            val query = "やめてー" + ending
            val input = selection(query).copy(sentence = "もう" + query, sentenceOffset = 2)
            val calls = mutableListOf<String>()
            val (popup, count) = requireNotNull(createLookupPopupItem(input, LookupPopupOptions(isVertical = false), emptyMap()) { text, _, _ ->
                calls.add(text)
                listOf(word)
            })
            assertEquals(listOf("やめてー"), calls)
            assertEquals("やめてー", popup.state.results.single().matched)
            assertEquals("やめてー".length, count)
            assertEquals(input.sentence, popup.state.ankiContext.sentence)
            assertEquals(2, popup.state.ankiContext.sentenceOffset)
        }
    }

    @Test fun leadingBoundaryCannotSelectTheFollowingWord() {
        for (query in listOf("。次", "\n次", "　次", "")) {
            var calls = 0
            val results = lookupTap(selection(query), DictionarySettings(), null) { _, _, _ ->
                calls++
                emptyList()
            }
            assertTrue(results.isEmpty())
            assertEquals(0, calls)
        }
    }

    @Test fun lookupCapsTheScanAndTheDisplayedRowsIndependently() {
        val rows = List(40) { hit("𠮷野", "𠮷野", "よしの") }
        for (limit in listOf(1, 4, 16, 30)) {
            val settings = DictionarySettings(maxResults = limit, scanLength = 2)
            val shown = lookupTap(selection("𠮷野です。"), settings, null) { query, depth, length ->
                assertEquals("𠮷野", query)
                assertEquals(2, length)
                assertEquals(maxOf(limit, 16), depth)
                rows.take(depth)
            }
            assertEquals(limit, shown.size)
            assertSame(rows.first(), shown.first())
        }
    }

    @Test fun oneDisplayedResultStillEnablesParticleRecovery() {
        val truncated = List(16) { hit("はいろ", "廃炉", "はいろ") }
        val queries = mutableListOf<String>()
        val rows = lookupTap(selection("はいろいろ", "は"), DictionarySettings(maxResults = 1), "Study") { query, depth, _ ->
            queries.add(query)
            if (query == "は") listOf(hit("は", "は", "は")) else truncated.take(depth)
        }
        assertEquals(listOf("はいろいろ", "は"), queries)
        assertEquals("は", rows.single().matched)
    }

    @Test fun onlyTheWinningAuxiliaryCanSupplyItsTraceDescription() {
        val stem = hit("食べ", "食べる", "たべる", "continuative")
        val other = hit("終わった", "始める", "はじめる", "-た")
        val winning = hit("終わった", "終わる", "おわる", "-た")
        val result = lookupTap(selection("食べ終わったね"), DictionarySettings(), null) { text, _, _ ->
            if (text.startsWith("終わった")) listOf(other, winning) else listOf(stem)
        }.first()
        assertEquals("食べ終わった", result.matched)
        assertSame(winning.process.single(), result.process.first())
    }

    @Test fun onlyPersonalNameTagsCanExtendNamesBeforeHonorifics() {
        val common = hit("東京", "東京", "とうきょう")
        for (tag in listOf("place", "company", "station", "work", "product", "organization", "unclass", "")) {
            val term = TermResult("東京", "とうきょう", "",
                arrayOf(GlossaryEntry("JMnedict [fixture]", "[]", tag, "")), emptyArray(), emptyArray())
            val row = LookupResult("東京", "東京", emptyArray(), term, 0)
            val result = lookupTap(selection("東京さん"), DictionarySettings(), null) { _, _, _ -> listOf(common, row) }
            assertSame(common, result.first())
        }
        val person = TermResult("太郎", "たろう", "",
            arrayOf(GlossaryEntry("JMnedict", "[]", "masc", "")), emptyArray(), emptyArray())
        val row = LookupResult("太郎", "太郎", emptyArray(), person, 0)
        fun tap(text: String) = lookupTap(selection(text), DictionarySettings(), null) { _, _, _ -> listOf(row) }.first()
        assertEquals("太郎さん", tap("太郎さんは").matched)
        assertEquals("太郎", tap("太郎さんぽ").matched)
    }

    @Test fun fallbackRetainsTheExactSourceSpanWhenTheLessonUsesNormalizedKana() {
        for ((source, surface) in listOf("ﾀｲﾌﾟ" to "タイプ", "か\u3099っ" to "がっ")) {
            val tap = selection(source + "を", surface).copy(studyReading = surface, studyMeaning = "test word")
            for (hits in listOf(emptyList(), listOf(hit(surface.take(1), "別", "べつ")))) {
                val first = lookupTap(tap, DictionarySettings(), "Lesson") { _, _, _ -> hits }.first()
                assertEquals(source, first.matched)
                assertEquals(surface, first.term.expression)
                assertEquals("Lesson", first.term.glossaries.single().dictName)
            }
        }
    }
}
