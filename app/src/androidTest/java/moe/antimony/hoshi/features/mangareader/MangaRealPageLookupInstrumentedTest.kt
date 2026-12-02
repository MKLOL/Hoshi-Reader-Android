package moe.antimony.hoshi.features.mangareader

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.features.dictionary.PopupActionButtonWebView
import org.json.JSONArray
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
        fun tapRange(revealed: Boolean) {
            val expression = if (revealed) {
                """const walk = document.createTreeWalker(box.querySelector('p'), NodeFilter.SHOW_TEXT);
                    let node;
                    while ((node = walk.nextNode())) {
                        if (node.parentElement.closest('rt')) continue;
                        const index = node.textContent.indexOf('来');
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
            val x = (point.getDouble(0) * reader.width).toFloat()
            val y = (point.getDouble(1) * reader.height).toFloat()
            compose.runOnUiThread {
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, x, y, 0)
                    try { reader.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
        }
        tapRange(false)
        compose.waitUntil(10_000) { evaluate(reader, """!!document.querySelector('[data-hoshi-block="p204b7"].revealed')""") == "true" }
        SystemClock.sleep(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val before = automation.takeScreenshot()
        val start = SystemClock.elapsedRealtime()
        tapRange(true)
        fun visiblePopup(view: View): WebView? {
            if (view.visibility != View.VISIBLE || view.alpha == 0f) return null
            if (view is PopupActionButtonWebView) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) visiblePopup(view.getChildAt(i))?.let { return it }
            return null
        }
        compose.waitUntil(15_000) { compose.runOnUiThread { visiblePopup(decor) != null } }
        val popup = compose.runOnUiThread { requireNotNull(visiblePopup(decor)) }
        val first = JSONArray(evaluate(popup, """
            (() => {
                const expr = document.querySelector('.expression');
                const base = expr.cloneNode(true);
                base.querySelectorAll('rt').forEach(rt => rt.remove());
                return [base.textContent,expr.querySelector('rt')?.textContent,
                    document.querySelector('.glossary-content')?.textContent];
            })()
        """.trimIndent()))
        assertEquals("first visible headword", "来る", first.getString(0))
        assertEquals("first visible reading", "く", first.getString(1))
        assertTrue("first visible definition: $first", first.getString(2).contains("come", ignoreCase = true))
        val bounds = android.graphics.Rect().also { compose.runOnUiThread { popup.getGlobalVisibleRect(it) } }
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
                    android.util.Log.i("HoshiLookupQA", "Tap to captured dictionary: ${SystemClock.elapsedRealtime() - start}ms")
                    firstPaint = frame
                    true
                } finally { if (frame !== firstPaint) frame.recycle() }
            }
            val captured = requireNotNull(firstPaint)
            val xRange = (bounds.left + bounds.width() * 3 / 4)..(bounds.right - 5)
            val yRange = (bounds.top + 4)..(bounds.top + bounds.height() / 5)
            val actionInk = yRange.step(2).sumOf { y ->
                xRange.step(2).count { x -> Color.red(captured.getPixel(x, y)) < 185 }
            }
            assertTrue("Audio and Anki should be visible at the top right on first paint", actionInk > 8)
            root.resolve("first.png").outputStream().use { captured.compress(Bitmap.CompressFormat.PNG, 100, it) }
            // Compare what the user saw first with the settled pixels, including native buttons.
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
    }
}
