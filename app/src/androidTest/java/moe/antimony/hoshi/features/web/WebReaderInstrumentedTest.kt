package moe.antimony.hoshi.features.web

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.R
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebReaderInstrumentedTest {
    private val address = "https://novel.example.org/article"

    @Test fun extractsRenderedParagraphsWithoutPageControlsRubyReadingsOrHiddenContent() = runBlocking {
        document(
            """
            <nav>Navigation</nav><main><article>
              <h1>第<ruby>一<rt>いち</rt></ruby>話</h1>
              <p>朝<ruby>日<rt>ひ</rt></ruby>が<span>昇る。</span><br>二行目。</p>
              <p style="display:none">hidden</p><textarea>private</textarea>
              <div contenteditable>draft</div><aside>Ads</aside><button>Send</button>
              <p id="late"></p><script>document.getElementById('late').textContent = 'その後。';</script>
            </article></main><footer>Footer</footer>
            """.trimIndent(),
        ) { view ->
            val article = extractWebReaderArticle(view, address, "Fallback")
            assertEquals("第一話", article.input.title)
            assertEquals("<p>朝日が昇る。</p>\n<p>二行目。</p>\n<p>その後。</p>", article.input.bodyXhtml)
            assertEquals(address, view.url)
        }
    }

    @Test fun novelBodyWinsOverNavigationAndEditorialFootnotes() = runBlocking {
        document(
            """<div>目次</div><div class="main_text">吾輩は猫である。<br>名前はまだ無い。</div><div>底本</div>""",
        ) { view ->
            val article = extractWebReaderArticle(view, address, "小説")
            assertEquals("小説", article.input.title)
            assertEquals("<p>吾輩は猫である。</p>\n<p>名前はまだ無い。</p>", article.input.bodyXhtml)
        }
    }

    @Test fun aLongNovelIsSavedWholeAndALongerOneSaysWhy() = runBlocking {
        document("""<div class="main_text" id="novel"></div><script>
            document.getElementById('novel').innerHTML =
                '<ruby>吾輩<rt>わがはい</rt></ruby>は猫である。名前はまだ無い。どこで生れたかとんと見当がつかぬ。<br>'.repeat(9000);
        </script>""") { view ->
            val article = extractWebReaderArticle(view, address, "小説")
            assertEquals(9_000, article.input.bodyXhtml.count { it == '\n' } + 1)
            assertTrue(article.input.bodyXhtml.length > 330_000)
            view.evaluateJavascript("document.getElementById('novel').append('長'.repeat(400000))", null)
            val error = runCatching { extractWebReaderArticle(view, address, "小説") }.exceptionOrNull()
            assertEquals(R.string.web_reader_too_long, (error as WebArticleException).reason)
        }
        document("<nav>Menu</nav>") { view ->
            val error = runCatching { extractWebReaderArticle(view, address, "") }.exceptionOrNull()
            assertEquals(R.string.web_reader_no_text, (error as WebArticleException).reason)
        }
    }

    @Test fun rejectsStaleAddressAndEmptyDocuments() = runBlocking {
        document("<nav>Menu</nav><button>Only a button</button>") { view ->
            assertTrue(runCatching { extractWebReaderArticle(view, address, "") }.isFailure)
        }
        document("<main><p>読みたい文章。</p></main>") { view ->
            assertTrue(runCatching { extractWebReaderArticle(view, "$address/other", "") }.isFailure)
        }
    }

    private suspend fun document(body: String, test: suspend (WebView) -> Unit) = withContext(Dispatchers.Main) {
        val loaded = CompletableDeferred<Unit>()
        val view = WebView(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            view.applyHoshiWebViewSecurityDefaults()
            view.settings.blockNetworkLoads = true
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) { loaded.complete(Unit) }
            }
            // A null history URL makes view.url about:blank, unlike a normal HTTPS navigation.
            view.loadDataWithBaseURL(address, "<html><body>$body</body></html>", "text/html", "UTF-8", address)
            withTimeout(10_000) { loaded.await() }
            assertEquals(address, view.url)
            test(view)
        } finally {
            view.destroy()
        }
    }
}
