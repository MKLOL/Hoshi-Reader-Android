package moe.antimony.hoshi.features.reader

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubChapter
import moe.antimony.hoshi.epub.EpubResource
import moe.antimony.hoshi.skipFullScreenHint
import moe.antimony.hoshi.tapWindowAt
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs without a Compose rule, whose test dispatcher would resume real lookups off the main thread. */
class ReaderBackInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun backClosesTheMenuAndTheCardsBeforeTheBook() {
        val title = "Back order ${UUID.randomUUID()}"
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                fun file(name: String, value: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
                file("index.json", """{"title":"$title","format":3,"revision":"1"}""")
                file("term_bank_1.json", """[["猫甲","ねここう","","",1,["鳥丙",$LINK],1,""],""" +
                    """["鳥丙","とりへい","","",1,["definition"],2,""],["犬乙","いぬおつ","","",1,["definition"],3,""]]""")
            }
        }
        val container = (instrumentation.targetContext.applicationContext as HoshiApplication).appContainer
        val dictionary = container.dictionaryRepository
        val closed = AtomicInteger()
        val html = """<html xmlns="http://www.w3.org/1999/xhtml"><body><p id="word">猫甲を見た。</p></body></html>"""
        val book = EpubBook(
            "Back order", listOf(EpubChapter("chapter", "chapter.xhtml", "application/xhtml+xml", html, 0)),
            resources = mapOf("chapter.xhtml" to EpubResource("application/xhtml+xml", html.toByteArray())),
        )
        skipFullScreenHint()
        try {
            dictionary.importDictionary(archive.toByteArray().inputStream(), lowRamImport = true)
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                            HoshiReaderTheme(darkTheme = false, dynamicColor = false) {
                                ReaderWebView(
                                    book = book, readerSettings = ReaderSettings(verticalWriting = false),
                                    onClose = { closed.incrementAndGet() }, onSaveBookmark = { _, _, _ -> },
                                )
                            }
                        }
                    }
                }
                var page: WebView? = null
                waitUntil("the chapter") {
                    scenario.onActivity { page = findWebView(it.window.decorView)?.takeIf { web -> web.alpha == 1f } }
                    page != null
                }
                val web = requireNotNull(page)
                val controls = instrumentation.targetContext.getString(R.string.reader_menu)
                val menu = instrumentation.targetContext.getString(R.string.reader_highlights)

                waitUntil("the controls") { shows(controls) }
                click(controls)
                waitUntil("the menu") { shows(menu) }
                back()
                waitUntil("the menu to close") { !shows(menu) }
                assertEquals("Back with the menu open keeps the book open", 0, closed.get())

                tapWindowAt(web, 0.5, 0.7)
                waitUntil("full screen") { !shows(controls) }
                tapCharacter(web, "猫", "document.querySelector('#word')")
                waitForCards(web, 1)
                // A followed link is undone before the card closes, like with the card's own button.
                evaluate(web, "$CARDS[0].contentDocument.querySelector('a[href]').click()")
                waitUntil("the linked word") { "犬乙" in shownWord(web) }
                back()
                waitUntil("the word before it") { "猫甲" in shownWord(web) }
                waitForCards(web, 1)
                tapCharacter(web, "鳥", "$CARDS[0].contentDocument.querySelector('.glossary-content')", "$CARDS[0]")
                waitForCards(web, 2)
                back()
                waitForCards(web, 1)
                back()
                waitForCards(web, 0)
                SystemClock.sleep(300)
                assertFalse("Closing a card must not bring the controls back", shows(controls))
                back()
                waitUntil("the controls") { shows(controls) }
                assertEquals(0, closed.get())
                back()
                waitUntil("the book to close") { closed.get() == 1 }
            }
        } finally {
            dictionary.loadDictionaries(DictionaryType.Term).firstOrNull { it.index.title == title }?.let {
                dictionary.deleteDictionary(DictionaryType.Term, it.path.name)
            }
        }
    }

    private fun find(label: String, node: AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow): AccessibilityNodeInfo? =
        node?.takeIf { it.text?.toString() == label || it.contentDescription?.toString() == label }
            ?: (0 until (node?.childCount ?: 0)).firstNotNullOfOrNull { index -> node?.getChild(index)?.let { find(label, it) } }

    private fun shows(label: String) = find(label) != null

    private fun click(label: String) {
        val button = generateSequence(find(label)) { it.parent }.first { it.isClickable }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun back() = instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    /** Taps a character of [element], which can be inside the card shown in [frame]. */
    private fun tapCharacter(web: WebView, character: String, element: String, frame: String = "null") {
        var point = JSONArray()
        waitUntil("$character on screen") {
            point = JSONArray(evaluate(web, """(() => {
                const root = $element, frame = $frame?.getBoundingClientRect() ?? { left: 0, top: 0 };
                if (!root) return [];
                const walk = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_TEXT);
                for (let node = walk.nextNode(); node; node = walk.nextNode()) {
                    const start = node.textContent.indexOf('$character');
                    if (start < 0) continue;
                    const range = root.ownerDocument.createRange();
                    range.setStart(node, start);
                    range.setEnd(node, start + 1);
                    const word = range.getBoundingClientRect();
                    return [(frame.left + word.left + word.width / 2) / innerWidth, (frame.top + word.top + word.height / 2) / innerHeight];
                }
                return [];
            })()"""))
            point.length() == 2
        }
        tapWindowAt(web, point.getDouble(0), point.getDouble(1))
    }

    private fun shownWord(web: WebView) = evaluate(web, "$CARDS[0]?.contentDocument.querySelector('.expression').textContent")

    private fun waitForCards(web: WebView, count: Int) =
        waitUntil("$count cards") { evaluate(web, "$CARDS.length") == "$count" }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!condition()) {
            assertTrue("Timed out waiting for $what", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun findWebView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findWebView(view.getChildAt(it)) }
        else -> null
    }

    private fun evaluate(web: WebView, script: String): String {
        val result = AtomicReference("null")
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync { web.evaluateJavascript(script) { result.set(it); done.countDown() } }
        check(done.await(5, TimeUnit.SECONDS)) { "JavaScript callback timed out" }
        return result.get()
    }

    private companion object {
        const val LINK = """{"type":"structured-content","content":{"tag":"a","href":"?query=犬乙","content":"犬乙"}}"""

        /** Cards the reader can see. The idle root card stays in the page, hidden and empty. */
        const val CARDS = "[...document.querySelectorAll('.hoshi-reader-popup-iframe')].filter(f => " +
            "getComputedStyle(f).visibility === 'visible' && getComputedStyle(f.parentElement).display !== 'none' && " +
            "f.contentDocument?.querySelector('.expression'))"
    }
}
