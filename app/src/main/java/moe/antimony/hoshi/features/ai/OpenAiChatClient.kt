package moe.antimony.hoshi.features.ai

import moe.antimony.hoshi.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL

/** Thrown when an OpenAI chat-completions request fails; [message] is safe to show the user. */
internal class MissingChatApiKey(message: String) : Exception(message)

class OpenAiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Minimal OpenAI Chat Completions client for the manga speech-bubble ChatGPT feature.
 *
 * Uses `HttpURLConnection` and `kotlinx.serialization`, matching the app's existing
 * networking style (see `GitHubReleaseUpdateRepository`). The request body is deliberately
 * just `model` + `messages` — no `temperature` / `max_tokens` — so it stays compatible across
 * model families (standard, reasoning, and whatever the user types into the model setting).
 *
 * The pure request/response helpers are `internal` so they can be unit-tested without a
 * network call; [complete] is the thin suspending wrapper that performs the HTTP request.
 */
object OpenAiChatClient {
    private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
    private val json = Json { ignoreUnknownKeys = true }

    /** Endpoint for a provider base URL; `/chat/completions` is appended. */
    private fun endpointFor(baseUrl: String): String =
        baseUrl.trim().trimEnd('/') + "/chat/completions"

    /**
     * Sends [prompt] followed by [bubbleText] to [model] and returns the assistant's reply.
     *
     * @throws OpenAiException on a missing key, an HTTP error (the OpenAI error message is
     *   surfaced when present), or an empty/unparseable response.
     */
    suspend fun complete(
        apiKey: String,
        model: String,
        prompt: String,
        bubbleText: String,
        baseUrl: String = DEFAULT_BASE_URL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): String = withContext(dispatcher) {
        if (apiKey.isBlank()) {
            throw MissingChatApiKey("Set your API key in Settings → Translation model.")
        }
        val requestBody = buildRequestBody(model, prompt, bubbleText)
        completeRequest(apiKey, requestBody, baseUrl)
    }

    /**
     * Sends [prompt] plus an image crop to [model] and returns the assistant's reply.
     *
     * The image is sent as a `data:` URL content part, matching OpenAI's Chat Completions
     * vision input shape. The caller owns cropping/compression so UI code can decide whether
     * to send the rendered WebView pixels or an original image crop.
     */
    suspend fun completeImage(
        apiKey: String,
        model: String,
        prompt: String,
        imageBase64: String,
        imageMimeType: String,
        baseUrl: String = DEFAULT_BASE_URL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): String = withContext(dispatcher) {
        if (apiKey.isBlank()) {
            throw MissingChatApiKey("Set your API key in Settings → Translation model.")
        }
        val requestBody = buildImageRequestBody(
            model = model,
            prompt = prompt,
            imageBase64 = imageBase64,
            imageMimeType = imageMimeType,
        )
        completeRequest(apiKey, requestBody, baseUrl)
    }

    private fun completeRequest(apiKey: String, requestBody: String, baseUrl: String): String {
        val connection = (URL(endpointFor(baseUrl)).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            // The reply arrives all at once, and a long one takes minutes to write.
            readTimeout = 300_000
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        val body = requestBody.toByteArray(Charsets.UTF_8)
        // A streamed body cannot be replayed, so a connection lost mid-request fails instead of
        // being sent (and paid for) a second time behind the caller's back.
        connection.setFixedLengthStreamingMode(body.size)
        return try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw OpenAiException(parseErrorMessage(code, raw))
            }
            parseResponse(raw)
        } catch (e: InterruptedTranslation) {
            throw e
        } catch (e: OpenAiException) {
            throw e
        } catch (e: Exception) {
            // Keep the cause: NetworkReachability.isNetworkFailure walks the chain for an
            // IOException to decide whether to serve the offline pre-translation.
            throw OpenAiException(e.message ?: "OpenAI request failed.", e)
        } finally {
            connection.disconnect()
        }
    }

    /** Builds the JSON request body. The bubble text is appended after the prompt. */
    internal fun buildRequestBody(model: String, prompt: String, bubbleText: String): String {
        val content = if (prompt.isBlank()) bubbleText else "${prompt.trim()}\n\n$bubbleText"
        return json.encodeToString(
            ChatRequest.serializer(),
            ChatRequest(
                model = model.trim().ifBlank { AiChatSettings.DEFAULT_MODEL },
                messages = listOf(ChatMessage(role = "user", content = JsonPrimitive(content))),
            ),
        )
    }

    /** Builds the JSON request body for a single image crop plus text prompt. */
    internal fun buildImageRequestBody(
        model: String,
        prompt: String,
        imageBase64: String,
        imageMimeType: String,
    ): String {
        val mimeType = imageMimeType.trim().ifBlank { "image/png" }
        val imageUrl = "data:$mimeType;base64,${imageBase64.trim()}"
        val contentParts = JsonArray(
            listOf(
                buildJsonObject {
                    put("type", "text")
                    put("text", prompt.trim().ifBlank { AiChatSettings.DEFAULT_IMAGE_PROMPT })
                },
                buildJsonObject {
                    put("type", "image_url")
                    put(
                        "image_url",
                        buildJsonObject {
                            put("url", imageUrl)
                        },
                    )
                },
            ),
        )
        return json.encodeToString(
            ChatRequest.serializer(),
            ChatRequest(
                model = model.trim().ifBlank { AiChatSettings.DEFAULT_MODEL },
                messages = listOf(ChatMessage(role = "user", content = contentParts)),
            ),
        )
    }

    /** Extracts the assistant reply text from a successful chat-completions response body. */
    internal fun parseResponse(raw: String): String {
        val response = runCatching {
            json.decodeFromString(ChatResponse.serializer(), raw)
        }.getOrNull() ?: throw OpenAiException("Could not read the OpenAI response.")
        val choice = response.choices.firstOrNull()
        val content = choice?.message?.content?.trim()
        if (!choice?.message?.refusal.isNullOrBlank() || choice?.finishReason == "content_filter") {
            throw InterruptedTranslation(R.string.ai_reply_declined)
        }
        // Compatible providers may use their own success reason. Reject known interruptions.
        when (choice?.finishReason) {
            "length" -> throw InterruptedTranslation(R.string.ai_reply_cut_short, content)
            "aborted", "insufficient_system_resource" -> throw InterruptedTranslation(R.string.ai_reply_interrupted)
        }
        if (content.isNullOrEmpty()) {
            throw OpenAiException("OpenAI returned an empty response.")
        }
        return content
    }

    /** Turns an error-status response body into a user-facing message. */
    internal fun parseErrorMessage(code: Int, raw: String): String {
        val apiMessage = runCatching {
            json.decodeFromString(ErrorEnvelope.serializer(), raw).error?.message
        }.getOrNull()
        return apiMessage?.takeIf { it.isNotBlank() }
            ?: "OpenAI request failed (HTTP $code)."
    }

    @Serializable
    private data class ChatRequest(
        val model: String,
        val messages: List<ChatMessage>,
    )

    @Serializable
    private data class ChatMessage(
        val role: String,
        val content: JsonElement,
    )

    @Serializable
    private data class ChatResponse(
        val choices: List<Choice> = emptyList(),
    )

    @Serializable
    private data class Choice(
        val message: ChoiceMessage? = null,
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    @Serializable
    private data class ChoiceMessage(
        val content: String? = null,
        val refusal: String? = null,
    )

    @Serializable
    private data class ErrorEnvelope(
        val error: ApiError? = null,
    )

    @Serializable
    private data class ApiError(
        val message: String? = null,
        val type: String? = null,
        @SerialName("code") val code: String? = null,
    )
}
