package moe.antimony.hoshi.features.reader.sentence

import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.sui.dictionary.JapaneseTap

internal data class SentenceLookupQuery(
    /** UTF-16 offset for Compose geometry, sentence context, and highlight ranges. */
    val startOffset: Int,
    val text: String,
)

/** Keep complete Unicode characters at both ends of the native lookup query. */
internal fun sentenceLookupQuery(text: String, tapOffset: Int): SentenceLookupQuery? {
    if (text.isEmpty()) return null
    var start = tapOffset.coerceIn(0, text.lastIndex)
    if (start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) {
        start -= 1
    }
    // A voicing mark belongs to the kana before it, so a word never starts at one.
    if (start > 0 && text[start] in "\u3099\u309aﾞﾟ" && JapaneseTap.dictionaryQuery(text.substring(start - 1, start + 1)).length == 1) {
        start -= 1
    }
    // Never copy a whole transcript for a tap. Two UTF-16 units per code point
    // are sufficient even if every character is supplementary.
    val end = start + minOf(text.length - start, 2 * DictionarySettings.MAX_SCAN_LENGTH)
    val scan = JapaneseTap.scan(text.substring(start, end), DictionarySettings.MAX_SCAN_LENGTH)
    return if (scan.isEmpty()) null else SentenceLookupQuery(start, scan)
}
