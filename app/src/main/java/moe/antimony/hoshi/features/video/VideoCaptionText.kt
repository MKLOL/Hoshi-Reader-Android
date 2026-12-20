package moe.antimony.hoshi.features.video

import moe.antimony.hoshi.features.ai.parseMarkdown
import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.sentence.ReaderSentence
import moe.antimony.hoshi.features.reader.sentence.RubyAnnotation
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.renderer.text.TextContentRenderer

// Japanese broadcast subtitles often carry the reading immediately after a name.
// Strip only a reading attached to a kanji base, preserving standalone speaker cues.
private val inlineReading = Regex("""[(（]([ぁ-ゖァ-ヺー]++(?:[ 　][ぁ-ゖァ-ヺー]++)*+)[)）]""")

/** Keep every offset in the same UTF-16 string used for layout, highlighting and mining. */
internal fun videoCaptionSentence(cue: VideoCue): ReaderSentence {
    val text = StringBuilder()
    val readings = mutableListOf<RubyAnnotation>()
    var cursor = 0

    fun appendUntil(end: Int) {
        if (cursor >= end) return
        val segment = cue.text.substring(cursor, end)
        var start = 0
        for (match in inlineReading.findAll(segment)) {
            val limit = match.range.first
            var base = limit
            while (base > start) {
                val point = segment.codePointBefore(base)
                if (Character.UnicodeScript.of(point) != Character.UnicodeScript.HAN &&
                    point != '々'.code && point != '〆'.code && point != 'ヶ'.code && point != 'ヵ'.code
                ) break
                base -= Character.charCount(point)
            }
            if (base == limit) continue
            text.append(segment, start, limit)
            val reading = match.groupValues[1].filterNot(Char::isWhitespace)
            val length = limit - base
            readings += RubyAnnotation(text.length - length, length, reading)
            start = match.range.last + 1
        }
        text.append(segment, start, segment.length)
    }

    for (entry in cue.readings.sortedBy { it.offset }) {
        if (entry.offset < cursor || entry.surface.isEmpty() || entry.reading.isBlank() ||
            !cue.text.startsWith(entry.surface, entry.offset)
        ) continue
        appendUntil(entry.offset)
        readings += RubyAnnotation(text.length, entry.surface.length, entry.reading)
        text.append(entry.surface)
        cursor = entry.offset + entry.surface.length
    }
    appendUntil(cue.text.length)
    return ReaderSentence(0, 0, text.length, text.toString(), 0, readings)
}

/** Use the same offline tokenizer as manga. Embedded readings always win, including proper names. */
internal fun ReaderSentence.withVideoReadings(): ReaderSentence {
    if (text.isEmpty()) return this
    val generated = MangaFurigana.annotations(text).mapNotNull { span ->
        if (ruby.any { it.start < span.start + span.length && it.start + it.length > span.start }) null
        else RubyAnnotation(span.start, span.length, span.reading)
    }
    return if (generated.isEmpty()) this else copy(ruby = (ruby + generated).sortedBy { it.start })
}

internal fun ReaderSelectionData.videoHighlight(count: Int): IntRange? {
    val start = sentenceOffset?.takeIf { it in sentence.indices } ?: return null
    val end = sentence.offsetByCodePoints(start, count.coerceIn(1, sentence.codePointCount(start, sentence.length)))
    return start until end
}

/** Plain translations may wrap across two lines. Study sidecars reserve line one for English. */
internal fun videoTranslationPreview(markdown: String): String {
    val blocks = markdown.split("\n\n", limit = 3)
    if (blocks.size == 1 && markdown.count { it == '\n' } == 1) {
        val block = parseMarkdown(markdown).firstChild
        if (block is Paragraph && block.next == null &&
            generateSequence(block.firstChild) { it.next }.all { it is Text || it is SoftLineBreak }
        ) return markdown
    }
    val renderer = TextContentRenderer.builder().build()
    return blocks.take(2).joinToString("\n") {
        val line = it.substringBefore('\n')
        renderer.render(parseMarkdown(line)).trim().ifEmpty { line }
    }
}
