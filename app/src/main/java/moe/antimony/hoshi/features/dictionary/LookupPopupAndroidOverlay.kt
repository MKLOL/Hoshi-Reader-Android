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
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import de.manhhao.hoshi.LookupResult
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.DictionaryRepository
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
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
    popups: List<LookupPopupItem> = emptyList(),
    onPopupsChange: (List<LookupPopupItem>) -> Unit,
    lookupChildPopup: (ReaderSelectionData) -> Pair<LookupPopupItem, Int>?,
    modifier: Modifier = Modifier,
    onRootPopupDismissed: () -> Boolean = { false },
    rootHighlightRects: List<ReaderSelectionRect> = emptyList(),
    /** Null when the text's background is not the app's own and can be light or dark. */
    rootHighlightDarkMode: Boolean? = false,
    rootHighlightEInkMode: Boolean = false,
    rootHighlightVerticalWriting: Boolean = false,
    rootHighlightEInkStyle: PopupSelectionEInkStyle = PopupSelectionEInkStyle.Underline,
    onPopupBoundsChanged: (List<ReaderSelectionRect>) -> Unit = {},
    dismissOnOutsideStylusTouch: Boolean = true,
    viewportInsets: Insets = Insets.NONE,
    warmRootOptions: LookupPopupOptions? = null,
    mangaPage: MangaPopupPage? = null,
    prewarmMangaRoot: Boolean = true,
    livePopups: StateFlow<List<LookupPopupItem>>? = null,
    outsideTouchTarget: WebView? = null,
    closeOnBack: Boolean = true,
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
    val controller = remember(context, appContainer) {
        LookupPopupOverlayController(
            context = context,
            assets = assets,
            fontManager = appContainer.readerFontManager,
            dictionary = appContainer.dictionaryRepository,
        )
    }
    if (livePopups != null) {
        // Deliver a resolved manga tap to its WebView in the same main-thread turn.
        LaunchedEffect(controller, livePopups) {
            withContext(Dispatchers.Main.immediate) { livePopups.collect(controller::showPopups) }
        }
    }
    AndroidView(
        modifier = modifier,
        factory = { controller.view },
        onRelease = { controller.release() },
        update = {
            controller.warmRootOptions = warmRootOptions
            controller.mangaPage = mangaPage
            controller.outsideTouchTarget = outsideTouchTarget
            controller.prewarmMangaRoot = prewarmMangaRoot
            controller.view.viewportInsets = viewportInsets
            controller.update(
                popups = livePopups?.value ?: popups,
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
    if (closeOnBack) PopupBackHandler(popups, livePopups, controller::back)
}

/** Back undoes one followed link, or closes one card, before anything the screen itself does. */
@Composable
private fun PopupBackHandler(
    popups: List<LookupPopupItem>,
    livePopups: StateFlow<List<LookupPopupItem>>?,
    onBack: () -> Unit,
) {
    val shown = livePopups?.collectAsState()?.value ?: popups
    BackHandler(enabled = shown.isNotEmpty(), onBack = onBack)
}

private class LookupPopupOverlayController(
    context: Context,
    private val assets: LookupPopupAssets,
    private val fontManager: ReaderFontManager,
    private val dictionary: DictionaryRepository,
) {
    val view = LookupPopupOverlayLayout(context)
    var warmRootOptions: LookupPopupOptions? = null
    var mangaPage: MangaPopupPage? = null
    var outsideTouchTarget: WebView? = null
    var prewarmMangaRoot = true
    private var warmRoot: LookupPopupHostView? = null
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

    fun back() {
        val top = lastUpdate?.popups?.lastOrNull() ?: return
        // Only the manga reader's reusable first card is not listed under its own id.
        if ((childHosts[top.id] ?: warmRoot)?.stepBack() != true) closeCard(top.id)
    }

    private fun closeCard(id: String) {
        val update = lastUpdate ?: return
        val index = update.popups.indexOfFirst { it.id == id }
        if (index < 0) return
        // Drop the cards now: cards that lost their renderer all report it before Compose catches up.
        val remaining = dismissPopupAt(update.popups, index)
        val next = update.copy(popups = remaining)
        lastUpdate = next
        applyUpdate(next)
        if (index != 0 || !update.onRootPopupDismissed()) update.onPopupsChange(remaining)
    }

    fun showPopups(popups: List<LookupPopupItem>) {
        val previous = lastUpdate ?: return
        if (previous.popups == popups) return
        val update = previous.copy(popups = popups)
        lastUpdate = update
        applyUpdate(update)
    }

    fun update(
        popups: List<LookupPopupItem>,
        rootHighlightRects: List<ReaderSelectionRect>,
        rootHighlightDarkMode: Boolean?,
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
        view.readerTouchTarget = null
        outsideTouchTarget = null
        view.onPopupBoundsChanged = {}
        // Destroy every remaining popup WebView when the overlay leaves composition so no native
        // render context survives the reader teardown.
        warmRoot?.release()
        warmRoot = null
        childHosts.values.forEach { it.release() }
        childHosts.clear()
    }

    private fun applyUpdate(requested: OverlayUpdate) {
        val page = mangaPage
        // A manga tap can resolve while the page-ready notification is reaching Compose.
        // Keep the result in lastUpdate; present it once its own reader document is available.
        val update = if (warmRootOptions != null && page == null && requested.popups.isNotEmpty()) {
            requested.copy(popups = emptyList())
        } else requested
        if (warmRoot?.mangaPage != page || warmRootOptions == null) {
            warmRoot?.release()
            warmRoot = null
        }
        val options = warmRootOptions?.takeIf { prewarmMangaRoot || update.popups.isNotEmpty() || warmRoot != null }
        val reusable = if (page != null && options != null) {
            (warmRoot ?: LookupPopupHostView(view.context, assets, fontManager, page).also {
                view.addView(it)
                warmRoot = it
            }).also {
                it.prepareRoot(options, update.ankiSettings)
                it.installTapLookup(view, options, dictionary)
            }
        } else null
        view.readerTouchTarget = page?.webView ?: outsideTouchTarget
        // An INVISIBLE full-screen AndroidView can intercept a hovering pen's next
        // press without dispatching it. Keep the host in the input path when forwarding
        // gestures to the manga reader or browser, even as the last card closes.
        view.visibility = lookupPopupOverlayVisibility(
            hasPopups = update.popups.isNotEmpty(),
            hasMangaRoot = reusable != null,
            hasOutsideTouchTarget = outsideTouchTarget != null,
        )
        if (update.popups.isEmpty()) reusable?.park()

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
        val childKeys = (if (reusable == null) childPopups else childPopups.drop(1)).mapTo(mutableSetOf()) { it.id }
        childHosts.keys.filterNot(childKeys::contains).forEach { key ->
            // release() removes the host from the overlay and destroys its WebView so the popup's
            // native context and JS bridge are not leaked as popups come and go during reading.
            childHosts.remove(key)?.release()
        }
        childPopups.forEachIndexed { childIndex, popup ->
            val index = childIndex
            val host = if (index == 0 && reusable != null) reusable else childHosts.getOrPut(popup.id) {
                LookupPopupHostView(view.context, assets, fontManager, onRendererLost = { closeCard(popup.id) })
                    .also { view.addView(it) }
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

internal fun lookupPopupOverlayVisibility(
    hasPopups: Boolean,
    hasMangaRoot: Boolean,
    hasOutsideTouchTarget: Boolean = false,
): Int = if (hasPopups || hasMangaRoot || hasOutsideTouchTarget) View.VISIBLE else View.GONE

private data class OverlayUpdate(
    val popups: List<LookupPopupItem>,
    val rootHighlightRects: List<ReaderSelectionRect>,
    val rootHighlightDarkMode: Boolean?,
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
    var readerTouchTarget: WebView? = null
        set(value) {
            if (field !== value) readerTouchStream = null
            field = value
        }
    private var readerTouchStream: WebView? = null
    private val overlayLocation = IntArray(2)
    private val readerLocation = IntArray(2)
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
            if (child !is LookupPopupHostView || !child.isPresented ||
                child.width <= 0 || child.height <= 0
            ) return@mapNotNull null
            child.cardBounds(density)
        })
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) readerTouchStream = null
        val hitHost = hitPopup(event)
        val hitPopup = hitHost != null
        if (dismissOnOutsideStylusTouch && shouldDismissForOutsideStylusTouch(
                actionMasked = event.actionMasked,
                toolType = event.getToolType(0),
                hitPopup = hitPopup,
            )
        ) {
            onOutsideStylusTouch()
            return true
        }

        // Outside native cards, the underlying page handles the gesture (including
        // a manga card rendered in that page's iframe).
        val nativeHit = hitHost?.handlesNativeTouch(event.y) == true
        // Keep the whole gesture on the surface that received the initial press.
        val reader = if (event.actionMasked == MotionEvent.ACTION_DOWN && !nativeHit) readerTouchTarget else readerTouchStream
        if (reader != null && reader.isAttachedToWindow) {
            getLocationOnScreen(overlayLocation)
            reader.getLocationOnScreen(readerLocation)
            val copy = MotionEvent.obtain(event)
            val handled = try {
                copy.offsetLocation((overlayLocation[0] - readerLocation[0]).toFloat(), (overlayLocation[1] - readerLocation[1]).toFloat())
                reader.dispatchTouchEvent(copy)
            } finally { copy.recycle() }
            readerTouchStream = if (handled && event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL) reader else null
            return handled
        }
        val shouldDispatch = touchStreamTracker.shouldDispatch(event.actionMasked, nativeHit)
        if (!shouldDispatch) return false
        val handled = super.dispatchTouchEvent(event)
        touchStreamTracker.onDispatchResult(event.actionMasked, handled)
        return handled
    }

    private fun hitPopup(event: MotionEvent): LookupPopupHostView? {
        for (index in childCount - 1 downTo 0) {
            val child = getChildAt(index)
            if (child !is LookupPopupHostView || !child.isPresented) continue
            val density = resources.displayMetrics.density.toDouble()
            val rect = child.cardBounds(density)
            val x = event.x / density
            val y = event.y / density
            if (x >= rect.x && x < rect.x + rect.width && y >= rect.y && y < rect.y + rect.height) {
                return child
            }
        }
        return null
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

/** Only the parts of a selection that can change the dictionary result belong in the cache. */
internal data class MangaTapKey(
    val text: String,
    val precedingContext: String,
    val studySurface: String?,
    val studyReading: String?,
    val studyMeaning: String?,
    val mangaOcrTap: Pair<String, Int>?,
) {
    constructor(selection: ReaderSelectionData) : this(
        selection.text, selection.precedingContext(),
        selection.studySurface, selection.studyReading, selection.studyMeaning, selection.mangaOcrTap,
    )
}

@SuppressLint("ViewConstructor")
private class LookupPopupHostView(
    context: Context,
    private val assets: LookupPopupAssets,
    private val fontManager: ReaderFontManager,
    val mangaPage: MangaPopupPage? = null,
    private val onRendererLost: () -> Unit = {},
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val callbacks = mangaPage?.bridge?.callbacks ?: PopupWebViewCallbackHolder(PopupWebViewCallbacks())
    private val selectionOffsetHolder = PopupSelectionOffsetHolder()
    @Volatile private var activeAudioSettings = moe.antimony.hoshi.features.audio.AudioSettings()
    private val nativeWebView = if (mangaPage == null) createWebView(context) else null
    private val webView: WebView = mangaPage?.webView ?: requireNotNull(nativeWebView)
    private var inPageBridge: PopupWebViewBridge? = null
    private val selectionHighlightView = PopupSelectionHighlightView(context)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val actionBar = PopupControlBar(context)
    private val sasayakiBar = PopupControlBar(context)
    // Only the manga root keeps a parsed document across selections. Children and other
    // clients retain their normal independent document lifetime.
    private var warmOptions: LookupPopupOptions? = null
    private var shellGeneration = 0L
    private var displayedWebFrame: PopupFrameDp? = null
    private var currentPopupId: String? = null
    // Keep two fully serialized first entries per manga shell. A repeat tap can advance its
    // selection and card together even when the native worker is servicing another query.
    private class PreparedWord(
        val key: MangaTapKey,
        val studySource: String?,
        val maxResults: Int,
        val scanLength: Int,
        val revision: Long,
        val results: List<LookupResult>,
        val styles: Map<String, String>,
        val firstEntry: String,
        val prefix: String,
    )
    @Volatile private var recentWords = emptyList<PreparedWord>()
    @Volatile private var sentStyles: Map<String, String>? = null
    private var loadedState: LookupPopupState? = null
    private var loadedAnkiSettings: AnkiPopupSettings? = null
    private var contentReady = false
    val isPresented: Boolean get() = contentReady && visibility == VISIBLE && alpha != 0f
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
        nativeWebView?.let { content.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)) }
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

    fun prepareRoot(options: LookupPopupOptions, anki: AnkiPopupSettings) {
        if (warmOptions == options && loadedAnkiSettings == anki) return
        val page = requireNotNull(mangaPage)
        if (inPageBridge == null) {
            val delegate = PopupWebViewBridge(webView, callbacks, selectionOffsetHolder, ::evaluatePopup)
            page.bridge.bind(delegate, popupResources())
            inPageBridge = delegate
        }
        page.bridge.clearTapLookup()
        warmOptions = options
        loadedAnkiSettings = anki
        // A tap draws the card before update() runs, and its autoplay request can arrive first.
        activeAudioSettings = options.audioSettings
        park()
        shellGeneration = callbacks.replaceDocument()
        sentStyles = null
        val style = options.cardStyle.resolveDictionary(readability, options.width, options.height, options.popupScale)
        val html = LookupPopupHtml.render(
            results = emptyList(), assets = assets, documentGeneration = shellGeneration, reusableRoot = true, settings = options.dictionarySettings,
            swipeToDismiss = options.swipeToDismiss, swipeThreshold = options.swipeThreshold,
            reducedMotionScrolling = options.reducedMotionScrolling, reducedMotionScrollPercent = options.reducedMotionScrollPercent,
            reducedMotionSwipeThreshold = options.reducedMotionSwipeThreshold, darkMode = options.darkMode,
            eInkMode = options.eInkMode, audioSettings = options.audioSettings, ankiSettings = anki,
            fontFaceCss = fontManager.popupFontFaceCss(), popupScale = style.scale, fontScale = style.fontScale,
            labels = PopupLabels.from(context),
        )
        // The packaged scripts run synchronously inside document.write. Later commands on
        // this WebView can use the frame as soon as this installation command returns in JS.
        page.command(LookupPopupHtml.installMangaFrame(
            html, shellGeneration, style.width, style.height, context.getString(R.string.card_dictionary),
        ))
    }

    /** Stop pending work and drop the previous selection while retaining the parsed shell. */
    fun park() {
        if (currentPopupId == null) return
        val closingGeneration = callbacks.documentGeneration
        currentPopupId = null
        childLookupJob?.cancel()
        callbacks.replaceDocument()
        callbacks.callbacks = PopupWebViewCallbacks()
        pendingDocumentLoad = null
        loadedState = null
        contentReady = false
        alpha = 0f
        visibility = INVISIBLE
        actionBar.clearActions()
        sasayakiBar.clearActions()
        selectionHighlightView.update(emptyList(), false, false)
        displayedWebFrame = null
        mangaPage?.command("window.hoshiMangaDictionary?.close($closingGeneration,${callbacks.documentGeneration})")
    }

    fun release() {
        lookupScope.cancel()
        (parent as? ViewGroup)?.removeView(this)
        inPageBridge?.let { delegate ->
            if (mangaPage?.bridge?.owns(delegate) == true) {
                mangaPage.command("if (window.hoshiMangaDictionary?.shell === $shellGeneration) window.hoshiMangaDictionary.dispose()")
                mangaPage.bridge.reset()
            }
        }
        nativeWebView?.release()
    }

    private fun evaluatePopup(script: String, reply: android.webkit.ValueCallback<String>? = null) {
        if (mangaPage != null) mangaPage.evaluate(callbacks.documentGeneration, script, reply)
        else webView.evaluateJavascript(script, reply)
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
        if (currentPopupId != popup.id || loadedState?.hasSameDocumentAs(state) != true || loadedAnkiSettings != ankiSettings) {
            displayedWebFrame = null
            currentPopupId = popup.id
            childLookupJob?.cancel()
            clearSelectionSignal = popup.clearSelectionSignal
            selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
            loadedState = state
            loadedAnkiSettings = ankiSettings
            val tap = mangaPage?.bridge?.claimTap(popup)
            callbacks.replaceDocument(state.results, tap?.generation ?: callbacks.reserveGeneration())
            contentReady = false
            backCount = 0
            forwardCount = 0
            nativeWebView?.clearActionButtons()
            pendingDocumentLoad = {
                documentScale = popupScale
                documentFontScale = fontScale
                if (warmOptions == null) {
                    webView.loadDataWithBaseURL("https://hoshi.local/popup/", renderHtml(state, ankiSettings), "text/html", "UTF-8", null)
                } else {
                    val webFrame = requireNotNull(currentWebFrame())
                    displayedWebFrame = webFrame
                    if (tap != null) {
                        mangaPage?.command("window.hoshiMangaDictionary?.adopt(${tap.generation},${webFrame.jsArguments})")
                    } else {
                        val args = state.swapArguments(callbacks.documentGeneration, sentStyles, webFrame, popupScale, fontScale)
                        mangaPage?.command("window.hoshiMangaDictionary?.swap(false,...$args)")
                    }
                    sentStyles = state.dictionaryStyles
                }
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
            evaluatePopup("window.hoshiSelection.clearSelection()")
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
        // A reusable root draws its background, border, header, buttons and glossary in
        // one Chromium frame. A delayed content frame therefore leaves the manga visible.
        background = if (warmOptions == null) state.popupBackground() else null
        foreground = if (warmOptions == null) state.popupOutline() else null
        nativeWebView?.setActionButtonTint(state.controlContentColor())
        val interactive = isPopupActive && isContentVisible && contentReady
        setNativeInput(interactive)
        layoutAt(frame)
        updateWebFrame()
        visibility = if (isPopupActive) VISIBLE else INVISIBLE
        alpha = if (interactive) 1f else 0f
        if (!isPopupActive) selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
        loadDocumentIfMeasured()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        loadDocumentIfMeasured()
    }

    private fun setNativeInput(interactive: Boolean) {
        nativeWebView?.apply {
            setPopupInputEnabled(interactive)
            isEnabled = interactive
            isClickable = interactive
            if (!interactive) clearFocus()
        }
    }

    fun cardBounds(density: Double): ReaderSelectionRect =
        ReaderSelectionRect(left / density, top / density, width / density, height / density)

    fun handlesNativeTouch(y: Float): Boolean =
        mangaPage == null || y / density < (currentWebFrame()?.topDp ?: 0.0)

    fun installTapLookup(view: View, options: LookupPopupOptions, dictionary: DictionaryRepository) {
        val page = mangaPage ?: return
        val viewportWidth = view.width
        val viewportHeight = view.height
        val insets = (view as? LookupPopupOverlayLayout)?.viewportInsets ?: Insets.NONE
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        val scale = largeScreenUiScale(viewportWidth / density.toDouble(), viewportHeight / density.toDouble())
        val windowReadability = popupReadabilityForWindow(context, viewportWidth, viewportHeight)
        val style = options.cardStyle.resolveDictionary(windowReadability, options.width, options.height, options.popupScale)
        // A fresh root has no redirect history or Sasayaki controls.
        val controlOffset = if (options.popupActionBar) PopupControlTotalHeightDp * scale else 0.0
        val shell = shellGeneration
        val settings = options.dictionarySettings.normalized()
        fun present(popup: LookupPopupItem, entry: String): MangaTapLookup {
            val state = popup.state
            val frame = state.popupFrame(viewportWidth, viewportHeight, insets, scale, windowReadability)
                .belowControls(controlOffset)
            val generation = callbacks.reserveGeneration()
            return MangaTapLookup(state.selection, popup, generation,
                state.swapArguments(generation, sentStyles, frame, style.scale * scale, style.fontScale, entry))
        }
        page.bridge.installTapLookups(cached = cached@{ selection ->
            if (selection.mangaLoadSequence != page.sequence || selection.mangaSelectionSequence == null) return@cached null
            val key = MangaTapKey(selection)
            val word = recentWords.firstOrNull {
                it.key == key && it.studySource == options.studySource && it.maxResults == settings.maxResults &&
                    it.scanLength == settings.scanLength && it.revision == LookupEngine.queryRevision
            } ?: return@cached null
            val popup = popupFromResults(selection, options, word.styles, word.results, word.prefix) ?: return@cached null
            present(popup.first, word.firstEntry)
        }, lookup = lookup@{ selection ->
            if (selection.mangaLoadSequence != page.sequence || selection.mangaSelectionSequence == null) return@lookup null
            val revision = LookupEngine.queryRevision
            val popup = createLookupPopupItem(selection, options, lookup = dictionary::lookup)?.first
                ?: return@lookup MangaTapLookup(selection, null, shell, "[]")
            val state = popup.state
            val entry = LookupPopupHtml.entryJsonString(state.results.first())
            if (state.results.size <= 32 && entry.length <= 64 * 1024 && revision == LookupEngine.queryRevision) {
                val word = PreparedWord(MangaTapKey(selection), options.studySource,
                    settings.maxResults, settings.scanLength, revision,
                    state.results, state.dictionaryStyles, entry, state.mangaPrefix)
                recentWords = listOf(word) + recentWords.filterNot { it.key == word.key }.take(1)
            }
            present(popup, entry)
        })
    }

    private fun LookupPopupState.swapArguments(generation: Long, previousStyles: Map<String, String>?,
        frame: PopupFrameDp, scale: Double, font: Double,
        entry: String = LookupPopupHtml.entryJsonString(results.first())): String {
        val first = results.first()
        val styles = if (previousStyles == dictionaryStyles) null else LookupPopupHtml.dictionaryStylesJson(dictionaryStyles)
        return "[$generation,${results.size},$entry,$styles,$scale,$font,${frame.jsArguments},${selection.mangaSelectionSequence},${first.matchedCharacterCount},${JsonPrimitive(mangaPrefix)}]"
    }

    private fun currentWebFrame(): PopupFrameDp? {
        val frame = currentFrame ?: return null
        val controlsHeight = (if (actionBar.visibility == VISIBLE) PopupControlTotalHeightDp else 0.0) +
            (if (sasayakiBar.visibility == VISIBLE) PopupControlTotalHeightDp else 0.0)
        val offset = controlsHeight * uiScale
        return frame.belowControls(offset)
    }

    private fun updateWebFrame() {
        if (displayedWebFrame == null || pendingDocumentLoad != null) return
        val webFrame = currentWebFrame() ?: return
        if (webFrame == displayedWebFrame) return
        displayedWebFrame = webFrame
        mangaPage?.command("window.hoshiMangaDictionary?.frame(${callbacks.documentGeneration},${webFrame.jsArguments})")
    }

    private fun hasMeasuredCard(): Boolean = if (mangaPage != null) {
        currentFrame != null && webView.width > 0 && webView.height > 0
    } else width > 0 && height > 0 && width == layoutParams.width && height == layoutParams.height &&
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
                        if (lookup == null) selectionHighlightView.update(emptyList(), state.darkMode, state.eInkMode)
                        onPopupsChange(popupsAfterChildLookup(allPopups, index, lookup?.first?.withoutRootInsets()))
                        reply(lookup?.second)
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
            onPronunciation = { automatic -> state.ankiContext.videoMining?.pronounced(automatic) },
            onMineEntry = mine@{ payload, reply ->
                if (state.previewUiScale != null) { reply(false); return@mine }
                val submit = ankiViewModel.prepareMining(payload)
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
                    submit(miningContext, reply)
                }
            },
            onDuplicateCheck = { expression, reply ->
                if (state.previewUiScale != null) reply(false) else ankiViewModel.duplicateCheckAsync(expression, reply)
            },
            onContentReady = ready@{ viewportWidth ->
                val expectedWidth = displayedWebFrame?.widthDp ?: (webView.width / density.toDouble())
                // Chromium rounds through CSS and physical pixels. At 1.75x a 522 px
                // card can report 524 px. Keep the stricter iframe check for manga.
                val tolerance = if (mangaPage != null) 1.0 else 1.0 + 1.0 / density
                if (!hasMeasuredCard() || abs(viewportWidth - expectedWidth) > tolerance) return@ready
                if (documentScale != popupScale || documentFontScale != fontScale) applyCardTypography()
                if (state.results.isNotEmpty()) {
                    fun reveal() {
                        contentReady = true
                        val interactive = isPopupActive && isContentVisible
                        setNativeInput(interactive)
                        alpha = if (interactive) 1f else 0f
                        onContentReady(popup.id)
                    }
                    if (mangaPage != null) {
                        reveal()
                    } else {
                        // An immediate replacement can still have old pixels in its buffer.
                        webView.postVisualStateCallback(callbacks.documentGeneration, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                if (requestId == callbacks.documentGeneration && isAttachedToWindow &&
                                    hasMeasuredCard() && abs(viewportWidth - (displayedWebFrame?.widthDp ?: (webView.width / density.toDouble()))) <= tolerance) reveal()
                            }
                        })
                    }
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
                evaluatePopup(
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
                evaluatePopup(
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

    /** What the card's own back button does. False at the first word, where it is disabled. */
    fun stepBack(): Boolean {
        if (backCount == 0) return false
        actionBar.onFirst()
        return true
    }

    private fun updateControlBar(state: LookupPopupState) {
        val show = state.popupActionBar || backCount > 0 || forwardCount > 0
        actionBar.visibility = if (show) VISIBLE else GONE
        if (warmOptions != null) {
            actionBar.background = if (show) state.popupBackground() else null
            updateWebFrame()
        }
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
        evaluatePopup(
            "document.documentElement.style.zoom = '$popupScale'; document.documentElement.style.setProperty('--hoshi-popup-font-scale', '$fontScale'); if (typeof syncButtonFrames === 'function') requestAnimationFrame(syncButtonFrames)",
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
                    selectionOffsetHolder = selectionOffsetHolder,
                ),
            )
            webViewClient = popupResources()
        }

    private fun popupResources() = PopupMessageWebViewClient(
        callbackHolder = callbacks,
        audioRequestHandler = AudioRequestHandler(LocalAudioRepository.fromContext(context), settings = { activeAudioSettings }),
        assets = assets,
        fontManager = fontManager,
        onRendererLost = onRendererLost,
    )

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

    private fun LookupPopupState.popupFrame(parentWidthPx: Int, parentHeightPx: Int, viewportInsets: Insets,
        viewportScale: Double = uiScale, viewportReadability: PopupReadability = readability): PopupFrameDp {
        val leftInset = viewportInsets.left / density.toDouble()
        val rightInset = viewportInsets.right / density.toDouble()
        val screenWidthDp = (parentWidthPx.takeIf { it > 0 } ?: width.dpToPx()) / density.toDouble()
        val screenHeightDp = (parentHeightPx.takeIf { it > 0 } ?: height.dpToPx()) / density
        val style = cardStyle.resolveDictionary(viewportReadability, width, height, popupScale)
        val frame = LookupPopupLayout(
            selectionRect = selection.rect.copy(x = selection.rect.x - leftInset),
            screenWidth = (screenWidthDp - leftInset - rightInset).coerceAtLeast(1.0),
            screenHeight = screenHeightDp.toDouble(),
            maxWidth = style.width,
            maxHeight = style.height,
            uiScale = viewportScale,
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

    fun clearActions() {
        onFirst = {}
        onSecond = {}
        onThird = {}
    }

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

/** ARGB. Mid-grey darkens a light background and lightens a dark one. */
internal fun popupSelectionFill(darkMode: Boolean?): Int = when (darkMode) {
    true -> 0x52FFFFFF
    false -> 0x52A0A0A0
    null -> 0x6E808080
}

private class PopupSelectionHighlightView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var rects = emptyList<ReaderSelectionRect>()
    private var darkMode: Boolean? = false
    private var eInkMode = false
    private var verticalWriting = false
    private var eInkStyle = PopupSelectionEInkStyle.Underline

    fun update(
        rects: List<ReaderSelectionRect>,
        darkMode: Boolean?,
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
                paint.color = if (darkMode == true) AndroidColor.WHITE else AndroidColor.BLACK
                val lineHeight = (PopupSelectionEInkLineSizeCssPx * density).roundToInt().coerceAtLeast(1).toFloat()
                if (eInkStyle == PopupSelectionEInkStyle.Box) {
                    val edges = boxEdges.getOrElse(index) { PopupSelectionBoxEdges() }
                    drawBoxEdges(canvas, left, top, right, bottom, lineHeight, edges)
                    if (darkMode == null) {
                        // A white line inside the black one, for a dark page.
                        paint.color = AndroidColor.WHITE
                        val inset = { edge: Boolean -> if (edge) lineHeight else 0f }
                        drawBoxEdges(canvas, left + inset(edges.left), top + inset(edges.top),
                            right - inset(edges.right), bottom - inset(edges.bottom), lineHeight, edges)
                    }
                } else if (verticalWriting) {
                    val lineLeft = (right - 2f * density - lineHeight).coerceAtLeast(left).roundToInt().toFloat()
                    canvas.drawRect(lineLeft, top, lineLeft + lineHeight, bottom, paint)
                } else {
                    val lineTop = (bottom - 2f * density).roundToInt().toFloat()
                    canvas.drawRect(left, lineTop, right, lineTop + lineHeight, paint)
                }
            } else {
                paint.isAntiAlias = true
                paint.color = popupSelectionFill(darkMode)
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
) {
    fun belowControls(offset: Double) = copy(topDp = topDp + offset, heightDp = (heightDp - offset).coerceAtLeast(1.0))
    val jsArguments: String get() = "$widthDp,$leftDp,$topDp,$heightDp"
}

private const val PopupControlTotalHeightDp = 37.0
private const val ControlHeightDp = 36
private const val ControlSizeDp = 32
