package moe.antimony.hoshi.features.video

import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.mangareader.MangaFuriganaSpan
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.sentence.ReaderSentence
import moe.antimony.hoshi.features.reader.sentence.RubyAnnotation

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
internal fun ReaderSentence.withVideoReadings(
    words: List<MangaFuriganaSpan> = MangaFurigana.annotations(text),
): ReaderSentence {
    val generated = words.mapNotNull { word ->
        val supplied = ruby.filter { it.start < word.start + word.length && it.start + it.length > word.start }
        if (supplied.isEmpty()) RubyAnnotation(word.start, word.length, word.reading) else word.beside(supplied.singleOrNull())
    }
    return if (generated.isEmpty()) this else copy(ruby = (ruby + generated).sortedBy { it.start })
}

/** In 迂(う)回 the word is read うかい, so 回 keeps かい. Never guess when the readings do not line up. */
private fun MangaFuriganaSpan.beside(supplied: RubyAnnotation?): RubyAnnotation? {
    val rest = length - (supplied ?: return null).length
    if (rest <= 0) return null
    val kana = when {
        supplied.start == start -> reading.removePrefix(supplied.reading)
        supplied.start == start + rest -> reading.removeSuffix(supplied.reading)
        else -> return null
    }
    if (kana.isEmpty() || kana == reading) return null
    return RubyAnnotation(if (supplied.start == start) start + supplied.length else start, rest, kana)
}

/**
 * Overlapping lines share one caption. Annotate each alone, so a line prepared ahead of time is ready in any
 * overlap. Null when [annotate] has no answer for a line yet.
 */
internal fun captionSentence(lines: List<VideoCue>, annotate: (String) -> List<MangaFuriganaSpan>?): ReaderSentence? {
    val text = StringBuilder()
    val readings = mutableListOf<RubyAnnotation>()
    for (cue in lines) {
        if (text.isNotEmpty()) text.append('\n')
        val plain = videoCaptionSentence(cue)
        plain.withVideoReadings(annotate(plain.text) ?: return null).ruby.mapTo(readings) { it.copy(start = it.start + text.length) }
        text.append(plain.text)
    }
    return ReaderSentence(0, 0, text.length, text.toString(), 0, readings)
}

/** The lookup and its Anki card belong to the tapped line, not to another speaker shown with it. */
internal fun ReaderSelectionData.inLine(lines: List<VideoCue>): ReaderSelectionData {
    var offset = sentenceOffset ?: return this
    for (cue in lines) {
        val line = videoCaptionSentence(cue).text
        if (offset < line.length) return copy(sentence = line, sentenceOffset = offset)
        offset -= line.length + 1
    }
    return this
}

/** Search the text the list shows, also across a line break. The original text keeps readings searchable. */
internal fun VideoCue.matches(query: String): Boolean = listOf(videoCaptionSentence(this).text, text).any {
    it.contains(query, ignoreCase = true) || it.replace("\n", "").contains(query, ignoreCase = true)
}

internal fun ReaderSelectionData.videoHighlight(count: Int): IntRange? {
    val start = sentenceOffset?.takeIf { it in sentence.indices } ?: return null
    val end = sentence.offsetByCodePoints(start, count.coerceIn(1, sentence.codePointCount(start, sentence.length)))
    return start until end
}
