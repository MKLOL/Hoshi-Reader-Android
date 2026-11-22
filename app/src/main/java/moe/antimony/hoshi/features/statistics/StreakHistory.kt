package moe.antimony.hoshi.features.statistics

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import moe.antimony.hoshi.core.shared.HoshiCore
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.epub.deduplicateReadingStatistics
import moe.antimony.hoshi.features.reader.BookStatisticsInput
import moe.antimony.hoshi.features.reader.DailyReading
import moe.antimony.hoshi.mokuro.deduplicateMangaTextStatistics
import moe.antimony.hoshi.epub.DAY_DEVICE_SEPARATOR
import moe.antimony.hoshi.epub.LEGACY_READING_ZONE
import moe.antimony.hoshi.epub.dayDeviceKey
import moe.antimony.hoshi.epub.zoneOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** The first day eligible for travel-aware statistics on both platforms. */
internal val TRAVEL_READING_START: LocalDate = LocalDate.of(2026, 11, 1)

internal fun legacyStatisticsZone(id: String?): ZoneId = zoneOrNull(id) ?: LEGACY_READING_ZONE

internal fun legacyStatisticsCutoff(resetHour: Int, legacyZone: ZoneId): Instant =
    TRAVEL_READING_START.atTime(resetHour.coerceIn(0, 23), 0).atZone(legacyZone).toInstant()

internal fun statisticsClock(now: ZonedDateTime, resetHour: Int, legacyZone: ZoneId): ZonedDateTime =
    if (now.toInstant() < legacyStatisticsCutoff(resetHour, legacyZone)) now.withZoneSameInstant(legacyZone) else now

/** A wall-clock boundary, not a fixed 24-hour duration: this also works on DST days. */
fun streakDate(now: ZonedDateTime, resetHour: Int): LocalDate =
    now.toLocalDate().let { if (now.hour < resetHour.coerceIn(0, 23)) it.minusDays(1) else it }

/** The reading day an exact hour belongs to: before [reset] it is still the previous day. */
internal fun readingDayOf(hour: LocalDateTime, reset: Int): LocalDate =
    if (hour.hour < reset) hour.toLocalDate().minusDays(1) else hour.toLocalDate()

/**
 * One book's records regrouped into reading days. Through October 2026, days follow the
 * previously selected shared clock. Starting in November, each recording device's clock
 * applies. Records stay keyed by calendar date on disk (iOS and ッツ read them). Time without
 * a plausible hour stays on its recorded date. Only a streak projection estimates extra
 * historical credit on the other possible day.
 * Characters are stored per calendar date and device, then divided according to where
 * that device's time fell, rounded so the book's total stays the same.
 * [charactersByDate] is keyed by [dayDeviceKey], or by the calendar date alone, which then
 * follows every device's time on that date.
 * Newest day first; days with neither time nor characters are left out.
 */
fun readingDays(
    statistics: List<ReadingStatistics>,
    charactersByDate: Map<String, Int>,
    resetHour: Int,
    legacyZone: ZoneId = LEGACY_READING_ZONE,
    includeEstimatedStreakCredit: Boolean = false,
): List<DailyReading> {
    val rows = statistics.deduplicateReadingStatistics().filter { it.readingTime.isFinite() && it.readingTime > 0 }
    val days = HoshiCore.call("streak.project", buildJsonObject {
        put("rows", JsonArray(rows.map(ReadingStatistics::projectionRow)))
        put("characters", JsonArray(charactersByDate.mapNotNull { (key, count) ->
            if (count <= 0) return@mapNotNull null
            buildJsonObject {
                put("key", key)
                put("date", key.substringBefore(DAY_DEVICE_SEPARATOR))
                put("count", count)
            }
        }))
        put("reset", resetHour)
        put("legacyZone", legacyZone.id)
        put("includeCredit", includeEstimatedStreakCredit)
    }).jsonObject
    return days.entries.map { (date, value) ->
        val day = value.jsonObject
        DailyReading(
            date, day.getValue("seconds").jsonPrimitive.double,
            day.getValue("characters").jsonPrimitive.long.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            day.getValue("streakCredit").jsonPrimitive.double,
        )
    }.sortedByDescending(DailyReading::dateKey)
}

private fun Map<String, Double>.finiteHours(): JsonObject =
    JsonObject(filterValues(Double::isFinite).mapValues { (_, seconds) -> JsonPrimitive(seconds) })

private fun ReadingStatistics.projectionRow(): JsonObject = buildJsonObject {
    put("key", dayDeviceKey(dateKey, deviceId))
    put("date", dateKey)
    put("seconds", readingTime.takeIf(Double::isFinite) ?: 0.0)
    put("updatedAt", lastStatisticModified)
    put("timeZone", timeZone)
    put("hours", readingTimeByHour.finiteHours())
    put("zones", JsonObject(readingTimeByZone.mapValues { (_, hours) -> hours.finiteHours() }))
}

/** Resolve the display hours with the same cutoff and zone rules as the day projection. */
internal fun ReadingStatistics.statisticsReadingHours(reset: Int, legacyZone: ZoneId): List<Pair<LocalDateTime, Double>> =
    HoshiCore.call("streak.hours", buildJsonObject {
        put("row", projectionRow())
        put("reset", reset)
        put("legacyZone", legacyZone.id)
    }).jsonArray.mapNotNull { value ->
        val (hour, seconds) = value.jsonArray
        val parsed = runCatching { LocalDateTime.parse(hour.jsonPrimitive.content) }.getOrNull() ?: return@mapNotNull null
        parsed to seconds.jsonPrimitive.double
    }

/**
 * The characters a book's records hold per calendar date and device ([dayDeviceKey]): text for
 * an EPUB, OCR text for a manga.
 */
internal fun BookStatisticsInput.charactersByDate(): Map<String, Int> = when (contentType) {
    ContentType.Epub -> statistics.deduplicateReadingStatistics()
        .groupBy { dayDeviceKey(it.dateKey, it.deviceId) }.mapValues { (_, entries) -> entries.sumOf { it.charactersRead } }
    ContentType.Mokuro -> mangaTextStatistics.deduplicateMangaTextStatistics()
        .groupBy { dayDeviceKey(it.dateKey, it.deviceId) }.mapValues { (_, entries) -> entries.sumOf { it.charactersRead } }
}

/** What every listed book read on one reading day (see [readingDays]). */
fun readingDayTotals(
    inputs: List<BookStatisticsInput>,
    day: LocalDate,
    resetHour: Int,
    legacyZone: ZoneId = LEGACY_READING_ZONE,
): DailyReading {
    val key = day.toString()
    val days = inputs.mapNotNull { book ->
        readingDays(book.statistics, book.charactersByDate(), resetHour, legacyZone).firstOrNull { it.dateKey == key }
    }
    return DailyReading(key, days.sumOf { it.seconds }, days.sumOf { it.characters })
}
