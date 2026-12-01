package moe.antimony.hoshi.features.news

import android.webkit.WebResourceResponse
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NewsPageIsolationTest {
    @Test fun sharedArticlesUseTheFinalUrlAndHonorHttpThenMetaThenDefaultEncoding() = runBlocking {
        val finalUrl = "https://daily.example.org/article#story"
        val text = "地元の小さな図書館では、こどもたちが毎週日本語の本を読んでいます。新しい作品も自由に借りられます。"
        for ((encoding, httpCharset, meta) in listOf(
            Triple("Shift_JIS", null, """<meta charset="Shift_JIS">"""),
            Triple("Shift_JIS", "Shift_JIS", """<meta charset="UTF-8">"""),
            Triple("UTF-8", null, ""),
        )) {
            val extractor = WebViewNewsExtractor(
                context = InstrumentationRegistry.getInstrumentation().targetContext,
                pageTimeoutMillis = 3_000,
                pollIntervalMillis = 25,
                downloadPage = {
                    val html = "<html><head>$meta</head><body><article><p>$text</p></article></body></html>"
                    NewsPage(finalUrl, html.toByteArray(charset(encoding)), httpCharset)
                },
                downloadResource = { WebResourceResponse("text/plain", "UTF-8", null) },
            )
            val article = extractor.extractArticle(NewsSourceCatalog.sharedLink, "https://daily.example.org/latest")
            assertEquals(finalUrl, article.url)
            assertTrue("HTTP=$httpCharset meta=$meta", article.xhtml.contains(text))
        }
    }

    @Test fun sharedArticleExecutesReadOnlyPageAssetsThroughThePublicTransport() = runBlocking {
        val url = "https://daily.example.org/news/article"
        val text = "図書館に新しい読書室ができました。地域の人たちはいつでも利用できます。日本語の本をたくさん読めます。"
        val requests = AtomicInteger()
        val extractor = WebViewNewsExtractor(
            context = InstrumentationRegistry.getInstrumentation().targetContext,
            pageTimeoutMillis = 3_000,
            pollIntervalMillis = 25,
            downloadPage = {
                NewsPage(url, """<html><head><title>Library</title></head>
                    <body><article><p></p></article><script src="/fill.js"></script></body></html>""".toByteArray(), "UTF-8")
            },
            downloadResource = { request ->
                if (request == "https://daily.example.org/fill.js") {
                    requests.incrementAndGet()
                    WebResourceResponse("application/javascript", "UTF-8",
                        """document.querySelector("p").textContent = "$text";""".byteInputStream())
                } else WebResourceResponse("text/plain", "UTF-8", null)
            },
        )
        val article = try {
            extractor.extractArticle(NewsSourceCatalog.sharedLink, url)
        } catch (error: NewsExtractionException) {
            throw AssertionError("Extraction failed after ${requests.get()} script requests", error)
        }
        assertTrue(article.text.contains(text))
        assertEquals(1, requests.get())
    }
}
