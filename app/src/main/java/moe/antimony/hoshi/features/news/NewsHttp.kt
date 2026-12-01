package moe.antimony.hoshi.features.news

import moe.antimony.hoshi.network.readLimited
import moe.antimony.hoshi.network.HttpEndpoints
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class NewsPage(val url: String, val html: String)

/** Bounded public HTTPS downloads for feeds and illustrations. */
class NewsHttp(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val userAgent: String = DEFAULT_USER_AGENT,
) {
    suspend fun getText(url: String, maxBytes: Int = 4 * 1024 * 1024): String =
        String(getBytes(url, maxBytes), Charsets.UTF_8)

    suspend fun getBytes(url: String, maxBytes: Int): ByteArray = withContext(ioDispatcher) {
        getBytesBlocking(url, maxBytes)
    }

    internal fun getBytesBlocking(url: String, maxBytes: Int): ByteArray =
        HttpEndpoints.get(url, userAgent = userAgent).use { response ->
            val body = response.body ?: throw IOException("News response is empty")
            body.byteStream().use { it.readLimited(maxBytes) }
        }

    internal suspend fun page(url: String): NewsPage = withContext(ioDispatcher) {
        HttpEndpoints.get(url, userAgent = userAgent).use { response ->
            val body = response.body ?: throw IOException("News response is empty")
            val type = body.contentType()
            if (type != null && type.type != "text" && type.subtype != "xhtml+xml") {
                throw IOException("News URL did not return a document")
            }
            NewsPage(response.request.url.toString(), body.byteStream().use {
                it.readLimited(4 * 1024 * 1024).toString(type?.charset() ?: Charsets.UTF_8)
            })
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0 Mobile Safari/537.36 HoshiReader"
    }
}
