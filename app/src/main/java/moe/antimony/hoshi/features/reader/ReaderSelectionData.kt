package moe.antimony.hoshi.features.reader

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
) {
    /** JS and Compose report UTF-16 offsets into the base sentence, excluding ruby. */
    internal fun precedingContext(): String {
        val end = sentenceOffset ?: return ""
        if (end !in sentence.indices || text.isEmpty() || !sentence.startsWith(text, end)) return ""
        if (text.codePointAt(0) in 0xd800..0xdfff || text.last().isHighSurrogate()) return ""
        return mangaContext ?: sentence.contextBefore(end)
    }
}

internal fun String.contextBefore(end: Int, joinOcrLines: Boolean = false): String {
    if (end !in 1..length) return ""
    var start = end
    var remaining = 3
    while (start > 0 && remaining > 0) {
        val last = this[start - 1]
        if (joinOcrLines && last == '\n') {
            if (start < 2 || this[start - 2] == '\n') break
            start--
            continue
        }
        if (last in "。！？.!?\n\r") break
        val point = codePointBefore(start)
        if (point in 0xd800..0xdfff) return ""
        val width = Character.charCount(point)
        if (width > remaining) break
        start -= width
        remaining -= width
    }
    val context = substring(start, end)
    return if (joinOcrLines) context.replace("\n", "") else context
}

data class ReaderSelectionRect(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)
