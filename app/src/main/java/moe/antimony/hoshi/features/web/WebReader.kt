package moe.antimony.hoshi.features.web

import android.webkit.WebView
import androidx.annotation.StringRes
import java.io.File
import java.time.Instant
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
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.recordedOpen
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter
import moe.antimony.hoshi.features.news.NewsArticleXhtml
import moe.antimony.hoshi.features.news.sha256Hex
import moe.antimony.hoshi.features.storage.StorageCleanupWork
import moe.antimony.hoshi.storage.BookCollectionAccess
import okhttp3.HttpUrl.Companion.toHttpUrl

// reader.js stops at these. The article becomes one chapter, held in memory several times over
// while it is written and then laid out as one document by the reader, so there has to be an end.
private const val MAX_ARTICLE_CHARACTERS = 400_000
private const val MAX_ARTICLE_PARAGRAPHS = 20_000
private const val TOO_LONG = "too-long"

/** Why a page cannot become a book, in words the user can act on. */
internal class WebArticleException(@param:StringRes val reason: Int) : IllegalArgumentException()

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
    saveWebArticle(article, container.bookRepository, File(context.filesDir, "ImportTemp"), bookshelf::importExtractedEpubDirectory)
}

/** Saves [article], or finds the copy this library already has, and returns the reader's book id. */
internal suspend fun saveWebArticle(
    article: WebReaderArticle,
    books: BookRepository,
    staging: File,
    import: suspend (directory: File, folder: String) -> String,
): String = BookCollectionAccess.use(Dispatchers.IO) {
    webReaderImports.withLock {
        books.savedCopy(article)?.let { copy ->
            // The user wants this book now, whatever another device deleted before.
            books.saveMetadata(copy.root, copy.metadata.copy(
                importedAt = Instant.now().toString(), lastOpenedAt = copy.metadata.recordedOpen(),
            ))
            return@withLock copy.metadata.id
        }
        val stage = File(staging, UUID.randomUUID().toString())
        StorageCleanupWork.hold(stage).use {
            try {
                NewsArticleEpubWriter.write(stage, article.input)
                ensureActive()
                // Once the book folder moves, finish its metadata even if the user leaves.
                withContext(NonCancellable) { import(stage, article.folder) }
            } finally {
                stage.deleteRecursively()
            }
        }
    }
}

/**
 * Sync installs a book under a folder name of its own, so the folder does not identify an article
 * that arrived from another device. Its package does: every release since 1.2.1 records the
 * article's hash as the source, and the package travels with the book unchanged. A second copy
 * would share the first one's sync identity, and deleting either could delete both everywhere.
 */
private suspend fun BookRepository.savedCopy(article: WebReaderArticle): BookEntry? {
    val source = "<dc:source>${article.input.sourceUrl}</dc:source>"
    // Most recently used first, for a library that already has two.
    return loadBookEntries().firstOrNull { entry ->
        val document = File(entry.root, "OEBPS/content.opf")
        File(entry.root, NewsArticleEpubWriter.ARTICLE_HREF).isFile && document.length() in 1..65_536 && source in document.readText()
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
    val result = withTimeoutOrNull(15_000) {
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
    if (result == "null") throw WebArticleException(R.string.web_reader_no_text)
    // JSON can take six characters to write one.
    if (result.length > 6 * (MAX_ARTICLE_CHARACTERS + MAX_ARTICLE_PARAGRAPHS)) throw WebArticleException(R.string.web_reader_too_long)
    require(result.startsWith('"') && result.endsWith('"'))
    val page = Json.decodeFromString<String>(result)
    if (page == TOO_LONG || page.length > MAX_ARTICLE_CHARACTERS + MAX_ARTICLE_PARAGRAPHS ||
        page.count { it == '\n' } > MAX_ARTICLE_PARAGRAPHS
    ) throw WebArticleException(R.string.web_reader_too_long)
    require('\n' in page)
    val text = page.substringAfter('\n').trim()
    if (text.none { it.isLetterOrDigit() }) throw WebArticleException(R.string.web_reader_no_text)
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
