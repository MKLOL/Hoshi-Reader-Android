package moe.antimony.hoshi.features.reader

import moe.antimony.hoshi.epub.LEGACY_READING_ZONE
import java.time.LocalDate

/** The pre-travel fixtures model a book read on its historical Eastern clock. */
internal class HistoricalReaderTestClock(
    var date: LocalDate = LocalDate.of(2026, 5, 13),
    var millis: Long = date.atTime(12, 0).atZone(LEGACY_READING_ZONE).toInstant().toEpochMilli(),
) : ReaderStatisticsClock {
    override fun currentDate() = date
    override fun currentTimeMillis() = millis
    override fun zoneId() = LEGACY_READING_ZONE

    fun advanceSeconds(seconds: Long) { millis += seconds * 1_000L }
}
