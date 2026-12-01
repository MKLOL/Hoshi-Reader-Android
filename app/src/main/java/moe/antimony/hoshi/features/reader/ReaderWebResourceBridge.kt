package moe.antimony.hoshi.features.reader

import android.webkit.WebResourceResponse
import java.io.File
import java.net.URI
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.features.news.LegacyNewsIllustrations
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter

internal data class ReaderWebResource(
    val mediaType: String,
    val encoding: String?,
    val data: ByteArray,
    val bookResource: Boolean = false,
) {
    fun toWebResourceResponse(): WebResourceResponse =
        WebResourceResponse(mediaType, encoding, data.inputStream()).apply {
            if (bookResource) responseHeaders = mapOf(
                "Content-Security-Policy" to BOOK_CONTENT_POLICY,
                "X-Content-Type-Options" to "nosniff",
            )
        }
}

// Native setup installs the reader scripts. Only the packaged popup may be embedded by a chapter.
internal const val BOOK_CONTENT_POLICY = "default-src 'none'; script-src 'none'; " +
    "style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; media-src 'self'; " +
    "frame-src https://hoshi.local/popup/iframe.html; object-src 'none'; base-uri 'none'; form-action 'none'"

internal class ReaderWebResourceBridge(
    private val book: EpubBook,
    private val fontFileForRequest: (String) -> File?,
    private val illustrations: LegacyNewsIllustrations? = null,
) {
    constructor(
        book: EpubBook,
        fontManager: ReaderFontManager,
    ) : this(book, fontManager::fontFileForRequest)

    fun resourceForUrl(url: String): ReaderWebResource? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.host != "hoshi.local") return null
        val path = uri.path.orEmpty()
        return when {
            path.startsWith("/fonts/") -> fontResource(path.removePrefix("/fonts/"))
            path.startsWith("/epub/") -> epubResource(uri.rawPath.orEmpty().removePrefix("/epub/"))
            else -> illustrations?.load(path)?.asReaderResource()
        }
    }

    fun imageResourceForUrl(url: String): ReaderWebResource? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.host != "hoshi.local") return null
        illustrations?.cached(uri.path.orEmpty())?.let { return it.asReaderResource() }
        val path = uri.rawPath.orEmpty().removePrefix("/epub/")
        if (path.isBlank() || path == uri.rawPath.orEmpty()) return null
        val mediaType = book.mediaType(path).substringBefore(';').trim()
        if (!mediaType.startsWith("image/", ignoreCase = true)) return null
        val data = book.readResource(path) ?: return null
        return ReaderWebResource(
            mediaType = mediaType,
            encoding = null,
            data = data,
            bookResource = true,
        )
    }

    private fun fontResource(fileName: String): ReaderWebResource? {
        val fontFile = fontFileForRequest(fileName) ?: return null
        return ReaderWebResource(
            mediaType = fontFile.mediaType(),
            encoding = null,
            data = fontFile.readBytes(),
        )
    }

    private fun epubResource(path: String): ReaderWebResource? {
        val mediaType = book.mediaType(path)
        val rawData = book.readResource(path) ?: return null
        val normalizedMediaType = mediaType.substringBefore(';').trim()
        val data = if (normalizedMediaType.isReaderHtmlMediaType()) {
            val html = rawData.toString(Charsets.UTF_8)
            val localized = if (path == NewsArticleEpubWriter.ARTICLE_HREF) illustrations?.localizeChapter(html) else null
            readerHtmlWithEarlyViewport(localized ?: html).toByteArray(Charsets.UTF_8)
        } else {
            sanitizeReaderResource(mediaType, rawData)
        }
        val encoding = if (
            normalizedMediaType.equals("text/css", ignoreCase = true) ||
            normalizedMediaType.isReaderHtmlMediaType()
        ) {
            "UTF-8"
        } else {
            null
        }
        return ReaderWebResource(
            mediaType = mediaType,
            encoding = encoding,
            data = data,
            bookResource = true,
        )
    }
}

private fun String.isReaderHtmlMediaType(): Boolean =
    equals("application/xhtml+xml", ignoreCase = true) ||
        equals("text/html", ignoreCase = true) ||
        endsWith("+html", ignoreCase = true)

private fun LegacyNewsIllustrations.Image.asReaderResource() = ReaderWebResource(mediaType, null, bytes, bookResource = true)
