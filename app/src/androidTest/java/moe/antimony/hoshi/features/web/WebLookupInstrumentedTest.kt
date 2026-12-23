package moe.antimony.hoshi.features.web

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.AnkiMiningContext
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.tapWindowAt
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WebLookupInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var browser by mutableStateOf<WebView?>(null)
    private var enabled by mutableStateOf(true)
    private var lookupLinks by mutableStateOf(false)
    private var document by mutableStateOf(1L)

    private fun render(lookup: (String) -> List<LookupResult> = { emptyList() }): WebView {
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AndroidView(
                            factory = { context ->
                                WebView(context).apply {
                                    settings.javaScriptEnabled = true
                                    loadDataWithBaseURL("https://example.test/", """
                                        <!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">
                                        <style>body{font-size:22px;padding:44px 8px}button{font:inherit}</style>
                                        <p><span id="morning">朝</span>。今は<ruby id="word">食<rt>た</rt></ruby><span>べ</span>る。次。</p>
                                        <p><a id="link" href="#next">町</a> <button id="button">山</button></p>
                                        <div contenteditable id="edit">入力</div>
                                        <p>𠮷<em id="name">野</em>に行く。<br>次</p>
                                        <script>window.taps=0; document.addEventListener('click',()=>window.taps++);</script>
                                    """.trimIndent(), "text/html", "UTF-8", "https://example.test/")
                                    browser = this
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                            onRelease = { it.destroy() },
                            update = {},
                        )
                        WebLookupLayer(
                            browser, enabled, document, "Web article", Modifier.fillMaxSize(),
                            lookupLinks = lookupLinks,
                        ) { text, _, _ ->
                            lookup(text)
                        }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { browser?.let { evaluate(it, "document.getElementById('word') != null") == "true" } == true }
        compose.waitForIdle()
        return requireNotNull(browser)
    }

    @Test fun rubyAndInlineNodesPreserveSentenceAndUtf16OffsetsAndControlsAreExcluded() {
        val page = render()
        val source = compose.activity.assets.open("hoshi-web/lookup.js").bufferedReader().use { it.readText() }
        fun hit(selector: String): WebLookupHit? {
            val point = point(page, selector)
            val payload = evaluate(page, point.script(source, 16))
            return decodeWebLookupHit(payload, point, DictionarySettings())
        }
        val word = requireNotNull(hit("#word"))
        assertEquals("食べる", word.selection.text)
        assertEquals("今は食べる。", word.selection.sentence)
        assertEquals(2, word.selection.sentenceOffset)
        assertEquals(3, word.boxes.size)
        val name = requireNotNull(hit("#name"))
        assertEquals("𠮷野に行く。", name.selection.sentence)
        assertEquals(2, name.selection.sentenceOffset)
        for (control in listOf("#link", "#button", "#edit", "rt")) assertNull(hit(control))
        evaluate(page, """document.getElementById('word').parentElement.insertAdjacentHTML('beforeend',
            '<ruby>本<rt>ほん</rt></ruby>'.repeat(400))""")
        assertEquals(word.selection.text, hit("#word")?.selection?.text)
        val note = AnkiMiningContext("A&B<本", "<title>", sentenceOffset = 4).webNote()
        assertEquals("A&amp;B&lt;本", note.sentence)
        assertEquals("&lt;title&gt;", note.documentTitle)
        assertEquals(note.sentence.indexOf('本'), note.sentenceOffset)
        val p = WebLookupPoint(5.0, 5.0, 100.0, 100.0)
        for (bad in listOf(
            """{"sentence":"本","offset":-1,"vertical":false,"boxes":[[2,2,9,9]]}""",
            """{"sentence":"本","offset":0,"vertical":false,"boxes":[[30,30,9,9]]}""",
            """{"sentence":"本","offset":0,"vertical":false,"boxes":[[1,1,1e300,9]]}""",
            "[".repeat(30_000),
        )) assertNull(decodeWebLookupHit(bad, p, DictionarySettings()))
    }

    @Test fun tappingAnotherPageWordReplacesTheCardWithOnePress() {
        val page = render { text ->
            when {
                text.startsWith("食べる") -> listOf(result("食べる", "たべる", "to eat"))
                text.startsWith("朝") -> listOf(result("朝", "あさ", "morning"))
                else -> emptyList()
            }
        }
        tap(page, "#word")
        awaitCard(page, "食べる")

        // Both words are on the same line and remain visible above either card.
        tap(page, "#morning")
        awaitCard(page, "朝")
        assertEquals(1, cards(page).size)

        tap(page, "#word", stylus = true)
        awaitCard(page, "食べる")
        assertEquals(1, cards(page).size)
    }

    @Test fun linkedRubyLooksUpWithoutClickingUntilLinkLookupIsTurnedOff() {
        lookupLinks = true
        val calls = AtomicInteger()
        val page = render { text ->
            calls.incrementAndGet()
            if (text.startsWith("町")) listOf(result("町", "まち", "town")) else emptyList()
        }
        evaluate(page, """
            const link = document.getElementById('link');
            link.innerHTML = '<span><ruby id="linkedTown">町<rt>まち</rt></ruby></span>';
            window.linkClicks = 0;
            link.setAttribute('onclick', 'window.linkClicks++');
            const button = document.getElementById('button');
            button.style.cssText = 'position:absolute;top:40px;right:16px';
            window.buttonClicks = 0;
            button.onclick = () => window.buttonClicks++;
        """.trimIndent())

        tap(page, "#linkedTown")
        awaitCard(page, "町")
        assertEquals("0", evaluate(page, "window.linkClicks"))
        assertEquals("0", evaluate(page, "window.taps"))
        assertEquals("\"\"", evaluate(page, "location.hash"))

        // A real control still receives one click while link lookup and the card are active.
        val before = calls.get()
        tap(page, "#button")
        compose.waitUntil(5_000) { cards(page).isEmpty() && evaluate(page, "window.buttonClicks") == "1" }
        assertEquals("1", evaluate(page, "window.taps"))
        assertEquals(before, calls.get())

        compose.runOnIdle { lookupLinks = false }
        compose.waitForIdle()
        tap(page, "#linkedTown")
        compose.waitUntil(5_000) { evaluate(page, "location.hash === '#next'") == "true" }
        assertEquals("1", evaluate(page, "window.linkClicks"))
        assertEquals("2", evaluate(page, "window.taps"))
        assertEquals(before, calls.get())
        assertTrue(cards(page).isEmpty())
    }

    @Test fun linksInOtherScriptsOpenWhileLinkLookupIsOn() {
        lookupLinks = true
        val calls = AtomicInteger()
        val page = render { calls.incrementAndGet(); emptyList() }
        evaluate(page, "document.getElementById('link').textContent = 'Login'")
        tap(page, "#link")
        compose.waitUntil(5_000) { evaluate(page, "location.hash === '#next'") == "true" }
        assertEquals("1", evaluate(page, "window.taps"))
        assertEquals(0, calls.get())
    }

    @Test fun stylusLinkTapWithoutAMatchDoesNotFallThroughToNavigation() {
        lookupLinks = true
        val calls = AtomicInteger()
        val page = render { text ->
            if (text.startsWith("町")) calls.incrementAndGet()
            emptyList()
        }
        val noResult = hasText(compose.activity.getString(R.string.video_caption_no_match)) or
            hasText(compose.activity.getString(R.string.video_caption_no_dictionary))
        tap(page, "#link", stylus = true)
        compose.waitUntil(10_000) { compose.onAllNodes(noResult).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(calls.get() > 0)
        assertEquals("0", evaluate(page, "window.taps"))
        assertEquals("\"\"", evaluate(page, "location.hash"))
        assertTrue(cards(page).isEmpty())

        compose.runOnIdle { enabled = false }
        compose.waitForIdle()
        tap(page, "#link", stylus = true)
        compose.waitUntil(5_000) { evaluate(page, "location.hash === '#next'") == "true" }
        assertEquals("1", evaluate(page, "window.taps"))
    }

    @Test fun lineBreaksInTheSourceDoNotCutTheWordOrTheSentence() {
        val page = render()
        evaluate(page, """document.body.insertAdjacentHTML('afterbegin',
            '<p>昨日、\n  <span id="wrapped">東</span></p><p id="plain">友達と一緒に\n    寿司を\n食べた。</p>')""")
        val source = compose.activity.assets.open("hoshi-web/lookup.js").bufferedReader().use { it.readText() }
        val point = point(page, "#plain")
        val hit = requireNotNull(decodeWebLookupHit(evaluate(page, point.script(source, 16)), point, DictionarySettings()))
        assertEquals("友達と一緒に寿司を食べた。", hit.selection.sentence)
        assertEquals("友達と一緒に寿司を食べた", hit.selection.text)
        assertEquals(hit.selection.text.length, hit.boxes.size)
    }

    @Test fun aBusyPageStillReceivesTheTapOnItsButton() {
        lookupLinks = true
        val calls = AtomicInteger()
        val page = render { calls.incrementAndGet(); emptyList() }
        evaluate(page, """
            const button = document.getElementById('button');
            button.style.cssText = 'position:absolute;top:40px;right:16px';
            window.clicks = 0;
            button.onclick = () => window.clicks++;
        """.trimIndent())
        val place = point(page, "#button")
        // Scripts keep the page from answering for longer than a press may be held back.
        evaluate(page, "setTimeout(() => { const end = performance.now() + 700; while (performance.now() < end); }, 0)")
        tapWindowAt(page, place.x / place.width, place.y / place.height)
        compose.waitUntil(8_000) { evaluate(page, "window.clicks") == "1" }
        compose.waitForIdle()
        assertEquals("1", evaluate(page, "window.clicks"))
        assertEquals("true", evaluate(page, "window.getSelection().isCollapsed"))
        assertEquals(0, calls.get())
    }

    @Test fun pressingAPageControlWhileACardIsOpenActivatesItOnce() {
        val calls = AtomicInteger()
        val page = render {
            calls.incrementAndGet()
            listOf(result("食べる", "たべる", "to eat"))
        }
        // Put the control above the text so it cannot be covered by the card.
        evaluate(page, """
            const button = document.getElementById('button');
            button.style.cssText = 'position:absolute;top:40px;right:16px';
            window.clicks = 0;
            button.onclick = () => window.clicks++;
        """.trimIndent())
        tap(page, "#word")
        awaitCard(page, "食べる")
        val before = calls.get()
        tap(page, "#button")
        compose.waitUntil(5_000) { cards(page).isEmpty() && evaluate(page, "window.clicks") == "1" }
        compose.waitForIdle()
        assertEquals(before, calls.get())
        assertEquals("1", evaluate(page, "window.clicks"))
    }

    @Test fun liveTapOpensReaderCardAndNestedGlossaryThenNavigationClearsBoth() {
        val calls = AtomicInteger()
        val page = render { text ->
            calls.incrementAndGet()
            when {
                text.startsWith("食べる") -> listOf(result("食べる", "たべる", "料理"))
                text.startsWith("料理") -> listOf(result("料理", "りょうり", "cooking"))
                else -> emptyList()
            }
        }
        tap(page, "#button")
        compose.waitUntil(5_000) { evaluate(page, "window.taps") == "1" }
        assertEquals(0, calls.get())
        tap(page, "#word")
        val card = awaitCard(page, "食べる")
        assertEquals("undefined", evaluate(page, "typeof HoshiAndroidPopup").trim('"'))
        tap(card, ".glossary-content")
        awaitCard(page, "料理")
        compose.runOnIdle { document++ }
        compose.waitUntil(5_000) { cards(page).isEmpty() }
        val before = calls.get()
        val clicks = evaluate(page, "window.taps").toInt()
        compose.runOnIdle { enabled = false }
        compose.waitForIdle()
        tap(page, "#word")
        compose.waitUntil(5_000) { evaluate(page, "window.taps").toInt() > clicks }
        assertEquals(before, calls.get())
        assertTrue(cards(page).isEmpty())
    }

    private fun result(word: String, reading: String, gloss: String) = LookupResult(
        word, word, emptyArray(), TermResult(word, reading, "",
            arrayOf(GlossaryEntry("Sample", gloss, "", "")), emptyArray(), emptyArray()), 0,
    )

    private fun cards(page: WebView): List<WebView> = compose.runOnUiThread {
        val result = mutableListOf<WebView>()
        fun find(view: View) {
            if (view is WebView && view !== page && view.isShown && view.width > 0) result.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))
        }
        find(compose.activity.window.decorView)
        result
    }

    private fun awaitCard(page: WebView, word: String): WebView {
        var found: WebView? = null
        compose.waitUntil(12_000) {
            found = cards(page).firstOrNull {
                evaluate(it, "window.lookupEntries?.[0]?.expression === '$word' && !!document.querySelector('.glossary-content')") == "true"
            }
            found != null
        }
        compose.waitForIdle()
        return requireNotNull(found)
    }

    private fun point(web: WebView, selector: String): WebLookupPoint {
        val coords = JSONArray(evaluate(web, """
            (() => {
                const el = document.querySelector('$selector');
                const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
                let node;
                while ((node = walker.nextNode())) {
                    const start = node.data.search(/\S/);
                    if (start < 0) continue;
                    const range = document.createRange();
                    range.setStart(node, start);
                    range.setEnd(node, start + 1);
                    const r = range.getBoundingClientRect();
                    return [(r.left+r.right)/2, (r.top+r.bottom)/2, innerWidth, innerHeight];
                }
            })()
        """.trimIndent()))
        return WebLookupPoint(coords.getDouble(0), coords.getDouble(1), coords.getDouble(2), coords.getDouble(3))
    }

    private fun tap(web: WebView, selector: String, stylus: Boolean = false) {
        val p = point(web, selector)
        tapWindowAt(web, p.x / p.width, p.y / p.height, stylus = stylus)
    }

    private fun evaluate(web: WebView, js: String): String {
        val result = AtomicReference<String>()
        val done = CountDownLatch(1)
        compose.runOnUiThread { web.evaluateJavascript(js) { result.set(it); done.countDown() } }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return result.get()
    }
}
