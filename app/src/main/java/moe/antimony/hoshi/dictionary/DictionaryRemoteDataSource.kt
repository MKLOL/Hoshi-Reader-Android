package moe.antimony.hoshi.dictionary

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.network.HttpEndpoints
import moe.antimony.hoshi.network.readLimited
import moe.sui.study.DictionaryArchiveCopy
import moe.sui.study.DictionaryReleases
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

internal interface DictionaryRemoteDataSource {
    fun downloadRecommended(source: RecommendedDictionary, url: String): InputStream = downloadArchive(url)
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

    override fun downloadRecommended(source: RecommendedDictionary, url: String): InputStream {
        if (source.repository.isEmpty() || source.asset.isEmpty()) return downloadArchive(url)
        val archive = File.createTempFile("hoshi-recommended-", ".zip")
        fun fetch(address: String, target: File) {
            downloadArchive(address).use { input ->
                DictionaryArchiveCopy.write(input, target, DictionaryArchiveCopy.RECOMMENDED_LIMIT, null)
            }
        }
        try {
            fetch(url, archive)
            val available = DictionaryReleases.ensureTerms(archive, source.repository, source.asset,
                { metadata -> downloadArchive(metadata.toString()) }, { asset, file -> fetch(asset.toString(), file) })
            if (!available) throw IOException("No published dictionary archive contains term entries")
            val input = archive.inputStream()
            // Linux keeps the descriptor readable after unlink, including across a cancelled import.
            archive.delete()
            return object : FilterInputStream(input) {
                override fun close() { try { super.close() } finally { archive.delete() } }
            }
        } catch (failure: Throwable) {
            archive.delete()
            throw failure
        }
    }

    override fun downloadArchive(url: String): InputStream {
        val response = HttpEndpoints.get(url)
        return response.body?.byteStream() ?: run {
            response.close()
            throw IOException("Empty dictionary archive")
        }
    }
}
