package moe.antimony.hoshi.features.dictionary

import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import kotlinx.serialization.json.JsonPrimitive
import moe.antimony.hoshi.features.reader.ReaderSelectionData

internal data class MangaTapLookup(
    val selection: ReaderSelectionData,
    val popup: LookupPopupItem?,
    val generation: Long,
    val arguments: String,
)

/** Installed before the reader navigates. Each actual page binds its own dictionary callbacks. */
internal class MangaPopupBridge {
    // Generation numbers stay unique for the lifetime of this WebView, across pages and settings.
    val callbacks = PopupWebViewCallbackHolder(PopupWebViewCallbacks())
    @Volatile private var active: PopupWebViewBridge? = null
    @Volatile private var resources: PopupMessageWebViewClient? = null

    @Volatile var lookupAtTap: ((ReaderSelectionData) -> MangaTapLookup?)? = null
    @Volatile private var lastLookup: MangaTapLookup? = null

    fun resolved(selection: ReaderSelectionData): MangaTapLookup? = lastLookup?.takeIf { it.selection == selection }

    // Android invokes this on the WebView bridge thread. It uses the already-open local dictionary
    // and an immutable viewport snapshot. The reader receives the same result for actions and logging.
    fun resolveWord(selection: ReaderSelectionData): String? {
        val lookup = lookupAtTap ?: return null
        val result = lookup(selection) ?: return null
        return synchronized(this) {
            if (lookupAtTap !== lookup) return@synchronized null
            lastLookup = result
            result.arguments
        }
    }

    fun bind(bridge: PopupWebViewBridge, resources: PopupMessageWebViewClient) {
        reset()
        this.resources = resources
        active = bridge
    }

    @Synchronized fun clearTapLookup(throughGeneration: Long = Long.MAX_VALUE) {
        if ((lastLookup?.generation ?: 0) > throughGeneration) return
        lookupAtTap = null
        lastLookup = null
    }

    fun reset() {
        clearTapLookup()
        val previous = active
        active = null
        resources = null
        previous?.release()
    }

    fun owns(bridge: PopupWebViewBridge): Boolean = active === bridge

    fun intercept(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        resources?.shouldInterceptRequest(view, request)

    @JavascriptInterface fun postMessage(message: String) { active?.postMessage(message) }
    @JavascriptInterface fun getEntry(index: Int, generation: Long): String? = active?.getEntry(index, generation)
    @JavascriptInterface fun lookupRedirect(query: String, generation: Long): Int =
        active?.lookupRedirect(query, generation) ?: 0
}

internal data class MangaPopupPage(val webView: WebView, val sequence: Long, val bridge: MangaPopupBridge) {
    fun command(script: String) {
        webView.evaluateJavascript("if (window.hoshiMangaLoadSequence === $sequence) { $script }", null)
    }

    fun evaluate(generation: Long, script: String, reply: ValueCallback<String>?) {
        val source = """(() => {
            if (window.hoshiMangaLoadSequence !== $sequence) return null;
            const w = document.getElementById('hoshi-manga-dictionary')?.contentWindow;
            if (w?.hoshiPopupGeneration === $generation) return w.eval(${JsonPrimitive(script)});
        })()""".trimIndent()
        webView.evaluateJavascript(source, reply)
    }
}
