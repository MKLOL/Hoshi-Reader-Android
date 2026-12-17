package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import de.manhhao.hoshi.TransformGroup
import moe.antimony.hoshi.features.reader.ReaderSelectionBridgePayload
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class JapaneseBoundaryAssetTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun loadBundledModel() {
            loadJapaneseBoundaryAsset(
                open = { name -> File("../shared/sui-study-core/swift-dictionary", name).inputStream() },
                warn = { throw it },
            )
        }
    }

    private fun tap(text: String, left: String = "") = ReaderSelectionData(
        text, left + text, ReaderSelectionRect(0.0, 0.0, 1.0, 1.0), null, left.length,
    )

    private fun row(surface: String, term: String = surface, vararg steps: String, tags: String = "") =
        LookupResult(
            surface, term, steps.map { TransformGroup(it, "Native $it") }.toTypedArray(),
            TermResult(term, "", "", arrayOf(GlossaryEntry("Dictionary", "[]", tags, "")), emptyArray(), emptyArray()),
            0,
        )

    @Test fun sameSuffixCanStartWithAParticleOrACompleteWord() {
        val yes = row("はい")
        val particle = row("は")
        val rows = listOf(yes, particle)
        val calls = mutableListOf<String>()
        fun lookup(selection: ReaderSelectionData) =
            lookupTap(selection, DictionarySettings(), "Study") { text, _, _ ->
                calls.add(text)
                rows
            }
        val selection = tap("はいい人", "彼")
        val result = lookup(selection)
        assertSame(particle.term, result.first().term)
        assertSame(yes, result.last())
        assertSame(yes, lookup(tap("はいい人")).first())
        assertSame(yes, lookup(selection.copy(studySurface = "はい")).first())
        assertEquals(List(3) { "はいい人" }, calls)
    }

    @Test fun printedWrapLeavesTheNextWordAvailableForItsOwnTap() {
        val selection = requireNotNull(ReaderSelectionBridgePayload.fromJson("""
            {"text":"は", "sentence":"彼は", "sentenceOffset":1,
             "mangaBlockId":"b1", "mangaBubbleText":"彼は\nいい人", "mangaOffset":1,
             "mangaJoinedText":"はいい人", "rect":{"x":1,"y":2,"width":3,"height":4}}
        """))
        val particle = row("は")
        val results = lookupTap(selection, DictionarySettings(), null) { query, _, _ ->
            assertEquals("はいい人", query)
            listOf(row("はい"), particle)
        }
        assertEquals("は", results.first().matched)
        assertSame(particle.term, results.first().term)
    }

    @Test fun realSuruAnalysisWinsOverTheNounHomophoneAndKeepsItsTrace() {
        val noun = row("して", "仕手")
        val verb = row("して", "する", "-て")
        val result = lookupTap(tap("してくれる"), DictionarySettings(), null) { _, _, _ ->
            listOf(noun, verb, row("し"))
        }
        assertSame(verb.term, result.first().term)
        assertEquals("して", result.first().matched)
        assertSame(verb.process.single(), result.first().process.single())
        assertSame(noun, result[1])
    }

    @Test fun auxiliaryUsesTheSameLemmaAsTheExtendedHighlight() {
        val rare = row("行って", "行る", "-て")
        val common = row("行って", "行く", "-て")
        val hits = listOf(rare, common)
        val choices = lookupTap(tap("行ってもいいかな"), DictionarySettings(), null) { _, _, _ -> hits }
        assertSame(common.term, choices.first().term)
        assertEquals("行ってもいい", choices.first().matched)
        assertEquals(listOf("〜てもいい", "-て"), choices.first().process.map { it.name })
        assertSame(rare, choices[1])
        assertSame(rare, hits[0])
    }

    @Test fun emphasisRetainsTheNativeVerbAndStopsAtTheScanLimit() {
        val verb = row("やめて", "やめる", "-て")
        fun lookup(limit: Int) = lookupTap(tap("やめてーっ"), DictionarySettings(scanLength = limit), null) { _, _, _ ->
            listOf(verb)
        }.single()
        val extended = lookup(16)
        assertEquals("やめてーっ", extended.matched)
        assertSame(verb.term, extended.term)
        assertEquals(listOf("〜ーっ", "-て"), extended.process.map { it.name })
        assertTrue(extended.process.first().description.contains("emphatic"))
        assertSame(verb, lookup(5))
        val unrelated = row("エリ", "領")
        val name = lookupTap(tap("エリー"), DictionarySettings(), null) { _, _, _ ->
            listOf(unrelated)
        }
        assertSame(unrelated, name.single())
        // A long vowel alone must never turn an unrelated short hit into a longer word.
        val partial = row("アリ", "蟻")
        assertSame(partial, lookupTap(tap("アリー"), DictionarySettings(), null) { _, _, _ ->
            listOf(partial)
        }.single())
    }

    @Test fun onlyAVerbalNounCanTriggerAnExtraSuruLookup() {
        val queries = mutableListOf<String>()
        fun lookup(tags: String) = lookupTap(tap("練習しましたよ"), DictionarySettings(), null) { query, _, _ ->
            queries.add(query)
            if (query == "練習しましたよ") listOf(row("練習", tags = tags))
            else listOf(row("しました", "する", "-た", "-ます"))
        }.first()
        assertEquals("練習", lookup("n").matched)
        assertEquals(listOf("練習しましたよ"), queries)
        queries.clear()
        val result = lookup("n vs")
        assertEquals("練習しました", result.matched)
        assertEquals("練習", result.term.expression)
        assertEquals(listOf("-た", "-ます", "〜する"), result.process.map { it.name })
        assertEquals(listOf("練習しましたよ", "しましたよ"), queries)
    }

    @Test fun suruHomophonesAllowDeeperSearchEvenWithFollowingParticles() {
        val noun = row("勉強", tags = "n vs")
        for (form in listOf("しよう", "したい")) {
            val suru = row(form, "する", if (form == "しよう") "volitional" else "-たい")
            val decoys = List(22) { row(form, "使用") }
            val input = "勉強" + form + "と思う"
            val limits = mutableListOf<Int>()
            val results = lookupTap(tap(input), DictionarySettings(maxResults = 2), null) { query, depth, _ ->
                limits += depth
                if (query == input) listOf(noun) else (decoys + suru).take(depth)
            }
            assertEquals(listOf(16, 64), limits)
            assertEquals("勉強$form", results.single().matched)
            assertSame(suru.process.single(), results.single().process.first())
        }
    }
    @Test fun directSuruProbeCanChooseADeepHitWithoutExceedingTheDisplayLimit() {
        for ((form, trace) in listOf("しよう" to "volitional", "したい" to "-たい")) {
            val suru = row(form, "する", trace)
            val decoys = List(26) { row(form, if (form == "しよう") "使用" else "死体") }
            val calls = mutableListOf<String>()
            val results = lookupTap(tap(form + "と思う。"), DictionarySettings(maxResults = 1), null) { query, depth, _ ->
                calls += query
                (decoys + suru).take(depth)
            }
            assertEquals(listOf(form + "と思う"), calls)
            assertSame(suru.term, results.single().term)
            assertSame(suru.process.single(), results.single().process.single())
        }
    }

    @Test fun finiteEndingsRequireAnActualVerbOrIAdjectiveTag() {
        fun read(base: String, tags: String): String =
            lookupTap(tap(base + "のか？"), DictionarySettings(), null) { _, _, _ ->
                listOf(row(base, tags = tags))
            }.single().matched
        for ((base, tag) in listOf(
            "食べる" to "v1", "去る" to "v5r", "信ずる" to "vz", "来る" to "vk",
            "勉強する" to "vs-i", "悪い" to "adj-i", "良い" to "adj-ix",
        )) {
            assertEquals(base + "のか", read(base, "other $tag vt"))
        }
        assertEquals("仕事する", read("仕事する", "vs"))
        assertEquals("出会い", read("出会い", "n"))
    }
}
