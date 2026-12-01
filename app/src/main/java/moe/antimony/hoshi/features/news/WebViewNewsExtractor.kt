package moe.antimony.hoshi.features.news

import moe.antimony.hoshi.network.readLimited
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults
import moe.antimony.hoshi.network.HttpEndpoints
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Renders a page in an off-screen WebView and runs `hoshi-news/extract.js` against its DOM.
 *
 * Nothing here touches the reader's WebViews: this instance is created lazily, never attached to
 * a window, has images and media disabled, and is destroyed when each extraction finishes. The
 * extraction script is polled after `onPageFinished` until it reports the article (or listing)
 * as ready, because client-rendered sites finish loading long after the navigation completes.
 */
class WebViewNewsExtractor internal constructor(
    private val context: Context,
    private val pageTimeoutMillis: Long = 25_000,
    private val pollIntervalMillis: Long = 400,
    private val downloadPage: suspend (String) -> NewsPage = NewsHttp()::page,
    private val downloadResource: (String) -> WebResourceResponse = ::downloadNewsResource,
) : NewsArticleExtractor {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var webView: WebView? = null
    private var pageFinished: CancellableContinuation<Unit>? = null
    private val script: String by lazy {
        appContext.assets.open("hoshi-news/extract.js").bufferedReader().use { it.readText() }
    }

    override suspend fun extractListing(source: NewsSource): List<NewsListingItem> {
        val listing = source.listing as? NewsListing.WebPage
            ?: throw NewsExtractionException("${source.name} is not a web listing")
        val result = run(listing.url, mode = "listing", source = source, pattern = listing.articleUrlPattern)
        val items = result["items"]?.jsonArray ?: JsonArray(emptyList())
        if (items.isEmpty()) {
            // Page diagnostics (anchor samples, viewport, notice state) go to the log; the UI only
            // needs to know that the listing was empty.
            Log.w(TAG, "No articles found on ${listing.url}: ${result["debug"] ?: result["error"] ?: "no diagnostics"}")
            throw NewsNoArticlesException("No articles found on ${listing.url}")
        }
        return items.mapNotNull { element ->
            val item = element.jsonObject
            val url = item.string("url")?.takeIf(HttpEndpoints::publicHttps) ?: return@mapNotNull null
            NewsListingItem(
                url = url,
                title = item.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: url,
                publishedAt = item["publishedAt"]?.jsonPrimitive?.longOrNull,
                imageUrl = item.string("imageUrl"),
            )
        }.distinctBy { it.url }
    }

    override suspend fun extractArticle(source: NewsSource, url: String): ExtractedNewsArticle {
        val result = run(url, mode = "article", source = source, pattern = null)
        val text = result.string("text")?.trim().orEmpty()
        val xhtml = result.string("xhtml").orEmpty()
        if (text.length < MIN_ARTICLE_CHARS) throw NewsExtractionException("No article text found at $url")
        return ExtractedNewsArticle(
            url = result.string("url") ?: url,
            title = result.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: url,
            xhtml = xhtml,
            text = text,
            publishedAt = result["publishedAt"]?.jsonPrimitive?.longOrNull,
            imageUrl = result.string("imageUrl"),
            titleXhtml = result.string("titleXhtml")?.takeIf { it.isNotBlank() },
        )
    }

    private suspend fun run(url: String, mode: String, source: NewsSource, pattern: String?): JsonObject = mutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            if (!HttpEndpoints.publicHttps(url)) throw NewsExtractionException("A public HTTPS article URL is required")
            val publisher = NewsSourceCatalog.trustedWebListing(source, url)
            val downloaded = if (publisher == null) downloadPage(url) else null
            val view = obtainWebView(publisher, downloaded)
            try {
                val loaded = withTimeoutOrNull(pageTimeoutMillis) {
                    suspendCancellableCoroutine { continuation ->
                        pageFinished = continuation
                        view.stopLoading()
                        view.loadUrl(downloaded?.url ?: url)
                    }
                }
                if (loaded == null) throw NewsExtractionException("Timed out loading $url")
                fun options(hints: NewsExtractionHints) = buildString {
                    append("{\"mode\":").append(Json.encodeToString(kotlinx.serialization.serializer<String>(), mode))
                    append(",\"articleUrlPattern\":").append(pattern?.let { Json.encodeToString(kotlinx.serialization.serializer<String>(), it) } ?: "null")
                    append(",\"hints\":").append(Json.encodeToString(NewsExtractionHints.serializer(), hints))
                    append("}")
                }
                val sourceOptions = options(source.hints)
                val redirectedOptions = if (source.hints.acknowledgeSelector == null) sourceOptions
                    else options(source.hints.copy(acknowledgeSelector = null))
                var deadline = System.currentTimeMillis() + pageTimeoutMillis
                var gateExtended = false
                var last: JsonObject? = null
                while (System.currentTimeMillis() < deadline) {
                    if (webView !== view) throw NewsExtractionException("The page renderer crashed while loading $url")
                    val onSource = NewsSourceCatalog.sourceForUrl(view.url.orEmpty()).id == source.id
                    val safeOptions = if (onSource) sourceOptions else redirectedOptions
                    val raw = evaluate(view, "$script\n;window.hoshiNewsExtract($safeOptions);")
                    val parsed = raw?.let { decodeResult(it) }
                    if (parsed != null) {
                        last = parsed
                        if (parsed["ready"]?.jsonPrimitive?.booleanOrNull == true) break
                        // Acknowledging an access notice navigates through a sign-in redirect and
                        // reloads the page; give that round trip its own budget once.
                        if (!gateExtended && parsed["gate"]?.jsonPrimitive?.booleanOrNull == true) {
                            gateExtended = true
                            deadline = System.currentTimeMillis() + pageTimeoutMillis
                        }
                    }
                    delay(pollIntervalMillis)
                }
                last ?: throw NewsExtractionException("Extraction script produced no result for $url")
            } finally {
                pageFinished = null
                if (webView === view) {
                    webView = null
                    view.stopLoading()
                    view.destroy()
                }
            }
        }
    }

    /** `evaluateJavascript` returns a JSON-encoded string; the script itself returns JSON text. */
    private fun decodeResult(raw: String): JsonObject? = runCatching {
        val inner = json.decodeFromString(kotlinx.serialization.serializer<String>(), raw)
        json.parseToJsonElement(inner).jsonObject
    }.getOrNull()

    /** Null when the page produced no value or the renderer never answered. */
    private suspend fun evaluate(view: WebView, code: String): String? = withTimeoutOrNull(EVALUATE_TIMEOUT_MILLIS) {
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(code) { result -> if (continuation.isActive) continuation.resume(result) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun obtainWebView(publisher: NewsSource?, document: NewsPage?): WebView = webView ?: WebView(appContext).also { view ->
        // The view is never attached to a window, so nothing measures it. Without a viewport a
        // client-rendered page sees a 0x0 window and lazy lists driven by IntersectionObserver or
        // media queries never render; lay it out at a phone-sized viewport explicitly.
        val widthSpec = View.MeasureSpec.makeMeasureSpec(VIEWPORT_WIDTH_PX, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(VIEWPORT_HEIGHT_PX, View.MeasureSpec.EXACTLY)
        view.measure(widthSpec, heightSpec)
        view.layout(0, 0, VIEWPORT_WIDTH_PX, VIEWPORT_HEIGHT_PX)
        view.applyHoshiWebViewSecurityDefaults()
        view.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        // Only the registered dynamic publishers need platform authentication/cookie handling.
        // Ordinary shared/RSS articles cannot open direct browser sockets to arbitrary URLs.
        // Cache-only keeps unhandled browser HTTP loads offline while still allowing our
        // shouldInterceptRequest transport to supply GET assets. blockNetworkLoads would also
        // suppress that interception callback on Android WebView.
        if (publisher == null) {
            view.settings.cacheMode = android.webkit.WebSettings.LOAD_CACHE_ONLY
            view.settings.defaultTextEncodingName = "UTF-8"
        }
        view.settings.domStorageEnabled = publisher != null
        // NHK ONE acknowledges the overseas notice through an accountless sign-in on a sibling
        // auth host; WebView blocks that host's cookies as third-party by default, unlike Chrome.
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, publisher?.id == NewsSourceCatalog.NHK_EASY_ID)
        view.settings.blockNetworkImage = true
        view.settings.loadsImagesAutomatically = false
        view.settings.mediaPlaybackRequiresUserGesture = true
        view.settings.userAgentString = NewsHttp.DEFAULT_USER_AGENT
        view.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) = Unit

            override fun onPageFinished(view: WebView?, url: String?) {
                if (view !== webView || url == "about:blank") return
                pageFinished?.takeIf { it.isActive }?.resume(Unit)
                pageFinished = null
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Untrusted pages render here; a crashed renderer must not take the app down.
                // Drop this instance (a fresh one is created on the next request) and fail the
                // caller instead of the process.
                Log.w(TAG, "News WebView renderer gone (crash=${detail?.didCrash()})")
                if (view !== webView) return true
                pageFinished?.takeIf { it.isActive }?.cancel(NewsExtractionException("The page renderer crashed"))
                pageFinished = null
                if (webView === view) webView = null
                view?.destroy()
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !HttpEndpoints.publicHttps(request.url.toString()) ||
                    (request.isForMainFrame && (publisher == null || !publisher.ownsWebNavigation(request.url.host)))

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val path = request?.url?.path?.lowercase().orEmpty()
                // Fonts, video and tracking beacons only slow the render down.
                val url = request?.url
                if (url == null || !HttpEndpoints.publicHttps(url.toString()) || BLOCKED_EXTENSIONS.any { path.endsWith(it) }) {
                    return blocked()
                }
                if (document != null && request.isForMainFrame) {
                    return if (url.toString().substringBefore('#') == document.url.substringBefore('#')) {
                        WebResourceResponse("text/html", document.charset, 200, "OK", mapOf(
                            "Content-Security-Policy" to OFFLINE_PAGE_POLICY,
                            "X-DNS-Prefetch-Control" to "off",
                        ), document.bytes.inputStream())
                    } else blocked()
                }
                if (publisher?.ownsWebNavigation(url.host) == true) {
                    // Registered publisher authentication may submit forms; Chromium owns its
                    // session. Direct requests are limited to that publisher's HTTPS domain.
                    return if (runCatching { HttpEndpoints.publicAddresses(url.host!!) }.isSuccess) null else blocked()
                }
                if (request.method != "GET") return blocked()
                return downloadResource(url.toString())
            }
        }
        webView = view
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val TAG = "HoshiNews"
        const val EVALUATE_TIMEOUT_MILLIS = 5_000L
        const val MIN_ARTICLE_CHARS = 40
        const val VIEWPORT_WIDTH_PX = 1080
        const val VIEWPORT_HEIGHT_PX = 2400
        const val OFFLINE_PAGE_POLICY = "default-src 'none'; script-src https: 'unsafe-inline'; " +
            "style-src https: 'unsafe-inline'; connect-src https:; base-uri 'self'; " +
            "form-action 'none'; frame-src 'none'; worker-src 'none'"
        val BLOCKED_EXTENSIONS = listOf(".woff", ".woff2", ".ttf", ".otf", ".mp4", ".m3u8", ".ts", ".mp3", ".gif", ".webp", ".png", ".jpg", ".jpeg", ".svg")
    }
}

private fun blocked() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)

private fun downloadNewsResource(url: String): WebResourceResponse {
    return try {
        HttpEndpoints.get(url, userAgent = NewsHttp.DEFAULT_USER_AGENT).use { response ->
            // Chromium treats intercepted content as coming from the initial URL. An
            // origin-changing redirect must never be exposed under that identity.
            if (!HttpEndpoints.sameOrigin(url, response.request.url.toString())) return blocked()
            val body = response.body ?: return blocked()
            val type = body.contentType()
            val headers = response.headers.names().filterNot {
                it.equals("Set-Cookie", true) || it.equals("Content-Encoding", true)
            }.associateWith { response.header(it).orEmpty() }
            WebResourceResponse(
                type?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream",
                type?.charset()?.name(), 200, "OK", headers,
                body.byteStream().use { it.readLimited(4 * 1024 * 1024) }.inputStream(),
            )
        }
    } catch (_: java.io.IOException) {
        blocked()
    }
}
