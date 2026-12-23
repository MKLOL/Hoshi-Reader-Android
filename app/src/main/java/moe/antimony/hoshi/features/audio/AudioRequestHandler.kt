package moe.antimony.hoshi.features.audio

import moe.antimony.hoshi.network.readLimited
import moe.antimony.hoshi.network.HttpEndpoints
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AudioRequestHandler(
    private val localAudioRepository: LocalAudioRepository,
    private val settings: () -> AudioSettings,
    private val fetchRemoteAudioList: (String) -> ByteArray = ::fetchRemoteAudioList,
    private val findLocalAudio: (term: String, reading: String) -> LocalAudioEntry? = localAudioRepository::findAudio,
) {
    fun handleAudioRequest(url: String): WebResourceResponse? {
        val body = handleAudioRequestBody(url) ?: return null
        return jsonResponse(body)
    }

    internal fun handleAudioRequestBody(url: String): ByteArray? {
        val uri = audioRequestUri(url) ?: return null
        val target = queryParameters(uri.rawQuery.orEmpty())?.get("url")
            ?: return emptyAudioResponse()
        return audioList(target)
    }

    /** The recording a card would play: the first one the enabled sources offer, in their order. */
    fun findWordAudio(term: String, reading: String): String? =
        settings().audioSources.filter { it.isEnabled }.firstNotNullOfOrNull { source ->
            val template = if (source == AudioSettings.LocalAudioSource) AudioSettings.InternalLocalAudioUrl else source.url
            val target = template.replace("{term}", term.urlComponent()).replace("{reading}", reading.urlComponent())
            runCatching {
                val list = Json.parseToJsonElement(audioList(target).decodeToString()).jsonObject
                val first = list.getValue("audioSources").jsonArray.firstOrNull()?.jsonObject
                first?.getValue("url")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

    private fun audioList(target: String): ByteArray {
        val current = settings()
        return when {
            target.substringBefore('?') == AudioSettings.InternalLocalAudioUrl.substringBefore('?') && current.enableLocalAudio ->
                localAudioResponse(target)
            current.allowsAudioList(target) -> runCatching { fetchRemoteAudioList(target) }.getOrElse { emptyAudioResponse() }
            else -> emptyAudioResponse()
        }
    }

    private fun localAudioResponse(targetUrl: String): ByteArray {
        val uri = runCatching { URI(targetUrl) }.getOrNull() ?: return emptyAudioResponse()
        val query = queryParameters(uri.rawQuery.orEmpty()) ?: return emptyAudioResponse()
        val term = query["term"].orEmpty()
        val reading = query["reading"].orEmpty()
        val entry = findLocalAudio(term, reading) ?: return emptyAudioResponse()
        val audioUrl = LocalAudioResolver.audioUrl(entry.source, entry.file)
        return """{"type":"audioSourceList","audioSources":[{"name":${entry.source.jsonString()},"url":${audioUrl.jsonString()}}]}""".toByteArray()
    }

    private fun jsonResponse(body: ByteArray): WebResourceResponse =
        WebResourceResponse(
            "application/json",
            "UTF-8",
            ByteArrayInputStream(body),
        ).apply {
            responseHeaders = mapOf("Access-Control-Allow-Origin" to "https://hoshi.local")
        }

    private fun emptyAudioResponse(): ByteArray =
        """{"type":"audioSourceList","audioSources":[]}""".toByteArray()

    private fun audioRequestUri(url: String): URI? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val isIosAudioScheme = uri.scheme == "audio"
        val isAndroidAudioEndpoint = uri.scheme == "https" &&
            uri.host == "hoshi.local" &&
            uri.path == "/audio"
        if (!isIosAudioScheme && !isAndroidAudioEndpoint) return null
        return uri
    }

    private fun queryParameters(rawQuery: String): Map<String, String>? = runCatching {
        rawQuery
            .split('&')
            .filter { it.contains('=') }
            .associate { part ->
                val name = part.substringBefore('=')
                val value = java.net.URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8.name())
                name to value
            }
    }.getOrNull()
}

private fun String.urlComponent(): String = URLEncoder.encode(this, Charsets.UTF_8.name()).replace("+", "%20")

private fun fetchRemoteAudioList(targetUrl: String): ByteArray =
    HttpEndpoints.get(targetUrl, configuredService = true).use { response ->
        response.body?.byteStream()?.use { it.readLimited(256 * 1024) } ?: byteArrayOf()
    }

private fun String.jsonString(): String =
    buildString {
        append('"')
        for (char in this@jsonString) {
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) {
                    append("\\u")
                    append(char.code.toString(16).padStart(4, '0'))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }
