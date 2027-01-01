package moe.antimony.hoshi.features.mangareader

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

/**
 * JavaScript bridge for manga page taps that select nothing. DOM click events already carry
 * WebView-correct client coordinates after pinch zoom and pan, so [MangaPageHtml] handles
 * bubble hit-testing in-page and calls this bridge when the current lookup popup should be
 * cleared, and when a hidden bubble is revealed (for the usage log).
 */
internal class MangaTapBridge(
    private val onSelectedNothing: () -> Unit,
    private val onBackgroundTap: () -> Unit = {},
    private val onBubbleRevealed: (String, String?) -> Unit = { _, _ -> },
    private val onScrollableBubbleRegions: (Int, String) -> Unit = { _, _ -> },
    private val isCurrentDocument: (Long) -> Boolean = { true },
) {
    @JavascriptInterface
    fun selectedNothing(sequence: Long, backgroundTap: Boolean) {
        mainHandler.post {
            if (!isCurrentDocument(sequence)) return@post
            onSelectedNothing()
            if (backgroundTap) onBackgroundTap()
        }
    }

    /** @param blockId the bubble's mokuro address (`p{page}b{block}`), or empty when unknown. */
    @JavascriptInterface
    fun bubbleRevealed(text: String, blockId: String, sequence: Long) {
        mainHandler.post { if (isCurrentDocument(sequence)) onBubbleRevealed(text, blockId.ifEmpty { null }) }
    }

    /** Visible paragraph rectangles in the same host CSS coordinates as selection geometry. */
    @JavascriptInterface
    fun scrollableBubbleRegions(pageIndex: Int, json: String) {
        mainHandler.post { onScrollableBubbleRegions(pageIndex, json) }
    }

    private companion object {
        val mainHandler = Handler(Looper.getMainLooper())
    }
}
