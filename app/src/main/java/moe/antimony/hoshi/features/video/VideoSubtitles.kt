package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Locale

/**
 * Hoshi SRT v1 uses the ordinal of every original cue, including overlapping ones.
 * Media3's rendering cues can be split at overlaps and lose those ordinals, so the
 * interactive subtitle timeline and its Book Sync sidecars share this decoder.
 */
internal object VideoSubtitles {
    const val MAX_BYTES = 50_000_000L
    private const val MAX_CUES = 200_000
    private const val MAX_BODY = 65_536
    private val timingLine = Regex("""\s*(\S+)\s*-->\s*(\S+)(?:\s+.*)?""")
    private val tags = Regex("<[^>]+>")
    private val ruby = Regex("(?is)<ruby\\b[^>]*>(.*?)</ruby>")
    private val pair = Regex("(?is)(.*?)<rt\\b[^>]*>(.*?)</rt>")
    private val fallback = Regex("(?is)<rp\\b[^>]*>.*?</rp>")
    private val drawing = Regex("""\{[^}]*\\p[1-9]""")
    private val assTags = Regex("""\{[^}]*\}""")

    private class Timeline(val cues: List<VideoCue>) : AbstractList<VideoCue>(), RandomAccess {
        override val size get() = cues.size
        override fun get(index: Int) = cues[index]
        val maxEnds = LongArray(size)
        init {
            for (i in indices) maxEnds[i] = maxOf(cues[i].endMs, if (i == 0) 0L else maxEnds[i - 1])
        }
    }

    fun read(source: File, translation: File? = null): List<VideoCue> {
        val original = decode(source, VideoProblem.SOURCE) { lines ->
            val cues = if (source.extension.lowercase() in setOf("ass", "ssa")) ass(lines) else srt(lines)
            if (cues.isEmpty()) throw VideoException(VideoProblem.SOURCE)
            cues
        }
        val playback = original.sortedWith(compareBy(VideoCue::startMs, VideoCue::endMs))
        if (translation == null) return Timeline(playback)
        val lines = decode(translation, VideoProblem.TRANSLATION, ::translations)
        // A partial translation may use either order, never a different order per block.
        fun matches(cues: List<VideoCue>) = lines.all { (index, line) ->
            index in cues.indices && timing(cues[index]) == line.timing
        }
        val order = when {
            matches(playback) -> playback
            matches(original) -> original
            else -> throw VideoException(VideoProblem.TRANSLATION)
        }
        // Identical time/text pairs can have different translations. Key by identity.
        val text = java.util.IdentityHashMap<VideoCue, String>()
        lines.forEach { (index, line) -> text[order[index]] = line.body }
        return Timeline(playback.map { it.copy(translation = text[it]) })
    }

    /** Resolve file numbering against each original, then merge equivalent timelines. */
    fun mergeTranslation(source: File, existing: File, selected: File, existingSource: File = source): ByteArray {
        val old = read(existingSource, existing)
        val incoming = read(source, selected)
        if (old.size != incoming.size || old.indices.any { i ->
                old[i].copy(translation = null) != incoming[i].copy(translation = null)
            }) throw VideoException(VideoProblem.TRANSLATION)
        val combined = incoming.mapIndexed { i, cue ->
            if (cue.translation == null) old[i] else cue
        }
        val result = export(combined, translated = true)
        if (result.size > MAX_BYTES) throw VideoException(VideoProblem.TRANSLATION)
        return result
    }

    private fun <T> decode(file: File, problem: VideoProblem, parse: (Sequence<String>) -> T): T {
        if (file.length() !in 1..MAX_BYTES) throw VideoException(problem)
        fun readWith(encoding: Charset) =
            InputStreamReader(file.inputStream(), encoding.newDecoder()).buffered().useLines { lines ->
                parse(lines.mapIndexed { index, line ->
                    if (line.length > MAX_BODY) throw VideoException(problem)
                    if (index == 0) line.removePrefix("\uFEFF") else line
                })
            }
        try {
            if (problem == VideoProblem.TRANSLATION) return readWith(Charsets.UTF_8)
            val utf16 = file.inputStream().use { (it.read() shl 8 or it.read()) in setOf(0xfffe, 0xfeff) }
            if (utf16) return readWith(Charsets.UTF_16)
            return try {
                readWith(Charsets.UTF_8)
            } catch (_: CharacterCodingException) {
                readWith(Charset.forName("Shift_JIS"))
            }
        } catch (e: IOException) {
            throw VideoException(problem, e)
        }
    }

    private fun millis(token: String): Long? {
        val parts = token.trim().replace(',', '.').split(':', limit = 4)
        if (parts.size !in 2..3) return null
        val hours = if (parts.size == 3) parts.first().toLongOrNull() ?: return null else 0L
        val minutes = parts[parts.size - 2].toIntOrNull() ?: return null
        val seconds = parts.last().toDoubleOrNull() ?: return null
        if (hours !in 0..9999 || minutes !in 0..59 || !seconds.isFinite() || seconds < 0 || seconds >= 60) return null
        return hours * 3_600_000 + minutes * 60_000 + Math.round(seconds * 1000)
    }

    private fun plain(input: String) = input.replace(tags, "").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&")

    private fun cue(start: Long, end: Long, input: String): VideoCue {
        val body = input.replace(fallback, "")
        val text = StringBuilder()
        val readings = mutableListOf<VideoReading>()
        var cursor = 0
        for (match in ruby.findAll(body)) {
            text.append(plain(body.substring(cursor, match.range.first)))
            val inner = match.groupValues[1]
            var last = 0
            for (part in pair.findAll(inner)) {
                val base = plain(part.groupValues[1])
                val reading = plain(part.groupValues[2]).trim()
                if (base.isNotEmpty() && reading.isNotEmpty()) readings.add(VideoReading(text.length, base, reading))
                text.append(base)
                last = part.range.last + 1
            }
            text.append(plain(inner.substring(last)))
            cursor = match.range.last + 1
        }
        text.append(plain(body.substring(cursor)))
        val left = text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val trimmed = text.toString().trim()
        val adjusted = readings.filter { it.offset >= left && it.offset + it.surface.length <= left + trimmed.length }
            .map { it.copy(offset = it.offset - left) }
        return VideoCue(start, end, trimmed, readings = adjusted)
    }

    private fun srt(lines: Sequence<String>): List<VideoCue> = buildList {
        var start: Long? = null
        var end: Long? = null
        val body = mutableListOf<String>()
        var length = 0
        fun finish(nextTiming: Boolean) {
            val from = start
            val to = end
            if (from != null && to != null && to > from && body.isNotEmpty()) {
                if (nextTiming && body.last().toIntOrNull() != null) body.removeAt(body.lastIndex)
                val cue = cue(from, to, body.joinToString("\n"))
                if (size >= MAX_CUES) throw VideoException(VideoProblem.SOURCE)
                if (cue.text.isNotEmpty()) add(cue)
            }
            start = null
            end = null
            body.clear()
            length = 0
        }
        for (line in lines) {
            when {
                "-->" in line -> {
                    finish(true)
                    val match = timingLine.matchEntire(line) ?: continue
                    start = millis(match.groupValues[1])
                    end = millis(match.groupValues[2])
                }
                line.isBlank() -> finish(false)
                start != null -> {
                    length += line.length + 1
                    if (length > MAX_BODY) throw VideoException(VideoProblem.SOURCE)
                    body.add(line)
                }
            }
        }
        finish(false)
    }

    private fun ass(lines: Sequence<String>): List<VideoCue> = buildList {
        var fields = "layer,start,end,style,name,marginl,marginr,marginv,effect,text".split(',')
        var events = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("[")) events = line.equals("[events]", ignoreCase = true)
            if (!events) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                fields = line.substringAfter(':').split(',').map { it.trim().lowercase() }
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val values = line.substringAfter(':').split(',', limit = fields.size)
            if (values.size != fields.size) continue
            val start = millis(values.getOrNull(fields.indexOf("start")) ?: continue) ?: continue
            val end = millis(values.getOrNull(fields.indexOf("end")) ?: continue) ?: continue
            val body = values.getOrNull(fields.indexOf("text")) ?: continue
            if (end <= start || drawing.containsMatchIn(body)) continue
            val text = body.replace(assTags, "").replace("\\N", "\n").replace("\\n", "\n")
                .replace("\\h", " ").trim()
            if (size >= MAX_CUES) throw VideoException(VideoProblem.SOURCE)
            if (text.isNotEmpty()) add(VideoCue(start, end, text))
        }
    }

    private data class Line(val timing: String, val body: String)

    private fun translations(lines: Sequence<String>): Map<Int, Line> = buildMap {
        val block = mutableListOf<String>()
        var length = 0
        fun invalid(): Nothing = throw VideoException(VideoProblem.TRANSLATION)
        fun finish() {
            if (block.isEmpty()) return
            val id = if (isEmpty()) block.first().trimStart() else block.first()
            val number = id.toIntOrNull() ?: invalid()
            if (block.size < 3 || number !in 1..MAX_CUES || number - 1 in this) invalid()
            val body = block.drop(2).joinToString("\n").trim()
            if (body.isBlank() || "-->" in body || "```" in body) invalid()
            put(number - 1, Line(block[1], body))
            length = 0
            block.clear()
        }
        for (line in lines) {
            if (line.isBlank()) finish() else {
                length += line.length + 1
                if (length > MAX_BODY) invalid()
                block.add(line)
            }
        }
        finish()
        if (isEmpty()) invalid()
    }

    private fun timestamp(ms: Long) = String.format(
        Locale.ROOT, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000,
    )

    private fun timing(cue: VideoCue) = "${timestamp(cue.startMs)} --> ${timestamp(cue.endMs)}"

    private fun japanese(cue: VideoCue) = buildString {
        fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        var cursor = 0
        for ((offset, surface, reading) in cue.readings) {
            if (offset < cursor || !cue.text.startsWith(surface, offset)) continue
            append(escape(cue.text.substring(cursor, offset)))
            append("<ruby>${escape(surface)}<rt>${escape(reading)}</rt></ruby>")
            cursor = offset + surface.length
        }
        append(escape(cue.text.substring(cursor)))
    }

    fun export(cues: List<VideoCue>, translated: Boolean): ByteArray = buildString {
        for ((index, cue) in cues.withIndex()) {
            val text = if (translated) {
                val body = cue.translation?.lineSequence()?.filterNot(String::isBlank)?.joinToString("\n")
                if (body.isNullOrEmpty()) continue
                body
            } else japanese(cue)
            if (isNotEmpty()) append('\n')
            append(index + 1).append('\n').append(timing(cue)).append('\n').append(text).append('\n')
        }
    }.toByteArray()

    private fun latest(cues: List<VideoCue>, timeMs: Long): Int {
        var low = 0
        var high = cues.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (cues[middle].startMs <= timeMs) low = middle + 1 else high = middle
        }
        return low - 1
    }

    fun previousIndex(cues: List<VideoCue>, timeMs: Long): Int {
        var index = latest(cues, timeMs)
        if (index < 0 || cues[index].endMs <= timeMs) return index
        val boundary = cues[index].startMs
        while (index >= 0 && cues[index].startMs == boundary) index--
        return index
    }

    fun nextIndex(cues: List<VideoCue>, timeMs: Long): Int =
        (latest(cues, timeMs) + 1).takeIf { it < cues.size } ?: -1

    fun activeIndex(cues: List<VideoCue>, timeMs: Long, keepLast: Boolean): Int =
        activeIndices(cues, timeMs, keepLast).lastOrNull() ?: -1

    fun activeIndices(cues: List<VideoCue>, timeMs: Long, keepLast: Boolean): List<Int> {
        val latest = latest(cues, timeMs)
        if (latest < 0) return emptyList()
        val ends = (cues as? Timeline)?.maxEnds
        val maxEnd = ends?.get(latest) ?: (0..latest).maxOf { cues[it].endMs }
        if (timeMs >= maxEnd && !keepLast) return emptyList()
        // Lingering shows the last group to disappear, never a shorter line that
        // finished while another caption was still visible.
        val cutoff = minOf(timeMs, maxEnd - 1)
        val active = ArrayList<Int>()
        for (i in latest downTo 0) {
            if (ends != null && ends[i] <= cutoff) break
            if (cues[i].endMs > cutoff) active.add(i)
        }
        active.reverse()
        return active
    }
}
