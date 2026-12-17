package moe.antimony.hoshi.features.reader.sentence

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
    // Never copy a whole transcript for a tap. Two UTF-16 units per code point
    // are sufficient even if all 32 characters are supplementary.
    val end = start + minOf(text.length - start, 2 * MAX_TAP_QUERY_CHARACTERS)
    val scan = JapaneseTap.scan(text.substring(start, end), MAX_TAP_QUERY_CHARACTERS)
    return if (scan.isEmpty()) null else SentenceLookupQuery(start, scan)
}

/** Longest query handed to the dictionary from a tap; the scan-length setting trims it further. */
private const val MAX_TAP_QUERY_CHARACTERS = 32
