package moe.antimony.hoshi.features.web

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.manhhao.hoshi.LookupResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupAndroidStack
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.PopupSelectionEInkStyle
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.dictionary.dismissPopupAt
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.dismissReaderLookupOnOutsideTouch
import moe.antimony.hoshi.features.reader.readerLookupContainsPoint
import kotlin.math.hypot

/** This layer and the browsing surface have the same origin and dimensions.
 * All privileged popup actions live in the app's own separate popup WebView. */
@Composable
internal fun WebLookupLayer(
    webView: WebView?,
    enabled: Boolean,
    documentKey: Long,
    title: String,
    modifier: Modifier = Modifier,
    lookup: (String, Int, Int) -> List<LookupResult> = LocalHoshiAppContainer.current.dictionaryRepository::lookup,
) {
    if (!enabled || webView == null) return
    val assets = webView.context.applicationContext.assets
    val source by produceState<String?>(null, assets) {
        value = withContext(Dispatchers.IO) { assets.open("hoshi-web/lookup.js").bufferedReader().use { it.readText() } }
    }
    val script = source ?: return
    key(webView, documentKey) {
        val dictionary = LocalHoshiAppContainer.current.dictionaryRepository
        val settings by rememberUpdatedState(webLookupOptions(title))
        val query by rememberUpdatedState(lookup)
        val scope = rememberCoroutineScope()
        var cards by remember { mutableStateOf<List<LookupPopupItem>>(emptyList()) }
        var highlights by remember { mutableStateOf<List<ReaderSelectionRect>>(emptyList()) }
        var message by remember { mutableStateOf<Int?>(null) }

        fun dismiss() {
            cards = emptyList()
            highlights = emptyList()
            message = null
        }

        DisposableEffect(Unit) {
            var pending: Job? = null
            fun cancel() {
                pending?.cancel()
                pending = null
                dismiss()
            }
            val observer = WebLookupTouch(webView, ::cancel) { point ->
                val options = settings
                val lookupWord = query
                val url = webView.url
                pending = scope.launch(Dispatchers.Main.immediate) {
                    val hit = withTimeoutOrNull(1_500) {
                        webView.readWebLookupHit(point, script, options.dictionarySettings)
                    } ?: return@launch
                    if (!webView.isAttachedToWindow || webView.url != url) return@launch
                    val result = withContext(Dispatchers.IO) {
                        createLookupPopupItem(hit.selection, options.copy(isVertical = hit.vertical), lookup = lookupWord)
                    }
                    if (!webView.isAttachedToWindow || webView.url != url) return@launch
                    if (result == null) {
                        val installed = withContext(Dispatchers.IO) {
                            runCatching { dictionary.loadDictionaries(DictionaryType.Term).any { it.isEnabled } }
                                .getOrDefault(false)
                        }
                        message = if (installed) R.string.video_caption_no_match else R.string.video_caption_no_dictionary
                    } else {
                        val (item, length) = result
                        highlights = hit.boxes.take(length)
                        cards = listOf(item.withWebNote())
                    }
                }
            }
            observer.attach()
            onDispose {
                observer.detach()
                pending?.cancel()
            }
        }

        message?.let { resource ->
            LaunchedEffect(resource) {
                delay(3_000)
                message = null
            }
            Box(modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                Surface(color = MaterialTheme.colorScheme.inverseSurface, shape = MaterialTheme.shapes.medium) {
                    Text(stringResource(resource), Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                }
            }
        }
        if (cards.isNotEmpty()) {
            BackHandler { cards = dismissPopupAt(cards, cards.lastIndex) }
            val density = webView.resources.displayMetrics.density.toDouble()
            val bounds = remember { mutableStateOf<List<ReaderSelectionRect>>(emptyList()) }
            val childOptions = settings.copy(isFullWidth = false)
            val childQuery = query
            LookupPopupAndroidStack(
                popups = cards,
                onPopupsChange = { cards = it },
                lookupChildPopup = { selection ->
                    createLookupPopupItem(selection, childOptions, lookup = childQuery)?.let { (item, length) ->
                        item.withWebNote() to length
                    }
                },
                rootHighlightRects = highlights,
                rootHighlightDarkMode = settings.darkMode,
                rootHighlightEInkMode = settings.eInkMode,
                rootHighlightVerticalWriting = cards.first().state.isVertical,
                rootHighlightEInkStyle = PopupSelectionEInkStyle.Box,
                onPopupBoundsChanged = { bounds.value = it },
                modifier = modifier.fillMaxSize().dismissReaderLookupOnOutsideTouch(
                    hasActiveLookup = { cards.isNotEmpty() },
                    hitPopup = { readerLookupContainsPoint(bounds.value, it.x / density, it.y / density) },
                    dismissLookup = ::dismiss,
                ),
            )
        }
    }
}

private fun LookupPopupItem.withWebNote(): LookupPopupItem =
    copy(state = state.copy(ankiContext = state.ankiContext.webNote()))

@Composable
private fun webLookupOptions(title: String): LookupPopupOptions {
    val app = LocalHoshiAppContainer.current
    val reader by app.readerSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val dictionary by app.dictionarySettingsRepository.settings.collectAsStateWithLifecycle(initialValue = DictionarySettings())
    val audio by app.audioSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = AudioSettings())
    return LookupPopupOptions(
        isVertical = false,
        isFullWidth = reader.popupFullWidth,
        width = reader.popupWidth,
        height = reader.popupHeight,
        swipeToDismiss = reader.popupSwipeToDismiss,
        swipeThreshold = reader.popupSwipeThreshold,
        reducedMotionScrolling = reader.popupReducedMotionScrolling,
        reducedMotionScrollPercent = reader.popupReducedMotionScrollPercent,
        reducedMotionSwipeThreshold = reader.popupReducedMotionSwipeThreshold,
        popupScale = reader.popupScale,
        cardStyle = reader.dictionaryCard,
        popupActionBar = reader.popupActionBar,
        dictionarySettings = dictionary.normalized(),
        darkMode = MaterialTheme.colorScheme.background.luminance() < 0.5f,
        eInkMode = reader.eInkMode,
        audioSettings = audio,
        documentTitle = title.take(512),
    )
}

/** Observe ordinary taps only. The WebView still handles all gestures, native
 * selections, controls and link navigation, including accessibility clicks. */
private class WebLookupTouch(
    private val web: WebView,
    private val cancelLookup: () -> Unit,
    private val inspect: (WebLookupPoint) -> Unit,
) : View.OnTouchListener {
    private val slop = ViewConfiguration.get(web.context).scaledTouchSlop
    private val layout = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (l != oldL || t != oldT || r != oldR || b != oldB) cancel()
    }
    private var tracking = false
    private var x = 0f
    private var y = 0f

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        web.addOnLayoutChangeListener(layout)
        web.setOnScrollChangeListener { _, _, _, _, _ -> cancel() }
        web.setOnTouchListener(this)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun detach() {
        web.removeOnLayoutChangeListener(layout)
        web.setOnScrollChangeListener(null)
        web.setOnTouchListener(null)
    }

    private fun cancel() {
        tracking = false
        cancelLookup()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                tracking = true
                x = event.x
                y = event.y
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (tracking) {
                if (event.pointerCount != 1 || hypot(event.x - x, event.y - y) > slop ||
                    event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                ) tracking = false
                if (tracking && event.actionMasked == MotionEvent.ACTION_UP) {
                    tracking = false
                    val density = web.resources.displayMetrics.density.toDouble()
                    if (x in 0f..web.width.toFloat() && y in 0f..web.height.toFloat() && web.width > 0 && web.height > 0) {
                        inspect(WebLookupPoint(x / density, y / density, web.width / density, web.height / density))
                    }
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancel()
        }
        return false
    }
}
