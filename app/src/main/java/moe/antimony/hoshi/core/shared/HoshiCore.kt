package moe.antimony.hoshi.core.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import uniffi.hoshiepub.callHoshiCore

internal object HoshiCore {
    fun call(operation: String, payload: JsonObject): JsonElement {
        val request = JsonObject(mapOf("operation" to JsonPrimitive(operation), "payload" to payload))
        val response = Json.parseToJsonElement(callHoshiCore(request.toString())).jsonObject
        return response["value"] ?: throw IllegalStateException(
            (response["error"] as? JsonPrimitive)?.content ?: "Invalid shared core response",
        )
    }
}
