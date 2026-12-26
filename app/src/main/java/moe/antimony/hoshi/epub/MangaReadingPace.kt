package moe.antimony.hoshi.epub

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

internal data class MangaPriorBook(
    val pages: Int,
    val characters: Int,
    val readingSeconds: Double,
    val syncId: String? = null,
)

/** Prepared once for the sheet. No images or OCR strings cross the Core bridge. */
internal class MangaForecast(
    val pageCharacters: List<Int>,
    priorBooks: List<MangaPriorBook> = emptyList(),
) {
    val pageCounts = JsonArray(pageCharacters.map(::JsonPrimitive))
    val history = JsonArray(priorBooks.filter { it.readingSeconds.isFinite() }.map { book ->
        buildJsonObject {
            book.syncId?.let { put("syncId", it) }
            put("pages", book.pages)
            put("characters", book.characters)
            put("readingSeconds", book.readingSeconds)
        }
    })
}

internal data class MangaProgress(
    val pages: Int,
    val remainingPages: Int,
    val secondsPerPage: Double?,
    val remainingSeconds: Double?,
    val quickTurns: Int,
    val historyBooks: Int,
)

internal fun ReadingStatistics.mangaAveragePageSeconds(): Double? {
    val payload = buildJsonObject {
        put("pages", charactersRead)
        put("readingSeconds", readingTime.takeIf(Double::isFinite)?.let(::JsonPrimitive) ?: JsonNull)
    }
    return (HoshiCore.call("manga.pace", payload) as? JsonPrimitive)?.doubleOrNull
}

/** Pass the current one-based position separately from the number of tracked forward turns. */
internal fun ReadingStatistics.mangaProgress(
    position: Int,
    pageCount: Int,
    forecast: MangaForecast? = null,
): MangaProgress {
    val payload = buildJsonObject {
        put("pages", charactersRead)
        put("readingSeconds", readingTime.takeIf(Double::isFinite)?.let(::JsonPrimitive) ?: JsonNull)
        put("position", position)
        put("pageCount", pageCount)
        if (forecast != null) {
            put("pageCharacters", forecast.pageCounts)
            put("priorBooks", forecast.history)
            put("samples", JsonArray(mangaPageSeconds.map { (seconds, count) ->
                JsonArray(listOf(JsonPrimitive(seconds), JsonPrimitive(count)))
            }))
        }
    }
    val result = HoshiCore.call("manga.progress", payload).jsonObject
    return MangaProgress(
        pages = result.getValue("pages").jsonPrimitive.int,
        remainingPages = result.getValue("remainingPages").jsonPrimitive.int,
        secondsPerPage = result.getValue("secondsPerPage").jsonPrimitive.doubleOrNull,
        remainingSeconds = result.getValue("remainingSeconds").jsonPrimitive.doubleOrNull,
        quickTurns = result.getValue("quickTurns").jsonPrimitive.int,
        historyBooks = result.getValue("historyBooks").jsonPrimitive.int,
    )
}
