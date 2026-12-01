package moe.antimony.hoshi.dictionary

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.network.HttpEndpoints
import moe.antimony.hoshi.network.readLimited
import java.io.IOException
import java.io.InputStream

internal interface DictionaryRemoteDataSource {
    fun fetchIndex(url: String): DictionaryIndex
    fun downloadArchive(url: String): InputStream
}

internal class UrlDictionaryRemoteDataSource(
    private val json: Json = Json { ignoreUnknownKeys = true },
) : DictionaryRemoteDataSource {
    override fun fetchIndex(url: String): DictionaryIndex =
        HttpEndpoints.get(url).use { response ->
            val input = response.body?.byteStream() ?: throw IOException("Empty dictionary index")
            json.decodeFromString<DictionaryIndex>(input.readLimited(4 * 1024 * 1024).decodeToString())
        }

    override fun downloadArchive(url: String): InputStream {
        val response = HttpEndpoints.get(url)
        return response.body?.byteStream() ?: run {
            response.close()
            throw IOException("Empty dictionary archive")
        }
    }
}
