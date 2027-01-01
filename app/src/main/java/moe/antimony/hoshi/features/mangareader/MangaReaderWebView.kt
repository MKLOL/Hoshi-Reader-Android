package moe.antimony.hoshi.features.mangareader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.view.MotionEvent
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.Insets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.ai.MangaStudyWordAt
import moe.antimony.hoshi.features.ai.PretranslationStore
import moe.antimony.hoshi.features.dictionary.MangaPopupBridge
import moe.antimony.hoshi.features.dictionary.MangaPopupPage
import moe.antimony.hoshi.features.reader.ReaderNavigationDirection
import moe.antimony.hoshi.features.reader.ReaderSelectionBridge
import moe.antimony.hoshi.features.reader.ReaderSelectionCommand
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSelectionScripts
import moe.antimony.hoshi.features.reader.ReaderSwipeGestureTracker
import moe.antimony.hoshi.mokuro.MokuroBook
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

private const val MANGA_SWIPE_MIN_DISTANCE = 72f
private const val MANGA_NAVIGATION_MAX_ZOOM = 1.01f

/**
 * The WebView that renders one mokuro manga page at a time.
 *
 * Mirrors the EPUB reader's `ChapterWebView` one-content-load-per-page pattern: each page
 * is a self-contained HTML document ([MangaPageHtml]) loaded via `loadDataWithBaseURL` with
 * the `https://hoshi.local/manga/` base URL, so the page image URL is intercepted by
 * [MangaWebResourceBridge]. Navigating pages just reloads the WebView with the next page's
 * HTML.
 *
 * Text selection -> dictionary lookup reuses the shared EPUB mechanism: the injected
 * [ReaderSelectionScripts] source plus a [ReaderSelectionBridge] bound to the
 * `HoshiTextSelection` JavaScript interface. OCR text is invisible until tapped — a tap
 * goes through `window.hoshiManga.handleTap` ([MangaPageHtml]): the first tap on a bubble
 * just reveals it, a second tap on that revealed bubble looks the tapped word up, a tap on
 * the copy button copies the bubble via the `HoshiMangaClipboard` interface
 * ([MangaClipboardBridge]), and a tap on empty artwork hides every revealed bubble.
 *
 * Right-to-left navigation: a right swipe moves *forward* in reading order and a left swipe
 * moves *backward* — see [MangaPageNavigation]. A tap never turns the page; it is reserved
 * for the OCR interactions above, so page turning is driven by swipes, the chrome buttons,
 * and the hardware page/volume keys.
 */
@Composable
internal fun MangaReaderWebView(
    book: MokuroBook,
    bookRoot: File,
    pageIndex: Int,
    renderConfig: MangaPageRenderConfig,
    pageRenderCache: MangaPageRenderCache,
    onNavigate: (ReaderNavigationDirection) -> Unit,
    onTextSelected: (ReaderSelectionData, WebView) -> Unit,
    onSelectionCleared: () -> Unit,
    /** Bubble OCR text plus its mokuro address (`p{page}b{block}`), null when unknown. */
    onAskAi: (String, String?) -> Unit,
    onPageReady: (Int) -> Unit,
    onWebViewReady: (WebView) -> Unit,
    modifier: Modifier = Modifier,
    /** A hidden bubble was tapped to show its text: its OCR text and mokuro block id, if known. */
    onBubbleRevealed: (String, String?) -> Unit = { _, _ -> },
    /** A bubble's Copy button copied its OCR text. */
    onBubbleCopied: (String) -> Unit = {},
    initialViewport: MangaPreviewViewport? = null,
    onPageLoadStarted: () -> Unit = {},
    actionInsets: Insets = Insets.NONE,
    onRendererLost: () -> Unit = {},
    onBackgroundTap: () -> Unit = {},
    onPopupPageChanged: ((WebView, MangaPopupPage?) -> Unit)? = null,
) {
    val currentOnNavigate = rememberUpdatedState(onNavigate)
    val currentOnTextSelected = rememberUpdatedState(onTextSelected)
    val currentOnSelectionCleared = rememberUpdatedState(onSelectionCleared)
    val currentOnBackgroundTap = rememberUpdatedState(onBackgroundTap)
    val currentOnAskAi = rememberUpdatedState(onAskAi)
    val currentOnBubbleRevealed = rememberUpdatedState(onBubbleRevealed)
    val currentOnBubbleCopied = rememberUpdatedState(onBubbleCopied)
    val currentOnPageReady = rememberUpdatedState(onPageReady)
    val currentOnPopupPageChanged = rememberUpdatedState(onPopupPageChanged)

    val imageLoader = pageRenderCache.imageLoader
    val resourceBridge = remember(book, bookRoot, imageLoader) { MangaWebResourceBridge(bookRoot, book, imageLoader) }

    val page = book.pages[pageIndex.coerceIn(0, book.pages.lastIndex)]
    // Word taps also use the tokenizer on kana-only pages and with furigana hidden.
    LaunchedEffect(renderConfig.textSizePreview) {
        if (!renderConfig.textSizePreview) withContext(Dispatchers.Default) { MangaFurigana.prepareTokenizer() }
    }
    val studyWordAt = remember(bookRoot) { AtomicReference<MangaStudyWordAt?>() }
    LaunchedEffect(bookRoot, page, renderConfig.textSizePreview) {
        studyWordAt.set(null)
        if (renderConfig.textSizePreview) return@LaunchedEffect
        PretranslationStore.studyRevisions.collectLatest {
            val lookup = withContext(Dispatchers.IO) {
                val blocks = page.textBoxes.associate { box ->
                    "p${page.index}b${box.blockIndex}" to box.lines.joinToString("\n")
                }
                PretranslationStore.prepareStudyWords(bookRoot, blocks)
            }
            studyWordAt.set(lookup)
        }
    }
    // Re-keyed on the viewport size so a real viewport change (rotation) reloads the page
    // with fresh dimensions baked in — see MangaPageHtml's frame-sizing script.
    // The image URL carries the file's version, and file metadata is never read on the main
    // thread: a page turned to renders at once from the version its neighbour preparation read,
    // and a page never looked at yet loads once the background read below finishes.
    var html by remember(page, renderConfig, pageRenderCache) {
        mutableStateOf(pageRenderCache.knownHtmlFor(page, renderConfig))
    }
    LaunchedEffect(page, renderConfig, pageRenderCache) {
        // Revalidate in the background: an image replaced since its version was read gets a new
        // URL, and the changed HTML reloads the page.
        html = withContext(Dispatchers.IO) { pageRenderCache.htmlFor(page, renderConfig) }
    }

    var rendererGeneration by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.runtime.key(resourceBridge, rendererGeneration) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                MangaWebView(context, if (onPopupPageChanged != null) MangaPopupBridge() else null).apply {
                    popupBridge?.let { addJavascriptInterface(it, "HoshiPopup") }
                    pendingViewport = initialViewport
                    applyHoshiWebViewSecurityDefaults()
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    setBackgroundColor(AndroidColor.TRANSPARENT)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    // OCR font sizes are derived from mokuro's image coordinates; Android's
                    // text zoom would resize only the DOM text, not the artwork it must track.
                    settings.textZoom = 100
                    // Android WebView ships with `minimumFontSize=8` by default — any CSS
                    // `font-size` below 8 px gets silently bumped up. That hurts the manga
                    // OCR overlay specifically: the parser clamp and the wrap-fallback both
                    // need to set sub-8-px fonts on tiny bubbles so the text fits the OCR
                    // box, and a silently larger render breaks the fit-to-box invariant the
                    // whole reveal pipeline depends on. Drop the floor.
                    settings.minimumFontSize = 1
                    settings.minimumLogicalFontSize = 1
                    // Deliberately NOT setting useWideViewPort / loadWithOverviewMode: those make
                    // the WebView size its layout viewport from a <meta viewport> tag (for zooming
                    // desktop pages to fit) and leave CSS vh / % heights resolving to 0 for our
                    // own generated document. Left at defaults, the layout viewport is the
                    // WebView's own size, so 100vh / height:100% work.
                    addJavascriptInterface(
                        // The shared selection bridge now hands back a `selectionRects` callback
                        // for the EPUB reader's Compose highlight overlay; the manga reader does
                        // not use that — it highlights the matched word with the in-page CSS
                        // Custom Highlight (see MangaPageHtml's `::highlight(hoshi-selection)`),
                        // so it ignores `selectionRects` and applies the highlight here.
                        ReaderSelectionBridge(this, popupBridge?.let { it::resolveWord },
                            studyWordAt = { id, text, offset -> studyWordAt.get()?.invoke(id, text, offset) },
                        ) { selection, _ ->
                            val current = tag as? MangaPageLoadToken
                            if (current != null && selection.mangaLoadSequence == current.sequence) {
                                currentOnTextSelected.value(selection, this)
                            }
                        },
                        "HoshiTextSelection",
                    )
                    addJavascriptInterface(
                        // Lets a revealed bubble's copy button copy the whole bubble's OCR text.
                        MangaClipboardBridge(context) { text -> currentOnBubbleCopied.value(text) },
                        "HoshiMangaClipboard",
                    )
                    addJavascriptInterface(
                        // Lets a revealed bubble's ChatGPT button send the bubble text for a
                        // lookup; MangaReaderScreen turns it into the ChatGPT popup.
                        MangaAiBridge { bubbleText, blockId -> currentOnAskAi.value(bubbleText, blockId) },
                        "HoshiMangaAi",
                    )
                    addJavascriptInterface(
                        MangaTapBridge(
                            onBackgroundTap = { currentOnBackgroundTap.value() },
                            onSelectedNothing = { currentOnSelectionCleared.value() },
                            onBubbleRevealed = { text, blockId -> currentOnBubbleRevealed.value(text, blockId) },
                            onScrollableBubbleRegions = bubbleScrollRegions::update,
                            isCurrentDocument = { sequence -> (tag as? MangaPageLoadToken)?.sequence == sequence },
                        ),
                        "HoshiMangaTap",
                    )
                    webViewClient = MangaWebViewClient(resourceBridge, imageLoader, onRendererLost = {
                        invalidateDictionaryPage(currentOnPopupPageChanged.value)
                        onRendererLost()
                        rendererGeneration++
                    }) { token ->
                        popupBridge?.let { currentOnPopupPageChanged.value?.invoke(this, MangaPopupPage(this, token.sequence, it)) }
                        currentOnPageReady.value(token.pageIndex)
                    }
                    attachMangaTouchListener(currentOnNavigate)
                    onWebViewReady(this)
                }
            },
            onRelease = { webView ->
                // Tear the WebView down when the reader leaves composition: it holds a
                // JavaScript interface and, via the Activity context, can otherwise leak
                // until GC. destroy() also stops any in-flight load.
                webView.invalidateDictionaryPage(currentOnPopupPageChanged.value)
                webView.tag = null
                webView.destroy()
            },
            update = { webView ->
                if (webView.actionInsets != actionInsets) {
                    webView.actionInsets = actionInsets
                    webView.syncMangaHostScale()
                }
                // The WebViewClient and touch listener are attached once in factory(); both
                // read rememberUpdatedState values, so they stay current without being
                // re-allocated on every recomposition. update() only swaps the page content.
                val pageHtml = html ?: return@AndroidView
                val hash = pageHtml.hashCode()
                val previous = webView.tag as? MangaPageLoadToken
                if (previous?.pageIndex == page.index && previous.htmlHash == hash) return@AndroidView
                if (previous != null) {
                    if (previous.pageIndex != page.index) webView.pendingViewport = null
                    else if (webView.readyLoad == previous) webView.pendingViewport = webView.captureMangaPreviewViewport()
                    // A superseded same-page load must keep the last ready viewport.
                }
                val token = MangaPageLoadToken(page.index, hash, ++webView.loadSequence, renderConfig.textSizePreview)
                imageLoader?.onPageRequested(page.index)
                webView.invalidateDictionaryPage(currentOnPopupPageChanged.value)
                webView.tag = token
                webView.bubbleScrollRegions.reset(page.index)
                onPageLoadStarted()
                webView.loadDataWithBaseURL(
                    MangaPageHtml.BASE_URL,
                    pageHtml.replaceFirst("<head>", "<head><script>window.hoshiMangaLoadSequence=${token.sequence};</script>"),
                    "text/html", "utf-8", null,
                )
            },
        )
    }
}

private class MangaWebView(context: Context, val popupBridge: MangaPopupBridge?) : WebView(context) {
    var popupBounds: List<ReaderSelectionRect> = emptyList()

    fun invalidateDictionaryPage(onPageChanged: ((WebView, MangaPopupPage?) -> Unit)?) {
        popupBounds = emptyList()
        popupBridge?.reset()
        onPageChanged?.invoke(this, null)
    }

    val bubbleScrollRegions = MangaBubbleScrollRegions()
    var loadSequence = 0L
    var readyLoad: MangaPageLoadToken? = null
    var finalizingLoad: MangaPageLoadToken? = null
    var pendingViewport: MangaPreviewViewport? = null
    var actionInsets: Insets = Insets.NONE

    fun mangaZoomScale(): Float {
        // The fitted document uses initial/minimum-scale=1. Never adopt a restored zoom as
        // the baseline: it would make a zoomed page look fitted to the swipe/selection code.
        return rawMangaScale() / resources.displayMetrics.density
    }
}

/** A ready document will not post a second onPageReady when a rapid turn returns to it. */
internal fun WebView.readyMangaPageIndex(): Int? {
    val view = this as? MangaWebView ?: return null
    return view.readyLoad?.takeIf { it == view.tag }?.pageIndex
}

private data class MangaPageLoadToken(
    val pageIndex: Int,
    val htmlHash: Int,
    val sequence: Long,
    val preview: Boolean,
)

@SuppressLint("ClickableViewAccessibility")
private fun MangaWebView.attachMangaTouchListener(
    onNavigate: androidx.compose.runtime.State<(ReaderNavigationDirection) -> Unit>,
) {
    val webView = this
    setOnTouchListener(
        object : View.OnTouchListener {
            private val tracker = ReaderSwipeGestureTracker(minDistance = MANGA_SWIPE_MIN_DISTANCE)
            private val navigationGate = MangaTouchNavigationGate()
            private var gestureInsideContent = false

            override fun onTouch(view: View, event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val density = webView.resources.displayMetrics.density
                    val x = event.x / density
                    val y = event.y / density
                    gestureInsideContent = webView.bubbleScrollRegions.containsTouch(event.x, event.y, density) ||
                        webView.popupBounds.any { x >= it.x && x < it.x + it.width && y >= it.y && y < it.y + it.height }
                }
                val decision = navigationGate.onTouch(
                    action = event.toMangaTouchAction(),
                    pointerCount = event.pointerCount,
                )
                val suppressPageNavigation = gestureInsideContent
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    gestureInsideContent = false
                }
                if (suppressPageNavigation || decision == MangaTouchNavigationDecision.CancelTracking) {
                    tracker.onCancel()
                    // WebView still receives the complete gesture for paragraph scrolling,
                    // selection and pinch zoom. Suppression lasts even after leaving its rect.
                    return false
                }

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> tracker.onDown(event.x, event.y, event.eventTime)
                    MotionEvent.ACTION_MOVE -> dispatch(tracker.onMove(event.x, event.y, event.eventTime))
                    MotionEvent.ACTION_UP -> dispatch(tracker.onUp(event.x, event.y, event.eventTime))
                    MotionEvent.ACTION_CANCEL -> tracker.onCancel()
                }
                return false
            }

            private fun dispatch(result: ReaderSwipeGestureTracker.Result) {
                when (result) {
                    ReaderSwipeGestureTracker.Result.LeftSwipe -> {
                        dispatchSwipe(MangaSwipeDirection.Left)
                    }
                    ReaderSwipeGestureTracker.Result.RightSwipe -> {
                        dispatchSwipe(MangaSwipeDirection.Right)
                    }
                    is ReaderSwipeGestureTracker.Result.Tap -> Unit
                    ReaderSwipeGestureTracker.Result.None -> Unit
                }
            }

            private fun dispatchSwipe(direction: MangaSwipeDirection) {
                if (!webView.shouldDispatchMangaSwipe()) {
                    tracker.onCancel()
                    return
                }
                onNavigate.value(MangaPageNavigation.directionForSwipe(direction))
            }
        },
    )
}

@Suppress("DEPRECATION")
private fun WebView.rawMangaScale(): Float = scale

internal data class MangaPreviewViewport(val scale: Float, val scrollX: Int, val scrollY: Int)

internal fun MangaPopupPage.setGestureBounds(bounds: List<ReaderSelectionRect>) {
    val reader = webView as? MangaWebView ?: return
    if ((reader.tag as? MangaPageLoadToken)?.sequence == sequence) reader.popupBounds = bounds
}

internal fun WebView.isMangaPageReady(): Boolean =
    this is MangaWebView && readyLoad != null && readyLoad == tag

internal fun WebView.mangaViewportForReload(): MangaPreviewViewport? {
    val manga = this as? MangaWebView ?: return null
    return if (isMangaPageReady()) captureMangaPreviewViewport() else manga.pendingViewport
}

internal fun WebView.captureMangaPreviewViewport() = MangaPreviewViewport(rawMangaScale(), scrollX, scrollY)

internal fun WebView.restoreMangaPreviewViewport(viewport: MangaPreviewViewport) {
    val current = rawMangaScale()
    if (current.isFinite() && current > 0 && viewport.scale.isFinite() && viewport.scale > 0) {
        if (abs(current - viewport.scale) > 0.001f) zoomBy(viewport.scale / current)
        scrollTo(viewport.scrollX, viewport.scrollY)
        syncMangaHostScale()
    }
}


private fun WebView.hasMangaViewport(expected: MangaPreviewViewport): Boolean {
    val actual = captureMangaPreviewViewport()
    return abs(actual.scale - expected.scale) <= 0.01f &&
        abs(actual.scrollX - expected.scrollX) <= 1 && abs(actual.scrollY - expected.scrollY) <= 1
}

private fun WebView.mangaZoomScale(): Float =
    (this as? MangaWebView)?.mangaZoomScale()
        ?: 1f

private fun WebView.shouldDispatchMangaSwipe(): Boolean =
    shouldDispatchMangaSwipe(
        canScrollLeft = canScrollHorizontally(-1),
        canScrollRight = canScrollHorizontally(1),
        zoomScale = mangaZoomScale(),
    )

internal fun shouldDispatchMangaSwipe(
    canScrollLeft: Boolean,
    canScrollRight: Boolean,
    zoomScale: Float,
): Boolean =
    !canScrollLeft &&
        !canScrollRight &&
        (zoomScale.isNaN() || zoomScale <= MANGA_NAVIGATION_MAX_ZOOM)

private fun WebView.syncMangaHostScale() {
    val scale = mangaZoomScale()
        .takeIf { it.isFinite() && it > 0f }
        ?: 1f
    val insets = (this as? MangaWebView)?.actionInsets ?: Insets.NONE
    val density = resources.displayMetrics.density
    evaluateJavascript(
        "window.hoshiManga && window.hoshiManga.setHostScale($scale, " +
            "[${insets.left / density}, ${insets.top / density}, ${insets.right / density}, ${insets.bottom / density}])",
        null,
    )
}

private fun MotionEvent.toMangaTouchAction(): MangaTouchAction =
    when (actionMasked) {
        MotionEvent.ACTION_DOWN -> MangaTouchAction.Down
        MotionEvent.ACTION_MOVE -> MangaTouchAction.Move
        MotionEvent.ACTION_UP -> MangaTouchAction.Up
        MotionEvent.ACTION_POINTER_DOWN -> MangaTouchAction.PointerDown
        MotionEvent.ACTION_POINTER_UP -> MangaTouchAction.PointerUp
        MotionEvent.ACTION_CANCEL -> MangaTouchAction.Cancel
        else -> MangaTouchAction.Other
    }

/** Clears any active in-page text selection and hides an unadopted manga popup card. */
internal fun WebView.clearMangaSelection() {
    evaluateJavascript(
        "window.hoshiMangaDictionary?.discardSelection();${ReaderSelectionCommand.ClearSelection.source}",
        null,
    )
}

/** Hides any revealed OCR bubble plates/action buttons before taking a raw page crop. */
internal fun WebView.clearMangaRevealedBubbles() {
    evaluateJavascript(
        "window.hoshiManga && window.hoshiManga.clearRevealed && window.hoshiManga.clearRevealed()",
        null,
    )
}

private class MangaWebViewClient(
    private val resourceBridge: MangaWebResourceBridge,
    private val imageLoader: MangaImageLoaderBackend?,
    private val onRendererLost: () -> Unit,
    private val onPageReady: (MangaPageLoadToken) -> Unit,
) : WebViewClient() {
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        val uri = request.url ?: return null
        if (uri.scheme != "https" || uri.encodedAuthority != MangaWebResourceBridge.HOST) return null
        return (view as? MangaWebView)?.popupBridge?.intercept(view, request)
            ?: resourceBridge.resourceForUrl(uri.toString())
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        // The only navigated document is our generated manga page. The dictionary iframe
        // starts at its inherited about:blank and is populated directly by the packaged renderer.
        return !MangaWebResourceBridge.permitsNavigation(request.url?.toString(), request.isForMainFrame)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        if (requestUrlHost(url) != MangaWebResourceBridge.HOST) return
        val manga = view as? MangaWebView ?: return
        val token = view.tag as? MangaPageLoadToken ?: return
        // All pages use the same base URL. An older navigation's callback cannot finish a
        // new document until the document itself confirms its identity.
        view.evaluateJavascript("window.hoshiMangaLoadSequence") { identity ->
            if (identity != token.sequence.toString() || view.tag != token || manga.finalizingLoad == token) return@evaluateJavascript
            manga.finalizingLoad = token
            val viewport = manga.pendingViewport ?: MangaPreviewViewport(manga.resources.displayMetrics.density, 0, 0)
            // A page turn can still report the previous document's zoom at onPageFinished.
            // Apply the intended viewport to the committed document and verify it before reporting ready.
            manga.afterVisualState(token) {
                manga.restoreMangaPreviewViewport(viewport)
                finishPage(manga, token, retryViewport = viewport)
            }
        }
    }

    private fun finishPage(
        view: MangaWebView,
        token: MangaPageLoadToken,
        retryViewport: MangaPreviewViewport? = null,
    ) {
        view.syncMangaHostScale()
        val fit = if (token.preview) "window.hoshiManga && window.hoshiManga.revealPreview()" else "0"
        view.evaluateJavascript(fit) {
            if (view.tag != token) return@evaluateJavascript
            view.afterVisualState(token) {
                if (retryViewport != null && !view.hasMangaViewport(retryViewport)) {
                    // The first scale read can still describe the old document. Apply the
                    // saved viewport once more after the new frame and refit preview text
                    // against it. The retry is bounded because the new viewport may clamp pan.
                    view.restoreMangaPreviewViewport(retryViewport)
                    finishPage(view, token)
                    return@afterVisualState
                }
                view.readyLoad = token
                onPageReady(token)
                imageLoader?.prepareAdjacentImages(token.pageIndex) { script ->
                    view.post {
                        if (view.tag == token && view.isAttachedToWindow) view.evaluateJavascript(script, null)
                    }
                }
            }
        }
    }

    override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
        super.onScaleChanged(view, oldScale, newScale)
        view.syncMangaHostScale()
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        view.tag = null
        onRendererLost()
        return true
    }

    private fun requestUrlHost(url: String?): String? =
        url?.let(android.net.Uri::parse)?.host
}

private var mangaPageReadyRequestId = 0L

private fun nextMangaPageReadyRequestId(): Long {
    mangaPageReadyRequestId += 1L
    return mangaPageReadyRequestId
}

private fun MangaWebView.afterVisualState(token: MangaPageLoadToken, action: () -> Unit) {
    postVisualStateCallback(nextMangaPageReadyRequestId(), object : WebView.VisualStateCallback() {
        override fun onComplete(requestId: Long) {
            if (tag == token) action()
        }
    })
}
