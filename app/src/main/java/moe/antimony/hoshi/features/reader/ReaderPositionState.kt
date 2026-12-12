package moe.antimony.hoshi.features.reader

internal data class ReaderPositionState(
    val loadPosition: ReaderChapterPosition,
    val displayedPosition: ReaderChapterPosition = loadPosition,
    val loadFragment: String? = null,
    // Explicit navigation can repeat the original target after the user paged within it.
    // WebView callbacks and regular page turns must never increment this value.
    val jumpRevision: Int = 0,
) {
    fun recordPageProgress(progress: Double): ReaderPositionState =
        copy(displayedPosition = loadPosition.withProgress(progress))

    fun prepareReloadAtDisplayedPosition(): ReaderPositionState =
        copy(loadPosition = displayedPosition, loadFragment = null)

    fun jumpTo(position: ReaderChapterPosition, fragment: String? = null): ReaderPositionState =
        copy(loadPosition = position, displayedPosition = position, loadFragment = fragment, jumpRevision = jumpRevision + 1)
}
