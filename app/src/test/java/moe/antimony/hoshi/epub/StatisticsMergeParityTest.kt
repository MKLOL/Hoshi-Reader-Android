package moe.antimony.hoshi.epub

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.mokuro.MangaTextStatistic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StatisticsMergeParityTest {
    @Test fun matchesTheLastShippedAndroidReadingAndMangaMerges() {
        val relative = "shared/sui-study-core/tests/fixtures/statistics_merge_android.json"
        val file = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { it.resolve(relative) }
            .first { it.isFile }
        val fixture = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals("0ae7fb34", fixture.getValue("baseline").jsonPrimitive.content)
        val cases = fixture.getValue("cases").jsonArray
        assertTrue(cases.size >= 20)
        for (case in cases) {
            val test = case.jsonObject
            val name = test.getValue("name").jsonPrimitive.content
            val legacy = test.getValue("legacy").jsonPrimitive.boolean
            val rows = test.getValue("rows")
            val expected = test.getValue("expected")
            when (test.getValue("kind").jsonPrimitive.content) {
                "reading" -> {
                    val serializer = ListSerializer(ReadingStatistics.serializer())
                    val input = Json.decodeFromJsonElement(serializer, rows)
                    val actual = if (legacy) StatisticsMerge.reading(input, legacyOrder = true)
                        else input.deduplicateReadingStatistics()
                    assertEquals(name, Json.decodeFromJsonElement(serializer, expected), actual)
                }
                "manga-text" -> {
                    val serializer = ListSerializer(MangaTextStatistic.serializer())
                    val input = Json.decodeFromJsonElement(serializer, rows)
                    val actual = StatisticsMerge.mangaText(input, legacyOrder = legacy)
                    assertEquals(name, Json.decodeFromJsonElement(serializer, expected), actual)
                }
                else -> error("Unknown fixture: $name")
            }
        }
    }

    @Test fun inMemoryExceptionalDurationsAndSignedZeroPreserveAndroidComparisons() {
        val row = ReadingStatistics("Fixture", "2026-11-01", readingTime = Double.POSITIVE_INFINITY)
        val moreEvidence = row.copy(readingTimeByHour = mapOf("2026-11-01T10:00" to 35.0))
        assertEquals(listOf(moreEvidence), listOf(row, moreEvidence).deduplicateReadingStatistics())

        val negativeZero = row.copy(readingTime = -0.0)
        val positiveZero = negativeZero.copy(readingTime = 0.0, readingTimeByHour = moreEvidence.readingTimeByHour)
        assertEquals(listOf(negativeZero), listOf(negativeZero, positiveZero).deduplicateReadingStatistics())
    }

    @Test fun importedResidualArithmeticAndNegativeHistogramMatchKotlinIntRules() {
        val baseline = ImportedReadingBaseline(
            charactersRead = Int.MAX_VALUE,
            readingTime = 100.0,
            sourceModified = 10,
            includedDevices = mapOf(
                "first" to ImportedReadingCheckpoint(Int.MIN_VALUE, 10.0, 12),
                "second" to ImportedReadingCheckpoint(Int.MIN_VALUE, 90.0, 13),
            ),
        )
        val row = ReadingStatistics("Fixture", "2026-11-01", importedBaseline = baseline, mangaPageSeconds = mapOf(1 to -2, 2 to -8))
        val remote = row.copy(mangaPageSeconds = mapOf(2 to -4, 3 to -1))
        val actual = listOf(row, remote).deduplicateReadingStatistics().single()
        assertEquals(Int.MAX_VALUE, actual.charactersRead)
        assertEquals(0.0, actual.readingTime, 0.0)
        assertEquals(mapOf(1 to 0, 2 to -4, 3 to 0), actual.mangaPageSeconds)
    }
}
