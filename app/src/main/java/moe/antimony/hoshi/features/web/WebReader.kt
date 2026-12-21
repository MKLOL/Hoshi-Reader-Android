package moe.antimony.hoshi.features.web

import android.webkit.WebView
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter
import moe.antimony.hoshi.features.news.NewsArticleXhtml
import moe.antimony.hoshi.features.news.sha256Hex
import moe.antimony.hoshi.features.storage.StorageCleanupWork
import okhttp3.HttpUrl.Companion.toHttpUrl

// Serialize the existing-book check with the import, including across rotation.
private val webReaderImports = Mutex()

/** Called only after the user confirms saving a copy to Books. Regular book sync rules apply. */
internal suspend fun openWebReader(
    webView: WebView,
    container: HoshiAppContainer,
    url: String,
    title: String,
): String = withContext(Dispatchers.Main.immediate) {
    val context = webView.context.applicationContext
    val article = extractWebReaderArticle(webView, url, title)
    val bookshelf = container.bookshelfRepository(context)
    withContext(Dispatchers.IO) {
        webReaderImports.withLock {
            val root = File(container.bookRepository.booksDirectory, article.folder)
            if (Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) &&
                File(root, NewsArticleEpubWriter.ARTICLE_HREF).isFile
            ) {
                container.bookRepository.loadMetadata(root)?.id?.let { return@withLock it }
            }
            val stage = File(context.filesDir, "ImportTemp/${UUID.randomUUID()}")
            StorageCleanupWork.hold(stage).use {
                try {
                    NewsArticleEpubWriter.write(stage, article.input)
                    ensureActive()
                    // Once the book folder moves, finish its metadata even if the user leaves.
                    withContext(NonCancellable) { bookshelf.importExtractedEpubDirectory(stage, article.folder) }
                } finally {
                    stage.deleteRecursively()
                }
            }
        }
    }
}

/** Query the rendered document once. No native JS interface, page rewriting or second fetch. */
internal suspend fun extractWebReaderArticle(
    webView: WebView,
    url: String,
    title: String,
): WebReaderArticle = withContext(Dispatchers.Main.immediate) {
    val address = requireNotNull(safeWebUrl(url))
    val assets = webView.context.assets
    val script = withContext(Dispatchers.IO) {
        assets.open("hoshi-web/reader.js").bufferedReader().use { it.readText() }
    }
    check(safeWebUrl(webView.url.orEmpty()) == address)
    val result = withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine<String?> { continuation ->
            webView.evaluateJavascript(script) { value ->
                if (continuation.isActive) continuation.resume(value)
            }
        }
    }
    check(safeWebUrl(webView.url.orEmpty()) == address)
    withContext(Dispatchers.Default) {
        webReaderArticle(address, title, checkNotNull(result))
    }
}

internal data class WebReaderArticle(val folder: String, val input: NewsArticleEpubWriter.Input)

/** The web page can forge any result, so enforce bounds again and escape every line as text. */
internal fun webReaderArticle(url: String, title: String, result: String): WebReaderArticle {
    val host = requireNotNull(safeWebUrl(url)).toHttpUrl().host
    require(result.length <= 800_000 && result.startsWith('"') && result.endsWith('"'))
    val page = Json.decodeFromString<String>(result)
    require(page.length <= 132_096 && page.count { it == '\n' } in 1..4096)
    val text = page.substringAfter('\n').trim()
    require(text.any { it.isLetterOrDigit() })
    val headline = page.substringBefore('\n').ifBlank { title }.take(256)
        .dropLastWhile { it.isHighSurrogate() }
        .filterNot { it.isUnsafeWebCharacter() }.trim()
        .takeUnless { it.isBlank() || it.startsWith("https://", ignoreCase = true) } ?: host
    // Identical snapshots reopen their saved position. No URL path, query or fragment in the EPUB.
    val key = sha256Hex("$host\n$text")
    return WebReaderArticle(
        folder = "web-$key",
        input = NewsArticleEpubWriter.Input(
            title = headline,
            bodyXhtml = NewsArticleXhtml.paragraphsFromText(text),
            sourceName = host,
            sourceUrl = "urn:sha256:$key",
        ),
    )
}
