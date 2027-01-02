package moe.antimony.hoshi.features.video

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.ai.MARKDOWN_EXTENSIONS
import moe.antimony.hoshi.features.ai.parseMarkdown
import moe.antimony.hoshi.features.anki.AnkiVideoFields
import moe.antimony.hoshi.features.anki.AnkiVideoSource
import moe.antimony.hoshi.features.anki.ankiVideoText
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.sentence.ReaderSentence
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.renderer.html.HtmlRenderer

/** Offsets are in the displayed string, after stripping inline readings and joining the speakers. */
internal fun miningCue(shown: List<VideoCue>, sentenceOffset: Int?): VideoCue? {
    var offset = sentenceOffset ?: return shown.singleOrNull()
    for (cue in shown) {
        val length = videoCaptionSentence(cue).text.length
        if (offset in 0 until length) return cue
        offset -= length + 1
        if (offset < 0) break
    }
    return null
}

internal fun ReaderSentence.ankiReadings(matched: String = "", sentenceOffset: Int? = null): String = buildString {
    // The lookup offset is in visible UTF-16 text. Emphasize only the tapped occurrence,
    // splitting at ruby boundaries so readings and markup never count toward the match.
    val from = sentenceOffset?.takeIf { matched.isNotBlank() && text.startsWith(matched, it) }
    fun appendSurface(start: Int, end: Int) {
        if (start >= end) return
        if (from == null || end <= from || start >= from + matched.length) {
            append(text.substring(start, end).ankiVideoText())
            return
        }
        val left = maxOf(start, from)
        val right = minOf(end, from + matched.length)
        append(text.substring(start, left).ankiVideoText())
        append("<b>").append(text.substring(left, right).ankiVideoText()).append("</b>")
        append(text.substring(right, end).ankiVideoText())
    }

    var start = 0
    for (entry in ruby) {
        if (entry.start !in start until text.length || entry.length !in 1..(text.length - entry.start)) continue
        val end = entry.start + entry.length
        appendSurface(start, entry.start)
        append("<ruby>")
        appendSurface(entry.start, end)
        append("<rt>").append(entry.reading.ankiVideoText()).append("</rt></ruby>")
        start = end
    }
    appendSurface(start, text.length)
}

private val translationRenderer = HtmlRenderer.builder().extensions(MARKDOWN_EXTENSIONS)
    .escapeHtml(true).sanitizeUrls(true).softbreak("<br>").build()

/** Use the player's Markdown and table parser. Remove link destinations and embedded images
 * entirely, including ordinary HTTP links, before rendering in the recipient's deck. */
internal fun ankiTranslation(markdown: String): String {
    if (markdown.isBlank()) return ""
    val document = parseMarkdown(markdown)
    fun stripLinks(node: Node, depth: Int) {
        if (depth > 50) { node.unlink(); return }
        var child = node.firstChild
        while (child != null) {
            val next = child.next
            stripLinks(child, depth + 1)
            child = next
        }
        if (node is Link || node is Image) {
            while (node.firstChild != null) node.insertBefore(node.firstChild)
            node.unlink()
        }
    }
    stripLinks(document, 0)
    return translationRenderer.render(document).trim().replace("[", "&#91;")
}

/** Take a cheap main-thread snapshot at lookup, and defer both media requests until Add. */
internal fun videoMiningSource(
    playback: VideoPlayback,
    shown: List<VideoCue>,
    word: ReaderSelectionData,
    captureFrame: suspend () -> Bitmap?,
    onMined: () -> Unit = {},
    onAttempt: () -> Unit = {},
    onFailed: () -> Unit = {},
    onFinished: () -> Unit = {},
    onPronunciation: (String) -> Unit = {},
    isPinned: () -> Boolean,
): AnkiVideoSource? {
    val cue = miningCue(shown, word.sentenceOffset) ?: return null
    val movie = playback.movie
    val position = playback.position
    val revision = playback.miningRevision
    val delayMs = playback.delayMs
    val duration = playback.duration
    val tracks = playback.audio
    val selected = tracks.indexOfFirst { it.selected }
    val track = tracks.getOrNull(selected)

    return object : AnkiVideoSource {
        override fun attempted() = onAttempt()
        override fun failed() = onFailed()
        override fun finished() = onFinished()
        override fun pronounced(automatic: Boolean) {
            if (current()) onPronunciation(if (automatic) "automatic" else "button")
        }

        // A pause can settle a few frames after the tap. Explicit seeks (even a seek back to
        // the same timestamp), closing the player, and changing tracks invalidate the revision.
        private fun current(): Boolean =
            isPinned() && !playback.playing && !playback.failed &&
                playback.miningRevision == revision && playback.delayMs == delayMs &&
                abs(playback.position - position) <= 500L &&
                playback.audio.indexOfFirst { it.selected } == selected &&
                (track == null || playback.audio.getOrNull(selected)?.isSameTrack(track) == true)

        override suspend fun isCurrent() = withContext(Dispatchers.Main.immediate) { current() }

        override fun fields() = studyFields("", null)

        override fun studyFields(matched: String, sentenceOffset: Int?): AnkiVideoFields {
            val line = videoCaptionSentence(cue)
            val annotated = runCatching { line.withVideoReadings() }.getOrDefault(line)
            return AnkiVideoFields(
                sentence = line.text,
                sourceTitle = movie.title.ankiVideoText() + " · " + videoTime(position),
                readings = annotated.ankiReadings(matched, sentenceOffset),
                translation = ankiTranslation(cue.translation.orEmpty()),
            )
        }

        override suspend fun frameJpeg(): ByteArray? {
            val bitmap = withContext(Dispatchers.Main.immediate) {
                if (current()) captureFrame() else null
            } ?: return null
            try {
                if (!isCurrent()) return null
                return bitmap.videoJpeg()
            } finally {
                bitmap.recycle()
            }
        }

        override suspend fun sentenceAudio(context: Context): ByteArray? {
            if (track == null || !isCurrent()) return null
            val range = videoMiningRange(cue, delayMs, duration) ?: return null
            return exportVideoAudio(context, movie.playbackUri(), range, selected, tracks.size, track.language,
                movie.id.takeIf { movie.externalUri != null }, minOf(cue.endMs + delayMs, range.endMs) - range.startMs)
        }

        override suspend fun didMine() = withContext(Dispatchers.Main.immediate) { onMined() }
    }
}

internal fun Bitmap.videoJpeg(): ByteArray? {
    val scale = 1280.0 / maxOf(width, height)
    val frame = if (scale >= 1.0) this else Bitmap.createScaledBitmap(
        this, (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1), true,
    )
    return try {
        val bytes = ByteArrayOutputStream()
        if (frame.compress(Bitmap.CompressFormat.JPEG, 86, bytes)) bytes.toByteArray() else null
    } finally {
        if (frame !== this) frame.recycle()
    }
}
