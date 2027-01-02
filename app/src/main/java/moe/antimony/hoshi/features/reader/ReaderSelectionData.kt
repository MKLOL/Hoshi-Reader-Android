package moe.antimony.hoshi.features.reader

import moe.sui.dictionary.JapaneseTap

data class ReaderSelectionData(
    val text: String,
    val sentence: String,
    val rect: ReaderSelectionRect,
    val normalizedOffset: Int?,
    val sentenceOffset: Int? = null,
    val mangaPopupOnLeft: Boolean? = null,
    val mangaLookupGlyphRect: ReaderSelectionRect? = null,
    val mangaLoadSequence: Long? = null,
    val mangaSelectionSequence: Long? = null,
    /** Exact word at a verified lesson boundary. [text] remains the forward lookup query. */
    val studySurface: String? = null,
    val studyReading: String? = null,
    val studyMeaning: String? = null,
    /** Only present for a verified OCR position near a physical line break. */
    internal val mangaContext: String? = null,
    /** Verified OCR text and UTF-16 tap offset. Only the manga dictionary worker tokenizes it. */
    internal val mangaOcrTap: Pair<String, Int>? = null,
    internal val mangaBlockId: String? = null,
) {
    /** JS and Compose report UTF-16 offsets into the base sentence, excluding ruby. */
    internal fun precedingContext(): String {
        val end = sentenceOffset ?: return ""
        if (end !in sentence.indices || text.isEmpty() || !sentence.startsWith(text, end)) return ""
        if (text.codePointAt(0) in 0xd800..0xdfff || text.last().isHighSurrogate()) return ""
        return mangaContext ?: sentence.contextBefore(end)
    }
}

internal fun String.contextBefore(end: Int): String {
    if (end !in 1..length) return ""
    // A WebView can provide an invalid UTF-16 offset. Validate only the
    // source window. Three voiced kana can use six units before folding.
    var start = end
    while (start > 0 && end - start < 6) {
        val point = codePointBefore(start)
        if (point in 0xd800..0xdfff) return ""
        start -= Character.charCount(point)
    }
    return JapaneseTap.context(substring(start, end))
}

data class ReaderSelectionRect(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)
