package moe.antimony.hoshi.epub

typealias ReadingStatistics = moe.sui.booksync.ReadingStatistics
typealias ImportedReadingCheckpoint = moe.sui.booksync.ImportedReadingCheckpoint
typealias ImportedReadingBaseline = moe.sui.booksync.ImportedReadingBaseline

/** A stable shared bucket: importing the same TTU day on a second device is not new reading. */
const val TTU_STATISTICS_DEVICE_ID: String = "hoshi:ttu"

internal fun ReadingStatistics.withImportedResidual(): ReadingStatistics =
    if (importedBaseline == null) this else StatisticsMerge.reading(listOf(this)).single()

/** Entries recorded before devices were tracked belong to [device], the device that wrote them. */
fun List<ReadingStatistics>.attributedTo(device: DeviceIdentity): List<ReadingStatistics> =
    map { if (it.deviceId == null) it.copy(deviceId = device.id, deviceName = device.name) else it }

/**
 * One entry per day with every device's time and characters added up: the device-less view
 * ッツ Reader statistics files expect. Speed fields are recomputed from the sums.
 */
fun List<ReadingStatistics>.collapsedByDay(): List<ReadingStatistics> =
    deduplicateReadingStatistics()
        .groupBy { it.dateKey }
        .map { (_, entries) ->
            val newest = entries.maxBy { it.lastStatisticModified }
            val readingTime = entries.sumOf { it.readingTime }
            val charactersRead = entries.sumOf { it.charactersRead }
            newest.copy(
                readingTime = readingTime,
                charactersRead = charactersRead,
                lastReadingSpeed = if (readingTime > 0.0) (charactersRead / readingTime * 3600.0).toInt() else 0,
                minReadingSpeed = entries.filter { it.minReadingSpeed > 0 }.minOfOrNull { it.minReadingSpeed } ?: 0,
                altMinReadingSpeed = entries.filter { it.altMinReadingSpeed > 0 }.minOfOrNull { it.altMinReadingSpeed } ?: 0,
                maxReadingSpeed = entries.maxOf { it.maxReadingSpeed },
                deviceId = null,
                deviceName = null,
                readingTimeByHour = entries.map { it.readingTimeByHour }.sumReadingHours(),
                timeZone = entries.map { it.timeZone }.distinct().singleOrNull(),
                readingTimeByZone = emptyMap(),
                importedBaseline = null,
                // TTU's shared imported baseline cannot own a device's page samples.
                mangaPageSeconds = emptyMap(),
            )
        }

/**
 * All-time totals of a book's per-day statistics. Every screen that shows a book's reading
 * time or amount read derives it from this one function, so the reader's Statistics sheet
 * and the Statistics screens can never disagree about the same `statistics.json`.
 */
data class ReadingTotals(
    val readingTime: Double,
    val charactersRead: Int,
) {
    /** Characters (or manga pages) per hour over the whole recorded time; 0 when nothing was read. */
    val readingSpeed: Int
        get() = if (readingTime > 0.0) (charactersRead.toDouble() / readingTime * 3600.0).toInt() else 0
}

fun List<ReadingStatistics>.readingTotals(): ReadingTotals {
    val deduplicated = deduplicateReadingStatistics()
    return ReadingTotals(
        readingTime = deduplicated.sumOf { it.readingTime },
        charactersRead = deduplicated.sumOf { it.charactersRead },
    )
}

/**
 * Collapses duplicate (day, device) entries, keeping the most recently modified one. Two
 * devices' entries for the same day are both kept: they are different reading.
 */
fun List<ReadingStatistics>.deduplicateReadingStatistics(): List<ReadingStatistics> =
    StatisticsMerge.reading(this)
