package moe.antimony.hoshi.features.news

import java.io.File
import java.io.IOException
import moe.antimony.hoshi.network.HttpEndpoints
import moe.antimony.hoshi.network.readLimited

internal const val MAX_ARTICLE_IMAGES = 8
internal const val MAX_ARTICLE_IMAGE_BYTES = 2 * 1024 * 1024
internal const val MAX_ARTICLE_IMAGES_BYTES = 6 * 1024 * 1024

/** Pre-embedding Hoshi news books have absolute image URLs. Serve those as local, cached raster
 * resources without changing the original EPUB, its identity or its sentence/bookmark positions. */
internal class LegacyNewsIllustrations(
    cacheDir: File,
    articleUrl: String,
    private val download: (String, Int) -> ByteArray = NewsHttp()::getBytesBlocking,
) {
    private val directory = File(cacheDir, "news-illustrations/" + sha256Hex(articleUrl))
    @Volatile private var sources = emptyMap<String, String>()

    fun localizeChapter(xhtml: String): String {
        val urls = mutableMapOf<String, String>()
        val localized = NewsArticleXhtml.localizeIllustrations(xhtml) { source ->
            if (!source.startsWith("https://", ignoreCase = true) || !HttpEndpoints.publicHttps(source)) return@localizeIllustrations null
            val path = "/news-illustrations/" + sha256Hex(source)
            if (path !in urls && urls.size >= MAX_ARTICLE_IMAGES) return@localizeIllustrations null
            urls[path] = source
            path
        }
        sources = urls
        return localized
    }

    data class Image(val bytes: ByteArray, val mediaType: String)

    fun cached(path: String): Image? {
        if (path !in sources) return null
        val file = File(directory, path.substringAfterLast('/'))
        return try {
            if (!file.isFile) null else file.inputStream().use { it.readLimited(MAX_ARTICLE_IMAGE_BYTES) }.asImage()
        } catch (_: IOException) {
            null
        }
    }

    /** Called only by the WebView resource thread. Failed downloads retry on the next open. */
    @Synchronized fun load(path: String): Image? {
        val source = sources[path] ?: return null
        cached(path)?.let { return it }
        val used = directory.listFiles()?.sumOf { it.length() } ?: 0L
        val allowance = minOf(MAX_ARTICLE_IMAGE_BYTES.toLong(), MAX_ARTICLE_IMAGES_BYTES - used)
        if (allowance <= 0) return null
        val image = try {
            download(source, allowance.toInt()).asImage()
        } catch (_: IOException) {
            null
        } ?: return null
        try {
            directory.mkdirs()
            val tmp = File.createTempFile("image-", ".tmp", directory)
            try {
                tmp.writeBytes(image.bytes)
                tmp.renameTo(File(directory, path.substringAfterLast('/')))
            } finally {
                tmp.delete()
            }
        } catch (_: IOException) {
            // Even when the cache is full the current open can display the downloaded image.
        }
        return image
    }

    private fun ByteArray.asImage(): Image? = NewsArticleEpubWriter.imageMediaType(this)?.let { Image(this, it) }
}
