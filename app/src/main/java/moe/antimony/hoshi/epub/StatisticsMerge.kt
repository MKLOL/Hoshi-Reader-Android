package moe.antimony.hoshi.epub

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import moe.antimony.hoshi.core.shared.HoshiCore
import moe.antimony.hoshi.mokuro.MangaTextStatistic

internal object StatisticsMerge {
    private val json = Json
    private val exceptionalNumbers = Json { allowSpecialFloatingPointValues = true }
    private val readingRows = ListSerializer(ReadingStatistics.serializer())
    private val textRows = ListSerializer(MangaTextStatistic.serializer())
    private val patches = ListSerializer(Patch.serializer())

    fun reading(rows: List<ReadingStatistics>, legacyOrder: Boolean = false): List<ReadingStatistics> {
        // Opening statistics and persisting a page turn routinely pass already distinct rows.
        // Those rows need neither normalization nor a bridge call.
        if (rows.none { it.importedBaseline != null } &&
            rows.areDistinct { dayDeviceKey(it.dateKey, it.deviceId) }
        ) return rows

        val result = merge("reading", rows, readingRows, legacyOrder).jsonPrimitive.content
        return exceptionalNumbers.decodeFromString(patches, result).map { patch ->
            val original = rows[patch.index]
            val residual = patch.residual
            original.copy(
                readingTime = residual?.readingTime ?: original.readingTime,
                charactersRead = residual?.charactersRead ?: original.charactersRead,
                lastReadingSpeed = residual?.lastReadingSpeed ?: original.lastReadingSpeed,
                readingTimeByHour = residual?.readingTimeByHour ?: original.readingTimeByHour,
                timeZone = if (residual != null) residual.timeZone else original.timeZone,
                readingTimeByZone = if (residual != null) emptyMap() else original.readingTimeByZone,
                importedBaseline = patch.importedBaseline ?: original.importedBaseline,
                lastStatisticModified = patch.lastStatisticModified ?: original.lastStatisticModified,
                mangaPageSeconds = patch.mangaPageSeconds ?: original.mangaPageSeconds,
            )
        }
    }

    fun mangaText(rows: List<MangaTextStatistic>, legacyOrder: Boolean = false): List<MangaTextStatistic> {
        if (rows.areDistinct { dayDeviceKey(it.dateKey, it.deviceId) }) return rows
        return merge("manga-text", rows, textRows, legacyOrder).jsonArray.map {
            rows[it.jsonPrimitive.int]
        }
    }

    private fun <T> merge(
        kind: String,
        rows: List<T>,
        serializer: KSerializer<List<T>>,
        legacyOrder: Boolean,
    ): JsonElement = HoshiCore.call("statistics-merge.$kind", buildJsonObject {
        // Preserve Kotlin's source map order. It affects floating-point residual math and
        // is part of the legacy record string used when two revisions share a timestamp.
        put("rows", try {
            json.encodeToString(serializer, rows)
        } catch (_: SerializationException) {
            exceptionalNumbers.encodeToJsonElement(serializer, rows).quoteNonfiniteNumbers().toString()
        })
        if (legacyOrder) put("recordText", JsonArray(rows.map { JsonPrimitive(it.toString()) }))
    })

    private inline fun <T> List<T>.areDistinct(key: (T) -> String): Boolean {
        if (size < 2) return true
        val seen = HashSet<String>(size)
        return all { seen.add(key(it)) }
    }

    private fun JsonElement.quoteNonfiniteNumbers(): JsonElement = when (this) {
        is JsonArray -> JsonArray(map { it.quoteNonfiniteNumbers() })
        is JsonObject -> JsonObject(mapValues { it.value.quoteNonfiniteNumbers() })
        is JsonPrimitive -> if (!isString && content in setOf("NaN", "Infinity", "-Infinity")) {
            JsonPrimitive(content)
        } else this
    }

    @Serializable private data class Patch(
        val index: Int,
        val residual: Residual? = null,
        val importedBaseline: ImportedReadingBaseline? = null,
        val lastStatisticModified: Long? = null,
        val mangaPageSeconds: Map<Int, Int>? = null,
    )

    @Serializable private data class Residual(
        val readingTime: Double,
        val charactersRead: Int,
        val lastReadingSpeed: Int,
        val readingTimeByHour: Map<String, Double>,
        val timeZone: String?,
    )
}
