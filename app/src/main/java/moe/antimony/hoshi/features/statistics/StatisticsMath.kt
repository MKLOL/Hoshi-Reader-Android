package moe.antimony.hoshi.features.statistics

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import moe.antimony.hoshi.core.shared.HoshiCore
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.ReadingTotals
import moe.antimony.hoshi.features.reader.BookReadingSummary
import moe.antimony.hoshi.features.reader.DailyReading
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** Streak of consecutive days on which at least [minimumSeconds] were read. */
data class ReadingStreak(
    /** Consecutive qualifying days ending today, or ending yesterday while today is still open. */
    val currentDays: Int,
    val longestDays: Int,
    /** Days that ever met the goal. */
    val qualifyingDays: Int,
    val todaySeconds: Double,
    val minimumSeconds: Double,
) {
    val todayQualifies: Boolean get() = todaySeconds >= minimumSeconds
}

internal fun Long.nextStamp() = if (this == Long.MAX_VALUE) this else this + 1

internal fun editGoal(history: String, day: LocalDate, old: Int, new: Int, stamp: Long): String =
    HoshiCore.call("streak.edit-goal", buildJsonObject {
        put("history", history)
        put("day", day.toString())
        put("old", old)
        put("new", new)
        put("stamp", stamp)
    }).jsonPrimitive.content

private fun streakRun(
    days: Sequence<DailyReading>,
    goal: Double,
    through: LocalDate,
    today: LocalDate? = null,
    state: JsonObject? = null,
    history: String = "",
): JsonObject = HoshiCore.call("streak.run", buildJsonObject {
    put("history", history)
    if (state != null) put("state", state)
    put("goal", goal.takeIf(Double::isFinite) ?: 0.0)
    put("through", through.toString())
    if (today != null) put("today", today.toString())
    put("days", JsonArray(days.map { day ->
        val seconds = day.streakSeconds.coerceIn(0.0, Double.MAX_VALUE).takeUnless(Double::isNaN) ?: 0.0
        JsonArray(listOf(JsonPrimitive(day.dateKey), JsonPrimitive(seconds)))
    }.toList()))
}).jsonObject

private fun JsonObject.streakProgress(): ReadingStreak = ReadingStreak(
    currentDays = getValue("current").jsonPrimitive.int,
    longestDays = getValue("longest").jsonPrimitive.int,
    qualifyingDays = getValue("count").jsonPrimitive.int,
    todaySeconds = getValue("todaySeconds").jsonPrimitive.double,
    minimumSeconds = getValue("todayGoal").jsonPrimitive.double,
)

fun computeReadingStreak(daily: List<DailyReading>, minimumSeconds: Double, today: LocalDate, history: String = ""): ReadingStreak =
    streakRun(daily.asSequence(), minimumSeconds, today, today, history = history).streakProgress()

/** Keep the completed run and the all-time record while only the last three days change. */
internal class ReadingStreakCache {
    companion object {
        val shared = ReadingStreakCache()
    }

    private var revision: Any? = null
    private var goalHistory = ""
    private var goalSeconds = 0.0
    private var through: LocalDate? = null
    private var historical: JsonObject? = null

    @Synchronized
    fun compute(
        older: List<DailyReading>,
        recent: List<DailyReading>,
        historyRevision: Any,
        minimumSeconds: Double,
        today: LocalDate,
        history: String = "",
    ): ReadingStreak {
        val endOfHistory = today.minusDays(3)
        val previousEnd = through
        if (revision !== historyRevision || goalHistory != history || goalSeconds != minimumSeconds || previousEnd == null || endOfHistory < previousEnd) {
            historical = streakRun(older.asSequence(), minimumSeconds, endOfHistory, history = history).getValue("state").jsonObject
        } else if (endOfHistory > previousEnd) {
            // Older days are newest first. At rollover only the newly finished days enter the prefix.
            val previousKey = previousEnd.toString()
            val matured = older.asSequence().takeWhile { it.dateKey > previousKey }
            historical = streakRun(matured, minimumSeconds, endOfHistory, state = historical, history = history).getValue("state").jsonObject
        }
        revision = historyRevision
        goalHistory = history
        goalSeconds = minimumSeconds
        through = endOfHistory
        val endKey = endOfHistory.toString()
        val live = recent.asSequence().filter { it.dateKey > endKey }
        return streakRun(live, minimumSeconds, today, today, historical, history).streakProgress()
    }
}

/** Seconds read per weekday, indexed Monday (0) to Sunday (6). */
fun weekdayDistribution(daily: List<DailyReading>): List<Double> {
    val totals = DoubleArray(7)
    daily.forEach { day ->
        val date = runCatching { LocalDate.parse(day.dateKey) }.getOrNull() ?: return@forEach
        totals[date.dayOfWeek.value - 1] += day.seconds
    }
    return totals.toList()
}

fun weekdayLabels(locale: Locale = Locale.getDefault()): List<String> =
    DayOfWeek.entries.map { it.getDisplayName(TextStyle.SHORT, locale) }

data class HeatmapCell(val date: LocalDate, val seconds: Double, val level: Int)

/** Seven cells, Monday to Sunday; null where the day is before the window or after today. */
data class HeatmapWeek(val cells: List<HeatmapCell?>)

data class ReadingHeatmap(
    val weeks: List<HeatmapWeek>,
    /** Week index to month label, for the first week of each month in the window. */
    val monthLabels: List<Pair<Int, String>>,
    val maxSeconds: Double,
)

const val HEATMAP_LEVELS = 4

/** Weeks between two month labels on the heatmap, so short-name labels never collide. */
const val HEATMAP_MIN_LABEL_GAP_WEEKS = 3

/** 0 for nothing read, otherwise 1..4 by quarter of the busiest day in the window. */
fun heatmapLevel(seconds: Double, maxSeconds: Double): Int {
    if (seconds <= 0.0 || maxSeconds <= 0.0) return 0
    val fraction = seconds / maxSeconds
    return when {
        fraction <= 0.25 -> 1
        fraction <= 0.5 -> 2
        fraction <= 0.75 -> 3
        else -> 4
    }
}

/** GitHub-style contribution grid for the last [weeks] weeks ending in the week of [today]. */
fun buildReadingHeatmap(
    daily: List<DailyReading>,
    today: LocalDate,
    weeks: Int = 16,
    locale: Locale = Locale.getDefault(),
): ReadingHeatmap {
    val secondsByDate = daily.mapNotNull { day ->
        runCatching { LocalDate.parse(day.dateKey) }.getOrNull()?.let { it to day.seconds }
    }.toMap()
    val weekStart = today.minusDays(((today.dayOfWeek.value - DayOfWeek.MONDAY.value + 7) % 7).toLong())
    val firstWeekStart = weekStart.minusWeeks((weeks - 1).toLong())
    val maxSeconds = secondsByDate.filterKeys { !it.isBefore(firstWeekStart) && !it.isAfter(today) }
        .values.maxOrNull() ?: 0.0
    val labels = mutableListOf<Pair<Int, String>>()
    var lastMonth: Int? = null
    val grid = (0 until weeks).map { weekIndex ->
        val start = firstWeekStart.plusWeeks(weekIndex.toLong())
        if (start.monthValue != lastMonth) {
            val label = weekIndex to start.month.getDisplayName(TextStyle.SHORT, locale)
            val previous = labels.lastOrNull()
            if (previous == null || weekIndex - previous.first >= HEATMAP_MIN_LABEL_GAP_WEEKS) {
                labels += label
            } else {
                // Two month starts within the gap can only be the window's partial leading month
                // followed by the month that owns the next columns: the latter gets the label.
                labels[labels.lastIndex] = label
            }
            lastMonth = start.monthValue
        }
        HeatmapWeek(
            (0 until 7).map { dayOffset ->
                val date = start.plusDays(dayOffset.toLong())
                if (date.isAfter(today)) {
                    null
                } else {
                    val seconds = secondsByDate[date] ?: 0.0
                    HeatmapCell(date, seconds, heatmapLevel(seconds, maxSeconds))
                }
            },
        )
    }
    return ReadingHeatmap(weeks = grid, monthLabels = labels, maxSeconds = maxSeconds)
}

/** Derived pace figures for one book. */
data class BookPace(
    /** Forward turns per hour for a manga, characters per hour for an EPUB. */
    val unitsPerHour: Int,
    /** Seconds per forward turn for a manga, seconds per 100 characters for an EPUB; null when nothing was read. */
    val secondsPerUnit: Double?,
    val averageSecondsPerDay: Double,
    val bestDay: DailyReading?,
)

fun bookPace(summary: BookReadingSummary): BookPace {
    val units = when (summary.contentType) {
        ContentType.Mokuro -> summary.pagesRead ?: 0
        ContentType.Epub -> summary.charactersRead
    }
    // Library totals include rereads. Only the open volume has a page position for its finish estimate.
    val unitsPerHour = ReadingTotals(readingTime = summary.totalSeconds, charactersRead = units).readingSpeed
    val secondsPerUnit = when (summary.contentType) {
        ContentType.Mokuro -> summary.pagesRead?.takeIf { it > 0 }?.let { summary.totalSeconds / it }
        ContentType.Epub -> summary.charactersRead.takeIf { it > 0 }?.let { summary.totalSeconds / (it / 100.0) }
    }
    val daysRead = summary.daysRead
    return BookPace(
        unitsPerHour = unitsPerHour,
        secondsPerUnit = secondsPerUnit,
        averageSecondsPerDay = if (daysRead > 0) summary.totalSeconds / daysRead else 0.0,
        bestDay = summary.days.maxByOrNull { it.seconds }?.takeIf { it.seconds > 0.0 },
    )
}
