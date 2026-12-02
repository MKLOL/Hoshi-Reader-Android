package moe.antimony.hoshi.features.dictionary

import moe.antimony.hoshi.ui.theme.largeScreenUiScale
import moe.antimony.hoshi.features.reader.resolveDictionary
import moe.antimony.hoshi.ui.theme.PopupReadability
import moe.antimony.hoshi.ui.theme.popupReadabilityForWindow
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.Insets
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.LookupEngine
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.features.anki.AnkiPopupSettings
import moe.antimony.hoshi.features.anki.AnkiViewModel
import moe.antimony.hoshi.features.audio.AudioRequestHandler
import moe.antimony.hoshi.features.audio.LocalAudioRepository
import moe.antimony.hoshi.features.audio.WordAudioPlayer
import moe.antimony.hoshi.features.reader.ReaderFontManager
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val PopupSelectionEInkLineSizeCssPx = 1.5f

// The native dictionary query (JNI) for a word tapped inside an open popup must not run on the main
// thread. Serialize child lookups off the UI thread; each host cancels superseded requests and
// cancels its scope on release, so a completed JNI call cannot revive a dismissed popup.
private val popupChildLookupDispatcher = Dispatchers.IO.limitedParallelism(1)

@Composable
internal fun LookupPopupAndroidStack(
    popups: List<LookupPopupItem>,
    onPopupsChange: (List<LookupPopupItem>) -> Unit,
    lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
    modifier: Modifier = Modifier,
    onRootPopupDismissed: () -> Boolean = { false },
    rootHighlightRects: List<ReaderSelectionRect> = emptyList(),
    rootHighlightDarkMode: Boolean = false,
    rootHighlightEInkMode: Boolean = false,
    rootHighlightVerticalWriting: Boolean = false,
    rootHighlightEInkStyle: PopupSelectionEInkStyle = PopupSelectionEInkStyle.Underline,
    onPopupBoundsChanged: (List<ReaderSelectionRect>) -> Unit = {},
    dismissOnOutsideStylusTouch: Boolean = true,
    viewportInsets: Insets = Insets.NONE,
) {
    val context = LocalContext.current
    val appContainer = LocalHoshiAppContainer.current
    val ankiViewModel: AnkiViewModel = viewModel(
        factory = remember(appContainer) {
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AnkiViewModel(appContainer.ankiRepository) as T
            }
        },
    )
    val ankiUiState by ankiViewModel.uiState.collectAsState()
    val assets = remember(context) { LookupPopupAssets.load(context) }
    val controller = remember(context) {
        LookupPopupOverlayController(
            context = context,
            assets = assets,
            fontManager = appContainer.readerFontManager,
        )
    }
    AndroidView(
        modifier = modifier,
        factory = { controller.view },
        onRelease = { controller.release() },
        update = {
            controller.view.viewportInsets = viewportInsets
            controller.update(
                popups = popups,
                rootHighlightRects = rootHighlightRects,
                rootHighlightDarkMode = rootHighlightDarkMode,
                rootHighlightEInkMode = rootHighlightEInkMode,
                rootHighlightVerticalWriting = rootHighlightVerticalWriting,
                rootHighlightEInkStyle = rootHighlightEInkStyle,
                ankiViewModel = ankiViewModel,
                ankiSettings = ankiUiState.popupSettings,
                onPopupsChange = onPopupsChange,
                lookupChildPopup = lookupChildPopup,
                onRootPopupDismissed = onRootPopupDismissed,
                onPopupBoundsChanged = onPopupBoundsChanged,
                dismissOnOutsideStylusTouch = dismissOnOutsideStylusTouch,
                sasayakiWasPaused = false,
                sasayakiIsPlaying = false,
                onSasayakiReplayCue = {},
                onSasayakiTogglePlayback = {},
                onSasayakiPauseStateCleared = {},
                onSasayakiPlayForward = {},
                onPrepareSasayakiAudio = { _, _ -> null },
            )
        },
    )
}

private class LookupPopupOverlayController(
    context: Context,
    private val assets: LookupPopupAssets,
    private val fontManager: ReaderFontManager,
) {
    val view = LookupPopupOverlayLayout(context)
    private val childHosts = linkedMapOf<String, LookupPopupHostView>()
    private val rootHighlightView = PopupSelectionHighlightView(context)
    private var lastUpdate: OverlayUpdate? = null
    private val resizeUpdate = Runnable { lastUpdate?.let(::applyUpdate) }

    init {
        // onSizeChanged runs after children were measured, during AndroidView's layout.
        // Updating their LayoutParams there can leave the old measured size in place.
        // Apply the new viewport after that pass so requestLayout remeasures the popups.
        view.onOverlaySizeChanged = {
            view.removeCallbacks(resizeUpdate)
            view.post(resizeUpdate)
        }
        view.onOutsideStylusTouch = ::dismissFromOverlay
        view.onPopupBoundsChanged = { lastUpdate?.onPopupBoundsChanged?.invoke(it) }
        view.addView(
            rootHighlightView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun dismissFromOverlay() {
        val update = lastUpdate ?: return
        if (update.popups.isEmpty()) return
        if (!update.onRootPopupDismissed()) {
            update.onPopupsChange(emptyList())
        }
    }

    fun update(
        popups: List<LookupPopupItem>,
        rootHighlightRects: List<ReaderSelectionRect>,
        rootHighlightDarkMode: Boolean,
        rootHighlightEInkMode: Boolean,
        rootHighlightVerticalWriting: Boolean,
        rootHighlightEInkStyle: PopupSelectionEInkStyle,
        ankiViewModel: AnkiViewModel,
        ankiSettings: AnkiPopupSettings,
        onPopupsChange: (List<LookupPopupItem>) -> Unit,
        lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
        onRootPopupDismissed: () -> Boolean,
        onPopupBoundsChanged: (List<ReaderSelectionRect>) -> Unit,
        dismissOnOutsideStylusTouch: Boolean,
        sasayakiWasPaused: Boolean,
        sasayakiIsPlaying: Boolean,
        onSasayakiReplayCue: (SasayakiMatch) -> Unit,
        onSasayakiTogglePlayback: () -> Unit,
        onSasayakiPauseStateCleared: () -> Unit,
        onSasayakiPlayForward: (SasayakiMatch) -> Unit,
        onPrepareSasayakiAudio: suspend (SasayakiMatch, String) -> String?,
    ) {
        lastUpdate = OverlayUpdate(
            popups = popups,
            rootHighlightRects = rootHighlightRects,
            rootHighlightDarkMode = rootHighlightDarkMode,
            rootHighlightEInkMode = rootHighlightEInkMode,
            rootHighlightVerticalWriting = rootHighlightVerticalWriting,
            rootHighlightEInkStyle = rootHighlightEInkStyle,
            ankiViewModel = ankiViewModel,
            ankiSettings = ankiSettings,
            onPopupsChange = onPopupsChange,
            lookupChildPopup = lookupChildPopup,
            onRootPopupDismissed = onRootPopupDismissed,
            onPopupBoundsChanged = onPopupBoundsChanged,
            dismissOnOutsideStylusTouch = dismissOnOutsideStylusTouch,
            sasayakiWasPaused = sasayakiWasPaused,
            sasayakiIsPlaying = sasayakiIsPlaying,
            onSasayakiReplayCue = onSasayakiReplayCue,
            onSasayakiTogglePlayback = onSasayakiTogglePlayback,
            onSasayakiPauseStateCleared = onSasayakiPauseStateCleared,
            onSasayakiPlayForward = onSasayakiPlayForward,
            onPrepareSasayakiAudio = onPrepareSasayakiAudio,
        )
        lastUpdate?.let(::applyUpdate)
    }

    fun release() {
        lastUpdate = null
        view.removeCallbacks(resizeUpdate)
        view.onOverlaySizeChanged = {}
        view.onOutsideStylusTouch = {}
        view.onPopupBoundsChanged = {}
        // Destroy every remaining popup WebView when the overlay leaves composition so no native
        // render context survives the reader teardown.
        childHosts.values.forEach { it.release() }
        childHosts.clear()
    }

    private fun applyUpdate(update: OverlayUpdate) {
        // The overlay sits above the reader WebView. When no popup is visible it must leave the
        // input path entirely; some stylus implementations do not pass through a visible full-size
        // parent even when its touch dispatch returns false.
        view.visibility = lookupPopupOverlayVisibility(hasPopups = update.popups.isNotEmpty())
        if (update.popups.isEmpty()) update.onPopupBoundsChanged(emptyList())
        view.dismissOnOutsideStylusTouch = update.dismissOnOutsideStylusTouch

        rootHighlightView.update(
            rects = if (update.popups.isNotEmpty()) update.rootHighlightRects else emptyList(),
            darkMode = update.rootHighlightDarkMode,
            eInkMode = update.rootHighlightEInkMode,
            verticalWriting = update.rootHighlightVerticalWriting,
            eInkStyle = update.rootHighlightEInkStyle,
        )

        val childPopups = update.popups
        val childKeys = childPopups.mapTo(mutableSetOf()) { it.id }
        childHosts.keys.filterNot(childKeys::contains).forEach { key ->
            // release() removes the host from the overlay and destroys its WebView so the popup's
            // native context and JS bridge are not leaked as popups come and go during reading.
            childHosts.remove(key)?.release()
        }
        childPopups.forEachIndexed { childIndex, popup ->
            val index = childIndex
            val host = childHosts.getOrPut(popup.id) {
                LookupPopupHostView(view.context, assets, fontManager).also { view.addView(it) }
            }
            host.update(
                popup = popup,
                index = index,
                allPopups = update.popups,
                ankiViewModel = update.ankiViewModel,
                ankiSettings = update.ankiSettings,
                isContentVisible = true,
                isPopupActive = true,
                onPopupsChange = update.onPopupsChange,
                lookupChildPopup = update.lookupChildPopup,
                onRootPopupDismissed = update.onRootPopupDismissed,
                onContentReady = { view.reportPopupBounds() },
                sasayakiWasPaused = update.sasayakiWasPaused,
                sasayakiIsPlaying = update.sasayakiIsPlaying,
                onSasayakiReplayCue = update.onSasayakiReplayCue,
                onSasayakiTogglePlayback = update.onSasayakiTogglePlayback,
                onSasayakiPauseStateCleared = update.onSasayakiPauseStateCleared,
                onSasayakiPlayForward = update.onSasayakiPlayForward,
                onPrepareSasayakiAudio = update.onPrepareSasayakiAudio,
            )
            host.bringToFront()
        }
    }
}

internal fun lookupPopupOverlayVisibility(hasPopups: Boolean): Int =
    if (hasPopups) View.VISIBLE else View.GONE

private data class OverlayUpdate(
    val popups: List<LookupPopupItem>,
    val rootHighlightRects: List<ReaderSelectionRect>,
    val rootHighlightDarkMode: Boolean,
    val rootHighlightEInkMode: Boolean,
    val rootHighlightVerticalWriting: Boolean,
    val rootHighlightEInkStyle: PopupSelectionEInkStyle,
    val ankiViewModel: AnkiViewModel,
    val ankiSettings: AnkiPopupSettings,
    val onPopupsChange: (List<LookupPopupItem>) -> Unit,
    val lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
    val onRootPopupDismissed: () -> Boolean,
    val onPopupBoundsChanged: (List<ReaderSelectionRect>) -> Unit,
    val dismissOnOutsideStylusTouch: Boolean,
    val sasayakiWasPaused: Boolean,
    val sasayakiIsPlaying: Boolean,
    val onSasayakiReplayCue: (SasayakiMatch) -> Unit,
    val onSasayakiTogglePlayback: () -> Unit,
    val onSasayakiPauseStateCleared: () -> Unit,
    val onSasayakiPlayForward: (SasayakiMatch) -> Unit,
    val onPrepareSasayakiAudio: suspend (SasayakiMatch, String) -> String?,
)

private class LookupPopupOverlayLayout(context: Context) : FrameLayout(context) {
    var viewportInsets = Insets.NONE
    var onOverlaySizeChanged: () -> Unit = {}
    var onOutsideStylusTouch: () -> Unit = {}
    var onPopupBoundsChanged: (List<ReaderSelectionRect>) -> Unit = {}
    var dismissOnOutsideStylusTouch = true
    private val touchStreamTracker = PopupTouchStreamTracker()

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        onOverlaySizeChanged()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        reportPopupBounds()
    }

    fun reportPopupBounds() {
        val density = resources.displayMetrics.density.toDouble()
        onPopupBoundsChanged((0 until childCount).mapNotNull { index ->
            val child = getChildAt(index)
            if (child !is LookupPopupHostView || child.visibility != VISIBLE || child.alpha == 0f ||
                child.width <= 0 || child.height <= 0
            ) return@mapNotNull null
            ReaderSelectionRect(child.left / density, child.top / density, child.width / density, child.height / density)
        })
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val hitPopup = hitPopup(event)
        if (dismissOnOutsideStylusTouch && shouldDismissForOutsideStylusTouch(
                actionMasked = event.actionMasked,
                toolType = event.getToolType(0),
                hitPopup = hitPopup,
            )
        ) {
            onOutsideStylusTouch()
            return true
        }

        val shouldDispatch = touchStreamTracker.shouldDispatch(event.actionMasked, hitPopup)
        if (!shouldDispatch) return false
        val handled = super.dispatchTouchEvent(event)
        touchStreamTracker.onDispatchResult(event.actionMasked, handled)
        return handled
    }

    private fun hitPopup(event: MotionEvent): Boolean {
        for (index in childCount - 1 downTo 0) {
            val child = getChildAt(index)
            if (child !is LookupPopupHostView || child.visibility != VISIBLE || child.alpha == 0f) continue
            if (event.x >= child.left && event.x < child.right && event.y >= child.top && event.y < child.bottom) {
                return true
            }
        }
        return false
    }
}

internal fun shouldDismissForOutsideStylusTouch(
    actionMasked: Int,
    toolType: Int,
    hitPopup: Boolean,
): Boolean =
    actionMasked == MotionEvent.ACTION_DOWN && !hitPopup && isStylusTool(toolType)

private fun isStylusTool(toolType: Int): Boolean =
    toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

internal class PopupTouchStreamTracker {
    private var activePopupStream = false

    fun shouldDispatch(actionMasked: Int, hitPopup: Boolean): Boolean =
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> hitPopup
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            -> activePopupStream || hitPopup
            else -> activePopupStream || hitPopup
        }

    fun onDispatchResult(actionMasked: Int, handled: Boolean) {
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> activePopupStream = handled
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            -> activePopupStream = false
        }
    }
}

@SuppressLint("ViewConstructor")
private class LookupPopupHostView(
    context: Context,
    private val assets: LookupPopupAssets,
    private val fontManager: ReaderFontManager,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val callbacks = PopupWebViewCallbackHolder(PopupWebViewCallbacks())
    private val lookupResultsHolder = PopupLookupResultsHolder(emptyList())
    private val selectionOffsetHolder = PopupSelectionOffsetHolder()
    @Volatile private var activeAudioSettings = moe.antimony.hoshi.features.audio.AudioSettings()
    private val webView = createWebView(context)
    private val selectionHighlightView = PopupSelectionHighlightView(context)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val actionBar = PopupControlBar(context)
    private val sasayakiBar = PopupControlBar(context)
    private var loadedState: LookupPopupState? = null
    private var loadedAnkiSettings: AnkiPopupSettings? = null
    private var contentReady = false
    private var pendingDocumentLoad: (() -> Unit)? = null
    private var clearSelectionSignal = 0
    private var popupScale = 1.0
    private var fontScale = 1.0
    private var documentScale = 1.0
    private var documentFontScale = 1.0
    private var readability = PopupReadability()
    private var uiScale = 1.0
    private var backCount = 0
    private var forwardCount = 0
    private var currentFrame: PopupFrameDp? = null
    private val lookupScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var childLookupJob: Job? = null

    init {
        addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        content.addView(actionBar)
        content.addView(sasayakiBar)
        content.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(
            selectionHighlightView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        actionBar.visibility = GONE
        sasayakiBar.visibility = GONE
        visibility = INVISIBLE
        alpha = 0f
    }

    /**
     * Removes this host from the overlay and destroys its WebView so the popup's native render
     * context and JS bridge are reclaimed instead of leaking across a reading session. A fresh host
     * is created per popup id, so a released host is never reused.
     */
    fun release() {
        lookupScope.cancel()
        (parent as? ViewGroup)?.removeView(this)
        webView.release()
    }

    fun update(
        popup: LookupPopupItem,
        index: Int,
        allPopups: List<LookupPopupItem>,
        ankiViewModel: AnkiViewModel,
        ankiSettings: AnkiPopupSettings,
        isContentVisible: Boolean,
        isPopupActive: Boolean,
        onPopupsChange: (List<LookupPopupItem>) -> Unit,
        lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
        onRootPopupDismissed: () -> Boolean,
        onContentReady: (String) -> Unit,
        sasayakiWasPaused: Boolean,
        sasayakiIsPlaying: Boolean,
        onSasayakiReplayCue: (SasayakiMatch) -> Unit,
        onSasayakiTogglePlayback: () -> Unit,
        onSasayakiPauseStateCleared: () -> Unit,
        onSasayakiPlayForward: (SasayakiMatch) -> Unit,
        onPrepareSasayakiAudio: suspend (SasayakiMatch, String) -> String?,
    ) {
        val state = popup.state
        activeAudioSettings = state.audioSettings
        val overlayView = parent as? View ?: return
        // A previously GONE overlay has no real viewport until its first layout.
        if (overlayView.width <= 0 || overlayView.height <= 0) return
        uiScale = largeScreenUiScale(
            overlayView.width / density.toDouble(),
            overlayView.height / density.toDouble(),
        )
        state.previewUiScale?.let { uiScale = it }
        readability = popupReadabilityForWindow(context, overlayView.width, overlayView.height)
        actionBar.setUiScale(uiScale)
        sasayakiBar.setUiScale(uiScale)
        val style = state.cardStyle.resolveDictionary(readability, state.width, state.height, state.popupScale)
        // Sizing changes update the existing document so dragging a slider preserves scroll
        // position and never replaces the WebView or flashes an empty dictionary.
        if (loadedState?.hasSameDocumentAs(state) != true || loadedAnkiSettings != ankiSettings) {
            loadedState = state
            loadedAnkiSettings = ankiSettings
            callbacks.documentGeneration++
            contentReady = false
            backCount = 0
            forwardCount = 0
            webView.clearActionButtons()
            lookupResultsHolder.results = state.results
            pendingDocumentLoad = {
                documentScale = popupScale
                documentFontScale = fontScale
                webView.loadDataWithBaseURL("https://hoshi.local/popup/", renderHtml(state, ankiSettings), "text/html", "UTF-8", null)
            }
        }
        if (popupScale != style.scale * uiScale || fontScale != style.fontScale) {
            popupScale = style.scale * uiScale
            fontScale = style.fontScale
            if (pendingDocumentLoad == null) applyCardTypography()
        }
        if (clearSelectionSignal != popup.clearSelectionSignal) {
            childLookupJob?.cancel()
            clearSelectionSignal = popup.clearSelectionSignal
            selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
            webView.evaluateJavascript("window.hoshiSelection.clearSelection()", null)
        }

        val frame = state.popupFrame(
            overlayView.width,
            overlayView.height,
            (overlayView as? LookupPopupOverlayLayout)?.viewportInsets ?: Insets.NONE,
        )
        currentFrame = frame
        syncSelectionOffset(frame, state, popup.sasayakiCue)
        callbacks.callbacks = callbacksFor(
            popup = popup,
            index = index,
            allPopups = allPopups,
            ankiViewModel = ankiViewModel,
            isPopupActive = isPopupActive,
            onPopupsChange = onPopupsChange,
            lookupChildPopup = lookupChildPopup,
            onRootPopupDismissed = onRootPopupDismissed,
            onContentReady = onContentReady,
            isContentVisible = isContentVisible,
            onPrepareSasayakiAudio = onPrepareSasayakiAudio,
        )
        updateBars(
            popup = popup,
            allPopups = allPopups,
            state = state,
            index = index,
            sasayakiWasPaused = sasayakiWasPaused,
            sasayakiIsPlaying = sasayakiIsPlaying,
            onPopupsChange = onPopupsChange,
            onRootPopupDismissed = onRootPopupDismissed,
            onSasayakiReplayCue = onSasayakiReplayCue,
            onSasayakiTogglePlayback = onSasayakiTogglePlayback,
            onSasayakiPauseStateCleared = onSasayakiPauseStateCleared,
            onSasayakiPlayForward = onSasayakiPlayForward,
        )
        background = state.popupBackground()
        foreground = state.popupOutline()
        webView.setActionButtonTint(state.controlContentColor())
        val interactive = isPopupActive && isContentVisible && contentReady
        webView.setPopupInputEnabled(interactive)
        webView.isEnabled = interactive
        webView.isClickable = interactive
        if (!interactive) webView.clearFocus()
        layoutAt(frame)
        visibility = if (isPopupActive) VISIBLE else INVISIBLE
        alpha = if (interactive) 1f else 0f
        if (!isPopupActive) selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
        loadDocumentIfMeasured()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        loadDocumentIfMeasured()
    }

    private fun hasMeasuredCard(): Boolean = width > 0 && height > 0 &&
        width == layoutParams.width && height == layoutParams.height &&
        webView.width == width - paddingLeft - paddingRight && webView.height > 0

    private fun loadDocumentIfMeasured() {
        val load = pendingDocumentLoad ?: return
        if (!hasMeasuredCard()) return
        pendingDocumentLoad = null
        load()
    }

    private fun callbacksFor(
        popup: LookupPopupItem,
        index: Int,
        allPopups: List<LookupPopupItem>,
        ankiViewModel: AnkiViewModel,
        isPopupActive: Boolean,
        onPopupsChange: (List<LookupPopupItem>) -> Unit,
        lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
        onRootPopupDismissed: () -> Boolean,
        onContentReady: (String) -> Unit,
        isContentVisible: Boolean,
        onPrepareSasayakiAudio: suspend (SasayakiMatch, String) -> String?,
    ): PopupWebViewCallbacks {
        val state = popup.state
        return PopupWebViewCallbacks(
            onTapOutside = {
                childLookupJob?.cancel()
                selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
                if (isPopupActive) onPopupsChange(closeChildPopups(allPopups, index))
            },
            onSwipeDismiss = {
                if (isPopupActive) dismiss(index, allPopups, onPopupsChange, onRootPopupDismissed)
            },
            onOpenLink = context::openPopupExternalLink,
            onTextSelected = { selection, reply ->
                childLookupJob?.cancel()
                if (!isPopupActive) {
                    reply(null)
                } else {
                    // Run the native dictionary query off the main thread, then apply the resulting
                    // child popup and report the highlight count back on the main thread. Selecting a
                    // word inside an open popup must not block the UI thread on the JNI lookup.
                    childLookupJob = lookupScope.launch {
                        val lookup = withContext(popupChildLookupDispatcher) {
                            lookupChildPopup(selection)
                        }
                        if (lookup == null) {
                            selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
                            reply(null)
                        } else {
                            val (childPopup, highlightCount) = lookup
                            onPopupsChange(closeChildPopups(allPopups, index) + childPopup.withoutRootInsets())
                            reply(highlightCount)
                        }
                    }
                }
            },
            onSelectionRectsLoaded = { rects ->
                selectionHighlightView.update(rects, state.darkMode, state.eInkMode)
            },
            onLookupRedirect = { query ->
                LookupEngine.lookup(query, state.dictionarySettings.maxResults, state.dictionarySettings.scanLength)
            },
            onLookupRedirected = { count ->
                if (count > 0) {
                    backCount += 1
                    forwardCount = 0
                    updateControlBar(state)
                    syncSelectionOffsetForCurrentFrame(state, popup.sasayakiCue)
                }
            },
            onPlayWordAudio = { url, mode ->
                WordAudioPlayer.get(context).play(url, mode)
            },
            onMineEntry = mine@{ payload, reply ->
                if (state.previewUiScale != null) { reply(false); return@mine }
                lookupScope.launch {
                    val miningContext = try {
                        popup.sasayakiCue?.let { cue ->
                            state.ankiContext.copy(
                                sasayakiAudioPath = onPrepareSasayakiAudio(cue, state.selection.sentence),
                            )
                        } ?: state.ankiContext
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        reply(false)
                        return@launch
                    }
                    ankiViewModel.mineEntryAsync(payload, miningContext, reply)
                }
            },
            onDuplicateCheck = { expression, reply ->
                if (state.previewUiScale != null) reply(false) else ankiViewModel.duplicateCheckAsync(expression, reply)
            },
            onContentReady = ready@{ viewportWidth ->
                val expectedWidth = webView.width / density.toDouble()
                if (!hasMeasuredCard() || abs(viewportWidth - expectedWidth) > 1.0) return@ready
                if (documentScale != popupScale || documentFontScale != fontScale) applyCardTypography()
                if (state.results.isNotEmpty()) {
                    // A DOM-ready message can arrive before Chromium has painted the word.
                    // Reveal only the completed frame for the current, still-attached document.
                    webView.postVisualStateCallback(callbacks.documentGeneration, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (requestId != callbacks.documentGeneration || !isAttachedToWindow ||
                                !hasMeasuredCard() || abs(viewportWidth - webView.width / density) > 1.0) return
                            contentReady = true
                            val interactive = isPopupActive && isContentVisible
                            webView.setPopupInputEnabled(interactive)
                            webView.isEnabled = interactive
                            webView.isClickable = interactive
                            alpha = if (interactive) 1f else 0f
                            onContentReady(popup.id)
                        }
                    })
                }
            },
            onScroll = {
                childLookupJob?.cancel()
                selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
                if (isPopupActive) {
                    val nextPopups = closeChildPopupsForScrolledParent(allPopups, index)
                    if (nextPopups != allPopups) onPopupsChange(nextPopups)
                }
            },
        )
    }

    private fun updateBars(
        popup: LookupPopupItem,
        allPopups: List<LookupPopupItem>,
        state: LookupPopupState,
        index: Int,
        sasayakiWasPaused: Boolean,
        sasayakiIsPlaying: Boolean,
        onPopupsChange: (List<LookupPopupItem>) -> Unit,
        onRootPopupDismissed: () -> Boolean,
        onSasayakiReplayCue: (SasayakiMatch) -> Unit,
        onSasayakiTogglePlayback: () -> Unit,
        onSasayakiPauseStateCleared: () -> Unit,
        onSasayakiPlayForward: (SasayakiMatch) -> Unit,
    ) {
        updateControlBar(state)
        actionBar.onFirst = {
            if (backCount > 0) {
                backCount -= 1
                forwardCount += 1
                webView.evaluateJavascript(
                    "window.navigateBack(); if (typeof syncButtonFrames === 'function') requestAnimationFrame(syncButtonFrames)",
                    null,
                )
                updateControlBar(state)
                syncSelectionOffsetForCurrentFrame(state, popup.sasayakiCue)
            }
        }
        actionBar.onSecond = {
            if (forwardCount > 0) {
                forwardCount -= 1
                backCount += 1
                webView.evaluateJavascript(
                    "window.navigateForward(); if (typeof syncButtonFrames === 'function') requestAnimationFrame(syncButtonFrames)",
                    null,
                )
                updateControlBar(state)
                syncSelectionOffsetForCurrentFrame(state, popup.sasayakiCue)
            }
        }
        actionBar.onThird = {
            dismiss(index, allPopups, onPopupsChange, onRootPopupDismissed)
        }

        sasayakiBar.visibility = if (popup.sasayakiCue == null) GONE else VISIBLE
        popup.sasayakiCue?.let { cue ->
            sasayakiBar.configure(
                tint = state.controlContentColor(),
                dividerColor = state.popupBorderColor(),
                firstIcon = R.drawable.ic_material_rounded_replay,
                secondIcon = if (sasayakiIsPlaying || sasayakiWasPaused) R.drawable.ic_material_rounded_pause else R.drawable.ic_material_rounded_play_arrow,
                thirdIcon = R.drawable.ic_material_rounded_start,
                firstDescription = context.getString(R.string.sasayaki_replay_cue),
                secondDescription = context.getString(
                    if (sasayakiIsPlaying || sasayakiWasPaused) {
                        R.string.sasayaki_pause
                    } else {
                        R.string.sasayaki_play
                    },
                ),
                thirdDescription = context.getString(R.string.sasayaki_play_from_cue),
                firstEnabled = true,
                secondEnabled = true,
                thirdEnabled = true,
                center = true,
            )
            sasayakiBar.onFirst = {
                WordAudioPlayer.get(context).stop()
                onSasayakiReplayCue(cue)
            }
            sasayakiBar.onSecond = {
                WordAudioPlayer.get(context).stop()
                if (sasayakiWasPaused) onSasayakiPauseStateCleared() else onSasayakiTogglePlayback()
            }
            sasayakiBar.onThird = {
                WordAudioPlayer.get(context).stop()
                onSasayakiPlayForward(cue)
            }
        }
    }

    private fun updateControlBar(state: LookupPopupState) {
        val show = state.popupActionBar || backCount > 0 || forwardCount > 0
        actionBar.visibility = if (show) VISIBLE else GONE
        if (!show) return
        actionBar.configure(
            tint = state.controlContentColor(),
            dividerColor = state.popupBorderColor(),
            firstIcon = R.drawable.ic_material_rounded_arrow_back,
            secondIcon = R.drawable.ic_material_rounded_arrow_forward,
            thirdIcon = R.drawable.ic_material_rounded_close,
            firstDescription = context.getString(R.string.action_back),
            secondDescription = context.getString(R.string.action_forward),
            thirdDescription = context.getString(R.string.action_close),
            firstEnabled = backCount > 0,
            secondEnabled = forwardCount > 0,
            thirdEnabled = true,
            center = false,
        )
    }

    private fun dismiss(
        index: Int,
        allPopups: List<LookupPopupItem>,
        onPopupsChange: (List<LookupPopupItem>) -> Unit,
        onRootPopupDismissed: () -> Boolean,
    ) {
        childLookupJob?.cancel()
        val rootDismissHandled = index == 0 && onRootPopupDismissed()
        if (!rootDismissHandled) onPopupsChange(dismissPopupAt(allPopups, index))
    }

    private fun applyCardTypography() {
        // Keep the initial HTML's scale recorded until contentReady: an update sent while
        // loading may have reached the old document and must be applied again to the new one.
        webView.evaluateJavascript(
            "document.documentElement.style.zoom = '$popupScale'; document.documentElement.style.setProperty('--hoshi-popup-font-scale', '$fontScale'); if (typeof syncButtonFrames === 'function') requestAnimationFrame(syncButtonFrames)",
            null,
        )
    }

    private fun renderHtml(
        state: LookupPopupState,
        ankiSettings: AnkiPopupSettings,
    ): String = LookupPopupHtml.render(
        results = state.results,
        documentGeneration = callbacks.documentGeneration,
        dictionaryStyles = state.dictionaryStyles,
        settings = state.dictionarySettings,
        swipeToDismiss = state.swipeToDismiss,
        swipeThreshold = state.swipeThreshold,
        reducedMotionScrolling = state.reducedMotionScrolling,
        reducedMotionScrollPercent = state.reducedMotionScrollPercent,
        reducedMotionSwipeThreshold = state.reducedMotionSwipeThreshold,
        darkMode = state.darkMode,
        eInkMode = state.eInkMode,
        audioSettings = state.audioSettings,
        ankiSettings = ankiSettings,
        fontFaceCss = fontManager.popupFontFaceCss(),
        popupScale = popupScale / uiScale,
        fontScale = fontScale,
        uiScale = uiScale,
    )

    private fun createWebView(context: Context): PopupActionButtonWebView =
        PopupActionButtonWebView(context).apply {
            applyHoshiWebViewSecurityDefaults()
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.offscreenPreRaster = true
            setBackgroundColor(AndroidColor.TRANSPARENT)
            installPopupBridge(
                PopupWebViewBridge(
                    webView = this,
                    callbackHolder = callbacks,
                    lookupResultsHolder = lookupResultsHolder,
                    selectionOffsetHolder = selectionOffsetHolder,
                ),
            )
            webViewClient = PopupMessageWebViewClient(
                callbackHolder = callbacks,
                audioRequestHandler = AudioRequestHandler(LocalAudioRepository.fromContext(context), settings = { activeAudioSettings }),
                assets = assets,
                fontManager = fontManager,
            )
        }

    private fun layoutAt(frame: PopupFrameDp) {
        val params = (layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(1, 1)
        val width = frame.widthDp.dpToPx()
        val height = frame.heightDp.dpToPx()
        val left = frame.leftDp.dpToPx()
        val top = frame.topDp.dpToPx()
        if (params.width != width || params.height != height || params.leftMargin != left || params.topMargin != top) {
            params.width = width
            params.height = height
            params.leftMargin = left
            params.topMargin = top
            layoutParams = params
        }
    }

    private fun LookupPopupState.popupFrame(parentWidthPx: Int, parentHeightPx: Int, viewportInsets: Insets): PopupFrameDp {
        val leftInset = viewportInsets.left / density.toDouble()
        val rightInset = viewportInsets.right / density.toDouble()
        val screenWidthDp = (parentWidthPx.takeIf { it > 0 } ?: width.dpToPx()) / density.toDouble()
        val screenHeightDp = (parentHeightPx.takeIf { it > 0 } ?: height.dpToPx()) / density
        val style = cardStyle.resolveDictionary(readability, width, height, popupScale)
        val frame = LookupPopupLayout(
            selectionRect = selection.rect.copy(x = selection.rect.x - leftInset),
            screenWidth = (screenWidthDp - leftInset - rightInset).coerceAtLeast(1.0),
            screenHeight = screenHeightDp.toDouble(),
            maxWidth = style.width,
            maxHeight = style.height,
            uiScale = uiScale,
            isVertical = isVertical,
            isFullWidth = isFullWidth,
            topInset = maxOf(topInset, viewportInsets.top / density.toDouble()),
            bottomInset = maxOf(bottomInset, viewportInsets.bottom / density.toDouble()),
            mangaPopupOnLeft = selection.mangaPopupOnLeft,
            mangaLookupGlyphRect = selection.mangaLookupGlyphRect?.let { it.copy(x = it.x - leftInset) },
        ).calculate()
        return PopupFrameDp(
            leftDp = frame.centerX - frame.width / 2 + leftInset,
            topDp = frame.centerY - frame.height / 2,
            widthDp = frame.width,
            heightDp = frame.height,
        )
    }

    private fun syncSelectionOffsetForCurrentFrame(state: LookupPopupState, sasayakiCue: SasayakiMatch?) {
        syncSelectionOffset(currentFrame ?: return, state, sasayakiCue)
    }

    private fun syncSelectionOffset(
        frame: PopupFrameDp,
        state: LookupPopupState,
        sasayakiCue: SasayakiMatch?,
    ) {
        val controlsHeight = popupSelectionControlsHeight(
            popupActionBar = state.popupActionBar,
            backCount = backCount,
            forwardCount = forwardCount,
            hasSasayakiCue = sasayakiCue != null,
        ) * uiScale
        selectionOffsetHolder.offsetX = frame.leftDp
        selectionOffsetHolder.offsetY = frame.topDp + controlsHeight
        selectionOffsetHolder.highlightOffsetX = 0.0
        selectionOffsetHolder.highlightOffsetY = controlsHeight
    }

    private fun Double.dpToPx(): Int = (this * density).toInt().coerceAtLeast(1)
    private fun Int.dpToPx(): Int = (this * density).toInt().coerceAtLeast(1)
}

internal fun popupSelectionOffsetY(
    frameTopDp: Double,
    popupActionBar: Boolean,
    backCount: Int,
    forwardCount: Int,
    hasSasayakiCue: Boolean,
    uiScale: Double = 1.0,
): Double =
    frameTopDp + popupSelectionControlsHeight(
        popupActionBar = popupActionBar,
        backCount = backCount,
        forwardCount = forwardCount,
        hasSasayakiCue = hasSasayakiCue,
    ) * uiScale

private fun popupSelectionControlsHeight(
    popupActionBar: Boolean,
    backCount: Int,
    forwardCount: Int,
    hasSasayakiCue: Boolean,
): Double =
    (if (popupActionBar || backCount > 0 || forwardCount > 0) PopupControlTotalHeightDp else 0.0) +
        (if (hasSasayakiCue) PopupControlTotalHeightDp else 0.0)

private class PopupControlBar(context: Context) : LinearLayout(context) {
    var onFirst: () -> Unit = {}
    var onSecond: () -> Unit = {}
    var onThird: () -> Unit = {}

    private val row = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(8.dp, 0, 8.dp, 0)
    }
    private val first = controlButton(context)
    private val second = controlButton(context)
    private val third = controlButton(context)
    private val spacer = View(context)
    private val divider = View(context)

    init {
        orientation = VERTICAL
        row.addView(first, LinearLayout.LayoutParams(ControlSizeDp.dp, ControlSizeDp.dp))
        row.addView(second, LinearLayout.LayoutParams(ControlSizeDp.dp, ControlSizeDp.dp).apply { leftMargin = 12.dp })
        row.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(third, LinearLayout.LayoutParams(ControlSizeDp.dp, ControlSizeDp.dp).apply { leftMargin = 12.dp })
        addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ControlHeightDp.dp))
        addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1.dp))
        first.setOnClickListener { onFirst() }
        second.setOnClickListener { onSecond() }
        third.setOnClickListener { onThird() }
    }

    private var uiScale = 1.0

    fun setUiScale(scale: Double) {
        if (uiScale == scale) return
        uiScale = scale
        fun px(dp: Int) = (dp * scale * resources.displayMetrics.density).roundToInt()
        row.setPadding(px(8), 0, px(8), 0)
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(ControlHeightDp))
        divider.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(1))
        listOf(first, second, third).forEachIndexed { index, button ->
            button.layoutParams = LinearLayout.LayoutParams(px(ControlSizeDp), px(ControlSizeDp)).apply {
                if (index > 0) leftMargin = px(12)
            }
            button.scaleType = if (scale == 1.0) ImageView.ScaleType.CENTER else ImageView.ScaleType.FIT_CENTER
            val padding = px(if (scale == 1.0) 6 else 4)
            button.setPadding(padding, padding, padding, padding)
        }
    }

    fun configure(
        tint: Int,
        dividerColor: Int,
        firstIcon: Int,
        secondIcon: Int,
        thirdIcon: Int,
        firstDescription: String,
        secondDescription: String,
        thirdDescription: String,
        firstEnabled: Boolean,
        secondEnabled: Boolean,
        thirdEnabled: Boolean,
        center: Boolean,
    ) {
        row.gravity = if (center) Gravity.CENTER else Gravity.CENTER_VERTICAL
        spacer.visibility = if (center) GONE else VISIBLE
        first.update(firstIcon, tint, firstDescription, firstEnabled)
        second.update(secondIcon, tint, secondDescription, secondEnabled)
        third.update(thirdIcon, tint, thirdDescription, thirdEnabled)
        divider.setBackgroundColor(dividerColor)
    }

    private fun controlButton(context: Context): ImageButton =
        ImageButton(context).apply {
            setBackgroundColor(AndroidColor.TRANSPARENT)
            scaleType = ImageView.ScaleType.CENTER
            isFocusable = false
            setPadding(6.dp, 6.dp, 6.dp, 6.dp)
        }

    private fun ImageButton.update(icon: Int, tint: Int, description: String, enabled: Boolean) {
        setImageResource(icon)
        contentDescription = description
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.3f
        imageTintList = ColorStateList.valueOf(tint)
    }
}

internal enum class PopupSelectionEInkStyle {
    Underline,
    Box,
}

internal data class PopupSelectionBoxEdges(
    val top: Boolean = true,
    val right: Boolean = true,
    val bottom: Boolean = true,
    val left: Boolean = true,
)

internal fun popupSelectionBoxRects(
    rects: List<ReaderSelectionRect>,
    verticalWriting: Boolean,
): List<ReaderSelectionRect> {
    val merged = mutableListOf<ReaderSelectionRect>()
    rects.filter { it.width > 0.0 && it.height > 0.0 }.forEach { rect ->
        val previous = merged.lastOrNull()
        if (previous != null && popupSelectionRectsInlineAdjacent(previous, rect, verticalWriting)) {
            merged[merged.lastIndex] = previous.union(rect)
        } else {
            merged += rect
        }
    }
    return merged
}

internal fun popupSelectionBoxEdges(
    rects: List<ReaderSelectionRect>,
    verticalWriting: Boolean,
    viewportWidth: Double,
    viewportHeight: Double,
): List<PopupSelectionBoxEdges> {
    val edges = rects.map { PopupSelectionBoxEdges() }.toMutableList()
    for (index in 0 until rects.lastIndex) {
        if (!popupSelectionSplitAcrossPage(rects[index], rects[index + 1], verticalWriting, viewportWidth, viewportHeight)) {
            continue
        }
        if (verticalWriting) {
            edges[index] = edges[index].copy(bottom = false)
            edges[index + 1] = edges[index + 1].copy(top = false)
        } else {
            edges[index] = edges[index].copy(right = false)
            edges[index + 1] = edges[index + 1].copy(left = false)
        }
    }
    return edges
}

private fun popupSelectionRectsInlineAdjacent(
    first: ReaderSelectionRect,
    second: ReaderSelectionRect,
    verticalWriting: Boolean,
): Boolean {
    val tolerance = 1.0
    return if (verticalWriting) {
        val sameColumn = popupSelectionRangesOverlap(
            first.x,
            first.x + first.width,
            second.x,
            second.x + second.width,
            tolerance,
        )
        val touches = popupSelectionRangesOverlap(
            first.y,
            first.y + first.height,
            second.y,
            second.y + second.height,
            tolerance,
        )
        sameColumn && touches
    } else {
        val sameLine = popupSelectionRangesOverlap(
            first.y,
            first.y + first.height,
            second.y,
            second.y + second.height,
            tolerance,
        )
        val touches = popupSelectionRangesOverlap(
            first.x,
            first.x + first.width,
            second.x,
            second.x + second.width,
            tolerance,
        )
        sameLine && touches
    }
}

private fun popupSelectionRangesOverlap(
    firstStart: Double,
    firstEnd: Double,
    secondStart: Double,
    secondEnd: Double,
    tolerance: Double,
): Boolean = secondStart <= firstEnd + tolerance && secondEnd >= firstStart - tolerance

private fun ReaderSelectionRect.union(other: ReaderSelectionRect): ReaderSelectionRect {
    val left = min(x, other.x)
    val top = min(y, other.y)
    val right = max(x + width, other.x + other.width)
    val bottom = max(y + height, other.y + other.height)
    return ReaderSelectionRect(
        x = left,
        y = top,
        width = right - left,
        height = bottom - top,
    )
}

private fun popupSelectionSplitAcrossPage(
    first: ReaderSelectionRect,
    second: ReaderSelectionRect,
    verticalWriting: Boolean,
    viewportWidth: Double,
    viewportHeight: Double,
): Boolean {
    val tolerance = 8.0
    return if (verticalWriting) {
        val sameWidth = abs(first.width - second.width) <= tolerance
        val wrapsToNextLine = first.y > second.y + tolerance
        val touchesPageEdge = first.y + first.height >= viewportHeight - tolerance ||
            second.y <= tolerance
        sameWidth && (wrapsToNextLine || touchesPageEdge)
    } else {
        val sameHeight = abs(first.height - second.height) <= tolerance
        val wrapsToNextLine = first.y + first.height <= second.y + tolerance &&
            first.x > second.x + tolerance
        val touchesPageEdge = first.x + first.width >= viewportWidth - tolerance ||
            second.x <= tolerance
        sameHeight && (wrapsToNextLine || touchesPageEdge)
    }
}

private class PopupSelectionHighlightView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var rects = emptyList<ReaderSelectionRect>()
    private var darkMode = false
    private var eInkMode = false
    private var verticalWriting = false
    private var eInkStyle = PopupSelectionEInkStyle.Underline

    fun update(
        rects: List<ReaderSelectionRect>,
        darkMode: Boolean,
        eInkMode: Boolean,
        verticalWriting: Boolean = false,
        eInkStyle: PopupSelectionEInkStyle = PopupSelectionEInkStyle.Underline,
    ) {
        this.rects = rects
        this.darkMode = darkMode
        this.eInkMode = eInkMode
        this.verticalWriting = verticalWriting
        this.eInkStyle = eInkStyle
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val drawRects = if (eInkMode && eInkStyle == PopupSelectionEInkStyle.Box) {
            popupSelectionBoxRects(rects, verticalWriting)
        } else {
            rects
        }
        val boxEdges = if (eInkMode && eInkStyle == PopupSelectionEInkStyle.Box) {
            popupSelectionBoxEdges(
                rects = drawRects,
                verticalWriting = verticalWriting,
                viewportWidth = width / density.toDouble(),
                viewportHeight = height / density.toDouble(),
            )
        } else {
            emptyList()
        }
        drawRects.forEachIndexed { index, rect ->
            if (rect.width <= 0.0 || rect.height <= 0.0) return@forEachIndexed
            val left = (rect.x * density).roundToInt().toFloat()
            val top = (rect.y * density).roundToInt().toFloat()
            val right = ((rect.x + rect.width) * density).roundToInt().toFloat()
            val bottom = ((rect.y + rect.height) * density).roundToInt().toFloat()
            paint.style = Paint.Style.FILL
            if (eInkMode) {
                paint.isAntiAlias = false
                paint.color = if (darkMode) AndroidColor.WHITE else AndroidColor.BLACK
                val lineHeight = (PopupSelectionEInkLineSizeCssPx * density).roundToInt().coerceAtLeast(1).toFloat()
                if (eInkStyle == PopupSelectionEInkStyle.Box) {
                    val edges = boxEdges.getOrElse(index) { PopupSelectionBoxEdges() }
                    drawBoxEdges(canvas, left, top, right, bottom, lineHeight, edges)
                } else if (verticalWriting) {
                    val lineLeft = (right - 2f * density - lineHeight).coerceAtLeast(left).roundToInt().toFloat()
                    canvas.drawRect(lineLeft, top, lineLeft + lineHeight, bottom, paint)
                } else {
                    val lineTop = (bottom - 2f * density).roundToInt().toFloat()
                    canvas.drawRect(left, lineTop, right, lineTop + lineHeight, paint)
                }
            } else {
                paint.isAntiAlias = true
                paint.color = if (darkMode) AndroidColor.argb(82, 255, 255, 255) else AndroidColor.argb(82, 160, 160, 160)
                canvas.drawRect(RectF(left, top, right, bottom), paint)
            }
        }
    }

    private fun drawBoxEdges(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        lineHeight: Float,
        edges: PopupSelectionBoxEdges,
    ) {
        val rightLineLeft = (right - lineHeight).coerceAtLeast(left)
        val rightLineRight = rightLineLeft + lineHeight
        val bottomLineTop = (bottom - lineHeight).coerceAtLeast(top)
        val bottomLineBottom = bottomLineTop + lineHeight
        val inlineEnd = right
        val blockEnd = bottom
        if (edges.top) canvas.drawRect(left, top, inlineEnd, top + lineHeight, paint)
        if (edges.right) canvas.drawRect(rightLineLeft, top, rightLineRight, blockEnd, paint)
        if (edges.bottom) canvas.drawRect(left, bottomLineTop, inlineEnd, bottomLineBottom, paint)
        if (edges.left) canvas.drawRect(left, top, left + lineHeight, blockEnd, paint)
    }
}

private fun LookupPopupItem.withoutRootInsets(): LookupPopupItem {
    if (state.topInset == 0.0 && state.bottomInset == 0.0) return this
    return copy(
        state = state.copy(
            topInset = 0.0,
            bottomInset = 0.0,
        ),
    )
}

private fun LookupPopupState.popupBackground(): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = if (eInkMode) 0f else 8.dp.toFloat()
        setColor(if (darkMode) AndroidColor.BLACK else AndroidColor.WHITE)
    }

private fun LookupPopupState.popupOutline(): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = if (eInkMode) 0f else 8.dp.toFloat()
        setColor(AndroidColor.TRANSPARENT)
        setStroke(1.dp, popupBorderColor())
    }

private fun LookupPopupState.popupBorderColor(): Int = when {
    eInkMode && darkMode -> AndroidColor.WHITE
    eInkMode -> AndroidColor.BLACK
    darkMode -> AndroidColor.rgb(58, 58, 60)
    else -> AndroidColor.rgb(209, 209, 214)
}

private fun LookupPopupState.controlContentColor(): Int = when {
    eInkMode && darkMode -> AndroidColor.WHITE
    eInkMode -> AndroidColor.BLACK
    darkMode -> AndroidColor.rgb(235, 235, 245)
    else -> AndroidColor.argb(153, 60, 60, 67)
}

private val Int.dp: Int
    get() = (this * android.content.res.Resources.getSystem().displayMetrics.density).toInt().coerceAtLeast(1)

private data class PopupFrameDp(
    val leftDp: Double,
    val topDp: Double,
    val widthDp: Double,
    val heightDp: Double,
)

private const val PopupControlTotalHeightDp = 37.0
private const val ControlHeightDp = 36
private const val ControlSizeDp = 32
