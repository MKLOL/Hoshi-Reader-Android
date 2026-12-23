package moe.antimony.hoshi.core.shared

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import uniffi.hoshiepub.callHoshiCore

internal object HoshiCore {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private class Reply<T>(val value: T? = null, val error: String? = null)

    fun call(operation: String, payload: JsonObject): JsonElement {
        val response = Json.parseToJsonElement(send(operation, payload)).jsonObject
        return response["value"] ?: throw IllegalStateException(
            (response["error"] as? JsonPrimitive)?.content ?: "Invalid shared core response",
        )
    }

    /** Decodes straight into [type], for replies too large to hold a second time as JSON elements. */
    fun <T> call(operation: String, payload: JsonElement, type: KSerializer<T>): T {
        val reply = try {
            json.decodeFromString(Reply.serializer(type), send(operation, payload))
        } catch (error: SerializationException) {
            throw IllegalStateException("Invalid shared core response", error)
        }
        return reply.value ?: throw IllegalStateException(reply.error ?: "Invalid shared core response")
    }

    private fun send(operation: String, payload: JsonElement) =
        callHoshiCore(JsonObject(mapOf("operation" to JsonPrimitive(operation), "payload" to payload)).toString())
}
