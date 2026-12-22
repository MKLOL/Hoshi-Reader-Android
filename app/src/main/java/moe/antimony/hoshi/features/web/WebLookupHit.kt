package moe.antimony.hoshi.features.web

import androidx.core.text.htmlEncode
import android.webkit.WebView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.anki.AnkiMiningContext
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.sui.dictionary.JapaneseTap
import kotlin.coroutines.resume

/** Web coordinates are local to the viewport in Android dp, including after pinch zoom. */
internal data class WebLookupPoint(val x: Double, val y: Double, val width: Double, val height: Double) {
    fun script(source: String, scanLength: Int, lookupLinks: Boolean = false): String =
        "($source)($x,$y,$width,${scanLength.coerceIn(1, DictionarySettings.MAX_SCAN_LENGTH)},$lookupLinks)"
}

internal data class WebLookupHit(
    val selection: ReaderSelectionData,
    val vertical: Boolean,
    val boxes: List<ReaderSelectionRect>,
)

/** No native interface or event handler is ever made available to a remote page. */
internal suspend fun WebView.readWebLookupHit(
    point: WebLookupPoint,
    source: String,
    settings: DictionarySettings,
    lookupLinks: Boolean = false,
): WebLookupHit? {
    val result = suspendCancellableCoroutine<String?> { continuation ->
        evaluateJavascript(point.script(source, settings.scanLength, lookupLinks)) {
            if (continuation.isActive) continuation.resume(it)
        }
    }
    return decodeWebLookupHit(result, point, settings)
}

@Serializable
private data class WebLookupPayload(
    val sentence: String,
    val offset: Int,
    val vertical: Boolean,
    val boxes: List<List<Double>>,
)

// The website controls its JS environment. Decode only this bounded, fixed shape,
// and derive the actual lookup from the sentence locally, never from a page command.
internal fun decodeWebLookupHit(
    value: String?,
    point: WebLookupPoint,
    settings: DictionarySettings,
): WebLookupHit? {
    if (value == null || value == "null" || value.length > 24_576) return null
    val payload = runCatching { Json.decodeFromString<WebLookupPayload>(value) }.getOrNull() ?: return null
    val (sentence, offset, vertical, boxes) = payload
    if (sentence.length > 1024 || offset !in sentence.indices || sentence[offset].isLowSurrogate() ||
        boxes.size !in 1..DictionarySettings.MAX_SCAN_LENGTH) return null
    var i = 0
    while (i < sentence.length) {
        val cp = sentence.codePointAt(i)
        if (cp == 0 || cp in 0xd800..0xdfff) return null
        i += Character.charCount(cp)
    }
    val query = JapaneseTap.scan(sentence.substring(offset), settings.scanLength)
    if (query.isEmpty()) return null
    var end = 0
    val rects = mutableListOf<ReaderSelectionRect>()
    for (box in boxes) {
        if (end == query.length) break
        val cp = query.codePointAt(end)
        if (!settings.scanNonJapaneseText && !cp.isJapaneseCharacter()) break
        if (box.size != 4) return null
        val (x, y, w, h) = box
        if (x !in -point.width..point.width * 2 || y !in -point.height..point.height * 2 ||
            w !in 0.0..point.width || h !in 0.0..point.height) break
        rects.add(ReaderSelectionRect(x, y, w, h))
        end += Character.charCount(cp)
    }
    val first = rects.firstOrNull() ?: return null
    if (first.width == 0.0 || first.height == 0.0 ||
        point.x !in (first.x - 1.0)..(first.x + first.width + 1.0) ||
        point.y !in (first.y - 1.0)..(first.y + first.height + 1.0)) return null
    return WebLookupHit(
        ReaderSelectionData(query.substring(0, end), sentence, first, normalizedOffset = null, sentenceOffset = offset),
        vertical,
        rects,
    )
}

private fun Int.isJapaneseCharacter(): Boolean =
    this in 0x3000..0x30ff || this in 0xff01..0xff9f || this in 0xffe0..0xffee ||
        Character.UnicodeScript.of(this) == Character.UnicodeScript.HAN

// Anki fields are HTML. Keep plain site text inert and preserve the selected
// occurrence when the encoded sentence contains repeated words.
internal fun AnkiMiningContext.webNote(): AnkiMiningContext = copy(
    sentence = sentence.htmlEncode(),
    sentenceOffset = sentenceOffset?.takeIf { it in 0..sentence.length }
        ?.let { sentence.substring(0, it).htmlEncode().length },
    documentTitle = documentTitle?.htmlEncode(),
)
