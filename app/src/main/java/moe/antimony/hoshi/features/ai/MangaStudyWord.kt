package moe.antimony.hoshi.features.ai

import moe.sui.dictionary.JapaneseTap
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text

internal data class MangaStudyWord(val surface: String, val reading: String?, val meaning: String)
internal typealias MangaStudyWordAt = (blockId: String, text: String, offset: Int) -> MangaStudyWord?

private val studyHeader = listOf("Word", "Furigana", "Romaji", "Meaning")
private val gap = Regex("""[\p{P}\p{S}\s　]*""")
private val kana = Regex("""[ぁ-ゖゝゞァ-ヺヽヾー]+""")
private val legacySeparator = Regex(""";\s+(?![^;【】]*】)""")

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

// Accept plain text and inline code. Never turn active Markdown or HTML into a glossary.
private fun Node.plainText(): String = buildString {
    for (part in children()) {
        when (part) {
            is Text -> append(part.literal)
            is Code -> append(part.literal)
            else -> return ""
        }
    }
}.trim()

private fun Node.studyRows(): List<MangaStudyWord> {
    val tables = children().filterIsInstance<TableBlock>().toList()
    if (tables.isEmpty()) return legacyRows()
    val table = tables.singleOrNull() ?: return emptyList()
    val header = table.firstChild as? TableHead ?: return emptyList()
    if (header.firstChild?.children()?.map { it.plainText() }?.toList() != studyHeader) return emptyList()
    val body = header.next as? TableBody ?: return emptyList()
    return body.children().toList().map { row ->
        val cells = row.children().map { it.plainText() }.toList()
        if (cells.size != 4 || cells[0].isBlank() || cells[1].isBlank() || cells[3].isBlank()) return emptyList()
        MangaStudyWord(cells[0], cells[1].takeIf(kana::matches), cells[3])
    }
}

// Early lessons use a "Words" or "Word by word" list. CommonMark identifies the
// list and its items. Only the label before each colon contains vocabulary.
private fun Node.legacyRows(): List<MangaStudyWord> {
    val title = firstChild as? Paragraph ?: return emptyList()
    val first = title.firstChild as? Text
    if (first != null && first.literal.startsWith("Words: ") && (first.next == null || first.next is SoftLineBreak)) {
        // Some volumes put all items on one line, separated by semicolons
        // outside the 【kana; romaji】 labels.
        return first.literal.removePrefix("Words: ").split(legacySeparator).map { legacyWord(it) ?: return emptyList() }
    }
    val label = title.children().singleOrNull() ?: return emptyList()
    val heading = when (label) {
        is StrongEmphasis -> label.plainText()
        is Text -> label.literal
        else -> return emptyList()
    }
    if (heading != "Word by word" && heading != "Words") return emptyList()
    val list = title.next as? BulletList ?: return emptyList()
    return list.children().toList().map { item ->
        val line = (item.children().singleOrNull() as? Paragraph)?.plainText() ?: return emptyList()
        legacyWord(line) ?: return emptyList()
    }
}

private fun legacyWord(line: String): MangaStudyWord? {
    val meaning = line.substringAfter(':', "").trim()
    val term = line.substringBefore(':').trim()
    val open = term.indexOfAny(charArrayOf('【', '（', '('))
    val surface = if (open < 0) term else term.take(open).trim()
    if (surface.isBlank() || meaning.isBlank()) return null
    val reading = if (open < 0) null else {
        val close = when (term[open]) {
            '【' -> '】'
            '（' -> '）'
            else -> ')'
        }
        if (!term.endsWith(close)) return null
        term.substring(open + 1, term.lastIndex).takeWhile { it !in ";,、" }.trim().takeIf(kana::matches)
    }
    return MangaStudyWord(surface, reading, meaning)
}

/**
 * The tutor table is useful only if its words consume the entire bubble in order.
 * Keep original UTF-16 offsets (including OCR line breaks) so repeated words and
 * supplementary characters address the same base glyphs as the WebView.
 */
internal fun mangaStudyWords(text: String, explanation: String): Map<Int, MangaStudyWord> {
    val result = mutableMapOf<Int, MangaStudyWord>()
    var cursor = 0
    for (word in parseMarkdown(explanation).studyRows()) {
        if (!text.startsWith(word.surface, cursor)) cursor += gap.matchAt(text, cursor)?.value?.length ?: 0
        val start = cursor
        // Keep the original offsets when the lesson uses composed or full-width kana.
        // Look only within this word's possible span, even for a long OCR block.
        val source = if (text.startsWith(word.surface, cursor) || word.surface.length > 64) word.surface else {
            val scan = buildString {
                // One folded kana can occupy two original UTF-16 units.
                for (index in cursor until text.length) {
                    if (text[index] != '\n' && text[index] != '\r') append(text[index])
                    if (length >= 2 * word.surface.length) break
                }
            }
            JapaneseTap.originalPrefix(scan, word.surface)
        }
        for (unit in source) {
            // A printed word can continue in another OCR line or vertical column.
            while (text.getOrNull(cursor) == '\n' || text.getOrNull(cursor) == '\r') cursor++
            if (text.getOrNull(cursor) != unit) return emptyMap()
            cursor++
        }
        result[start] = word
    }
    return if (gap.matches(text.substring(cursor))) result else emptyMap()
}
