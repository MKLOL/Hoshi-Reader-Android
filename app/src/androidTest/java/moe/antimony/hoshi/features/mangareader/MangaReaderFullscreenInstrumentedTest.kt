package moe.antimony.hoshi.features.mangareader

import android.app.Dialog
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.manhhao.hoshi.HoshiDicts
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.navigation.MangaReaderRouteDestination
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.mokuro.MokuroPage
import moe.antimony.hoshi.mokuro.MokuroTextBox
import moe.antimony.hoshi.skipFullScreenHint
import moe.antimony.hoshi.swipeWindowAcross
import moe.antimony.hoshi.tapWindowAt
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MangaReaderFullscreenInstrumentedTest : MangaReaderTestHost() {
    @Test
    fun resumingMangaUsesTheSyncedPageForDisplayAndTheNextTurn() {
        val activity = compose.activity
        val container = (activity.application as HoshiApplication).appContainer
        val repo = container.bookRepository
        val id = UUID.randomUUID().toString()
        val root = runBlocking {
            val root = repo.createBookDirectory(id)
            repo.saveMetadata(root, BookMetadata(id, "Resume test", null, id, 0.0, id))
            val image = Bitmap.createBitmap(48, 64, Bitmap.Config.ARGB_8888)
            try {
                root.resolve("page.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { image.recycle() }
            val pages = (1..40).joinToString(",") { """{"img_width":48,"img_height":64,"img_path":"page.png","blocks":[]}""" }
            root.resolve("mokuro.json").writeText("""{"title":"Resume test","pages":[$pages]}""")
            repo.saveBookmark(root, Bookmark(28, 0.0, 29, 800_000_000.0))
            root
        }
        var handleKey: ((KeyEvent) -> Boolean)? = null
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MangaReaderRouteDestination(id, ReaderSettings(), {}, { handleKey = it }, {}, {})
            }
        }
        fun expectPage(index: Int) = compose.waitUntil(10_000) {
            val reader = compose.runOnUiThread { findWebView(activity.window.decorView) } ?: return@waitUntil false
            pageDimensions(reader)?.optInt(0) == index
        }
        expectPage(28)
        val original = compose.runOnUiThread { requireNotNull(findWebView(activity.window.decorView)) }
        val next = activity.getString(R.string.manga_reader_next_page)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        // A newer timestamp for the same page must preserve the WebView and its live state.
        runBlocking { repo.saveBookmark(root, Bookmark(28, 0.0, 29, 800_000_050.0)) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasContentDescription(next) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        assertSame(original, compose.runOnUiThread { findWebView(activity.window.decorView) })
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking { repo.saveBookmark(root, Bookmark(35, 0.0, 36, 800_000_100.0)) }
        var keyConsumed = false
        compose.runOnUiThread {
            activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    keyConsumed = handleKey?.invoke(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)) == true
                }
            })
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        expectPage(35)
        assertTrue("The stale hardware turn was intercepted on resume", keyConsumed)
        compose.onNodeWithContentDescription(activity.getString(R.string.manga_reader_next_page)).performClick()
        expectPage(36)
        compose.waitUntil(5_000) { runBlocking { repo.loadBookmark(root)?.chapterIndex } == 36 }
    }

    @Test
    fun rapidDictionaryTapsKeepThePaintedDefinitionAndHighlightTogether() = verifyDictionaryTaps(stylus = false)

    @Test
    fun penRevealsBubbleAndChangesWordsAfterDictionaryPrewarms() = verifyDictionaryTaps(stylus = true)

    private fun verifyDictionaryTaps(stylus: Boolean) {
        val dictionary = (compose.activity.application as HoshiApplication).appContainer.dictionaryRepository
        val title = "Popup handoff ${UUID.randomUUID()}"
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                fun file(name: String, value: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
                file("index.json", """{"title":"$title","format":3,"revision":"1"}""")
                file("term_bank_1.json", """[["猫甲","ねここう","","",1,["definition 猫甲"],1,""],
                    ["鳥丙","とりへい","","",1,["definition 鳥丙"],2,""],
                    ["犬乙","いぬおつ","","",1,["definition 犬乙"],3,""]]""")
            }
        }
        skipFullScreenHint()
        try {
            dictionary.importDictionary(archive.toByteArray().inputStream(), lowRamImport = true)
            val box = MokuroTextBox(210, 1010, 55, 380, 28, true, listOf("猫甲。鳥丙。犬乙。"), blockIndex = 0)
            // Keep the second target outside the dictionary card to the right of the first.
            val other = MokuroTextBox(90, 250, 55, 250, 28, true, listOf("犬乙。"), blockIndex = 1)
            val opened = mountReader(initialPage = 0, fixturePage = MokuroPage(0, "page.png", 800, 1600, listOf(box, other)))
            compose.runOnIdle { opened.value = true }
            compose.onNodeWithTag("manga-reader-surface").assertExists()
            val reader = compose.runOnUiThread { requireNotNull(findWebView(compose.activity.window.decorView)) }
            compose.waitUntil(10_000) { compose.runOnUiThread { reader.isMangaPageReady() } }
            val selector = "[data-hoshi-block='p0b0']"
            if (stylus) {
                // Early taps can bypass the overlay entirely. Wait for the hidden card to be attached.
                compose.waitUntil(5_000) {
                    evaluate(reader, "!!document.getElementById('hoshi-manga-dictionary')") == "true"
                }
                evaluate(reader, """
                    window.contacts = [];
                    document.addEventListener('pointerdown', e => contacts.push(e.pointerType), true);
                """.trimIndent())
            }
            if (stylus) compose.onNodeWithTag("manga-page-indicator").performClick()
            tapMangaBox(reader, selector, stylus = stylus)
            compose.waitUntil(3_000) { evaluate(reader, "!!document.querySelector('.ocr-box.revealed')") == "true" }
            if (!stylus) SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
            evaluate(reader, """
                window.popupFrame = () => {
                    const surface = document.getElementById('hoshi-manga-dictionary');
                    const doc = surface?.contentDocument;
                    const visible = !!surface && surface.style.visibility === 'visible';
                    const highlight = [...(CSS.highlights?.get('hoshi-selection') ?? [])].map(r => r.toString()).join('');
                    const headword = doc?.querySelector('.expression')?.cloneNode(true);
                    headword?.querySelectorAll('rt').forEach(rt => rt.remove());
                    return [visible, surface?.inert, headword?.textContent, highlight, doc?.querySelector('.glossary-content')?.textContent];
                };
                window.showsWord = word => {
                    const [visible,inert,headword,highlight,gloss] = popupFrame();
                    return visible && !inert && headword === word && highlight === word && gloss.includes('definition '+word);
                };
            """.trimIndent())
            fun tapAndWait(word: String) {
                tapMangaBox(reader, selector, word.take(1), stylus)
                try {
                    compose.waitUntil(5_000) { evaluate(reader, "showsWord('$word')") == "true" }
                } catch (e: ComposeTimeoutException) {
                    throw AssertionError("Timed out waiting for $word, observed " + evaluate(reader, "popupFrame()"), e)
                }
            }
            // Open the surface first, then prepare both words through its persistent tap bridge.
            tapAndWait("猫甲")
            tapAndWait("犬乙")
            if (stylus) {
                tapMangaBox(reader, "[data-hoshi-block='p0b1']", stylus = true)
                compose.waitUntil(3_000) {
                    evaluate(reader, "!!document.querySelector('[data-hoshi-block=p0b1].revealed') && !popupFrame()[0]") == "true"
                }
                compose.onNodeWithTag("manga-page-indicator").assertDoesNotExist()
                tapWindowAt(reader, 0.25, 0.4, stylus = true)
                compose.waitUntil(3_000) {
                    evaluate(reader, "!document.querySelector('.ocr-box.revealed') && !popupFrame()[0] && !popupFrame()[3]") == "true"
                }
                compose.waitUntil(3_000) { compose.onAllNodesWithTag("manga-page-indicator").fetchSemanticsNodes().isNotEmpty() }
                tapMangaBox(reader, selector)
                compose.waitUntil(3_000) { evaluate(reader, "!!document.querySelector('.ocr-box.revealed')") == "true" }
                assertEquals(
                    "Each tip or finger contact should reach the page once, including with the card open",
                    "pen,pen,pen,pen,pen,touch",
                    evaluate(reader, "contacts.join(',')").trim('"'),
                )
                swipeWindowAcross(reader, right = true)
                compose.waitUntil(10_000) { compose.runOnUiThread { reader.readyMangaPageIndex() == 1 } }
                compose.waitForIdle()
                tapMangaBox(reader, "[data-hoshi-block='p1b0']", stylus = true)
                compose.waitUntil(3_000) {
                    evaluate(reader, """!!document.querySelector('[data-hoshi-block="p1b0"].revealed')""") == "true"
                }
                return
            }
            tapAndWait("猫甲")
            evaluate(reader, """
                window.tapFrames = [];
                document.addEventListener('click', () => tapFrames.push(popupFrame()));
            """.trimIndent())
            synchronized(HoshiDicts) {
                tapMangaBox(reader, selector, "鳥")
                compose.waitUntil(3_000) {
                    evaluate(reader, "(() => { const [visible,inert,,highlight] = popupFrame(); return !visible && inert && !highlight; })()") == "true"
                }
                tapAndWait("犬乙")
                assertEquals("The uncached tap clears both the old card and selection in its click handler", "true",
                    evaluate(reader, "tapFrames.length === 2 && !tapFrames[0][0] && tapFrames[0][1] && !tapFrames[0][3]"))
                assertEquals("The prepared tap commits the current word and highlight in its click handler", "true",
                    evaluate(reader, "tapFrames[1][0] && !tapFrames[1][1] && tapFrames[1][2] === '犬乙' && tapFrames[1][3] === '犬乙' && tapFrames[1][4].includes('definition 犬乙')"))
            }
            evaluate(reader, """
                window.switchFrames = [];
                requestAnimationFrame(function sample() {
                    switchFrames.push(showsWord('犬乙'));
                    if (switchFrames.length < 8) requestAnimationFrame(sample);
                });
            """.trimIndent())
            compose.waitUntil(3_000) { evaluate(reader, "switchFrames.length") == "8" }
            assertEquals("Late lookup changed the active word, highlight or definition",
                "true", evaluate(reader, "switchFrames.every(Boolean)"))
            fun back() {
                compose.waitForIdle()
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            }
            back()
            compose.waitUntil(3_000) { evaluate(reader, "!popupFrame()[0] && !popupFrame()[3]") == "true" }
            compose.runOnIdle { assertTrue("Back closes the card before the manga", opened.value) }
            back()
            compose.waitUntil(3_000) { !opened.value }
        } finally {
            dictionary.loadDictionaries(DictionaryType.Term).firstOrNull { it.index.title == title }?.let {
                dictionary.deleteDictionary(DictionaryType.Term, it.path.name)
            }
        }
    }

    @Test
    fun counterHidesControlsUntilAnEmptyTapOrBackWithoutReloadingThePage() {
        val opened = mountReader()
        compose.runOnIdle { opened.value = true }
        val decor = compose.activity.window.decorView
        waitForHiddenBars(decor)
        val reader = compose.runOnUiThread { requireNotNull(findWebView(decor)) }
        val document = assertFullWindowPage(reader).getLong(9)
        val counter = compose.onNodeWithTag("manga-page-indicator")
        val close = compose.onNodeWithContentDescription(compose.activity.getString(R.string.manga_reader_close))
        val bottom = counter.fetchSemanticsNode().boundsInWindow.bottom
        assertEquals(14f, (decor.height - bottom) / decor.resources.displayMetrics.density, 1f)
        counter.performClick()
        close.assertDoesNotExist()
        counter.assertDoesNotExist()
        tapWindowAt(reader, 0.5, 0.5)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("manga-page-indicator").fetchSemanticsNodes().isNotEmpty() }
        close.assertExists()
        counter.performClick()
        counter.assertDoesNotExist()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        close.assertExists()
        counter.assertExists()
        assertTrue(opened.value)
        assertEquals(document, assertFullWindowPage(reader).getLong(9))
    }

    @Test
    fun firstPageFillsWindowWhileSystemBarsStayVisible() {
        val opened = mountReader(immersive = false)
        val decor = compose.activity.window.decorView
        val bars = WindowInsetsCompat.Type.systemBars()
        compose.runOnUiThread { WindowCompat.getInsetsController(compose.activity.window, decor).show(bars) }
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(decor)?.let { it.getInsets(bars) != Insets.NONE } == true
            }
        }
        compose.runOnIdle { opened.value = true }
        compose.onNodeWithTag("manga-reader-surface").assertExists()
        val reader = compose.runOnUiThread { requireNotNull(findWebView(decor)) }
        val first = assertFullWindowPage(reader)
        compose.runOnUiThread {
            assertTrue("the system bars must still be visible while the page draws",
                requireNotNull(ViewCompat.getRootWindowInsets(decor)).getInsets(bars) != Insets.NONE)
            WindowCompat.getInsetsController(compose.activity.window, decor).hide(bars)
        }
        waitForHiddenBars(decor)
        compose.waitForIdle()
        assertEquals("hiding system bars must keep the same page document", first.getLong(9), assertFullWindowPage(reader).getLong(9))
    }

    @Test
    fun topButtonsUseTheFreeCornersAndLeaveTheArtworkFullSize() {
        val opened = mountReader()
        compose.runOnIdle { opened.value = true }
        val decor = compose.activity.window.decorView
        waitForHiddenBars(decor)
        val reader = compose.runOnUiThread { requireNotNull(findWebView(decor)) }
        assertFullWindowPage(reader)
        val cutouts = compose.runOnUiThread { ViewCompat.getRootWindowInsets(decor)?.displayCutout?.boundingRects.orEmpty() }
        val origin = IntArray(2).also { reader.getLocationInWindow(it) }
        for (label in listOf(R.string.manga_reader_close, R.string.manga_reader_more_options)) {
            val bounds = compose.onNodeWithContentDescription(compose.activity.getString(label)).fetchSemanticsNode().boundsInWindow
            val blocking = cutouts.filter { it.left < bounds.right && it.right > bounds.left && it.top < origin[1] + reader.height / 2 }
            val top = maxOf(origin[1], blocking.maxOfOrNull { it.bottom } ?: 0)
            assertTrue("button covers the cutout: $bounds vs $blocking", bounds.top >= top - 1)
            assertTrue("clear corner left unused: $bounds vs top=$top", bounds.top <= top + 12 * reader.resources.displayMetrics.density)
        }
    }

    @Test
    fun focusedReaderRehidesBarsShownWithoutWindowFocusChange() {
        val opened = mountReader()
        val activity = compose.activity
        val decor = activity.window.decorView
        val bars = WindowInsetsCompat.Type.systemBars()
        compose.runOnIdle { opened.value = true }
        compose.onNodeWithTag("manga-reader-surface").assertExists()
        val reader = compose.runOnUiThread { requireNotNull(findWebView(decor)) }
        waitForHiddenBars(decor)
        val first = assertFullWindowPage(reader)

        val visibleInsets = CountDownLatch(1)
        val observer = compose.runOnUiThread {
            View(activity).also { view ->
                ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
                    if (insets.getInsets(bars) != Insets.NONE) visibleInsets.countDown()
                    insets
                }
                activity.findViewById<ViewGroup>(android.R.id.content)
                    .addView(view, 0, FrameLayout.LayoutParams(1, 1))
                WindowCompat.getInsetsController(activity.window, decor).show(bars)
            }
        }
        try {
            assertTrue("the system must dispatch the late visible insets", visibleInsets.await(5, TimeUnit.SECONDS))
            waitForHiddenBars(decor)
            assertEquals("rehiding system bars must keep the same page document", first.getLong(9), assertFullWindowPage(reader).getLong(9))
        } finally {
            compose.runOnUiThread {
                activity.findViewById<ViewGroup>(android.R.id.content).removeView(observer)
            }
        }
    }

    @Test
    fun firstOpenFinishesFullscreenAfterAnotherWindowReturnsFocus() {
        val opened = mountReader()
        val activity = compose.activity
        val decor = activity.window.decorView
        val (initialStatus, initialNavigation) = compose.runOnIdle {
            requireNotNull(ViewCompat.getRootWindowInsets(decor)).let {
                it.isVisible(WindowInsetsCompat.Type.statusBars()) to it.isVisible(WindowInsetsCompat.Type.navigationBars())
            }
        }
        val dialog = compose.runOnIdle {
            Dialog(activity).apply {
                setContentView(TextView(activity).apply { text = "Temporary window" })
                show()
            }
        }
        try {
            compose.waitUntil(5_000) {
                compose.runOnUiThread { !decor.hasWindowFocus() && dialog.window?.decorView?.hasWindowFocus() == true }
            }
            compose.runOnIdle { opened.value = true }
            compose.onNodeWithTag("manga-reader-surface").assertExists()
            val reader = compose.runOnUiThread { requireNotNull(findWebView(decor)) }
            compose.runOnUiThread {
                // Model a late system-bar visibility request while the reader can't control the window.
                WindowCompat.getInsetsController(activity.window, decor).show(WindowInsetsCompat.Type.systemBars())
                dialog.dismiss()
            }

            compose.waitUntil(10_000) {
                compose.runOnUiThread {
                    val content = activity.findViewById<View>(android.R.id.content)
                    decor.hasWindowFocus() &&
                        ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars()) == Insets.NONE &&
                        reader.width == content.width && reader.height == content.height
                }
            }
            val (expectedWidth, expectedHeight) = compose.runOnUiThread {
                val density = reader.resources.displayMetrics.density
                reader.width / density to reader.height / density
            }
            compose.waitUntil(10_000) {
                val dimensions = pageDimensions(reader) ?: return@waitUntil false
                dimensions.getInt(0) == 1 &&
                    abs(dimensions.getDouble(1) - expectedWidth) <= 1 &&
                    abs(dimensions.getDouble(2) - expectedHeight) <= 1 &&
                    abs(dimensions.getDouble(3) - minOf(expectedHeight, expectedWidth * 3)) <= 1
            }
            compose.runOnUiThread { assertSame(reader, findWebView(decor)) }

            compose.onNodeWithContentDescription(activity.getString(R.string.manga_reader_close)).performClick()
            compose.onNodeWithTag("manga-reader-surface").assertDoesNotExist()
            compose.waitUntil(5_000) {
                compose.runOnUiThread {
                    ViewCompat.getRootWindowInsets(decor)?.let {
                        it.isVisible(WindowInsetsCompat.Type.statusBars()) == initialStatus &&
                            it.isVisible(WindowInsetsCompat.Type.navigationBars()) == initialNavigation
                    } == true
                }
            }
        } finally {
            compose.runOnUiThread { dialog.dismiss() }
        }
    }

    private fun waitForHiddenBars(decor: View) {
        compose.waitUntil(10_000) {
            compose.runOnUiThread {
                decor.hasWindowFocus() &&
                    ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars()) == Insets.NONE
            }
        }
    }

    private fun assertFullWindowPage(reader: WebView): JSONArray {
        compose.waitUntil(10_000) { compose.runOnUiThread { reader.isMangaPageReady() } }
        val (expectedWidth, expectedHeight) = compose.runOnUiThread {
            val content = compose.activity.findViewById<View>(android.R.id.content)
            assertSame(reader, findWebView(compose.activity.window.decorView))
            assertEquals("native surface width", content.width, reader.width)
            assertEquals("native surface height", content.height, reader.height)
            val readerOrigin = IntArray(2).also(reader::getLocationInWindow)
            val contentOrigin = IntArray(2).also(content::getLocationInWindow)
            assertArrayEquals("native surface origin", contentOrigin, readerOrigin)
            assertEquals("horizontal pan", 0, reader.scrollX)
            assertEquals("vertical pan", 0, reader.scrollY)
            val density = reader.resources.displayMetrics.density.toDouble()
            content.width / density to content.height / density
        }
        val dimensions = checkNotNull(pageDimensions(reader))
        val expectedImageHeight = minOf(expectedHeight, expectedWidth * 3)
        assertEquals("page number", 1, dimensions.getInt(0))
        assertEquals("DOM viewport width", expectedWidth, dimensions.getDouble(1), 1.0)
        assertEquals("DOM viewport height", expectedHeight, dimensions.getDouble(2), 1.0)
        assertEquals("fitted artwork height", expectedImageHeight, dimensions.getDouble(3), 1.0)
        assertEquals("fitted artwork width", expectedImageHeight / 3, dimensions.getDouble(4), 1.0)
        assertEquals("visual viewport scale", 1.0, dimensions.getDouble(5), 0.01)
        assertEquals("visual viewport width", expectedWidth, dimensions.getDouble(6), 1.0)
        assertEquals("visual viewport height", expectedHeight, dimensions.getDouble(7), 1.0)
        assertEquals("source artwork aspect ratio", 3.0, dimensions.getDouble(8), 0.01)
        return dimensions
    }

    private fun pageDimensions(reader: WebView): JSONArray? {
        val done = CountDownLatch(1)
        var result = "null"
        compose.runOnUiThread {
            reader.evaluateJavascript(
                """
                (() => {
                    const page = document.querySelector('.page');
                    const frame = page && page.querySelector('.frame');
                    const image = frame && frame.querySelector('img');
                    if (!image || !image.naturalWidth) return null;
                    const rect = page.getBoundingClientRect();
                    const artwork = image.getBoundingClientRect();
                    const viewport = window.visualViewport;
                    return [Number(frame.dataset.pageIndex), rect.width, rect.height, artwork.height, artwork.width,
                            viewport.scale, viewport.width, viewport.height, image.naturalHeight / image.naturalWidth,
                            window.hoshiMangaLoadSequence];
                })()
                """.trimIndent(),
            ) {
                result = it ?: "null"
                done.countDown()
            }
        }
        assertTrue("Page measurement timed out", done.await(5, TimeUnit.SECONDS))
        return result.takeUnless { it == "null" }?.let(::JSONArray)
    }

}
