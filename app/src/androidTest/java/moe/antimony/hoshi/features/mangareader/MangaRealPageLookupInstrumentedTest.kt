package moe.antimony.hoshi.features.mangareader

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.tapWindowAt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MangaRealPageLookupInstrumentedTest : MangaReaderTestHost() {
    /** Opt-in real-volume smoke test. Supply the volume sidecar, page image and JMdict in cache/lookup-qa. */
    @Test
    fun tapInflectedWordOnYotsubaPage205() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realMangaLookup") == "true")
        val activity = compose.activity
        val root = File(activity.cacheDir, "lookup-qa")
        val dictionary = (activity.application as HoshiApplication).appContainer.dictionaryRepository
        if (dictionary.loadDictionaries(DictionaryType.Term).isEmpty()) {
            root.resolve("JMdict_english.zip").inputStream().use { dictionary.importDictionary(it, lowRamImport = true) }
        }
        val opened = mountReader(realBook = root, initialPage = 204)
        compose.runOnIdle { opened.value = true }
        val decor = activity.window.decorView
        compose.onNodeWithTag("manga-reader-surface").assertExists()
        val reader = compose.runOnUiThread { requireNotNull(findWebView(decor)) }
        compose.waitUntil(15_000) { compose.runOnUiThread { reader.isMangaPageReady() } }
        fun tapRange(word: String? = null): Long {
            val expression = if (word != null) {
                """const walk = document.createTreeWalker(box.querySelector('p'), NodeFilter.SHOW_TEXT);
                    let node;
                    while ((node = walk.nextNode())) {
                        if (node.parentElement.closest('rt')) continue;
                        const index = node.textContent.indexOf(${JSONObject.quote(word)});
                        if (index < 0) continue;
                        const range = document.createRange();
                        range.setStart(node,index); range.setEnd(node,index+1);
                        rect = range.getBoundingClientRect(); break;
                    }"""
            } else "rect = box.getBoundingClientRect();"
            val point = JSONArray(evaluate(reader, """
                (() => {
                    const box = document.querySelector('[data-hoshi-block="p204b7"]');
                    let rect;
                    $expression
                    return [(rect.left+rect.width/2)/innerWidth,(rect.top+rect.height/2)/innerHeight];
                })()
            """.trimIndent()))
            return tapWindowAt(reader, point.getDouble(0), point.getDouble(1))
        }
        tapRange()
        compose.waitUntil(10_000) { evaluate(reader, """!!document.querySelector('[data-hoshi-block="p204b7"].revealed')""") == "true" }
        SystemClock.sleep(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val before = automation.takeScreenshot()
        val firstTapNs = tapRange("来")
        val iframe = "document.getElementById('hoshi-manga-dictionary')"
        fun shownWord(): String = evaluate(reader, """
            (() => {
                const doc = $iframe?.contentDocument;
                if (doc?.documentElement.dataset.hoshiWarm !== 'shown') return null;
                return doc.defaultView.lookupEntries?.[0]?.expression;
            })()
        """.trimIndent())
        compose.waitUntil(15_000) { shownWord() == "\"来る\"" }
        val first = JSONArray(evaluate(reader, """
            (() => {
                const frame = $iframe;
                const card = frame.contentDocument;
                const expr = card.querySelector('.expression');
                const base = expr.cloneNode(true);
                base.querySelectorAll('rt').forEach(rt => rt.remove());
                return [base.textContent,expr.querySelector('rt')?.textContent,
                    card.querySelector('.glossary-content')?.textContent];
            })()
        """.trimIndent()))
        assertEquals("first visible headword", "来る", first.getString(0))
        assertEquals("first visible reading", "く", first.getString(1))
        assertTrue("first visible definition: $first", first.getString(2).contains("come", ignoreCase = true))
        val normalized = JSONArray(evaluate(reader, """
            (() => {
                const frame = $iframe;
                const card = frame.contentDocument;
                const rect = frame.getBoundingClientRect();
                const normalized = (x,y,w,h) => [x/innerWidth,y/innerHeight,(x+w)/innerWidth,(y+h)/innerHeight];
                const result = [normalized(rect.x, rect.y, rect.width, rect.height)];
                for (const kind of ['audio','mine']) {
                    const slot = card.querySelector(`button[data-entry-index="0"][data-kind="${'$'}{kind}"]`).getBoundingClientRect();
                    result.push(normalized(rect.x + slot.x, rect.y + slot.y, slot.width, slot.height));
                }
                return result;
            })()
        """.trimIndent()))
        val (bounds, audio, anki) = compose.runOnUiThread {
            val origin = IntArray(2)
            reader.getLocationOnScreen(origin)
            List(normalized.length()) { index ->
                val rect = normalized.getJSONArray(index)
                android.graphics.Rect(
                    origin[0] + (rect.getDouble(0) * reader.width).toInt(),
                    origin[1] + (rect.getDouble(1) * reader.height).toInt(),
                    origin[0] + (rect.getDouble(2) * reader.width).toInt(),
                    origin[1] + (rect.getDouble(3) * reader.height).toInt(),
                )
            }
        }
        var firstPaint: Bitmap? = null
        try {
            // The compositor can still return the prior screen even when the WebView DOM is ready.
            // Wait until the actual card area visibly replaces the underlying manga.
            compose.waitUntil(5_000) {
                val frame = automation.takeScreenshot()
                try {
                    var changed = 0
                    for (ix in 1..10) for (iy in 1..10) {
                        val x = bounds.left + ix * bounds.width() / 11
                        val y = bounds.top + iy * bounds.height() / 11
                        if (abs(Color.red(before.getPixel(x, y)) - Color.red(frame.getPixel(x, y))) > 30) changed++
                    }
                    if (changed < 8) return@waitUntil false
                    android.util.Log.i("HoshiLookupQA", "word=来る touchDownElapsedNs=$firstTapNs frameCapturedElapsedNs=${SystemClock.elapsedRealtimeNanos()} cardScreenPx=$bounds")
                    firstPaint = frame
                    true
                } finally { if (frame !== firstPaint) frame.recycle() }
            }
            val captured = requireNotNull(firstPaint)
            for ((label, rect) in listOf("Audio" to audio, "Anki" to anki)) {
                assertTrue("$label must stay inside the first card", bounds.contains(rect))
                val ink = (rect.top + 2 until rect.bottom - 2 step 2).sumOf { y ->
                    (rect.left + 2 until rect.right - 2 step 2).count { x -> Color.red(captured.getPixel(x, y)) < 185 }
                }
                assertTrue("$label glyph was missing on first paint", ink > 8)
            }
            root.resolve("first.png").outputStream().use { captured.compress(Bitmap.CompressFormat.PNG, 100, it) }
            // Compare the first sampled card with its settled word, buttons and glossary.
            SystemClock.sleep(650)
            val settled = automation.takeScreenshot()
            try {
                root.resolve("after.png").outputStream().use { settled.compress(Bitmap.CompressFormat.PNG, 100, it) }
                fun assertSameInk(label: String, top: Int, bottom: Int) {
                    var ink = 0
                    var different = 0
                    for (y in top until bottom step 2) {
                        for (x in bounds.left + 3 until bounds.right - 3 step 2) {
                            val initial = Color.red(captured.getPixel(x, y)) < 160
                            val final = Color.red(settled.getPixel(x, y)) < 160
                            if (initial || final) ink++
                            if (initial != final) different++
                        }
                    }
                    assertTrue("$label moved between first paint and settled card ($different of $ink ink pixels)",
                        ink > 40 && different < ink * 0.2)
                }
                val split = bounds.top + bounds.height() / 3
                assertSameInk("Headword, reading and buttons", bounds.top + 3, split)
                assertSameInk("First definition", split, bounds.top + bounds.height() * 3 / 4)
            } finally { settled.recycle() }
        } finally {
            firstPaint?.recycle()
            before.recycle()
        }
        // The tappable OCR remains in the manga document alongside the first open card.
        // A second physical tap on that same bubble must present the next entry in-place.
        val documentOrigin = evaluate(reader, "$iframe.contentWindow.performance.timeOrigin")
        evaluate(reader, """
            window.switchFrames = [];
            document.addEventListener('click', () => {
                const surface = $iframe;
                const doc = surface.contentDocument;
                const headword = doc.querySelector('.expression')?.cloneNode(true);
                headword?.querySelectorAll('rt').forEach(node => node.remove());
                window.switchFrames.push([surface.style.visibility, headword?.textContent,
                    !!doc.querySelector('.glossary-content')?.textContent,
                    !!doc.querySelector('[data-kind="audio"]'), !!doc.querySelector('[data-kind="mine"]')]);
            });
        """.trimIndent())
        tapRange("兄")
        compose.waitUntil(5_000) { shownWord() == "\"兄ちゃん\"" }
        assertEquals(documentOrigin, evaluate(reader, "$iframe.contentWindow.performance.timeOrigin"))
        tapRange("来")
        compose.waitUntil(5_000) { shownWord() == "\"来る\"" }
        assertEquals("Each accepted tap must already contain the complete new definition before the next paint",
            """[["visible","兄ちゃん",true,true,true],["visible","来る",true,true,true]]""", evaluate(reader, "window.switchFrames"))
        assertEquals(documentOrigin, evaluate(reader, "$iframe.contentWindow.performance.timeOrigin"))

        // A media read or dictionary rebuild can hold this exact JNI monitor. Even then, the
        // next tap must finish handling input and retire the old card before the lock is released.
        synchronized(de.manhhao.hoshi.HoshiDicts) {
            tapRange("兄")
            compose.waitUntil(3_000) { evaluate(reader, "window.switchFrames.length") == "3" }
            assertEquals("A busy lookup must immediately hide the retired word",
                "true", evaluate(reader, "$iframe.inert && $iframe.style.visibility === 'hidden'"))
        }
        compose.waitUntil(5_000) { shownWord() == "\"兄ちゃん\"" }
        assertEquals(documentOrigin, evaluate(reader, "$iframe.contentWindow.performance.timeOrigin"))

        // Dismiss, reveal the bubble again and look up a word using the same prepared reader.
        tapWindowAt(reader, 0.48, 0.20)
        compose.waitUntil(3_000) { evaluate(reader, "$iframe.inert") == "true" }
        tapRange()
        compose.waitUntil(3_000) { evaluate(reader, """!!document.querySelector('[data-hoshi-block="p204b7"].revealed')""") == "true" }
        tapRange("来")
        compose.waitUntil(5_000) { shownWord() == "\"来る\"" }
        assertEquals(documentOrigin, evaluate(reader, "$iframe.contentWindow.performance.timeOrigin"))
        assertEquals("""["visible","来る",true,true,true]""", evaluate(reader, "window.switchFrames.at(-1)"))


    }
}
