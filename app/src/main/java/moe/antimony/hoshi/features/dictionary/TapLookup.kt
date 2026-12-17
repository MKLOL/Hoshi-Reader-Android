package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import de.manhhao.hoshi.TransformGroup
import kotlinx.serialization.json.JsonPrimitive
import moe.antimony.hoshi.features.reader.ReaderSelectionData

private val auxiliaryVerbs = setOf("する", "終わる", "始める", "続ける")

/** All popup tap sources share this path. Explicit searches and dictionary redirects stay literal. */
internal fun lookupTap(
    selection: ReaderSelectionData,
    settings: DictionarySettings,
    studySource: String?,
    lookup: (String, Int, Int) -> List<LookupResult>,
): List<LookupResult> {
    val text = selection.text
    val hits = lookup(text, settings.maxResults, settings.scanLength)
    val scan = text.substring(0, text.offsetByCodePoints(0, minOf(settings.scanLength, text.codePointCount(0, text.length))))
    val hint = selection.studySurface?.takeIf { it.isNotEmpty() && scan.startsWith(it) }
    var auxiliary: List<LookupResult> = emptyList()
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
        override fun lookup(text: String): List<LookupResult> =
            runCatching { lookup(text, settings.maxResults, settings.scanLength) }.getOrDefault(emptyList())
                .also { auxiliary = it }
    }
    val choice = JapaneseTap.select(scan, if (hint == null) selection.precedingContext() else "", hint, hits, rows)
    if (choice != null) {
        val base = choice.row
        val steps = choice.trace.split('\n').filter { it.isNotEmpty() }.map { name ->
            base.process.firstOrNull { it.name == name }
                ?: auxiliary.firstOrNull { it.term.expression in auxiliaryVerbs }?.process?.firstOrNull { it.name == name }
                ?: TransformGroup(name, JapaneseTap.description(name))
        }
        val winner = LookupResult(choice.surface, base.deinflected, steps.toTypedArray(), base.term, base.preprocessorSteps)
        return (listOf(winner) + hits.filterNot { it === base }).take(settings.maxResults)
    }
    val reading = selection.studyReading
    val gloss = selection.studyMeaning
    if (hint != null && studySource != null && reading != null && gloss != null &&
        hint.length > (hits.firstOrNull()?.matched?.length ?: 0) && JapaneseTap.useStudy(
            hint, reading, gloss, hits.firstOrNull()?.matched.orEmpty(), hits.firstOrNull()?.let(rows::trace).orEmpty(),
        )
    ) {
        // The popup interprets JSON as structured Yomitan content. A lesson is always plain text.
        val definition = GlossaryEntry(studySource, JsonPrimitive(gloss).toString(), "", "")
        val term = TermResult(hint, reading, "", arrayOf(definition), emptyArray(), emptyArray())
        return (listOf(LookupResult(hint, hint, emptyArray(), term, 0)) + hits).take(settings.maxResults)
    }
    return hits
}
