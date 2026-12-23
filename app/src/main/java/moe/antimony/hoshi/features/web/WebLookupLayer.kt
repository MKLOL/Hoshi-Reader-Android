package moe.antimony.hoshi.features.web

import android.annotation.SuppressLint
import android.os.SystemClock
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
import androidx.compose.runtime.snapshotFlow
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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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
    lookupLinks: Boolean = false,
    lookup: (String, Int, Int) -> List<LookupResult> = LocalHoshiAppContainer.current.dictionaryRepository::lookup,
) {
    if (!enabled || webView == null) return
    val assets = webView.context.applicationContext.assets
    val source by produceState<String?>(null, assets) {
        value = withContext(Dispatchers.IO) { assets.open("hoshi-web/lookup.js").bufferedReader().use { it.readText() } }
    }
    key(webView, documentKey, lookupLinks) {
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
            val observer = WebLookupTouch(webView, ::cancel, lookupLinks) { point, tap ->
                val options = settings
                val lookupWord = query
                val url = webView.url
                pending = scope.launch(Dispatchers.Main.immediate) {
                    // Decide the native tap before consulting the dictionary. A missing
                    // definition must never cause a link to open behind the card.
                    var passThrough = false
                    // WebView would take a press held any longer for a long press. A busy page can
                    // take longer to answer, and its buttons must still work.
                    val holding = if (lookupLinks) launch { delay(250); tap.release() } else null
                    val hit = try {
                        withTimeoutOrNull(1_500L) {
                            val script = source ?: snapshotFlow { source }.filterNotNull().first()
                            webView.readWebLookupHit(point, script, options.dictionarySettings, lookupLinks)
                                .also { passThrough = it == null && webView.url == url }
                        }
                    } finally {
                        holding?.cancel()
                        tap.finish(passThrough)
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
        BackHandler(enabled = cards.isNotEmpty()) {
            if (cards.isNotEmpty()) cards = dismissPopupAt(cards, cards.lastIndex)
        }
        // Keep the touch receiver mounted when DOWN clears a card. The rest of that
        // same gesture must reach the page, including after a pen hover.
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
            // Sites choose their own background, whatever the app's theme.
            rootHighlightDarkMode = null,
            rootHighlightEInkMode = settings.eInkMode,
            rootHighlightVerticalWriting = cards.firstOrNull()?.state?.isVertical == true,
            rootHighlightEInkStyle = PopupSelectionEInkStyle.Box,
            dismissOnOutsideStylusTouch = false,
            outsideTouchTarget = webView,
            modifier = modifier.fillMaxSize(),
        )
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

/** A tap that waits for the page to say what is under it. */
private interface PendingTap {
    /** Ends the press without a click. [finish] can still repeat the tap. */
    fun release()
    fun finish(deliver: Boolean)
}

/** In link lookup mode defer only the final UP of a short tap until the DOM hit
 * test resolves. Long presses, pinches and scrolls remain native WebView gestures. */
private class WebLookupTouch(
    private val web: WebView,
    private val cancelLookup: () -> Unit,
    private val lookupLinks: Boolean,
    private val inspect: (WebLookupPoint, PendingTap) -> Unit,
) : View.OnTouchListener {
    private val slop = ViewConfiguration.get(web.context).scaledTouchSlop
    private val layout = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
        if (l != oldL || t != oldT || r != oldR || b != oldB) cancel()
    }
    private var tracking = false
    private var deferredUp: MotionEvent? = null
    private var released = false
    private var tapSequence = 0L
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
        finishTap(false)
        web.removeOnLayoutChangeListener(layout)
        web.setOnScrollChangeListener(null)
        web.setOnTouchListener(null)
    }

    private fun cancel() {
        tracking = false
        finishTap(false)
        cancelLookup()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun finishTap(deliver: Boolean) {
        val event = deferredUp ?: return
        deferredUp = null
        try {
            if (released) {
                if (deliver) repeatTap(event)
            } else {
                if (!deliver) event.action = MotionEvent.ACTION_CANCEL
                send(event)
            }
        } finally {
            event.recycle()
        }
    }

    private fun releaseTap() {
        val event = deferredUp ?: return
        if (released) return
        released = true
        val cancel = MotionEvent.obtain(event)
        try {
            cancel.action = MotionEvent.ACTION_CANCEL
            send(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun repeatTap(up: MotionEvent) {
        val finger = arrayOf(MotionEvent.PointerProperties().also { up.getPointerProperties(0, it) })
        val place = arrayOf(MotionEvent.PointerCoords().also { up.getPointerCoords(0, it) })
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, 1, finger, place, up.metaState, 0,
                up.xPrecision, up.yPrecision, up.deviceId, up.edgeFlags, up.source, up.flags)
            try {
                send(event)
            } finally {
                event.recycle()
            }
        }
    }

    /** Bypasses this listener so that the event cannot trigger a second lookup. */
    @SuppressLint("ClickableViewAccessibility")
    private fun send(event: MotionEvent) {
        if (web.isAttachedToWindow) web.onTouchEvent(event)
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
                        val sequence = ++tapSequence
                        released = false
                        if (lookupLinks) deferredUp = MotionEvent.obtain(event)
                        inspect(WebLookupPoint(x / density, y / density, web.width / density, web.height / density), object : PendingTap {
                            // A cancelled job must not finish a newer tap.
                            override fun release() { if (tapSequence == sequence) releaseTap() }
                            override fun finish(deliver: Boolean) { if (tapSequence == sequence) finishTap(deliver) }
                        })
                        return lookupLinks
                    }
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancel()
        }
        return false
    }
}
