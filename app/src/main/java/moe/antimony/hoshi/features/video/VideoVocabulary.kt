package moe.antimony.hoshi.features.video

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.buildAnnotatedString
import de.manhhao.hoshi.LookupResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import moe.antimony.hoshi.features.ai.appendInline
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.lookupTap
import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.sentence.RubyAnnotation
import moe.antimony.hoshi.features.reader.sentence.sentenceLookupQuery
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomBlock
import org.commonmark.node.Document
import org.commonmark.node.Node

internal data class VocabularyRow(
    val surface: String, val reading: String?, val meaning: String?, val offset: Int?,
    val readingColumn: Int = -1, val meaningColumn: Int = -1, val romajiColumn: Int = -1,
)

private fun Node.children() = generateSequence(firstChild) { it.next }

/** Use the renderer's actual cells. Reference only one unambiguous lesson table. */
internal fun Document.videoVocabulary(text: String): Map<Int, VocabularyRow> {
    val table = children().filterIsInstance<TableBlock>().singleOrNull() ?: return emptyMap()
    var nestedTable = false
    accept(object : AbstractVisitor() {
        override fun visit(block: CustomBlock) {
            if (block is TableBlock && block !== table) nestedTable = true
            super.visit(block)
        }
    })
    if (nestedTable) return emptyMap()
    val rows = table.children().flatMap { it.children() }.map { row ->
        row.children().map { cell -> buildAnnotatedString { appendInline(cell, Color.Unspecified) }.text.trim() }.toList()
    }.toList()
    val headers = rows.firstOrNull()?.map(String::lowercase) ?: return emptyMap()
    if (headers.size !in 2..4 || headers.first() !in listOf("word", "term", "expression", "japanese")) return emptyMap()
    val reading = headers.indexOfFirst { it in listOf("reading", "reading (furigana)", "furigana", "kana") }
    val meaning = headers.indexOfFirst { it in listOf("meaning", "gloss", "definition", "translation") }
    val romaji = headers.indexOfFirst { it in listOf("romaji", "rōmaji", "romanization") }
    if (reading < 0 && meaning < 0) return emptyMap()
    var cursor = 0
    return buildMap {
        for (index in 1 until rows.size) {
            val cells = rows[index]
            val surface = cells.firstOrNull()?.takeIf { it.length in 1..128 } ?: continue
            val offset = text.indexOf(surface, cursor).takeIf { it >= 0 }
            if (offset != null) cursor = offset + surface.length
            put(index, VocabularyRow(surface, cells.getOrNull(reading)?.ifBlank { null },
                cells.getOrNull(meaning)?.ifBlank { null }, offset, reading, meaning, romaji))
        }
    }
}

internal data class VideoWordHit(val offset: Int, val hit: LookupResult)

internal fun VocabularyRow.queued(word: SavedWord): Boolean {
    if (offset != null) return word.offset == offset && word.matched == surface
    return word.expression == surface && (reading == null ||
        MangaFurigana.toHiragana(reading) == MangaFurigana.toHiragana(word.reading.ifBlank { word.expression }))
}

private fun matchesReading(row: VocabularyRow, hit: LookupResult, lemma: String? = null): Boolean {
    val expected = row.reading?.let(MangaFurigana::toHiragana) ?: return true
    val actual = MangaFurigana.toHiragana(hit.term.reading.ifBlank { hit.term.expression })
    if (actual == expected) return true
    if (row.surface == hit.term.expression) return false
    // The irregular 来る stem changes from く to き or こ. Require a verified verb
    // and keep every preceding character and reading of a compound intact.
    if ((hit.process.isNotEmpty() || hit.term.expression == lemma) && hit.term.expression.endsWith("来る") &&
        actual.endsWith("くる") && row.surface.startsWith(hit.term.expression.dropLast(1))
    ) {
        val prefix = actual.dropLast(2)
        val ending = MangaFurigana.toHiragana(row.surface.drop(hit.term.expression.length - 1))
        return expected == prefix + "き" + ending || expected == prefix + "こ" + ending ||
            expected == prefix + "く" + ending
    }
    // 行って can be 行く or 行う. Compare the reading on the kanji before the ending changes.
    val a = MangaFurigana.alignReading(row.surface, expected, 0)
    val b = MangaFurigana.alignReading(hit.term.expression, actual, 0)
    return a.isEmpty() || b.isEmpty() || a.map { it.reading } == b.map { it.reading }
}

/** The table identifies a span, never a dictionary definition. The result always carries the
 * dictionary's headword/reading and a separate matched surface in the displayed sentence. */
internal fun videoWordHit(
    text: String, tap: Int?, row: VocabularyRow?, settings: DictionarySettings,
    lookup: (String, Int, Int) -> List<LookupResult>,
): VideoWordHit? = videoWordHit(text, tap, row, settings, emptyList(), lookup)

internal fun videoWordHit(
    text: String, tap: Int?, row: VocabularyRow?, settings: DictionarySettings,
    ruby: List<RubyAnnotation>, lookup: (String, Int, Int) -> List<LookupResult>,
): VideoWordHit? {
    if (tap != null && (tap !in text.indices || sentenceLookupQuery(text, tap)?.startOffset != tap)) return null
    // A phrase in the table can span multiple dictionary words. A sentence tap can
    // fall back to the tapped word, while a cell tap must verify the complete row.
    if (row != null && tap != null) {
        val fromRow = videoWordHit(text, null, row, settings, ruby, lookup)
        if (fromRow != null && tap in fromRow.offset until fromRow.offset + fromRow.hit.matched.length) return fromRow
        return videoWordHit(text, tap, null, settings, ruby, lookup)
    }
    return resolveVideoWord(text, tap, row, settings, lookup, requireAgreement = false, ruby = ruby)
}

private fun List<LookupResult>.hasMultipleForms() = distinctBy {
    it.term.expression to MangaFurigana.toHiragana(it.term.reading.ifBlank { it.term.expression })
}.size > 1

private fun resolveVideoWord(
    text: String, tap: Int?, row: VocabularyRow?, settings: DictionarySettings,
    lookup: (String, Int, Int) -> List<LookupResult>, requireAgreement: Boolean,
    ruby: List<RubyAnnotation> = emptyList(),
): VideoWordHit? {
    val tokens = MangaFurigana.studyTokens(text)
    val limits = settings.normalized().copy(maxResults = settings.maxResults.coerceIn(16, DictionarySettings.MAX_MAX_RESULTS),
        scanLength = DictionarySettings.MAX_SCAN_LENGTH)
    val direct = row?.offset
    val starts = when {
        direct != null -> listOf(direct)
        row != null -> {
            if (row.surface.length < 2 || text.contains(row.surface)) return null
            tokens.filter { it.surface.startsWith(row.surface.first()) }.map { it.position }.takeIf { it.size <= 6 } ?: return null
        }
        tap != null && tap in text.indices -> {
            val at = tokens.indexOfFirst { tap in it.position until it.position + it.surface.length }
            // Try preceding stems for a tap on an auxiliary or okurigana. A candidate has to span the tap.
            val token = tokens.getOrNull(at)
            val previous = when {
                token == null -> 0
                token.surface.all { it in 'ぁ'..'ゖ' } -> 3
                token.surface.length == 1 -> 1 // A tokenizer can split a compound such as 図書 / 館.
                else -> 0
            }
            ((maxOf(0, at - previous)..at).map { tokens[it].position } + tap).distinct()
        }
        else -> return null
    }
    var found: VideoWordHit? = null
    for (start in starts) {
        val query = sentenceLookupQuery(text, start) ?: continue
        if (query.startOffset != start) continue
        val selection = ReaderSelectionData(query.text, text, ReaderSelectionRect(0.0, 0.0, 0.0, 0.0), null, start)
        val contextual = lookupTap(selection, limits, null, lookup)
        // A contextual lookup can absorb the next particle. Re-run the native ranking at the
        // exact verified lesson boundary before considering a fallback to a dictionary lemma.
        val hits = if (row != null && direct != null && query.text != row.surface &&
            query.text.startsWith(row.surface) && contextual.none {
                it.matched == row.surface && it.process.isNotEmpty() && matchesReading(row, it)
            }
        ) contextual + lookupTap(selection.copy(text = row.surface), limits, null, lookup) else contextual
        fun covers(hit: LookupResult) = hit.matched.isNotBlank() && text.startsWith(hit.matched, start) &&
            hit.term.expression.isNotBlank() && (tap == null || tap in start until start + hit.matched.length)
        val ranked = when {
            row == null -> hits.firstOrNull()?.takeIf(::covers)
            direct == null -> hits.firstOrNull {
                covers(it) && it.term.expression == row.surface && it.process.isNotEmpty() && matchesReading(row, it)
            }
            else -> {
                if (!text.startsWith(row.surface, start)) return null
                val token = tokens.firstOrNull { it.position == start && it.isKnown && it.partOfSpeechLevel1 == "動詞" }
                // Some dictionaries index a negative as its own entry. Prefer the verified verb.
                val lemma = token?.baseForm?.takeIf { it.isNotBlank() && it != "*" && it != row.surface }
                val exact = hits.filter { covers(it) && it.matched == row.surface && matchesReading(row, it, lemma) }
                // A ranked tap can show the best result. Never silently replace the lesson
                // when compatible inflections disagree, as with いった (言う or 行く).
                val inflections = exact.filter { it.term.expression == lemma || it.process.isNotEmpty() }
                if (requireAgreement && exact.hasMultipleForms()) return null
                inflections.firstOrNull { it.term.expression == lemma } ?: inflections.firstOrNull()
                    ?: lemma?.let { base ->
                        // A contracted progressive can be missing from the native trace. Require the same
                        // verb stem plus only auxiliary tokens through the exact end of the table word.
                        val end = start + row.surface.length
                        val rest = tokens.dropWhile { it.position <= start }.takeWhile { it.position < end }
                        if (rest.any { it.partOfSpeechLevel1 != "助動詞" &&
                                !(it.partOfSpeechLevel1 == "動詞" && it.partOfSpeechLevel2 == "非自立") &&
                                !(it.partOfSpeechLevel1 == "助詞" && it.surface in listOf("て", "で")) } ||
                            (rest.lastOrNull()?.let { it.position + it.surface.length } ?: (start + token.surface.length)) != end
                        ) return@let null
                        val compatible = lookup(base, limits.maxResults, limits.scanLength).filter {
                            it.term.expression == base && it.matched == base && matchesReading(row, it, base)
                        }
                        if (requireAgreement && compatible.hasMultipleForms()) return null
                        compatible.firstOrNull()?.let { LookupResult(row.surface, base, it.process, it.term, it.preprocessorSteps) }
                    } ?: exact.firstOrNull()
            }
        } ?: continue
        // Authored ruby can distinguish homographs. An automatic reading can only break
        // ties on the same ranked headword. Neither hint changes the selected occurrence.
        val authored = ruby.firstOrNull { it.start == start && it.length == ranked.matched.length }?.reading
        val hint = authored ?: tokens.firstOrNull {
            it.isKnown && it.position == start && it.surface == ranked.matched
        }?.reading?.takeUnless { it == "*" }
        val candidate = if (requireAgreement || row != null && (row.reading != null || direct == null) || hint.isNullOrBlank()) ranked
        else hits.firstOrNull {
            it.matched == ranked.matched && covers(it) &&
                (authored != null || it.term.expression == ranked.term.expression) &&
                MangaFurigana.toHiragana(it.term.reading) == MangaFurigana.toHiragana(hint)
        } ?: ranked
        if (found != null) return null // Multiple inflections of an unmatched table headword.
        found = VideoWordHit(start, candidate)
        if (row == null || direct != null) return found
    }
    return found
}

private val glossWhitespace = Regex("""[\s　]+""")

/** A short plain label for a table cell. The review card itself uses the full popup renderer. */
internal fun String.shortGloss(): String? {
    fun clean(text: String): String? {
        val compact = text.trim().replace(glossWhitespace, " ")
        if (compact.isEmpty()) return null
        if (compact.codePointCount(0, compact.length) <= 180) return compact
        return compact.substring(0, compact.offsetByCodePoints(0, 179)) + "…"
    }
    // A bare, single-word definition can be decoded as a non-string JSON literal.
    if (trimStart().firstOrNull() !in listOf('[', '{', '"')) return clean(this)
    val content = try { Json.parseToJsonElement(this) } catch (_: IllegalArgumentException) {
        return clean(this)
    }
    // Structured dictionaries can include examples and metadata beside the actual definitions.
    fun definitions(node: JsonElement, depth: Int): JsonElement? {
        if (depth > 12) return null
        return when (node) {
            is JsonObject -> if (((node["data"] as? JsonObject)?.get("content") as? JsonPrimitive)?.content == "glossary") node
                else node["content"]?.let { definitions(it, depth + 1) }
            is JsonArray -> node.firstNotNullOfOrNull { definitions(it, depth + 1) }
            else -> null
        }
    }
    fun read(node: JsonElement, depth: Int, list: Boolean = false): String {
        if (depth > 12) return ""
        return when (node) {
            is JsonObject -> when (val tag = (node["tag"] as? JsonPrimitive)?.content) {
                "rt", "img", "rp", "style", "script" -> ""
                else -> node["content"]?.let { read(it, depth + 1, tag == "ul" || tag == "ol") }.orEmpty()
            }
            is JsonArray -> node.asSequence().map { read(it, depth + 1) }.filter { it.isNotBlank() }
                .take(4).joinToString(if (list || depth == 0) " · " else " ")
            is JsonPrimitive -> if (node.isString) node.content else ""
        }.trim().take(362)
    }
    return clean(read(definitions(content, 0) ?: content, 0))
}

private fun videoRomaji(kana: String): String = if (android.os.Build.VERSION.SDK_INT >= 29) {
    runCatching { android.icu.text.Transliterator.getInstance("Hiragana-Latin").transliterate(kana) }.getOrNull() ?: kana
} else kana

/** Display dictionary forms for verified inflections only. Leave the tap range, saved Markdown
 * and source sentence intact; particles, names and contextual glosses retain their original wording. */
internal suspend fun Map<Int, VocabularyRow>.videoDictionaryForms(
    text: String, settings: DictionarySettings, lookup: (String, Int, Int) -> List<LookupResult>,
    romanize: (String) -> String = ::videoRomaji,
): Map<Int, Map<Int, String>> = buildMap {
    for ((i, row) in this@videoDictionaryForms) {
        currentCoroutineContext().ensureActive()
        if (row.offset == null || row.surface.length < 2 || row.surface.last() !in 'ぁ'..'ゖ') continue
        val hit = resolveVideoWord(text, null, row, settings, lookup, requireAgreement = true)?.hit ?: continue
        val term = hit.term
        if (term.expression == row.surface || hit.matched != row.surface) continue
        val tags = sequenceOf(term.rules) + term.glossaries.asSequence().map { it.definitionTags }
        if (tags.none { entry -> entry.split(' ').any { it.startsWith("v") || it == "adj-i" } }) continue
        val meaning = term.glossaries.take(4).firstNotNullOfOrNull { it.glossary.shortGloss() } ?: continue
        val kana = term.reading.ifBlank { term.expression }
        put(i, buildMap {
            put(0, term.expression)
            if (row.readingColumn >= 0) put(row.readingColumn, kana)
            if (row.romajiColumn >= 0) put(row.romajiColumn, romanize(MangaFurigana.toHiragana(kana)))
            if (row.meaningColumn >= 0) put(row.meaningColumn, meaning)
        })
    }
}
