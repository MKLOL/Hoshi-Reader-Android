package moe.antimony.hoshi.features.reader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.ai.MangaStudyWordAt
import org.json.JSONArray

internal class ReaderSelectionBridge(
    private val webView: WebView,
    private val resolveAtTap: ((ReaderSelectionData) -> String?)? = null,
    private val studyWordAt: MangaStudyWordAt? = null,
    private val onTextSelected: (ReaderSelectionData, selectionRects: (Int, (List<ReaderSelectionRect>) -> Unit) -> Unit) -> Unit,
) {
    @JavascriptInterface
    fun postMessage(message: String): String? {
        val data = ReaderSelectionBridgePayload.fromJson(message, studyWordAt) ?: return null
        val presentation = resolveAtTap?.invoke(data)
        webView.post {
            onTextSelected(data) { highlightCount, onRectsLoaded ->
                webView.evaluateJavascript(ReaderSelectionCommand.SelectionRects(highlightCount).source) { result ->
                    onRectsLoaded(ReaderSelectionBridgePayload.rectsFromJavascriptResult(result))
                }
            }
        }
        return presentation
    }
}

internal object ReaderSelectionBridgePayload {
    private val json = Json { ignoreUnknownKeys = true }

    fun fromJson(message: String, studyWordAt: MangaStudyWordAt? = null): ReaderSelectionData? {
        val payload = runCatching { json.decodeFromString<Payload>(message) }.getOrNull() ?: return null
        var selection = ReaderSelectionData(
            text = payload.text,
            sentence = payload.sentence,
            rect = payload.rect.toSelectionRect(),
            normalizedOffset = payload.normalizedOffset,
            sentenceOffset = payload.sentenceOffset,
            mangaPopupOnLeft = payload.mangaPopupOnLeft,
            mangaLookupGlyphRect = payload.mangaLookupGlyphRect?.toSelectionRect(),
            mangaLoadSequence = payload.mangaLoadSequence,
            mangaSelectionSequence = payload.mangaSelectionSequence,
        )
        // Only the native lesson cache can supply a definition. Web content supplies
        // a position, never a word, reading or gloss to display.
        val blockId = payload.mangaBlockId ?: return selection
        val bubble = payload.mangaBubbleText ?: return selection
        val offset = payload.mangaOffset ?: return selection
        if (offset !in bubble.indices || payload.text.isEmpty() || !bubble.startsWith(payload.text, offset)) return selection
        // JS resets the sentence at physical OCR line breaks. Keep the original
        // sentence and highlight, but recover nearby context in the same bubble.
        val local = payload.sentenceOffset
        if (local != null && local in 0..2 && offset > local && bubble[offset - local - 1] == '\n' &&
            bubble.regionMatches(offset - local, payload.sentence, 0, local)) {
            selection = selection.copy(mangaContext = bubble.contextBefore(offset, joinOcrLines = true))
        }
        val word = studyWordAt?.invoke(blockId, bubble, offset)
        val aligned = if (word == null) selection else {
            selection.copy(studySurface = word.surface, studyReading = word.reading, studyMeaning = word.meaning)
        }
        if (word != null && payload.text.startsWith(word.surface)) return aligned

        // A printed line can split a dictionary word even when there is no lesson.
        // Give the normal resolver the same unbroken scan and ranges as on iOS.
        // It chooses the matched span, so the next word remains independently tappable.
        val joined = payload.mangaJoinedText ?: return selection
        if (joined.length <= payload.text.length || !joined.startsWith(payload.text) ||
            bubble.getOrNull(offset + payload.text.length) != '\n' ||
            (word != null && !joined.startsWith(word.surface))) return selection

        // Never infer a continuation past a paragraph break or outside the tapped bubble.
        val start = bubble.lastIndexOf("\n\n", offset - 2).let { if (it < 0) 0 else it + 2 }
        val end = bubble.indexOf("\n\n", offset).let { if (it < 0) bubble.length else it }
        val paragraph = bubble.substring(start, end).replace("\n", "")
        val position = bubble.substring(start, offset).count { it != '\n' }
        if (!paragraph.startsWith(joined, position)) return selection
        return aligned.copy(text = joined, sentence = paragraph, sentenceOffset = position)
    }

    fun rectsFromJavascriptResult(result: String?): List<ReaderSelectionRect> {
        val rectsJson = runCatching { json.decodeFromString<String>(result.orEmpty()) }.getOrNull()
            ?: return emptyList()
        val array = runCatching { JSONArray(rectsJson) }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val rect = array.optJSONObject(index) ?: continue
                add(
                    ReaderSelectionRect(
                        x = rect.optDouble("x"),
                        y = rect.optDouble("y"),
                        width = rect.optDouble("width"),
                        height = rect.optDouble("height"),
                    ),
                )
            }
        }
    }

    @Serializable
    private data class Payload(
        val text: String,
        val sentence: String,
        val rect: Rect,
        val normalizedOffset: Int? = null,
        val sentenceOffset: Int? = null,
        val mangaPopupOnLeft: Boolean? = null,
        val mangaLookupGlyphRect: Rect? = null,
        val mangaLoadSequence: Long? = null,
        val mangaSelectionSequence: Long? = null,
        val mangaBlockId: String? = null,
        val mangaBubbleText: String? = null,
        val mangaOffset: Int? = null,
        val mangaJoinedText: String? = null,
    )

    @Serializable
    private data class Rect(
        val x: Double,
        val y: Double,
        val width: Double,
        val height: Double,
    ) {
        fun toSelectionRect() = ReaderSelectionRect(x, y, width, height)
    }
}
