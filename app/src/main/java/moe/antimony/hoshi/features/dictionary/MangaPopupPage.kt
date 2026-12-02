package moe.antimony.hoshi.features.dictionary

import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import kotlinx.serialization.json.JsonPrimitive

/** Installed before the reader navigates. Each actual page binds its own dictionary callbacks. */
internal class MangaPopupBridge {
    // Generation numbers stay unique for the lifetime of this WebView, across pages and settings.
    val callbacks = PopupWebViewCallbackHolder(PopupWebViewCallbacks())
    @Volatile private var active: PopupWebViewBridge? = null
    @Volatile private var resources: PopupMessageWebViewClient? = null

    fun bind(bridge: PopupWebViewBridge, resources: PopupMessageWebViewClient) {
        reset()
        this.resources = resources
        active = bridge
    }

    fun reset() {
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
