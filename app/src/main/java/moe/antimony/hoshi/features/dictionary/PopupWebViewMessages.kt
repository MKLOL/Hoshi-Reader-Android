package moe.antimony.hoshi.features.dictionary

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject.quote
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import de.manhhao.hoshi.HoshiDicts
import de.manhhao.hoshi.LookupResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray as KotlinJsonArray
import kotlinx.serialization.json.JsonObject as KotlinJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.dictionary.LookupEngine
import moe.antimony.hoshi.features.audio.AudioPlaybackMode
import moe.antimony.hoshi.features.audio.AudioRequestHandler
import moe.antimony.hoshi.features.reader.ReaderFontManager
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSelectionBridgePayload
import org.json.JSONArray
import org.json.JSONObject

internal class PopupWebViewCallbacks(
    val onTapOutside: () -> Unit = {},
    val onSwipeDismiss: () -> Unit = {},
    val onOpenLink: (String) -> Unit = {},
    val onTextSelected: (ReaderSelectionData, (Int?) -> Unit) -> Unit = { _, reply -> reply(null) },
    val onSelectionRectsLoaded: ((List<ReaderSelectionRect>) -> Unit)? = null,
    val onLookupRedirect: (String) -> List<LookupResult> = { query -> LookupEngine.lookup(query) },
    val onLookupRedirected: (Int) -> Unit = {},
    val onPlayWordAudio: (String, AudioPlaybackMode) -> Unit = { _, _ -> },
    val onPronunciation: (Boolean) -> Unit = {},
    val onContentReady: (Double) -> Unit = {},
    val onScroll: () -> Unit = {},
    val onMineEntry: (String, (Boolean) -> Unit) -> Unit = { _, reply -> reply(false) },
    val onDuplicateCheck: (String, (Boolean) -> Unit) -> Unit = { _, reply -> reply(false) },
)

internal class PopupWebViewCallbackHolder(
    @Volatile var callbacks: PopupWebViewCallbacks,
    generation: Long = 0L,
) {
    private class Document(val generation: Long, val results: List<LookupResult>)
    private val document = AtomicReference(Document(generation, emptyList()))
    val documentGeneration: Long get() = document.get().generation

    private val generations = AtomicLong(generation)
    fun reserveGeneration(): Long = generations.incrementAndGet()

    // The UI thread installs documents. WebView bridge calls read them on a different thread.
    fun replaceDocument(results: List<LookupResult> = emptyList(), generation: Long = reserveGeneration()): Long {
        generations.updateAndGet { maxOf(it, generation) }
        document.set(Document(generation, results))
        return generation
    }

    fun entry(generation: Long, index: Int): LookupResult? =
        document.get().takeIf { it.generation == generation }?.results?.getOrNull(index)

    fun redirect(generation: Long, lookup: () -> List<LookupResult>): Int {
        val original = document.get()
        if (original.generation != generation) return 0
        val results = lookup()
        if (results.isEmpty()) return 0
        return if (document.compareAndSet(original, Document(generation, results))) results.size else 0
    }
}

internal enum class PopupButtonKind(val rawValue: String) {
    Audio("audio"),
    Mine("mine");

    fun actionScript(entryIndex: Int): String =
        when (this) {
            Audio -> "playEntryAudio($entryIndex)"
            Mine -> "mineEntryAtIndex($entryIndex)"
        }

    companion object {
        fun fromRawValue(value: String): PopupButtonKind? =
            entries.firstOrNull { it.rawValue == value }
    }
}

internal enum class PopupButtonState(val rawValue: String) {
    Default("default"),
    Error("error"),
    Duplicate("duplicate");

    companion object {
        fun fromRawValue(value: String): PopupButtonState =
            entries.firstOrNull { it.rawValue == value } ?: Default
    }
}

internal data class PopupButtonFrame(
    val kind: PopupButtonKind,
    val entryIndex: Int,
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val state: PopupButtonState = PopupButtonState.Default,
    val enabled: Boolean = true,
) {
    val key: String = "${kind.rawValue}-$entryIndex"
}

private val popupButtonFrameJson = Json { ignoreUnknownKeys = true }

internal fun popupButtonFramesFromMessageJson(message: String): List<PopupButtonFrame> =
    runCatching {
        val payload = popupButtonFrameJson.parseToJsonElement(message) as? KotlinJsonObject
            ?: return@runCatching emptyList()
        popupButtonFramesFromJsonArray(payload["body"] as? KotlinJsonArray ?: return@runCatching emptyList())
    }.getOrDefault(emptyList())

internal fun popupButtonFramesFromJson(array: JSONArray?): List<PopupButtonFrame> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val frame = array.optJSONObject(index)?.toPopupButtonFrame() ?: continue
            add(frame)
        }
    }
}

internal class PopupSelectionOffsetHolder(
    var offsetX: Double = 0.0,
    var offsetY: Double = 0.0,
    var highlightOffsetX: Double = 0.0,
    var highlightOffsetY: Double = 0.0,
)

internal class PopupMessageWebViewClient(
    private val callbackHolder: PopupWebViewCallbackHolder,
    private val audioRequestHandler: AudioRequestHandler? = null,
    private val assets: LookupPopupAssets? = null,
    private val fontManager: ReaderFontManager? = null,
    private val imageRequestHandler: DictionaryImageRequestHandler = DictionaryImageRequestHandler(),
    private val onRendererLost: () -> Unit = {},
) : WebViewClient() {
    // All WebViews share one renderer. Android kills the app unless each of them handles its loss.
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onRendererLost()
        return true
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        handlePopupUrl(request.url)

    @Suppress("OVERRIDE_DEPRECATION")
    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
        handlePopupUrl(Uri.parse(url))

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        handleAssetRequest(request.url)
            ?: handleFontRequest(request.url)
            ?: imageRequestHandler.handleImageRequest(request.url)
            ?: audioRequestHandler?.handleAudioRequest(request.url.toString())

    @Suppress("OVERRIDE_DEPRECATION")
    override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? =
        Uri.parse(url).let { uri ->
            handleAssetRequest(uri)
                ?: handleFontRequest(uri)
                ?: imageRequestHandler.handleImageRequest(uri)
                ?: audioRequestHandler?.handleAudioRequest(url)
        }

    private fun handleAssetRequest(uri: Uri): WebResourceResponse? {
        val assets = assets ?: return null
        if (uri.host != "hoshi.local" || !uri.path.orEmpty().startsWith("/popup/")) return null
        val content = when (uri.lastPathSegment) {
            "popup.css" -> assets.popupCss
            "selection.js" -> assets.selectionJs
            "popup.js" -> assets.popupJs
            else -> return null
        }
        val mimeType = when (uri.lastPathSegment) {
            "popup.css" -> "text/css"
            else -> "application/javascript"
        }
        return WebResourceResponse(
            mimeType,
            "UTF-8",
            ByteArrayInputStream(content.toByteArray(Charsets.UTF_8)),
        )
    }

    private fun handleFontRequest(uri: Uri): WebResourceResponse? {
        val fontManager = fontManager ?: return null
        if (uri.scheme != "https" || uri.host != "hoshi.local") return null
        val fileName = uri.lastPathSegment?.takeIf { uri.path.orEmpty().startsWith("/fonts/") } ?: return null
        val fontFile = fontManager.fontFileForRequest(fileName) ?: return null
        return WebResourceResponse(
            fontFile.popupFontMediaType(),
            null,
            fontFile.inputStream(),
        )
    }

    private fun handlePopupUrl(uri: Uri): Boolean {
        if (uri.scheme != "hoshi-popup") return false
        when (uri.host) {
            "tapOutside" -> callbackHolder.callbacks.onTapOutside()
            "swipeDismiss" -> callbackHolder.callbacks.onSwipeDismiss()
        }
        return true
    }
}

internal class DictionaryImageRequestHandler(
    private val loadMedia: (dictionary: String, path: String) -> ByteArray? = { dictionary, path ->
        HoshiDicts.getMediaFile(HoshiDicts.lookupObject, dictionary, path)
    },
) {
    fun handleImageRequest(uri: Uri): WebResourceResponse? {
        val isIosImageScheme = uri.scheme == "image"
        val isAndroidImageEndpoint = uri.scheme == "https" &&
            uri.host == "hoshi.local" &&
            uri.path == "/image"
        if (!isIosImageScheme && !isAndroidImageEndpoint) return null
        val dictionary = uri.getQueryParameter("dictionary").orEmpty()
        val mediaPath = uri.getQueryParameter("path").orEmpty()
        if (dictionary.isBlank() || mediaPath.isBlank()) return null
        val data = loadMedia(dictionary, mediaPath)?.takeIf { it.isNotEmpty() } ?: return null

        return WebResourceResponse(
            dictionaryImageMimeType(mediaPath),
            null,
            ByteArrayInputStream(data),
        ).apply {
            responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
        }
    }
}

internal fun dictionaryImageMimeType(path: String): String =
    when (path.substringAfterLast('.', missingDelimiterValue = "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "heic" -> "image/heic"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

internal class PopupWebViewBridge(
    private val webView: WebView?,
    private val callbackHolder: PopupWebViewCallbackHolder,
    private val selectionOffsetHolder: PopupSelectionOffsetHolder = PopupSelectionOffsetHolder(),
    private val evaluatePopup: (String, android.webkit.ValueCallback<String>?) -> Unit = { script, reply ->
        webView?.evaluateJavascript(script, reply)
    },
    callbackDispatcher: PopupCallbackDispatcher? = null,
) {
    private val mainHandler = if (callbackDispatcher == null) Handler(Looper.getMainLooper()) else null
    private val callbackDispatcher = callbackDispatcher ?: PopupCallbackDispatcher(
        enqueue = { action -> mainHandler!!.post { action() } },
        clearQueue = { mainHandler!!.removeCallbacksAndMessages(null) },
    )
    private var buttonFrameVisualStateRequestId = 0L

    fun release() {
        callbackDispatcher.release()
        callbackHolder.callbacks = PopupWebViewCallbacks()
        callbackHolder.replaceDocument()
    }

    @JavascriptInterface
    fun getEntry(index: Int, generation: Long): String? =
        if (callbackDispatcher.isReleased) null
        else callbackHolder.entry(generation, index)?.let { LookupPopupHtml.entryJsonString(it) }

    @JavascriptInterface
    fun lookupRedirect(query: String, generation: Long): Int {
        if (callbackDispatcher.isReleased) return 0
        val count = callbackHolder.redirect(generation) { callbackHolder.callbacks.onLookupRedirect(query) }
        if (count > 0) callbackDispatcher.post {
            if (generation == callbackHolder.documentGeneration) {
                callbackHolder.callbacks.onLookupRedirected(count)
            }
        }
        return count
    }

    @JavascriptInterface
    fun postMessage(message: String) {
        if (callbackDispatcher.isReleased) return
        val payload = runCatching { JSONObject(message) }.getOrNull() ?: return
        val generation = payload.optLong("documentGeneration", 0L)
        fun postCurrent(action: (PopupWebViewCallbacks) -> Unit) = callbackDispatcher.post {
            if (generation == callbackHolder.documentGeneration) action(callbackHolder.callbacks)
        }
        when (payload.optString("name")) {
            "openLink" -> payload.optString("body").takeIf { it.isNotBlank() }?.let { url ->
                postCurrent { it.onOpenLink(url) }
            }
            "tapOutside" -> postCurrent { callbacks ->
                callbacks.onTapOutside()
                evaluatePopup("window.hoshiSelection.clearSelection()", null)
            }
            "swipeDismiss" -> postCurrent { it.onSwipeDismiss() }
            "contentReady" -> postCurrent { callbacks ->
                if (payload.optLong("documentGeneration") != callbackHolder.documentGeneration) return@postCurrent
                val frames = popupButtonFramesFromMessageJson(message)
                buttonFrameVisualStateRequestId += 1
                updateActionButtonFrames(frames)
                callbacks.onContentReady(payload.optDouble("viewportWidth", 0.0))
            }
            "popupScrolled" -> postCurrent { it.onScroll() }
            "buttonFrames" -> {
                val frames = popupButtonFramesFromMessageJson(message)
                postCurrent {
                    if (payload.optLong("documentGeneration") != callbackHolder.documentGeneration) return@postCurrent
                    // A delayed visual-state callback must not restore older bounds or a
                    // disabled Anki button after typography/duplicate state has advanced.
                    buttonFrameVisualStateRequestId += 1
                    updateActionButtonFrames(frames)
                }
            }
            "visualStateButtonFrames" -> {
                val frames = popupButtonFramesFromMessageJson(message)
                postCurrent {
                    val currentGeneration = payload.optLong("documentGeneration")
                    if (currentGeneration != callbackHolder.documentGeneration) return@postCurrent
                    val requestId = buttonFrameVisualStateRequestId + 1
                    buttonFrameVisualStateRequestId = requestId
                    webView?.postVisualStateCallback(
                        requestId,
                        object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                if (!callbackDispatcher.isReleased && currentGeneration == callbackHolder.documentGeneration &&
                                    buttonFrameVisualStateRequestId == requestId) {
                                    updateActionButtonFrames(frames)
                                }
                            }
                        },
                    )
                }
            }
            "playWordAudio" -> payload.optJSONObject("body")?.let { body ->
                val url = body.optString("url").takeIf { it.isNotBlank() } ?: return
                val mode = AudioPlaybackMode.fromRawValue(body.optString("mode"))
                val automatic = body.optBoolean("automatic")
                postCurrent {
                    it.onPlayWordAudio(url, mode)
                    it.onPronunciation(automatic)
                }
            }
            "textSelected" -> payload.optJSONObject("body")?.toSelectionData(selectionOffsetHolder.offsetX, selectionOffsetHolder.offsetY)?.let { selection ->
                postCurrent { callbacks ->
                    // onTextSelected reports its highlight count asynchronously: the reader runs the
                    // native lookup on a background thread and replies on the main thread, so the
                    // highlight is applied here once the popup lookup completes.
                    callbacks.onTextSelected(selection) { highlightCount ->
                        if (!callbackDispatcher.isReleased && generation == callbackHolder.documentGeneration && highlightCount != null) {
                            val onSelectionRectsLoaded = callbackHolder.callbacks.onSelectionRectsLoaded
                            if (onSelectionRectsLoaded == null) {
                                evaluatePopup("window.hoshiSelection.highlightSelection($highlightCount)", null)
                            } else {
                                evaluatePopup("JSON.stringify(window.hoshiSelection.selectionRects($highlightCount))") { result ->
                                    callbackDispatcher.runIfActive {
                                        if (generation != callbackHolder.documentGeneration) return@runIfActive
                                        callbackHolder.callbacks.onSelectionRectsLoaded?.invoke(
                                            ReaderSelectionBridgePayload.rectsFromJavascriptResult(result).map { rect ->
                                                ReaderSelectionRect(
                                                    x = selectionOffsetHolder.highlightOffsetX + rect.x,
                                                    y = selectionOffsetHolder.highlightOffsetY + rect.y,
                                                    width = rect.width,
                                                    height = rect.height,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            "duplicateCheck" -> {
                val messageId = payload.optString("id").takeIf { it.isNotBlank() } ?: return
                val expression = payload.optString("body").takeIf { it.isNotBlank() } ?: return
                postCurrent { callbacks ->
                    callbacks.onDuplicateCheck(expression) { isDuplicate ->
                        postCurrent {
                            evaluatePopup(
                                "window.HoshiAndroidPopup && window.HoshiAndroidPopup.resolveMessage(${quote(messageId)}, $isDuplicate)",
                                null,
                            )
                        }
                    }
                }
            }
            "mineEntry" -> {
                val messageId = payload.optString("id").takeIf { it.isNotBlank() } ?: return
                val body = payload.opt("body").takeIf { it != null && it != JSONObject.NULL } ?: return
                postCurrent { callbacks ->
                    callbacks.onMineEntry(body.toString()) { mined ->
                        postCurrent {
                            evaluatePopup(
                                "window.HoshiAndroidPopup && window.HoshiAndroidPopup.resolveMessage(${quote(messageId)}, $mined)",
                                null,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun updateActionButtonFrames(frames: List<PopupButtonFrame>) {
        (webView as? PopupActionButtonWebView)?.updateActionButtonFrames(frames)
    }
}

private fun JSONObject.toSelectionData(
    offsetX: Double,
    offsetY: Double,
): ReaderSelectionData? {
    val rect = optJSONObject("rect") ?: return null
    return ReaderSelectionData(
        text = optString("text"),
        sentence = optString("sentence"),
        rect = ReaderSelectionRect(
            x = offsetX + rect.optDouble("x"),
            y = offsetY + rect.optDouble("y"),
            width = rect.optDouble("width"),
            height = rect.optDouble("height"),
        ),
        normalizedOffset = opt("normalizedOffset")?.let { if (it == JSONObject.NULL) null else (it as? Number)?.toInt() },
        sentenceOffset = opt("sentenceOffset")?.let { if (it == JSONObject.NULL) null else (it as? Number)?.toInt() },
    )
}

private fun JSONObject.toPopupButtonFrame(): PopupButtonFrame? {
    val kind = PopupButtonKind.fromRawValue(optString("kind")) ?: return null
    val entryIndex = optInt("entryIndex", -1).takeIf { it >= 0 } ?: return null
    val x = finiteDouble("x") ?: return null
    val y = finiteDouble("y") ?: return null
    val width = finiteDouble("width")?.takeIf { it > 0.0 } ?: return null
    val height = finiteDouble("height")?.takeIf { it > 0.0 } ?: return null
    return PopupButtonFrame(
        kind = kind,
        entryIndex = entryIndex,
        x = x,
        y = y,
        width = width,
        height = height,
        state = PopupButtonState.fromRawValue(optString("state")),
        enabled = if (has("enabled")) optBoolean("enabled") else true,
    )
}

private fun JSONObject.finiteDouble(name: String): Double? =
    optDouble(name, Double.NaN).takeIf { it.isFinite() }

private fun File.popupFontMediaType(): String =
    when (extension.lowercase()) {
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        else -> "application/octet-stream"
    }

private fun popupButtonFramesFromJsonArray(array: KotlinJsonArray): List<PopupButtonFrame> =
    array.mapNotNull { (it as? KotlinJsonObject)?.toPopupButtonFrame() }

private fun KotlinJsonObject.toPopupButtonFrame(): PopupButtonFrame? {
    val kind = PopupButtonKind.fromRawValue(this["kind"]?.jsonPrimitive?.content.orEmpty()) ?: return null
    val entryIndex = this["entryIndex"]?.jsonPrimitive?.intOrNull?.takeIf { it >= 0 } ?: return null
    val x = this["x"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() } ?: return null
    val y = this["y"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() } ?: return null
    val width = this["width"]?.jsonPrimitive?.doubleOrNull?.takeIf { it > 0.0 && it.isFinite() } ?: return null
    val height = this["height"]?.jsonPrimitive?.doubleOrNull?.takeIf { it > 0.0 && it.isFinite() } ?: return null
    return PopupButtonFrame(
        kind = kind,
        entryIndex = entryIndex,
        x = x,
        y = y,
        width = width,
        height = height,
        state = PopupButtonState.fromRawValue(this["state"]?.jsonPrimitive?.content.orEmpty()),
        enabled = this["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
    )
}
