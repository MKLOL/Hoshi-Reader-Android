package moe.antimony.hoshi.features.dictionary

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.graphics.Insets
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import kotlinx.coroutines.flow.MutableStateFlow
import moe.antimony.hoshi.tapWindowAt
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
                    const faces = new Set([{status:'loading'}]);
                    faces.check = (_, glyphs) => !glyphs.includes('先');
                    faces.load = () => delayed;
                    Object.defineProperty(document, 'fonts', {value:faces, configurable:true});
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
        assertEquals(observed.toString(), """["来る"]""", observed.getJSONArray("readyWords").toString())
    }

    @Test fun firstCardAfterAnEmptyStackPaintsAtTheFinalWidth() = assertFirstCardAtFinalWidth(preheat = false)

    @Test fun preheatedCardPaintsCompleteRubyAndActionsAtTheFinalWidth() = assertFirstCardAtFinalWidth(preheat = true)

    private fun assertFirstCardAtFinalWidth(preheat: Boolean) {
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
                button[data-kind=audio] .button-slot-icon {fill: #00baff !important}
                button[data-kind=mine] .button-slot-icon {fill: #fa00fc !important}
            """.trimIndent()),
        ))
        val pageWeb = AtomicReference<WebView>()
        data class Header(val kanji: Rect, val kana: Rect, val reading: Rect, val audioX: Int, val mineX: Int, val width: Int)
        fun capture(frame: ReaderSelectionRect): Header {
            val web = if (preheat) requireNotNull(pageWeb.get())
                else descendants(compose.activity.window.decorView).filterIsInstance<PopupActionButtonWebView>().single()
            // Sample the ruby, headword and both action glyphs on the first painted card.
            val density = web.resources.displayMetrics.density
            val width = if (preheat) (frame.width * density).toInt() else web.width
            val bitmap = Bitmap.createBitmap(width, (frame.height * density / 2).toInt(), Bitmap.Config.ARGB_8888)
            val kanji = Rect()
            val kana = Rect()
            val reading = Rect()
            val mine = Rect()
            val audio = Rect()
            try {
                web.draw(Canvas(bitmap).apply {
                    if (preheat) translate((-frame.x * density).toFloat(), (-frame.y * density).toFloat())
                })
                for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                    val color = bitmap.getPixel(x, y)
                    if (Color.alpha(color) < 160) continue
                    if (Color.red(color) > 160 && Color.green(color) < 70 && Color.blue(color) < 70)
                        kanji.union(x, y, x + 1, y + 1)
                    if (Color.green(color) > 120 && Color.red(color) < 70 && Color.blue(color) < 70)
                        kana.union(x, y, x + 1, y + 1)
                    if (Color.blue(color) > 120 && Color.red(color) < 70 && Color.green(color) < 65)
                        reading.union(x, y, x + 1, y + 1)
                    if (Color.red(color) < 75 && Color.green(color) > 115 && Color.blue(color) > 160)
                        audio.union(x, y, x + 1, y + 1)
                    if (Color.red(color) > 150 && Color.blue(color) > 150 && Color.green(color) < 85)
                        mine.union(x, y, x + 1, y + 1)
                }
            } finally { bitmap.recycle() }
            return Header(kanji, kana, reading, web.findViewWithTag<View>("audio-0")?.x?.toInt() ?: audio.left,
                web.findViewWithTag<View>("mine-0")?.x?.toInt() ?: mine.left, width)
        }
        var popups by mutableStateOf(emptyList<LookupPopupItem>())
        val first = AtomicReference<Header?>()
        val bounds = AtomicReference<ReaderSelectionRect>()
        fun recordFirstPaint(frame: ReaderSelectionRect) {
            if (first.get() != null || bounds.get() != frame) return
            val pixels = capture(frame)
            if (!preheat || !pixels.kanji.isEmpty || !pixels.kana.isEmpty || !pixels.reading.isEmpty || pixels.audioX > 0 || pixels.mineX > 0) {
                first.compareAndSet(null, pixels)
            } else {
                // The JS layout notification can precede the first Chromium surface frame.
                compose.activity.window.decorView.postOnAnimation { recordFirstPaint(frame) }
            }
        }
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                TestPage(preheat, Modifier.requiredSize(706.dp, 935.dp), pageWeb) { page ->
                    LookupPopupAndroidStack(
                        popups = popups, onPopupsChange = {}, lookupChildPopup = { null },
                        modifier = Modifier.fillMaxSize(), mangaPage = page,
                        warmRootOptions = if (preheat) LookupPopupOptions(isVertical = false, dictionarySettings = root.state.dictionarySettings) else null,
                        onPopupBoundsChanged = { frames ->
                            frames.singleOrNull()?.let {
                                bounds.set(it)
                                recordFirstPaint(it)
                            }
                        },
                    )
                }
            }
        }
        if (preheat) {
            compose.waitUntil(10_000) {
                val web = pageWeb.get()
                web != null && evaluate(web, "typeof window.replacePopupResults") == "\"function\""
            }
        }
        compose.runOnIdle { popups = listOf(root) }
        compose.waitUntil(15_000) { first.get() != null }
        val initial = requireNotNull(first.get())
        assertTrue("Missing or wrapped headword on reveal: $initial",
            !initial.kanji.isEmpty && !initial.kana.isEmpty && initial.kanji.right <= initial.kana.left + 1 &&
                kotlin.math.abs(initial.kanji.centerY() - initial.kana.centerY()) < initial.kanji.height() / 2)
        assertTrue("Missing furigana above the kanji: $initial",
            !initial.reading.isEmpty && initial.reading.centerY() < initial.kanji.centerY())
        assertTrue("Audio and Anki must both be visible in the first header: $initial",
            initial.audioX > initial.width * 0.65 && initial.mineX > initial.audioX)
        // Allow the browser's asynchronous resize/paint notifications to reach their final state.
        android.os.SystemClock.sleep(350)
        compose.runOnIdle { assertEquals(initial, capture(bounds.get())) }
    }

    @Test fun warmRootReusesItsDocumentAndDiscardsAnOldNestedLookup() {
        val options = LookupPopupOptions(isVertical = false)
        fun item(word: String, gloss: String, onLeft: Boolean): LookupPopupItem {
            val metrics = compose.activity.resources.displayMetrics
            val displayWidth = metrics.widthPixels / metrics.density.toDouble()
            val x = if (onLeft) displayWidth - 50.0 else 15.0
            val selection = ReaderSelectionData(word, word, ReaderSelectionRect(x, 170.0, 30.0, 60.0), null, mangaPopupOnLeft = onLeft)
            val term = TermResult(word, word, "", arrayOf(GlossaryEntry("Test", gloss, "", "")), emptyArray(), emptyArray())
            return requireNotNull(createLookupPopupItem(selection, options, dictionaryStyles = emptyMap()) { _, _, _ ->
                listOf(LookupResult(word, word, emptyArray(), term, 0))
            }).first
        }
        val old = item("先", "first", true)
        val latest = item("本", "book", false)
        val child = item("中", "inside", false)
        val staleChild = item("待", "wait", false)
        val emitted = mutableListOf<List<String>>()
        val delayed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bounds = AtomicReference(emptyList<ReaderSelectionRect>())
        val stack = MutableStateFlow(emptyList<LookupPopupItem>())
        val pageWeb = AtomicReference<WebView>()
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                TestPage(true, Modifier.fillMaxSize(), pageWeb) { page ->
                    LookupPopupAndroidStack(
                        livePopups = stack, warmRootOptions = options,
                        onPopupsChange = { next -> emitted += next.map { it.id }; stack.value = next },
                        onPopupBoundsChanged = bounds::set, modifier = Modifier.fillMaxSize(), mangaPage = page,
                        lookupChildPopup = { selection ->
                            if (selection.text == "待") {
                                delayed.countDown()
                                check(release.await(15, TimeUnit.SECONDS))
                                staleChild to 1
                            } else child to 1
                        },
                    )
                }
            }
        }
        fun rootView() = pageWeb.get()
        compose.waitUntil(15_000) {
            val web = compose.runOnUiThread { rootView() }
            web != null && evaluate(web, "typeof window.replacePopupResults") == "\"function\""
        }
        val root = compose.runOnUiThread { requireNotNull(rootView()) }
        val timeOrigin = evaluate(root, "performance.timeOrigin")
        assertTrue(bounds.get().isEmpty())
        compose.runOnIdle { stack.value = listOf(old) }
        compose.waitUntil(10_000) { bounds.get().size == 1 }
        assertEquals("\"先\"", evaluate(root, "window.lookupEntries[0].expression"))
        assertEquals(timeOrigin, evaluate(root, "performance.timeOrigin"))
        fun select(text: String) = evaluate(root, """
            webkit.messageHandlers.textSelected.postMessage({text:'$text', sentence:'$text', rect:{x:8,y:8,width:20,height:20}})
        """.trimIndent())
        try {
            select("待")
            assertTrue("nested lookup started", delayed.await(5, TimeUnit.SECONDS))
            compose.runOnIdle {
                stack.value = emptyList()
                assertTrue("Dismissed bounds lingered until a Compose frame", bounds.get().isEmpty())
            }
            compose.runOnIdle { stack.value = listOf(latest) }
            compose.waitUntil(5_000) { bounds.get().size == 1 }
            assertSame(root, compose.runOnUiThread { rootView() })
            assertEquals(timeOrigin, evaluate(root, "performance.timeOrigin"))
            assertEquals("""["本","book"]""", evaluate(root, """
                [window.lookupEntries[0].expression, document.querySelector('.glossary-content').textContent]
            """.trimIndent()))
            // Both buttons must accept real window taps on the current word. An overlay
            // covering the embedded card would fail this even if button.click() worked.
            evaluate(root, """
                window.clickedWords = [];
                fetchAudioUrl = async expression => 'audio:' + expression;
                webkit.messageHandlers.playWordAudio.postMessage = value => clickedWords.push(value.url);
                webkit.messageHandlers.mineEntry.postMessage = async value => {
                    clickedWords.push('mine:' + value.expression);
                    return true;
                };
            """.trimIndent())
            // The user can tap the new location once the moved card has actually been drawn.
            val painted = CountDownLatch(1)
            compose.runOnUiThread {
                root.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) { painted.countDown() }
                })
            }
            assertTrue("Replacement card did not reach the compositor", painted.await(5, TimeUnit.SECONDS))
            for ((index, kind) in listOf("audio", "mine").withIndex()) {
                val hit = AtomicReference<org.json.JSONArray>()
                compose.waitUntil(5_000) {
                    val value = evaluate(root, """
                        (() => {
                            const button = document.querySelector('button[data-kind="$kind"][data-entry-index="0"]');
                            if (!button || button.disabled) return null;
                            const r = button.getBoundingClientRect();
                            const x = r.left + r.width/2, y = r.top + r.height/2;
                            if (document.elementFromPoint(x,y)?.closest('button') !== button) return null;
                            const outer = frameElement.getBoundingClientRect();
                            return [(outer.left+x)/parent.innerWidth,(outer.top+y)/parent.innerHeight];
                        })()
                    """.trimIndent())
                    if (value == "null") false else { hit.set(org.json.JSONArray(value)); true }
                }
                tapWindowAt(root, hit.get().getDouble(0), hit.get().getDouble(1))
                compose.waitUntil(5_000) { evaluate(root, "clickedWords.length") == (index + 1).toString() }
            }
            assertEquals("""["audio:本","mine:本"]""", evaluate(root, "clickedWords.slice().sort()"))
        } finally {
            release.countDown()
        }
        // The delayed job ran on the serialized child lookup dispatcher. Completing a subsequent
        // child lookup puts a deterministic barrier after it, without a timing-dependent sleep.
        select("中")
        compose.waitUntil(10_000) { bounds.get().size == 2 }
        compose.runOnIdle {
            assertEquals(listOf(latest.id, child.id), stack.value.map { it.id })
            assertTrue("Obsolete nested lookup was shown: $emitted", emitted.none { staleChild.id in it })
        }
        compose.runOnIdle { stack.value = listOf(latest) }
        compose.waitUntil(5_000) { bounds.get().size == 1 }
        assertEquals("\"本\"", evaluate(root, "window.lookupEntries[0].expression"))

        // Sample the visible document at animation frames while the open card changes sides.
        // Its geometry and word must always belong to the same selection.
        evaluate(root, """
            parent.swapFrames = [];
            function sample() {
                const frame = parent.document.getElementById('hoshi-manga-dictionary');
                const doc = frame?.contentDocument;
                const bounds = frame?.getBoundingClientRect();
                parent.swapFrames.push([
                    doc?.documentElement.dataset.hoshiWarm, doc?.querySelector('.expression')?.textContent,
                    bounds?.left, bounds?.top, frame && parent.getComputedStyle(frame).visibility
                ]);
                if (parent.swapFrames.length < 20) parent.requestAnimationFrame(sample);
            }
            sample();
        """.trimIndent())
        compose.runOnIdle { stack.value = listOf(old) }
        compose.waitUntil(5_000) { evaluate(root, "parent.swapFrames.length") == "20" }
        val frames = org.json.JSONArray(evaluate(root, "parent.swapFrames"))
        val previous = frames.getJSONArray(0)
        val next = frames.getJSONArray(frames.length() - 1)
        assertEquals("本", previous.getString(1))
        assertEquals("先", next.getString(1))
        assertTrue("Expected the card to switch sides", previous.getDouble(2) != next.getDouble(2))
        for (i in 0 until frames.length()) {
            val frame = frames.getJSONArray(i)
            assertEquals("The card disappeared between words", "shown", frame.getString(0))
            assertEquals("Hidden iframe during swap", "visible", frame.getString(4))
            assertTrue("Wrong word or position in frame $i: $frame",
                frame.toString() == previous.toString() || frame.toString() == next.toString())
        }
        val dismissedPoint = org.json.JSONArray(evaluate(root, """
            (() => { const r = frameElement.getBoundingClientRect();
                return [(r.left+r.width/2)/parent.innerWidth,(r.top+r.height/2)/parent.innerHeight];
            })()
        """.trimIndent()))
        val precedingTaps = evaluate(root, "parent.pageTapCount").toInt()
        compose.runOnIdle { stack.value = emptyList() }
        compose.waitUntil(5_000) { bounds.get().isEmpty() && evaluate(root, "frameElement.style.pointerEvents") == "\"none\"" }
        tapWindowAt(root, dismissedPoint.getDouble(0), dismissedPoint.getDouble(1))
        compose.waitUntil(3_000) { evaluate(root, "parent.pageTapCount").toInt() > precedingTaps }
        compose.runOnIdle {
            assertTrue("The reader must own the only WebView after the nested card closes",
                descendants(compose.activity.window.decorView).filterIsInstance<WebView>().single() === root)
        }
    }

    private fun switchItem(word: String, x: Double, left: Boolean): LookupPopupItem {
        val selection = ReaderSelectionData(word, word, ReaderSelectionRect(x, 90.0, 20.0, 40.0), null, mangaPopupOnLeft = left)
        val term = TermResult(word, word, "", arrayOf(GlossaryEntry("Test", word, "", "")), emptyArray(), emptyArray())
        return requireNotNull(createLookupPopupItem(selection, LookupPopupOptions(isVertical = false), dictionaryStyles = emptyMap()) { _, _, _ ->
            listOf(LookupResult(word, word, emptyArray(), term, 0))
        }).first
    }

    private fun openSwitchFixture(onPage: (MangaPopupPage) -> Unit = {}): Pair<MutableStateFlow<List<LookupPopupItem>>, WebView> {
        val options = LookupPopupOptions(isVertical = false)
        val stack = MutableStateFlow(listOf(switchItem("先", 50.0, false)))
        val pageWeb = AtomicReference<WebView>()
        val app = HoshiAppContainer(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                TestPage(true, Modifier.fillMaxSize(), pageWeb) { page ->
                    page?.let(onPage)
                    LookupPopupAndroidStack(livePopups = stack, mangaPage = page, warmRootOptions = options,
                        onPopupsChange = { stack.value = it }, lookupChildPopup = { null }, modifier = Modifier.fillMaxSize())
                }
            }
        }
        compose.waitUntil(10_000) {
            pageWeb.get()?.let { evaluate(it, "document.querySelector('.expression')?.textContent") == "\"先\"" } ?: false
        }
        return stack to requireNotNull(pageWeb.get())
    }

    @Test fun parkBetweenPreparedTapAndNativeBindingKeepsItsFirstAction() {
        val page = AtomicReference<MangaPopupPage>()
        val (stack, web) = openSwitchFixture(page::set)
        val bridge = page.get().bridge
        fun word(text: String, sequence: Long): LookupPopupItem {
            val item = switchItem(text, 75.0, false)
            return item.copy(state = item.state.copy(selection = item.state.selection.copy(
                mangaLoadSequence = 1L, mangaSelectionSequence = sequence,
            )))
        }
        val olderEvent = word("古", 1)
        val selected = word("見る", 2)
        val generation = bridge.callbacks.reserveGeneration()
        val entry = LookupPopupHtml.entryJsonString(selected.state.results.first())
        val args = "[$generation,1,$entry,null,1,1,260,45,40,240,2,0]"
        // Inject just the local dictionary result. Publication, parking, binding and requests
        // below go through the real bridge, stack and WebView.
        val arguments = compose.runOnIdle {
            bridge.lookupAtTap = { MangaTapLookup(it, selected, generation, args) }
            bridge.resolveWord(selected.state.selection)
        }
        requireNotNull(arguments)
        evaluate(web, """
            parent.hoshiSelection = {selection:{mangaSelectionSequence:2},highlightSelection() {}};
            parent.hoshiMangaDictionary.presentTap($arguments);
            window.tappedRow = document.querySelector('.expression');
            window.earlyEntry = 'pending';
            parent.hoshiMangaDictionary.native.getEntry(0, $generation).then(entry => {
                window.earlyEntry = entry ? JSON.parse(entry).expression : 'dropped';
                window.keptTapRow = window.tappedRow === document.querySelector('.expression');
            });
            webkit.messageHandlers.swipeDismiss.postMessage();
        """.trimIndent())

        // An old update reaches the native stack after the tap. Its JS swap is rejected
        // because the active selection has moved on. The following close belongs to that update.
        compose.runOnIdle { stack.value = listOf(olderEvent) }
        compose.waitUntil(5_000) { bridge.callbacks.documentGeneration > generation }
        val closing = bridge.callbacks.documentGeneration
        compose.runOnIdle { stack.value = emptyList() }
        compose.waitUntil(5_000) { bridge.callbacks.documentGeneration != closing }
        assertEquals("A late close hid the new word", "true",
            evaluate(web, "!frameElement.inert && window.hoshiPopupGeneration === $generation"))

        compose.runOnIdle { stack.value = listOf(selected) }
        compose.waitUntil(5_000) { evaluate(web, "window.earlyEntry !== 'pending'") == "true" }
        assertEquals("The first request must reach the selected word", "\"見る\"", evaluate(web, "window.earlyEntry"))
        assertEquals("Adoption must preserve the already visible row", "true",
            evaluate(web, "window.keptTapRow"))
        compose.waitUntil(5_000) { stack.value.isEmpty() }
    }

    @Test fun aSupersededFirstCardStillLeavesTheDictionaryStylesForTheNextOne() {
        val (stack, web) = openSwitchFixture()
        evaluate(web, "parent.hoshiSelection = {selection:{mangaSelectionSequence:2},highlightSelection() {}}")
        fun styled(word: String, sequence: Long): LookupPopupItem {
            val item = switchItem(word, 75.0, false)
            return item.copy(state = item.state.copy(
                dictionaryStyles = mapOf("Test" to "span { color: red }"),
                selection = item.state.selection.copy(mangaSelectionSequence = sequence),
            ))
        }
        // The page has already moved on to the second word when the first card arrives.
        compose.runOnIdle { stack.value = listOf(styled("古", 1)) }
        compose.runOnIdle { stack.value = listOf(styled("新", 2)) }
        compose.waitUntil(5_000) { evaluate(web, "document.querySelector('.expression')?.textContent") == "\"新\"" }
        assertEquals("\"span { color: red }\"", evaluate(web, "window.dictionaryStyles.Test"))
    }

    @Test fun retiredSelectionCannotSendRequestsWhileNativeStillOwnsTheOldWord() {
        val (_, web) = openSwitchFixture()
        val result = evaluate(web, """
            (() => {
                const surface = parent.hoshiMangaDictionary;
                const generation = window.hoshiPopupGeneration;
                const visibleEntry = surface.native.getEntry(0, generation);
                surface.discardSelection();
                surface.presentTap([]);
                const lateEntry = surface.native.getEntry(0, generation);
                return [JSON.parse(visibleEntry).expression, lateEntry];
            })()
        """.trimIndent())
        assertEquals("""["先",null]""", result)
    }

    @Test fun completeTapSurvivesALateDismissAndAMissCannotResurrectThePreviousWord() {
        val (_, web) = openSwitchFixture()
        val snapshots = evaluate(web, """
            (() => {
                const surface = parent.hoshiMangaDictionary;
                const old = window.hoshiPopupGeneration;
                const term = {...window.lookupEntries[0],expression:'見る',reading:'みる',
                    glossaries: [{dictionary:'Test',content:'to see',termTags:'',definitionTags:''}]};
                const width = frameElement.getBoundingClientRect().width;
                parent.hoshiSelection = {selection:{mangaSelectionSequence:2},highlightSelection() {}};
                surface.discardSelection();
                surface.presentTap([old+1,1,term,null,1,1,width,20,20,240,2,2]);
                function snapshot() {
                    if (frameElement.inert || frameElement.style.visibility !== 'visible') return 'hidden';
                    const word = document.querySelector('.expression').cloneNode(true);
                    word.querySelectorAll('rt').forEach(rt => rt.remove());
                    return word.textContent + ' ' + document.querySelector('.glossary-content').textContent;
                }
                const atTap = snapshot();
                surface.close(old,old+5);
                surface.adopt(old+1,width,20,20,240);
                const afterClose = snapshot();
                parent.hoshiSelection.selection.mangaSelectionSequence = 3;
                surface.discardSelection();
                surface.presentTap([]);
                webkit.messageHandlers.contentReady.postMessage([]);
                surface.presentTap([old+6,1,term,null,1,1,width,20,20,240,2,2]);
                return [atTap,afterClose,snapshot()];
            })()
        """.trimIndent())
        assertEquals("""["見る to see","見る to see","hidden"]""", snapshots)
    }

    @Test fun aPendingDefinitionFontCannotExposeAnIncompleteOrSupersededCard() {
        val (stack, web) = openSwitchFixture()
        val latest = switchItem("本", 290.0, true)
        evaluate(web, """
            window.oldRect = JSON.stringify(frameElement.getBoundingClientRect());
            window.oldGeneration = window.hoshiPopupGeneration;
            window.fontDone = new Promise(resolve => { window.finishFont = resolve; });
            const fonts = new Set([{status:'loading'}]);
            const css = document.createElement('style');
            css.textContent = '.glossary-content { font-family: DelayedGlossary }';
            document.head.appendChild(css);
            fonts.check = (font, text) => !(font.includes('DelayedGlossary') && text.includes('本'));
            fonts.load = () => { window.waitingForFont = true; return fontDone; };
            Object.defineProperty(document, 'fonts', {value:fonts, configurable:true});
        """.trimIndent())
        compose.runOnIdle { stack.value = listOf(latest) }
        compose.waitUntil(5_000) { evaluate(web, "window.waitingForFont === true") == "true" }
        assertEquals("The old word and the unfinished card must both be absent", "true", evaluate(web, """
            (() => {
                parent.hoshiMangaDictionary.close(oldGeneration,window.hoshiPopupGeneration + 5);
                return frameElement.inert && frameElement.getAttribute('aria-hidden') === 'true' &&
                    frameElement.style.pointerEvents === 'none' && frameElement.style.visibility === 'hidden' &&
                    document.querySelector('.expression').textContent === '本' &&
                    !document.body.textContent.includes('先');
            })()
        """.trimIndent()))
        // A later tap wins even if the original font completes several frames afterwards.
        val newest = switchItem("猫", 250.0, true)
        compose.runOnIdle { stack.value = listOf(newest) }
        compose.waitUntil(5_000) { evaluate(web, "frameElement.style.visibility === 'visible' && window.lookupEntries[0]?.expression === '猫'") == "true" }
        evaluate(web, "finishFont(); window.fontDone.then(() => window.fontSettled = true)")
        compose.waitUntil(5_000) { evaluate(web, """
            window.fontSettled && !frameElement.inert && frameElement.style.pointerEvents === 'auto' &&
            !frameElement.hasAttribute('aria-hidden') && document.querySelector('.expression').textContent === '猫' &&
            JSON.stringify(frameElement.getBoundingClientRect()) !== oldRect
        """.trimIndent()) == "true" }
    }

    @Composable
    private fun TestPage(
        embedded: Boolean,
        modifier: Modifier,
        pageWeb: AtomicReference<WebView>,
        content: @Composable (MangaPopupPage?) -> Unit,
    ) {
        Box(modifier) {
            if (embedded) {
                val bridge = remember { MangaPopupBridge() }
                var page by remember { mutableStateOf<MangaPopupPage?>(null) }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            addJavascriptInterface(bridge, "HoshiPopup")
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, url: String?) {
                                    pageWeb.set(view)
                                    page = MangaPopupPage(view, 1L, bridge)
                                }
                            }
                            loadDataWithBaseURL("https://hoshi.local/manga/", """
                                <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                                <style>body{margin:0;min-height:100vh;background:white}</style>
                                <script>
                                window.hoshiMangaLoadSequence=1;window.pageTapCount=0;
                                addEventListener('click',()=>window.pageTapCount++);
                                </script>
                            """.trimIndent(), "text/html", "UTF-8", null)
                        }
                    },
                    onRelease = { it.destroy() },
                    update = {},
                )
                page?.let { content(it) }
            } else content(null)
        }
    }

    private fun evaluate(web: WebView, expression: String): String {
        val result = AtomicReference<String>()
        val done = CountDownLatch(1)
        val script = "(document.getElementById('hoshi-manga-dictionary')?.contentWindow ?? window).eval(" + JSONObject.quote(expression) + ")"
        compose.runOnUiThread { web.evaluateJavascript(script) { result.set(it); done.countDown() } }
        assertTrue("WebView evaluation timed out", done.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    @Test fun queuedMessagesCannotRevealOrActOnAReplacementWord() {
        val received = mutableListOf<String>()
        lateinit var web: PopupActionButtonWebView
        lateinit var bridge: PopupWebViewBridge
        compose.runOnIdle {
            web = PopupActionButtonWebView(compose.activity)
            val holder = PopupWebViewCallbackHolder(PopupWebViewCallbacks(
                onContentReady = { received += "ready" },
                onSwipeDismiss = { received += "dismiss" },
                onPlayWordAudio = { url, _ -> received += url },
                onMineEntry = { body, _ -> received += JSONObject(body).getString("expression") },
            ), 1)
            bridge = PopupWebViewBridge(web, holder)
            fun send(generation: Int, word: String) {
                bridge.postMessage("""{"name":"contentReady","documentGeneration":$generation,"body":[]}""")
                bridge.postMessage("""{"name":"swipeDismiss","documentGeneration":$generation}""")
                bridge.postMessage("""{"name":"playWordAudio","documentGeneration":$generation,"body":{"url":"audio-$word"}}""")
                bridge.postMessage("""{"name":"mineEntry","documentGeneration":$generation,"id":"1","body":{"expression":"$word"}}""")
            }
            send(1, "先")
            holder.replaceDocument(generation = 2)
            send(1, "古") // a late message after the old visible result has already been removed
            send(2, "今")
        }
        compose.runOnIdle {
            try {
                assertEquals(listOf("ready", "dismiss", "audio-今", "今"), received)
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
