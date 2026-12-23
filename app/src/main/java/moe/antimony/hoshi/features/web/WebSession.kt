package moe.antimony.hoshi.features.web

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Message
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.SavedStateHandle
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

/** What a page could not do, for the user to hear about. */
internal sealed interface WebNotice {
    data object Blocked : WebNotice
    data object Failed : WebNotice
    /** [url] is null when only the page itself could have opened the file. */
    data class Download(val url: String?) : WebNotice
    /** The page asked for a file to upload. */
    data class Upload(val url: String?) : WebNotice
}

/** The parts of a WebView that decide which page is showing. */
internal interface WebSurface {
    val url: String?
    val title: String?
    val canGoForward: Boolean
    /** Equal for as long as the page stays on one entry of the WebView's own Back list. */
    val place: Any?
}

/** One tab. Navigation history stays in memory when switching tabs or opening the EPUB reader, and
 * the address outlives the process. A WebView and its Activity must never be retained by the model. */
internal class WebSession(private val saved: SavedStateHandle = SavedStateHandle()) : ViewModel() {
    private val shown = mutableStateOf(saved.get<String>(ADDRESS)?.let(::safeWebUrl)?.let { BrowserPage(it) })
    var page: BrowserPage?
        get() = shown.value
        private set(value) {
            if (value?.url != shown.value?.url) saved[ADDRESS] = value?.url
            shown.value = value
        }

    private var history: Bundle? = null
    // A new composition can attach before the previous AndroidView releases its view.
    class Owner
    private var owner: Owner? = null
    private var visit: Job? = null

    /** The main-frame load WebView is working on. It reports a load that was given up (a bad
     * certificate, a download, a refused redirect) only as "finished", without ever showing it. */
    private var loading: String? = null
    private var requested = false // by the app, which hides the page on screen until the new one shows
    private var started = false
    private var committed = false
    /** What WebView has yet to report as finished. Asking for the same address again cancels it, and
     * its own report must not pass for the new load's. */
    private var unfinished: String? = null
    private var superseded = false
    /** The page a load hides. WebView keeps it until the load commits. */
    private var covered: BrowserPage? = null

    private fun begin(url: String?, byApp: Boolean) {
        loading = url
        requested = byApp
        started = false
        committed = false
        superseded = false
        if (url != null) unfinished = url
    }

    fun home() {
        owner = null
        visit?.cancel()
        begin(null, byApp = false)
        unfinished = null
        covered = null
        page = null
        history = null
    }

    fun open(url: String, view: WebView?) {
        val safe = safeWebUrl(url) ?: return
        val current = page
        history = null
        if (view == null) covered = null else if (current?.ready == true) covered = current
        val repeated = view != null && unfinished == safe
        begin(safe, byApp = true)
        superseded = repeated
        page = BrowserPage(safe, document = (current?.document ?: 0L) + 1)
        if (current == null || view == null) return
        // Loading the address on screen again would only scroll to its #fragment.
        if (current.ready && view.url?.let(::safeWebUrl) == safe) view.reload() else view.loadUrl(safe)
    }

    /** Returns to the page that a load which has not shown anything hides. The caller stops that load. */
    fun uncover(): Boolean {
        val state = page ?: return false
        val previous = covered?.takeUnless { state.ready } ?: return false
        begin(null, byApp = false)
        covered = null
        page = previous.copy(document = state.document + 1)
        return true
    }

    /** The page events of one WebView. They stop counting once another one has taken over. */
    inner class Events(
        private val token: Owner,
        private val surface: WebSurface,
        private val onVisit: (page: WebPage, replacing: String?) -> Unit,
        private val onNotice: (WebNotice) -> Unit,
        private val now: () -> Long,
    ) {
        private var unvisited = true
        private var shownPlace: Any? = null
        private var recorded: Visit? = null

        val isCurrent: Boolean get() = current() != null
        private fun current(): BrowserPage? = page.takeIf { owner === token }

        fun fail() {
            val state = current() ?: return
            page = state.copy(ready = false, error = true, progress = 100, document = state.document + 1)
        }

        /** Whether the main frame must not go to [address]. */
        fun refuses(address: String, gesture: Boolean, redirect: Boolean): Boolean {
            val url = safeWebUrl(address)
            val state = current() ?: return url == null
            if (url != null) {
                begin(url, byApp = redirect && requested)
                return false
            }
            if (redirect && !state.ready) giveUp()
            if (redirect || gesture) onNotice(WebNotice.Blocked)
            return true
        }

        /** Returns whether the load may go on. */
        fun started(address: String?): Boolean {
            val state = current() ?: return true
            val url = address?.let(::safeWebUrl)
            if (url == null) {
                fail()
                return false
            }
            visit?.cancel()
            unvisited = true
            // Older WebViews announce a tapped link before they know whether it leads to a page.
            if (state.ready) covered = state
            begin(url, byApp = requested && !state.ready)
            started = true
            page = BrowserPage(url, canForward = surface.canGoForward, document = state.document + 1)
            return true
        }

        fun progressed(percent: Int) {
            val state = current() ?: return
            if (!state.ready && !state.error) page = state.copy(progress = percent.coerceIn(0, 100))
        }

        fun titled(title: String?) {
            val state = current() ?: return
            if (state.ready && surface.url?.let(::safeWebUrl) == state.url) page = state.copy(title = title.webTitle())
        }

        /** The document or its address changed. history.pushState and #fragments need not finish afterwards. */
        fun committed(address: String?, reload: Boolean) {
            val state = current() ?: return
            val url = address?.let(::safeWebUrl)
            if (url != null && (url == loading || !state.ready && url == state.url)) {
                committed = true
                covered = null
            }
            if (state.ready && !reload) show(address, sameDocument = true)
        }

        fun visible(address: String?) = show(address, visibleOnly = true)

        fun finished(address: String?) {
            val state = current() ?: return
            val url = address?.let(::safeWebUrl)
            val current = surface.url?.let(::safeWebUrl)
            if (url == unfinished) unfinished = null
            when {
                url != null && url == loading && !committed && !(started && url == current) ->
                    if (superseded) { superseded = false; unfinished = url } else giveUp()
                // A page can change its own address before it has finished loading.
                committed && !state.ready -> show(current)
                else -> show(address)
            }
        }

        fun failed(address: String) {
            if (current()?.url == safeWebUrl(address)) fail()
        }

        /** The certificate cannot be trusted. Only the page itself matters, not something in it. */
        fun distrusted(address: String) {
            if (current() == null || loading == null || committed || safeWebUrl(address) != loading) return
            giveUp()
            if (current()?.error == false) onNotice(WebNotice.Failed)
        }

        fun downloading(address: String) {
            val state = current() ?: return
            begin(null, byApp = false)
            if (!state.ready && !uncover()) fail()
            onNotice(WebNotice.Download(safeWebUrl(address)))
        }

        fun uploading() {
            val state = current() ?: return
            onNotice(WebNotice.Upload(state.url))
        }

        fun lost() {
            fail()
            begin(null, byApp = false)
            covered = null
            owner = null
            visit?.cancel()
            history = null
        }

        /** The load ended without a page. A link leaves the user where they were; an address says so. */
        private fun giveUp() {
            val state = current() ?: return
            val asked = requested
            begin(null, byApp = false)
            if (state.ready || state.error) return
            if (asked || !uncover()) fail()
        }

        private fun show(address: String?, visibleOnly: Boolean = false, sameDocument: Boolean = false) {
            val state = current() ?: return
            val url = address?.let(::safeWebUrl) ?: return
            if (state.error || surface.url?.let(::safeWebUrl) != url) return
            val place = surface.place
            // history.replaceState renames the page on screen. Its card and menu can stay.
            val renamed = sameDocument && place == shownPlace
            shownPlace = place
            val next = state.copy(
                url = url, title = surface.title.webTitle(), ready = true, progress = 100,
                canForward = surface.canGoForward,
                document = if (url == state.url || renamed) state.document else state.document + 1,
            )
            page = next
            covered = null
            if (!visibleOnly && !sameDocument) unfinished = null
            if (visibleOnly || !(unvisited || !state.ready || url != state.url)) return
            unvisited = false
            visit?.cancel()
            if (sameDocument) {
                // Scroll-driven replaceState calls can happen every frame.
                visit = viewModelScope.launch {
                    delay(400)
                    if (current()?.url == url) record(next.entry(), place, sameDocument = true)
                }
            } else {
                record(next.entry(), place, sameDocument = false)
            }
        }

        /** One page is one visit, however often it changes its address or moves on within moments. */
        private fun record(entry: WebPage, place: Any?, sameDocument: Boolean) {
            val time = now()
            val replaced = recorded?.takeIf {
                sameDocument && it.url != entry.url && (it.place == place || time - it.time < PASSING_MILLIS)
            }
            recorded = Visit(entry.url, place, time)
            onVisit(entry, replaced?.url)
        }
    }

    /** Takes over the tab. A new WebView starts by loading the current address. */
    internal fun events(
        token: Owner, surface: WebSurface, onVisit: (page: WebPage, replacing: String?) -> Unit, onNotice: (WebNotice) -> Unit,
        now: () -> Long = { System.nanoTime() / 1_000_000 },
    ): Events {
        owner = token
        visit?.cancel()
        covered = null
        unfinished = null
        begin(page?.url, byApp = true)
        return Events(token, surface, onVisit, onNotice, now)
    }

    fun attach(
        view: WebView, token: Owner, onVisit: (page: WebPage, replacing: String?) -> Unit,
        onNotice: (WebNotice) -> Unit, onGone: () -> Unit,
    ) {
        val initial = page ?: return
        val events = events(token, object : WebSurface {
            override val url: String? get() = view.url
            override val title: String? get() = view.title
            override val canGoForward: Boolean get() = view.canGoForward()
            // The list is capped, so the index alone stops growing at some point.
            override val place: Any? get() = view.copyBackForwardList().let { list ->
                val index = list.currentIndex
                index to if (index > 0) list.getItemAtIndex(index - 1)?.url else null
            }
        }, onVisit, onNotice)

        view.applyBrowserSettings()
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && events.refuses(request.url.toString(), request.hasGesture(), request.isRedirect)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // No app assets, storage, or cleartext exceptions from the app's LAN sync policy.
                val url = request.url
                if (url.scheme == "https" && safeWebUrl(url.toString()) != null) return null
                if (!request.isForMainFrame && url.scheme in setOf("data", "blob", "about")) return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(),
                    ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!events.started(url)) view.stopLoading()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) =
                events.committed(url, isReload)

            override fun onPageCommitVisible(view: WebView, url: String?) = events.visible(url)
            override fun onPageFinished(view: WebView, url: String?) = events.finished(url)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) events.failed(request.url.toString())
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                events.distrusted(error.url)
            }

            override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
                // Reloading asks for the page again. It never repeats what a form sent.
                dontResend.sendToTarget()
                page?.takeIf { events.isCurrent && !it.ready && !it.error }?.let { view.loadUrl(it.url) }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (events.isCurrent) {
                    events.lost()
                    onGone()
                }
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) = events.progressed(newProgress)
            override fun onReceivedTitle(view: WebView, title: String?) = events.titled(title)

            // Without an answer the page's button would stay dead, so tell it that nothing was chosen.
            override fun onShowFileChooser(
                view: WebView, files: ValueCallback<Array<Uri>>, params: FileChooserParams,
            ): Boolean {
                files.onReceiveValue(null)
                events.uploading()
                return true
            }
        }
        view.setDownloadListener { url, _, _, _, _ -> events.downloading(url) }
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
        view.setDownloadListener(null)
        view.stopLoading()
        view.destroy()
    }

    private class Visit(val url: String, val place: Any?, val time: Long)

    private companion object {
        const val ADDRESS = "web_address"
        const val PASSING_MILLIS = 3_000L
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
