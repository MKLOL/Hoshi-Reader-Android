package moe.antimony.hoshi.mokuro

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.core.shared.HoshiCore

@Serializable
internal data class MangaTextSlider(val min: Int, val max: Int, val step: Int) {
    val sliderRange: ClosedFloatingPointRange<Float> get() = min.toFloat()..max.toFloat()
    val sliderSteps: Int get() = (max - min) / step - 1
}

@Serializable
internal data class MangaTextPreset(val id: String, val amount: Int, val threshold: Int)

@Serializable
internal data class MangaTextConfiguration(
    val amount: MangaTextSlider,
    val threshold: MangaTextSlider,
    val presets: List<MangaTextPreset>,
)

internal object MangaSmallTextRules {
    val configuration by lazy<MangaTextConfiguration> {
        Json.decodeFromJsonElement(HoshiCore.call("manga.text-config", JsonObject(emptyMap())))
    }
    val defaults by lazy { configuration.presets.single { it.id == "balanced" } }

    fun fontSizes(
        originals: List<Int>,
        enabled: Boolean,
        amount: Int = defaults.amount,
        threshold: Int = defaults.threshold,
    ): List<Int> {
        if (originals.isEmpty()) return emptyList()
        val payload = JsonObject(mapOf(
            "originals" to JsonArray(originals.map(::JsonPrimitive)),
            "enabled" to JsonPrimitive(enabled),
            "amount" to JsonPrimitive(amount),
            "threshold" to JsonPrimitive(threshold),
        ))
        return HoshiCore.call("manga.text-sizes", payload).jsonArray.map { it.jsonPrimitive.int }
    }
}
