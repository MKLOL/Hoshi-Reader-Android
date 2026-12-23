package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import de.manhhao.hoshi.TransformGroup
import kotlinx.serialization.json.JsonPrimitive
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.sui.dictionary.JapaneseTap

private val verbTag = Regex("""(?:^|\s)(?:v1\S*|v5\S*|vs-\S+|vk|vz)(?=\s|$)""")
private val iAdjectiveTag = Regex("""(?:^|\s)adj-i(?:x)?(?=\s|$)""")

/** All popup tap sources share this path. Explicit searches and dictionary redirects stay literal. */
internal fun lookupTap(
    selection: ReaderSelectionData,
    settings: DictionarySettings,
    studySource: String?,
    lookup: (String, Int, Int) -> List<LookupResult>,
): List<LookupResult> {
    if (settings.maxResults <= 0) return emptyList()
    val scan = JapaneseTap.scan(selection.text, settings.scanLength)
    if (scan.isEmpty()) return emptyList()

    // Ranking needs the particle alternatives even with a one-row popup. Only
    // the two crowded する forms need a deeper probe, including before particles.
    fun probe(text: String): List<LookupResult> =
        lookup(text, JapaneseTap.searchDepth(text, settings.maxResults), settings.scanLength)
    val query = JapaneseTap.dictionaryQuery(scan)
    val hits = probe(query)
    val hint = selection.studySurface?.takeIf { it.isNotEmpty() && query.startsWith(JapaneseTap.dictionaryQuery(it)) }
    val rows = object : JapaneseTap.Rows<LookupResult> {
        override fun surface(row: LookupResult) = row.matched
        override fun term(row: LookupResult) = row.term.expression
        override fun trace(row: LookupResult) = row.process.joinToString("\n") { it.name }
        override fun hasTrace(row: LookupResult) = row.process.isNotEmpty()
        override fun scanLimit() = settings.scanLength
        override fun isVerbalNoun(row: LookupResult) =
            row.term.glossaries.any { " vs " in " ${it.definitionTags} " }
        override fun isNaAdjective(row: LookupResult) =
            row.term.glossaries.any { " adj-na " in " ${it.definitionTags} " }
        override fun isVerb(row: LookupResult) =
            row.term.glossaries.any { verbTag.containsMatchIn(it.definitionTags) }
        override fun isIAdjective(row: LookupResult) =
            row.term.glossaries.any { iAdjectiveTag.containsMatchIn(it.definitionTags) }
        override fun isName(row: LookupResult) =
            row.term.glossaries.any {
                JapaneseTap.isPersonName(it.dictName, it.definitionTags)
            }
        override fun lookup(text: String): List<LookupResult> = runCatching { probe(text) }.getOrDefault(emptyList())
    }
    val choice = JapaneseTap.select(scan, if (hint == null) selection.precedingContext() else "", hint, hits, rows)
    val reading = selection.studyReading
    val gloss = selection.studyMeaning
    // Mapping a partial dictionary hit back to the original kana is not a ranking decision.
    if ((choice == null || choice.originalOnly) && hint != null && studySource != null &&
        reading != null && gloss != null && JapaneseTap.useStudy(
            hint, reading, gloss, hits.firstOrNull()?.matched.orEmpty(), hits.firstOrNull()?.let(rows::trace).orEmpty(),
        )
    ) {
        // The popup interprets JSON as structured Yomitan content. A lesson is always plain text.
        val definition = GlossaryEntry(studySource, JsonPrimitive(gloss).toString(), "", "")
        val term = TermResult(hint, reading, "", arrayOf(definition), emptyArray(), emptyArray())
        val matched = JapaneseTap.originalPrefix(scan, hint)
        return (listOf(LookupResult(matched, hint, emptyArray(), term, 0)) + hits.inSource(scan)).take(settings.maxResults)
    }
    if (choice != null) {
        val base = choice.row
        val steps = choice.trace.split('\n').filter { it.isNotEmpty() }.map { name ->
            base.process.firstOrNull { it.name == name }
                ?: choice.auxiliary?.process?.firstOrNull { it.name == name }
                ?: TransformGroup(name, JapaneseTap.description(name))
        }
        val winner = LookupResult(choice.surface, base.deinflected, steps.toTypedArray(), base.term, base.preprocessorSteps)
        // A winner from a second query is a different object for an entry the first one may list too.
        val listed = hits.firstOrNull { it === base } ?: hits.firstOrNull {
            it.term.expression == base.term.expression && it.term.reading == base.term.reading
        }
        val others = hits.filterNot { it === listed }
        return (listOf(winner) + others.inSource(scan)).take(settings.maxResults)
    }
    return hits.inSource(scan).take(settings.maxResults)
}

/** Half-width and decomposed kana are looked up in composed form. Report the characters actually tapped. */
private fun List<LookupResult>.inSource(scan: String): List<LookupResult> = map { row ->
    val matched = JapaneseTap.originalPrefix(scan, row.matched)
    if (matched == row.matched) row
    else LookupResult(matched, row.deinflected, row.process, row.term, row.preprocessorSteps)
}
