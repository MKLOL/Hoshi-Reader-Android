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
)

data class ReaderSelectionRect(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)
