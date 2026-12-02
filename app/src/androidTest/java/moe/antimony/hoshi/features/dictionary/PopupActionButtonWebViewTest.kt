package moe.antimony.hoshi.features.dictionary

import android.graphics.Rect
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class PopupActionButtonWebViewTest {
    @Test
    fun duplicateReplyUpdatesOnlyTheAffectedActionAndClearingAllowsTheSameFramesAgain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val view = PopupActionButtonWebView(instrumentation.targetContext)
            try {
                view.layout(0, 0, 400, 400)
                val audio = PopupButtonFrame(PopupButtonKind.Audio, 0, 10.0, 10.0, 28.0, 28.0)
                val mine = audio.copy(kind = PopupButtonKind.Mine, x = 44.0)
                view.updateActionButtonFrames(listOf(audio, mine))
                val audioButton = view.findViewWithTag<ImageView>(audio.key)
                val audioIcon = audioButton.drawable
                val mineButton = view.findViewWithTag<View>(mine.key)
                val left = mineButton.x
                val top = mineButton.y

                val duplicate = mine.copy(state = PopupButtonState.Duplicate, enabled = false)
                view.updateActionButtonFrames(listOf(audio, duplicate))
                assertSame(audioIcon, audioButton.drawable)
                assertFalse(mineButton.isEnabled)
                assertEquals(left, mineButton.x, 0f)
                assertEquals(top, mineButton.y, 0f)

                view.updateActionButtonFrames(listOf(audio))
                assertNull(view.findViewWithTag<View>(mine.key))
                view.clearActionButtons()
                view.updateActionButtonFrames(listOf(audio))
                assertNotNull(view.findViewWithTag<View>(audio.key))
            } finally {
                view.destroy()
            }
        }
    }

    @Test
    fun audioAndAnkiStayAtTheSameCornerAcrossHeadwordsAndActionStates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = LookupPopupAssets.load(instrumentation.targetContext)
        val loaded = CountDownLatch(1)
        val result = AtomicReference<String>()
        lateinit var webView: WebView
        instrumentation.runOnMainSync {
            webView = WebView(instrumentation.targetContext)
            webView.settings.javaScriptEnabled = true
            webView.layout(0, 0, 400, 400)
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript("JSON.stringify(window.geometry)") {
                        result.set(it)
                        loaded.countDown()
                    }
                }
            }
            webView.loadDataWithBaseURL(null, """
                <!doctype html><meta name="viewport" content="width=device-width">
                <style>${assets.popupCss}</style><body><script>${assets.popupJs}</script>
                <script>$testScript
                    verifyActionGeometry().then(result => { window.geometry = result; });
                </script>
            """.trimIndent(), "text/html", "UTF-8", null)
        }
        try {
            assertTrue("WebView did not render the action layout fixture", loaded.await(10, TimeUnit.SECONDS))
            val layouts = JSONArray(JSONTokener(result.get()).nextValue() as String)
            assertEquals(20, layouts.length())
            for (i in 0 until layouts.length()) {
                val buttons = layouts.getJSONArray(i)
                assertEquals(2, buttons.length())
                for (j in 0..1) {
                    val bounds = buttons.getJSONArray(j)
                    assertEquals("right inset, case $i button $j", if (j == 0) 34.0 else 0.0, bounds.getDouble(0), 0.1)
                    assertEquals("top inset, case $i button $j", 4.0, bounds.getDouble(1), 0.1)
                    assertEquals(28.0, bounds.getDouble(2), 0.1)
                    assertEquals(28.0, bounds.getDouble(3), 0.1)
                }
            }
        } finally {
            instrumentation.runOnMainSync { webView.destroy() }
        }
    }

    @Test
    fun popupWebViewClampsHorizontalScrollToZero() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        instrumentation.runOnMainSync {
            val webView: WebView = PopupActionButtonWebView(context)

            webView.scrollTo(50, 12)
            assertEquals(0, webView.scrollX)
            assertEquals(12, webView.scrollY)

            webView.scrollBy(40, 5)
            assertEquals(0, webView.scrollX)
            assertEquals(17, webView.scrollY)

            webView.destroy()
        }
    }

    @Test
    fun nativeButtonsUseContentCoordinatesAndScrollWithWebView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        instrumentation.runOnMainSync {
            val webView = PopupActionButtonWebView(context)
            webView.layout(0, 0, 360, 320)

            webView.updateActionButtonFrames(
                listOf(
                    PopupButtonFrame(
                        kind = PopupButtonKind.Audio,
                        entryIndex = 0,
                        x = 20.0,
                        y = 240.0,
                        width = 28.0,
                        height = 28.0,
                    ),
                ),
            )

            val button = webView.findViewWithTag<android.view.View>("audio-0")
            assertNotNull(button)
            val density = context.resources.displayMetrics.density
            assertEquals((20.0 * density).toFloat(), button.x, 0.5f)
            assertEquals((240.0 * density).toFloat(), button.y, 0.5f)
            assertEquals(ImageView.ScaleType.FIT_CENTER, (button as ImageView).scaleType)
            assertEquals(
                popupActionButtonIconPaddingPx(
                    width = (28.0 * density).toInt(),
                    height = (28.0 * density).toInt(),
                ),
                button.paddingLeft,
            )
            assertEquals(0, webView.scrollX)

            webView.scrollTo(0, (160 * density).toInt())
            assertEquals(0, webView.scrollX)
            assertEquals((160 * density).toInt(), webView.scrollY)
            assertEquals((240.0 * density).toFloat(), button.y, 0.5f)

            webView.destroy()
        }
    }

    @Test
    fun nativeButtonsClipToWebViewViewportWhenScrolledUnderPopupControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        instrumentation.runOnMainSync {
            val webView = PopupActionButtonWebView(context)
            webView.layout(0, 0, 360, 120)

            webView.updateActionButtonFrames(
                listOf(
                    PopupButtonFrame(
                        kind = PopupButtonKind.Audio,
                        entryIndex = 0,
                        x = 20.0,
                        y = 20.0,
                        width = 28.0,
                        height = 28.0,
                    ),
                ),
            )

            val density = context.resources.displayMetrics.density
            val button = webView.findViewWithTag<View>("audio-0")
            assertNotNull(button)

            webView.scrollTo(0, (30 * density).toInt())

            assertEquals(View.VISIBLE, button.visibility)
            assertEquals(
                Rect(
                    0,
                    (10 * density).toInt(),
                    (28 * density).toInt(),
                    (28 * density).toInt(),
                ),
                button.clipBounds,
            )

            webView.scrollTo(0, (60 * density).toInt())

            assertEquals(View.INVISIBLE, button.visibility)
            webView.destroy()
        }
    }

    @Test
    fun nativeButtonClickInvokesMatchingJavascriptEntryPoint() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val loaded = CountDownLatch(1)
        val clicked = CountDownLatch(1)

        lateinit var webView: PopupActionButtonWebView
        instrumentation.runOnMainSync {
            WebView.setWebContentsDebuggingEnabled(true)
            webView = PopupActionButtonWebView(context)
            webView.settings.javaScriptEnabled = true
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    loaded.countDown()
                }
            }
            webView.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun playEntryAudio(index: Int) {
                        if (index == 2) clicked.countDown()
                    }
                },
                "ButtonClickTest",
            )
            webView.layout(0, 0, 360, 320)
            webView.loadDataWithBaseURL(
                "https://hoshi.local/popup-button-test.html",
                """
                    <!DOCTYPE html>
                    <html>
                    <body>
                    <script>
                        function playEntryAudio(index) { ButtonClickTest.playEntryAudio(index); }
                    </script>
                    </body>
                    </html>
                """.trimIndent(),
                "text/html",
                "UTF-8",
                null,
            )
        }

        assertTrue(loaded.await(5, TimeUnit.SECONDS))

        instrumentation.runOnMainSync {
            webView.updateActionButtonFrames(
                listOf(
                    PopupButtonFrame(
                        kind = PopupButtonKind.Audio,
                        entryIndex = 2,
                        x = 20.0,
                        y = 20.0,
                        width = 28.0,
                        height = 28.0,
                    ),
                ),
            )
            webView.findViewWithTag<android.view.View>("audio-2").performClick()
        }

        assertTrue(clicked.await(2, TimeUnit.SECONDS))
        instrumentation.runOnMainSync { webView.destroy() }
    }
}

private val testScript = """
async function verifyActionGeometry() {
    const results = [];
    const viewport = document.createElement('div');
    viewport.style.width = '250px';
    document.body.append(viewport);
    window.audioSources = ['fixture'];
    let resolveDuplicate;
    window.webkit = {messageHandlers: {duplicateCheck: {
        postMessage: () => new Promise(resolve => { resolveDuplicate = resolve; }),
    }}};
    for (const native of [true, false]) {
        window.nativePopupButtons = native;
        for (const [expression, reading] of [
            ['かな', 'かな'],
            ['聞く', 'きく'],
            ['国際連合', 'こくさいれんごう'],
            ['あいうえお'.repeat(9), ''],
            ['W'.repeat(30), ''],
        ]) {
            const header = createEntryHeader({expression, reading}, 0);
            viewport.replaceChildren(header);
            const bounds = () => {
                const parent = header.getBoundingClientRect();
                return Array.from(header.querySelectorAll('.button-slot'), button => {
                    const rect = button.getBoundingClientRect();
                    return [parent.right - rect.right, rect.top - parent.top, rect.width, rect.height];
                });
            };
            results.push(bounds());
            resolveDuplicate(true);
            await Promise.resolve();
            updateButtonSlot(header.querySelector('[data-kind=audio]'), {state: 'error'});
            results.push(bounds());
        }
    }
    return results;
}
""".trimIndent()
