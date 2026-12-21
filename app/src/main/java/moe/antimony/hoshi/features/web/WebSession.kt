package moe.antimony.hoshi.features.web

import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults
import java.io.ByteArrayInputStream

internal data class BrowserPage(
    val url: String,
    val title: String = "",
    val progress: Int = 0,
    val ready: Boolean = false,
    val error: Boolean = false,
    val canForward: Boolean = false,
    val document: Long = 0,
) {
    fun entry() = WebPage(url = url, title = title)
}

/** One tab. Navigation history stays in memory when switching tabs or opening the EPUB reader.
 * A WebView and its Activity must never be retained by the model. */
internal class WebSession : ViewModel() {
    var page by mutableStateOf<BrowserPage?>(null)
        private set
    var textZoom by mutableIntStateOf(100)
        private set
    fun zoom(percent: Int) {
        textZoom = percent.coerceIn(75, 250)
    }

    private var history: Bundle? = null
    // A new composition can attach before the previous AndroidView releases its view.
    class Owner
    private var owner: Owner? = null
    private var visit: Job? = null

    fun home() {
        owner = null
        visit?.cancel()
        page = null
        history = null
    }

    fun open(url: String, view: WebView?) {
        val safe = safeWebUrl(url) ?: return
        val current = page
        history = null
        page = BrowserPage(safe, document = (current?.document ?: 0L) + 1)
        if (current != null) view?.loadUrl(safe)
    }

    fun attach(view: WebView, token: Owner, onVisit: (WebPage) -> Unit, onBlocked: () -> Unit, onGone: () -> Unit) {
        val initial = page ?: return
        owner = token
        visit?.cancel()
        var pendingHistory = true
        fun current(): BrowserPage? = page.takeIf { owner === token }
        fun fail() {
            val state = current() ?: return
            page = state.copy(ready = false, error = true, progress = 100, document = state.document + 1)
        }
        fun finish(view: WebView, address: String?, visibleOnly: Boolean = false, sameDocument: Boolean = false) {
            val state = current() ?: return
            val url = address?.let(::safeWebUrl) ?: return
            if (state.error || view.url?.let(::safeWebUrl) != url) return
            val title = view.title.webTitle()
            val next = state.copy(
                url = url, title = title, ready = true, progress = 100,
                canForward = view.canGoForward(),
                document = if (url == state.url) state.document else state.document + 1,
            )
            page = next
            if (!visibleOnly && (pendingHistory || !state.ready || url != state.url)) {
                pendingHistory = false
                visit?.cancel()
                if (sameDocument) {
                    // Scroll-driven replaceState calls can happen every frame.
                    visit = viewModelScope.launch {
                        delay(400)
                        if (current()?.url == url) onVisit(next.entry())
                    }
                } else {
                    onVisit(next.entry())
                }
            }
        }

        view.applyBrowserSettings()
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame || safeWebUrl(request.url.toString()) != null) return false
                if (current() != null && request.hasGesture()) onBlocked()
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // No app assets, storage, or cleartext exceptions from the app's LAN sync policy.
                val url = request.url
                if (url.scheme == "https" && safeWebUrl(url.toString()) != null) return null
                if (!request.isForMainFrame && url.scheme in setOf("data", "blob", "about")) return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(),
                    ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                val state = current() ?: return
                val target = url?.let(::safeWebUrl)
                if (target == null) {
                    view.stopLoading()
                    fail()
                    return
                }
                visit?.cancel()
                pendingHistory = true
                page = BrowserPage(target, canForward = view.canGoForward(),
                    document = state.document + 1)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                // Same-document history.pushState / hash changes need not trigger onPageFinished.
                val state = current() ?: return
                if (state.ready && !isReload) finish(view, url, sameDocument = true)
            }

            override fun onPageCommitVisible(view: WebView, url: String?) = finish(view, url, visibleOnly = true)
            override fun onPageFinished(view: WebView, url: String?) = finish(view, url)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && current()?.url == safeWebUrl(request.url.toString())) fail()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (current() != null) {
                    fail()
                    owner = null
                    visit?.cancel()
                    history = null
                    onGone()
                }
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                val state = current() ?: return
                if (!state.ready && !state.error) page = state.copy(progress = newProgress.coerceIn(0, 100))
            }
            override fun onReceivedTitle(view: WebView, title: String?) {
                val state = current() ?: return
                if (state.ready && view.url?.let(::safeWebUrl) == state.url) {
                    page = state.copy(title = title.webTitle())
                }
            }
        }
        val restore = history
        history = null
        val restored = restore?.let { view.restoreState(it) }
        // A switched-away tab may have been navigating. Android saves only committed entries.
        if (restored?.currentItem?.url?.let(::safeWebUrl) != initial.url) {
            view.loadUrl(initial.url)
        }
    }

    fun detach(view: WebView, token: Owner) {
        if (owner === token) {
            owner = null
            visit?.cancel()
            val snapshot = Bundle()
            val saved = view.saveState(snapshot)
            if (saved?.currentItem?.url?.let(::safeWebUrl) != null) history = snapshot
        }
        view.webChromeClient = null
        view.webViewClient = WebViewClient()
        view.stopLoading()
        view.destroy()
    }
}

private fun String?.webTitle() = orEmpty().take(300).trimEnd { it.isHighSurrogate() }
    .filterNot { it.isUnsafeWebCharacter() }.trim()

/** Only the app initiates lookups. Arbitrary sites get no reader bridge or local file permissions. */
internal fun WebView.applyBrowserSettings() {
    applyHoshiWebViewSecurityDefaults()
    settings.apply {
        domStorageEnabled = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        setGeolocationEnabled(false)
        mediaPlaybackRequiresUserGesture = true
        builtInZoomControls = true
        displayZoomControls = false
        // Reflow older Japanese text sites at the display width instead of shrinking a
        // desktop viewport to fit. Users can still pinch to zoom.
        useWideViewPort = false
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
}
