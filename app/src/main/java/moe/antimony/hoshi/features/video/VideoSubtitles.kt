package moe.antimony.hoshi.features.video

import java.io.File
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import moe.antimony.hoshi.core.shared.HoshiCore

/**
 * Hoshi SRT v1 uses the ordinal of every original cue, including overlapping ones.
 * Media3's rendering cues can be split at overlaps and lose those ordinals, so the
 * interactive subtitle timeline and its Book Sync sidecars share this decoder.
 * The shared core parses and writes the files, with the same rules and cases as iOS.
 */
internal object VideoSubtitles {
    const val MAX_BYTES = 50_000_000L // The shared core refuses larger files.

    /** [numbers] are the lines' places in an exported translation. */
    private class Timeline(val cues: List<VideoCue>, val numbers: List<Int>) : AbstractList<VideoCue>(), RandomAccess {
        override val size get() = cues.size
        override fun get(index: Int) = cues[index]
        val maxEnds = LongArray(size)
        init {
            for (i in indices) maxEnds[i] = maxOf(cues[i].endMs, if (i == 0) 0L else maxEnds[i - 1])
        }
        // Tracks that count hidden lines differently cannot share a stored translation.
        override fun equals(other: Any?) = super.equals(other) && (other !is Timeline || numbers == other.numbers)
        override fun hashCode() = super.hashCode()
    }

    @Serializable
    private class Track(val cues: List<Line> = emptyList(), val problem: Problem? = null)

    @Serializable
    private class Problem(val file: String)

    @Serializable
    private class Line(
        val startMs: Long, val endMs: Long, val text: String,
        val readings: List<VideoReading> = emptyList(), val translation: String? = null, val number: Int? = null,
    ) {
        constructor(cue: VideoCue, number: Int? = null) :
            this(cue.startMs, cue.endMs, cue.text, cue.readings, cue.translation, number)
        fun cue() = VideoCue(startMs, endMs, text, translation, readings)
    }

    @Serializable
    private class Text(val text: String, val readings: List<VideoReading>)

    private fun <T> shared(operation: String, payload: JsonElement, type: KSerializer<T>, problem: VideoProblem): T = try {
        HoshiCore.call(operation, payload, type)
    } catch (e: IllegalStateException) {
        // Never expected. The file then counts as one that cannot be read.
        throw VideoException(problem, e)
    } catch (e: OutOfMemoryError) {
        // A file close to the limit, on a phone that gives the app little memory.
        throw VideoException(problem, e)
    }

    /**
     * Stored and downloaded translations always load by the first numbering that fits, playback order first.
     * A file the user picks is [imported]: refuse it when its numbers could mean different lines.
     */
    fun read(source: File, translation: File? = null, imported: Boolean = false): List<VideoCue> {
        val request = buildJsonObject {
            putJsonObject("source") {
                put("name", source.name)
                put("path", source.path)
            }
            if (translation != null) putJsonObject("translation") { put("path", translation.path) }
            put("imported", imported)
        }
        val track = shared("subtitles.read", request, Track.serializer(), VideoProblem.SOURCE)
        if (track.problem != null) {
            throw VideoException(if (track.problem.file == "translation") VideoProblem.TRANSLATION else VideoProblem.SOURCE)
        }
        return Timeline(track.cues.map(Line::cue), track.cues.map { checkNotNull(it.number) })
    }

    /** Resolve file numbering against each original, then merge equivalent timelines. */
    fun mergeTranslation(source: File, existing: File, selected: File, existingSource: File = source): ByteArray {
        val old = read(existingSource, existing) as Timeline
        val incoming = read(source, selected, imported = true)
        if (old.size != incoming.size || old.indices.any { i ->
                old[i].copy(translation = null) != incoming[i].copy(translation = null)
            }) throw VideoException(VideoProblem.TRANSLATION)
        val combined = incoming.mapIndexed { i, cue ->
            if (cue.translation == null) old[i] else cue
        }
        val result = export(Timeline(combined, old.numbers), translated = true)
        if (result.size > MAX_BYTES) throw VideoException(VideoProblem.TRANSLATION)
        return result
    }

    /**
     * The cues as Book Sync's Japanese SRT can hold them. A copied SRT keeps its own lines and numbers.
     * Any other format is written out again, where a blank line would end the cue.
     */
    fun forUpload(source: File, translation: File): List<VideoCue> {
        val cues = read(source, translation)
        if (source.extension.equals("srt", true)) return cues
        val lines = Json.encodeToJsonElement(cues.map { Line(it.copy(translation = null)) })
        val written = shared("subtitles.without-blank-lines", lines, ListSerializer(Text.serializer()), VideoProblem.SOURCE)
        return cues.zip(written) { cue, line -> cue.copy(text = line.text, readings = line.readings) }
    }

    fun export(cues: List<VideoCue>, translated: Boolean): ByteArray {
        val numbers = (cues as? Timeline)?.numbers
        val lines = cues.mapIndexed { index, cue -> Line(cue, numbers?.get(index)) }
        val request = buildJsonObject {
            put("cues", Json.encodeToJsonElement(lines))
            put("translated", translated)
        }
        val problem = if (translated) VideoProblem.TRANSLATION else VideoProblem.SOURCE
        return shared("subtitles.write", request, String.serializer(), problem).toByteArray()
    }

    /** Lines to prepare before they are needed: any on screen, then those around the clock. */
    fun nearby(cues: List<VideoCue>, timeMs: Long): List<Int> {
        val latest = latest(cues, timeMs)
        return (activeIndices(cues, timeMs, keepLast = true, limit = DISPLAY_LIMIT) + (latest - 2..latest + 8)).filter { it in cues.indices }.distinct()
    }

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

    const val DISPLAY_LIMIT = 8

    fun activeIndices(cues: List<VideoCue>, timeMs: Long, keepLast: Boolean, limit: Int = Int.MAX_VALUE): List<Int> {
        if (limit <= 0) return emptyList()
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
            if (cues[i].endMs > cutoff) {
                active.add(i)
                if (active.size >= limit) break
            }
        }
        active.reverse()
        return active
    }
}
