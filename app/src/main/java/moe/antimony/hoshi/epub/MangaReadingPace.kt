package moe.antimony.hoshi.epub

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import moe.antimony.hoshi.core.shared.HoshiCore

/** Add disjoint page samples (different days/devices, or one newly completed page). */
internal fun Iterable<Map<Int, Int>>.sumMangaPageSeconds(): Map<Int, Int> {
    val result = sortedMapOf<Int, Int>()
    forEach { histogram ->
        histogram.forEach { (seconds, count) ->
            if (seconds > 0 && count > 0) {
                result[seconds] = ((result[seconds] ?: 0).toLong() + count).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
        }
    }
    return result
}

/** Weighted median of completed page durations, including both middle pages for even counts. */
fun ReadingStatistics.medianMangaPageSeconds(): Double? {
    val samples = mangaPageSeconds.filter { (seconds, count) -> seconds > 0 && count > 0 }.toSortedMap()
    val count = samples.values.sumOf { it.toLong() }
    if (count == 0L) return null
    val lower = (count - 1) / 2
    val upper = count / 2
    var seen = 0L
    var lowerSeconds = 0
    for ((seconds, occurrences) in samples) {
        val next = seen + occurrences
        if (seen <= lower && next > lower) lowerSeconds = seconds
        if (next > upper) return (lowerSeconds.toDouble() + seconds) / 2.0
        seen = next
    }
    return null
}

/**
 * Session and today's pace use the recorded average. The all-time estimate also supplies the
 * page histogram so the core can trim outliers when it covers nearly all the reading.
 */
internal fun ReadingStatistics.mangaPageSeconds(estimate: Boolean): Double? {
    val payload = buildJsonObject {
        put("pages", charactersRead)
        put("readingSeconds", readingTime.takeIf(Double::isFinite)?.let(::JsonPrimitive) ?: JsonNull)
        if (estimate) put("samples", JsonArray(mangaPageSeconds.map { (seconds, count) ->
            JsonArray(listOf(JsonPrimitive(seconds), JsonPrimitive(count)))
        }))
    }
    return (HoshiCore.call("manga.pace", payload) as? JsonPrimitive)?.doubleOrNull
}

internal fun mangaRemainingSeconds(remainingPages: Int, pageSeconds: Double?): Double? {
    val payload = buildJsonObject {
        put("remainingPages", remainingPages)
        put("secondsPerPage", pageSeconds?.takeIf(Double::isFinite)?.let(::JsonPrimitive) ?: JsonNull)
    }
    return (HoshiCore.call("manga.remaining-seconds", payload) as? JsonPrimitive)?.doubleOrNull
}
