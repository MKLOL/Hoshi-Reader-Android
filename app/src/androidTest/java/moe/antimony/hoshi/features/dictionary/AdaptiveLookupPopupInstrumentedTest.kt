package moe.antimony.hoshi.features.dictionary

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.graphics.Insets
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class AdaptiveLookupPopupInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun nativeFrameAndWebContentScaleTogetherWithoutChangingUserZoom() {
        var tablet by mutableStateOf(false)
        val popup = LookupPopupItem(state = LookupPopupState(
            selection = ReaderSelectionData("いつも", "いつものやつ", ReaderSelectionRect(100.0, 100.0, 50.0, 80.0), null, null),
            results = emptyList(), isVertical = false, popupActionBar = true, popupScale = 1.25,
        ))
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                MaterialTheme {
                    LookupPopupAndroidStack(
                        popups = listOf(popup), onPopupsChange = {}, lookupChildPopup = { null },
                        modifier = Modifier.requiredSize(if (tablet) 1260.dp else 706.dp, if (tablet) 1680.dp else 935.dp),
                    )
                }
            }
        }
        verifyPopup(expectedWidthDp = 320.0, expectedHeightDp = 250.0, expectedZoom = 1.25)
        compose.runOnIdle { tablet = true }
        // Existing 1.5× large-window controls plus 1.4× popup frame and 1.6× reading text.
        verifyPopup(expectedWidthDp = 672.0, expectedHeightDp = 525.0, expectedZoom = 3.0)
        compose.runOnIdle { tablet = false }
        verifyPopup(expectedWidthDp = 320.0, expectedHeightDp = 250.0, expectedZoom = 1.25)
    }

    @Test fun stackReportsVisibleReadyCardsAndClearsBoundsWhenTheyClose() {
        val result = LookupResult("本", "本", emptyArray(), TermResult(
            expression = "本", reading = "ほん", rules = "",
            glossaries = arrayOf(GlossaryEntry("Sample", "book", "n", "")),
            frequencies = emptyArray(), pitches = emptyArray(),
        ), 0)
        val root = LookupPopupItem(id = "root", state = LookupPopupState(
            selection = ReaderSelectionData(
                "本", "本を読む", ReaderSelectionRect(552.0, 520.0, 80.0, 46.0), null,
                mangaPopupOnLeft = true,
                mangaLookupGlyphRect = ReaderSelectionRect(572.0, 540.0, 18.0, 18.0),
            ),
            results = listOf(result),
            isVertical = false,
        ))
        val child = root.copy(id = "child", state = root.state.copy(
            selection = ReaderSelectionData(
                "本", "book", ReaderSelectionRect(260.0, 560.0, 30.0, 30.0), null,
                mangaPopupOnLeft = true,
            ),
        ))
        var popups by mutableStateOf(listOf(root))
        var viewportInsets by mutableStateOf(Insets.NONE)
        val reported = AtomicReference<List<ReaderSelectionRect>>(emptyList())
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                MaterialTheme {
                    LookupPopupAndroidStack(
                        popups = popups,
                        onPopupsChange = {},
                        lookupChildPopup = { null },
                        modifier = Modifier.requiredSize(706.dp, 935.dp),
                        onPopupBoundsChanged = reported::set,
                        viewportInsets = viewportInsets,
                    )
                }
            }
        }
        compose.waitUntil(15_000) { reported.get().size == 1 }
        val rootBounds = reported.get().single()
        assertEquals(320.0, rootBounds.width, 1.0)
        assertEquals(250.0, rootBounds.height, 1.0)
        assertEquals(root.state.selection.rect.x - 4.0, rootBounds.x + rootBounds.width, 1.0)
        assertEquals(540.0, rootBounds.y, 1.0)
        compose.runOnIdle { popups = listOf(root, child) }
        compose.waitUntil(15_000) { reported.get().size == 2 }
        assertEquals(rootBounds, reported.get().first())
        val childBounds = reported.get().last()
        assertEquals(child.state.selection.rect.x - 4.0, childBounds.x + childBounds.width, 1.0)
        compose.runOnIdle {
            val density = compose.activity.resources.displayMetrics.density
            viewportInsets = Insets.of((36 * density).toInt(), (570 * density).toInt(), 0, 0)
        }
        compose.waitUntil(15_000) {
            reported.get().let { cards -> cards.size == 2 && cards.all { it.x >= 41.0 && it.y >= 575.0 } }
        }
        val insetRoot = reported.get().first()
        assertEquals(rootBounds.x + rootBounds.width, insetRoot.x + insetRoot.width, 1.0)
        compose.runOnIdle { viewportInsets = Insets.NONE }
        compose.runOnIdle { popups = listOf(root) }
        compose.waitUntil(15_000) { reported.get() == listOf(rootBounds) }
        compose.runOnIdle { popups = emptyList() }
        compose.waitUntil(15_000) { reported.get().isEmpty() }
    }

    @Test fun firstFrameShowsCompleteHeadwordAndGlossaryForLatestTap() {
        val selection = ReaderSelectionData(
            "来れた", "今日はお兄ちゃんのおごりだから来れた",
            ReaderSelectionRect(260.0, 350.0, 40.0, 95.0), null, mangaPopupOnLeft = true,
        )
        fun popup(expression: String, reading: String, definition: String) = LookupPopupItem(
            state = LookupPopupState(selection = selection, results = listOf(
                LookupResult(expression, selection.text, emptyArray(), TermResult(
                    expression = expression, reading = reading, rules = "",
                    glossaries = arrayOf(GlossaryEntry("JMdict", definition, "", "")),
                    frequencies = emptyArray(), pitches = emptyArray(),
                ), 0),
            )),
        )
        val first = popup("お兄ちゃん", "おにいちゃん", "older brother")
        val latest = popup("来る", "くる", "to come")
        var visible by mutableStateOf(first)
        val ready = AtomicReference<String?>()
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                LookupPopupAndroidStack(
                    popups = listOf(visible), onPopupsChange = {}, lookupChildPopup = { null },
                    onPopupBoundsChanged = { if (it.isNotEmpty()) ready.set(visible.id) },
                    modifier = Modifier.requiredSize(400.dp, 650.dp),
                )
            }
        }
        compose.waitUntil(15_000) { ready.get() == first.id }
        compose.runOnIdle { visible = latest }
        compose.waitUntil(15_000) { ready.get() == latest.id }
        val outcome = AtomicReference<JSONObject?>()
        compose.runOnIdle {
            val web = descendants(compose.activity.window.decorView).filterIsInstance<WebView>().single()
            val script = """
                (function () {
                    function snapshot() {
                        const expr = document.querySelector('.expression');
                        const base = expr.cloneNode(true);
                        base.querySelectorAll('rt').forEach(rt => rt.remove());
                        return [base.textContent, expr.querySelector('rt')?.textContent,
                            document.querySelector('.glossary-content')?.textContent];
                    }
                    const firstVisible = snapshot();
                    const current = window.lookupEntries[0];
                    const previous = {...current, expression:'先', reading:'さき',
                        glossaries: current.glossaries.map(g => ({...g, dictionary:'constructor'}))};
                    // Make the previous headword's font resolve after the current selection.
                    let finish;
                    const delayed = new Promise(resolve => { finish = resolve; });
                    document.fonts.check = (_, text) => !text.includes('先');
                    document.fonts.load = () => delayed;
                    const readyWords = [];
                    webkit.messageHandlers.contentReady.postMessage = () => readyWords.push(snapshot()[0]);
                    window.replacePopupResults(1, [previous]);
                    const previousDefinition = document.querySelector('.glossary-content')?.textContent;
                    window.replacePopupResults(1, [current]);
                    const beforeNextFrame = snapshot();
                    finish();
                    requestAnimationFrame(() => requestAnimationFrame(() => {
                        window.firstFrameTest = {previousDefinition, firstVisible, beforeNextFrame, readyWords, settled:snapshot()};
                    }));
                })();
            """.trimIndent()
            web.evaluateJavascript(script, null)
        }
        compose.waitUntil(15_000) {
            compose.runOnIdle {
                val web = descendants(compose.activity.window.decorView).filterIsInstance<WebView>().single()
                web.evaluateJavascript("JSON.stringify(window.firstFrameTest)") {
                    val json = runCatching { JSONTokener(it).nextValue() as String }.getOrNull()
                    if (json != null) outcome.set(JSONObject(json))
                }
            }
            outcome.get() != null
        }
        val observed = requireNotNull(outcome.get())
        assertEquals("to come", observed.getString("previousDefinition"))
        for (frame in listOf("firstVisible", "beforeNextFrame", "settled")) {
            assertEquals(frame, """["来る","く","to come"]""", observed.getJSONArray(frame).toString())
        }
        assertEquals("""["来る"]""", observed.getJSONArray("readyWords").toString())
    }

    @Test fun firstCardAfterAnEmptyStackPaintsAtTheFinalWidth() {
        val result = LookupResult("来る", "来れた", emptyArray(), TermResult(
            expression = "来る", reading = "くる", rules = "",
            glossaries = arrayOf(GlossaryEntry("JMdict", "to come", "", "")),
            frequencies = emptyArray(), pitches = emptyArray(),
        ), 0)
        val root = LookupPopupItem(state = LookupPopupState(
            selection = ReaderSelectionData(
                "来れた", "今日はお兄ちゃんのおごりだから来れた",
                ReaderSelectionRect(242.0, 180.0, 22.0, 60.0), null, mangaPopupOnLeft = false,
            ),
            results = listOf(result), width = 320, isVertical = false,
            dictionarySettings = DictionarySettings(customCSS = """
                .entry-header .expression {color: #00af00 !important}
                .entry-header .expression ruby {color: #f00000 !important}
                .entry-header .expression rt {color: #0000c0 !important}
            """.trimIndent()),
        ))
        data class Header(val kanji: Rect, val kana: Rect, val mineX: Int, val width: Int)
        fun capture(): Header {
            val web = descendants(compose.activity.window.decorView).filterIsInstance<PopupActionButtonWebView>().single()
            // Sample the actual glyph pixels and the native button on the very first reveal.
            val bitmap = Bitmap.createBitmap(web.width, web.height, Bitmap.Config.ARGB_8888)
            val kanji = Rect()
            val kana = Rect()
            try {
                web.draw(Canvas(bitmap))
                for (y in 0 until web.height / 2) for (x in 0 until web.width) {
                    val color = bitmap.getPixel(x, y)
                    if (Color.alpha(color) < 160) continue
                    if (Color.red(color) > 160 && Color.green(color) < 70 && Color.blue(color) < 70)
                        kanji.union(x, y, x + 1, y + 1)
                    if (Color.green(color) > 120 && Color.red(color) < 70 && Color.blue(color) < 70)
                        kana.union(x, y, x + 1, y + 1)
                }
            } finally { bitmap.recycle() }
            return Header(kanji, kana, web.findViewWithTag<View>("mine-0")?.x?.toInt() ?: -1, web.width)
        }
        var popups by mutableStateOf(emptyList<LookupPopupItem>())
        val first = AtomicReference<Header?>()
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                LookupPopupAndroidStack(
                    popups = popups, onPopupsChange = {}, lookupChildPopup = { null },
                    modifier = Modifier.requiredSize(706.dp, 935.dp),
                    onPopupBoundsChanged = { if (it.isNotEmpty() && first.get() == null) first.set(capture()) },
                )
            }
        }
        compose.runOnIdle { popups = listOf(root) }
        compose.waitUntil(15_000) { first.get() != null }
        val initial = requireNotNull(first.get())
        assertTrue("Missing or wrapped headword on reveal: $initial",
            !initial.kanji.isEmpty && !initial.kana.isEmpty && initial.kanji.right <= initial.kana.left + 1 &&
                kotlin.math.abs(initial.kanji.centerY() - initial.kana.centerY()) < initial.kanji.height() / 2)
        assertTrue("Anki was outside its right-hand slot: $initial", initial.mineX > initial.width * 0.7)
        // Allow the browser's asynchronous resize/paint notifications to reach their final state.
        android.os.SystemClock.sleep(350)
        compose.runOnIdle { assertEquals(initial, capture()) }
    }

    @Test fun aQueuedReadyMessageCannotRevealAReplacementDocument() {
        var readyCount = 0
        lateinit var web: PopupActionButtonWebView
        lateinit var bridge: PopupWebViewBridge
        compose.runOnIdle {
            web = PopupActionButtonWebView(compose.activity)
            val holder = PopupWebViewCallbackHolder(PopupWebViewCallbacks(onContentReady = { readyCount++ }), 1)
            bridge = PopupWebViewBridge(web, holder)
            bridge.postMessage("""{"name":"contentReady","documentGeneration":1,"body":[]}""")
            holder.documentGeneration = 2
            bridge.postMessage("""{"name":"contentReady","documentGeneration":2,"body":[]}""")
        }
        compose.runOnIdle {
            try {
                assertEquals(1, readyCount)
            } finally {
                bridge.release()
                web.release()
            }
        }
    }

    private fun verifyPopup(expectedWidthDp: Double, expectedHeightDp: Double, expectedZoom: Double) {
        val result = AtomicReference<JSONObject?>()
        compose.waitUntil(15_000) {
            compose.runOnIdle {
                val webView = descendants(compose.activity.window.decorView).filterIsInstance<WebView>().firstOrNull()
                val host = (webView?.parent as? View)?.parent as? View
                val density = host?.resources?.displayMetrics?.density ?: 1f
                if (webView != null && host != null && kotlin.math.abs(host.width - expectedWidthDp * density) <= 1 &&
                    kotlin.math.abs(host.height - expectedHeightDp * density) <= 1) {
                    webView.evaluateJavascript("JSON.stringify({zoom:parseFloat(getComputedStyle(document.documentElement).zoom),ready:document.readyState})") {
                        val state = runCatching { JSONObject(JSONTokener(it).nextValue() as String) }.getOrNull()
                        if (state?.optString("ready") == "complete" && kotlin.math.abs(state.optDouble("zoom") - expectedZoom) <= 0.0051) result.set(state)
                    }
                }
            }
            result.get() != null
        }
        compose.runOnIdle {
            val webView = descendants(compose.activity.window.decorView).filterIsInstance<WebView>().first()
            val host = (webView.parent as View).parent as View
            val density = host.resources.displayMetrics.density
            assertEquals(expectedWidthDp * density, host.width.toDouble(), 1.0)
            assertEquals(expectedHeightDp * density, host.height.toDouble(), 1.0)
            assertTrue("controls must leave space for dictionary content", webView.height > host.height / 2)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
