package moe.antimony.hoshi.features.reader

import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.ai.MangaStudyWordAt
import moe.sui.dictionary.JapaneseTap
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
        val selection = ReaderSelectionData(
            text = payload.text,
            sentence = payload.sentence,
            rect = payload.rect.toSelectionRect(),
            normalizedOffset = payload.normalizedOffset,
            sentenceOffset = payload.sentenceOffset,
            mangaPopupOnLeft = payload.mangaPopupOnLeft,
            mangaLookupGlyphRect = payload.mangaLookupGlyphRect?.toSelectionRect(),
            mangaLoadSequence = payload.mangaLoadSequence,
            mangaSelectionSequence = payload.mangaSelectionSequence,
            mangaBlockId = payload.mangaBlockId,
        )
        // Only the native lesson cache can supply a definition. Web content supplies
        // a position, never a word, reading or gloss to display.
        val blockId = payload.mangaBlockId ?: return selection
        val bubble = payload.mangaBubbleText ?: return selection
        val offset = payload.mangaOffset ?: return selection
        if (offset !in bubble.indices || payload.text.isEmpty() || !bubble.startsWith(payload.text, offset)) return selection
        val word = studyWordAt?.invoke(blockId, bubble, offset)
        val fits = word != null && payload.text.hasStudyPrefix(word.surface)
        val aligned = if (word == null) selection else {
            selection.copy(studySurface = word.surface, studyReading = word.reading, studyMeaning = word.meaning)
        }
        val original = if (fits) aligned else selection
        val canExpand = word == null && payload.mangaSelectionSequence != null
        if ('\n' !in bubble && '\r' !in bubble) {
            return if (canExpand && offset > 0 && (payload.sentenceOffset ?: 0) > 0) {
                original.copy(mangaOcrTap = bubble to offset)
            } else original
        }

        // Normalize printed lines only after resolving the lesson at its original
        // UTF-16 offset. A blank line always ends a paragraph, including on CRLF.
        val raw = bubble.replace("\r\n", "\n").replace('\r', '\n')
        val tap = if (raw.length == bubble.length) offset else bubble.substring(0, offset).replace("\r\n", "\n").length
        val local = payload.sentenceOffset ?: return original
        if (local !in 0..tap || !payload.sentence.startsWith(payload.text, local) ||
            !raw.regionMatches(tap - local, payload.sentence, 0, local)) return original
        val start = raw.lastIndexOf("\n\n", tap - 2).let { if (it < 0) 0 else it + 2 }
        val end = raw.indexOf("\n\n", tap).let { if (it < 0) raw.length else it }
        val paragraph = raw.substring(start, end).replace("\n", "")
        val position = raw.substring(start, tap).count { it != '\n' }
        val context = paragraph.contextBefore(position)

        // Only extend the lookup through a line break when the supplied ranges
        // match the text in this paragraph. The native lesson may end sooner.
        val joined = payload.mangaJoinedText?.takeUnless { it == payload.text }
        if (joined != null && (!joined.startsWith(payload.text) ||
                raw.getOrNull(tap + payload.text.length) != '\n' || !paragraph.startsWith(joined, position))) {
            return original.copy(mangaContext = context)
        }
        val query = if (fits || joined == null) payload.text else joined
        if (word != null && !query.hasStudyPrefix(word.surface)) return selection.copy(mangaContext = context)

        // The lookup can cross a printed wrap, but Anki should receive just the
        // sentence containing the tapped occurrence, not the surrounding bubble.
        var first = position
        while (first > 0 && !paragraph.isSentenceStop(first - 1)) first--
        while (first < position && (paragraph[first].isWhitespace() || paragraph[first] in sentenceTails)) first++
        var last = position
        while (last < paragraph.length && !paragraph.isSentenceStop(last)) last++
        while (last < paragraph.length && paragraph[last] in sentenceTails) last++
        if (query.length > last - position) return original.copy(mangaContext = context)
        return aligned.copy(
            text = query,
            sentence = paragraph.substring(first, last),
            sentenceOffset = position - first,
            mangaContext = context,
            // A tap at the start of a printed line may still be inside the preceding word.
            mangaOcrTap = if (canExpand && position > first) paragraph to position else null,
        )
    }

    private fun String.hasStudyPrefix(surface: String): Boolean =
        startsWith(surface) || JapaneseTap.dictionaryQuery(this).startsWith(JapaneseTap.dictionaryQuery(surface))

    private fun String.isSentenceStop(index: Int): Boolean = when (this[index]) {
        '.', '．' -> index == 0 || index == lastIndex || !Character.isDigit(codePointBefore(index)) ||
            !Character.isDigit(codePointAt(index + 1))
        else -> this[index] in "。！？!?"
    }

    private const val sentenceTails = "。！？.．!?、…‥」』）)】〉》〕｝}］]"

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
