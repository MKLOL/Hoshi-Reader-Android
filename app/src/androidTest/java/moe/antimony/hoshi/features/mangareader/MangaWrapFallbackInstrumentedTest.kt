package moe.antimony.hoshi.features.mangareader

import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.antimony.hoshi.mokuro.MokuroPage
import moe.antimony.hoshi.mokuro.MokuroTextBox
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies that the runtime wrap-fallback in [MangaPageHtml]'s `MANGA_TAP_HANDLER_SCRIPT`
 * actually promotes a known-broken horizontal bubble (mokuro mis-detected a tall narrow
 * box as horizontal) to a multi-row wrap layout, instead of leaving it as a tiny single-
 * row strip.
 *
 * Regression case: Yotsubato Vol 2 HD page 193 block 3, "なんだそりゃ" — 6 chars,
 * `vertical=false`, `font_size=137`, box 85×145. Before the fallback, the OCR plate
 * either rendered as a giant horizontal pill (~10x the box) or — after the parse-time
 * clamp — as a single-line strip too small to read. The fallback should detect that
 * wrapping has ample room at the configured font and apply `.wrap` without another size boost.
 *
 * This test loads the generated HTML in a real WebView, invokes the tap handler via
 * `evaluateJavascript` (no actual touch event needed — we just need the JS to run),
 * then reads back the bubble's `class` list and computed `font-size`. Pure JS unit
 * tests can't catch this because the wrap decision depends on real DOM measurement
 * (`scrollWidth`/`scrollHeight`), which only Chromium provides.
 */
@RunWith(AndroidJUnit4::class)
class MangaWrapFallbackInstrumentedTest {
    @Test
    fun previewHasExactlyTheNormalReaderPageAndTextGeometry() {
        val page = MokuroPage(0, "test.png", 400, 600, listOf(
            MokuroTextBox(315, 3, 70, 160, 21, true, listOf("学校で本を読む"), blockIndex = 1, originalFontSize = 12),
            MokuroTextBox(20, 250, 200, 100, 40, false, listOf("大きな文字"), originalFontSize = 40),
        ))
        for ((width, height) in listOf(400 to 800, 800 to 400)) {
            val states = listOf(false, true).map { preview ->
                val html = MangaPageHtml.build(page, "#fff", "", false, false, width, height,
                    enlargeSmallText = true, smallTextAmount = 75, smallTextThreshold = 40, textSizePreview = preview,
                    furigana = mapOf(1 to listOf(MangaFuriganaSpan(0, 2, "がっこう"))))
                runInWebView(html, viewport = width to height) { webView, done ->
                    webView.evaluateJavascript("""
                        (() => {
                          const boxes = [...document.querySelectorAll('.ocr-box')];
                          if ($preview) window.hoshiManga.revealPreview();
                          else boxes.forEach(b => {
                            window.hoshiManga.layoutReveal(b);
                            b.classList.add('revealed');
                          });
                          if (!boxes.every(b => b.classList.contains('revealed'))) return JSON.stringify('unrevealed boxes');
                          if (!boxes[0].querySelector('rt') || boxes[0].dataset.furiganaFitted !== '1') return JSON.stringify('unfitted ruby');
                          if ($preview && getComputedStyle(boxes[0].querySelector('.ocr-actions')).visibility !== 'hidden') {
                            return JSON.stringify('visible reader actions');
                          }
                          const rect = e => { const r = e.getBoundingClientRect(); return [r.x,r.y,r.width,r.height]; };
                          return JSON.stringify([innerWidth,innerHeight,...rect(document.querySelector('.frame')),
                            ...[...document.querySelectorAll('.ocr-box')].flatMap(b => [parseFloat(getComputedStyle(b).fontSize),...rect(b)])]);
                        })()
                    """) { raw -> done(JSONTokener(raw).nextValue().toString()) }
                }
            }
            assertTrue(states[0], states[0]?.startsWith("[") == true)
            assertEquals(states[0], states[1])
        }
    }

    @Test
    fun pagePreviewRevealsAllTextAtConfiguredSizesAndOriginalComparison() {
        val page = MokuroPage(0, "test.png", 400, 600, listOf(
            MokuroTextBox(20, 30, 200, 50, 21, false, listOf("学校"), originalFontSize = 12),
            MokuroTextBox(20, 150, 200, 80, 40, false, listOf("大きな文字"), originalFontSize = 40),
        ))
        for (enabled in listOf(true, false)) {
            val html = MangaPageHtml.build(page, "#fff", "", false, false, 400, 600,
                enlargeSmallText = enabled, smallTextAmount = 75, smallTextThreshold = 40, textSizePreview = true)
            val result = runInWebView(html) { webView, done ->
                webView.evaluateJavascript("""
                    JSON.stringify([...document.querySelectorAll('.ocr-box')].map(b => ({
                      revealed:b.classList.contains('revealed'), size:parseFloat(getComputedStyle(b).fontSize)
                    })))
                """) { raw -> done(JSONTokener(raw).nextValue().toString()) }
            }
            val boxes = org.json.JSONArray(result)
            assertTrue(boxes.getJSONObject(0).getBoolean("revealed"))
            assertTrue(boxes.getJSONObject(1).getBoolean("revealed"))
            assertEquals(if (enabled) 33.0 else 12.0, boxes.getJSONObject(0).getDouble("size"), 0.1)
            assertEquals(40.0, boxes.getJSONObject(1).getDouble("size"), 0.1)
        }
    }

    @Test
    fun disablingEnlargementRestoresOriginalGlyphSizeAndSkipsWrapBoost() {
        val page = MokuroPage(0, "test.png", 1000, 1000, listOf(
            MokuroTextBox(100, 100, 85, 145, 22, false, listOf("なんだそりゃ"), originalFontSize = 15),
        ))
        for (enabled in listOf(false, true)) {
            val html = MangaPageHtml.build(page, "#ffffff", "", false, false, 500, 500,
                enlargeSmallText = enabled)
            val result = runInWebView(html) { webView, done ->
                webView.evaluateJavascript("""
                    (function() {
                      var box = document.querySelector('.ocr-box');
                      var before = parseFloat(getComputedStyle(box).fontSize);
                      window.hoshiManga.tryWrapFallback(box);
                      return JSON.stringify({before:before,after:parseFloat(getComputedStyle(box).fontSize),wrapped:box.classList.contains('wrap')});
                    })();
                """.trimIndent()) { value -> done(JSONTokener(value).nextValue() as String) }
            }
            val state = JSONObject(requireNotNull(result))
            assertEquals(if (enabled) 11.0 else 7.5, state.getDouble("before"), 0.05)
            assertEquals(state.getDouble("before"), state.getDouble("after"), 0.05)
            if (!enabled) {
                assertEquals(7.5, state.getDouble("after"), 0.05)
                assertFalse(state.getBoolean("wrapped"))
            }
        }
    }

    @Test
    fun revealNeverAddsAHiddenGeometryBoostForZeroAmountOrAboveCutoff() {
        for ((amount, threshold) in listOf(0 to 60, 100 to 10, 58 to 51)) {
            val page = MokuroPage(0, "test.png", 1000, 1000, listOf(
                MokuroTextBox(100, 100, 180, 240, 22, false, listOf("文字"), originalFontSize = 15),
            ))
            val html = MangaPageHtml.build(page, "#ffffff", "", false, false, 500, 500,
                smallTextAmount = amount, smallTextThreshold = threshold)
            val result = runInWebView(html) { webView, done ->
                webView.evaluateJavascript("""
                    (function() {
                      var box = document.querySelector('.ocr-box');
                      var before = parseFloat(getComputedStyle(box).fontSize);
                      var r = box.getBoundingClientRect();
                      window.hoshiManga.handleTap(r.left + r.width / 2, r.top + r.height / 2, 16);
                      return JSON.stringify({before:before,after:parseFloat(getComputedStyle(box).fontSize),revealed:box.classList.contains('revealed')});
                    })();
                """.trimIndent()) { value -> done(JSONTokener(value).nextValue() as String) }
            }
            val state = JSONObject(requireNotNull(result))
            assertTrue(state.getBoolean("revealed"))
            assertEquals(state.getDouble("before"), state.getDouble("after"), 0.05)
        }
    }

    @Test
    fun fractionalFittingFontTerminatesAndPromotesWrap() {
        val state = runFractionalFontFallback(initialPx = 7.4)

        assertTrue("fitting font should promote wrapping: $state", state.getBoolean("wrapped"))
        assertTrue("wrapped text must fit its box: $state", state.getBoolean("fits"))
        assertEquals("reflow must preserve the configured font: $state", 7.4, state.getDouble("fontSize"), 0.01)
    }

    @Test
    fun fractionalOverflowingFontTerminatesAndKeepsOriginalPresentation() {
        val state = runFractionalFontFallback(initialPx = 14.8)

        assertFalse("smaller fitting text must not promote wrapping: $state", state.getBoolean("wrapped"))
        assertEquals("original font should be restored: $state", 14.8, state.getDouble("fontSize"), 0.01)
    }

    @Test
    fun wrapFallbackPromotesMisTaggedHorizontalBubble() {
        val brokenBubble = MokuroTextBox(
            left = 527, top = 278,
            width = 85, height = 145,
            fontSize = 14, // matches what the parser's clamp would produce
            vertical = false,
            lines = listOf("なんだそりゃ"),
        )
        val page = MokuroPage(
            index = 0,
            imagePath = "test.png",
            imageWidth = 1950,
            imageHeight = 2800,
            textBoxes = listOf(brokenBubble),
        )
        val html = MangaPageHtml.build(
            page = page,
            backgroundCssColor = "#ffffff",
            selectionScript = "",
            scanNonJapaneseText = false,
            eInkMode = false,
            viewportCssWidth = 411,
            viewportCssHeight = 844,
        )

        val state = runInWebView(html) { webView, done ->
            // Wait for the tap-handler script's IIFE to install `window.hoshiManga`,
            // then call `tryWrapFallback` directly on the only OCR box. This avoids
            // synthesising MotionEvents while exercising the exact code path the user's
            // tap takes (see MANGA_TAP_HANDLER_SCRIPT.handleTap branch for `!revealed`).
            webView.evaluateJavascript(
                """
                (function() {
                  var box = document.querySelector('.ocr-box');
                  if (!box) return JSON.stringify({error: 'no box'});
                  window.hoshiManga.tryWrapFallback(box);
                  var computed = window.getComputedStyle(box);
                  return JSON.stringify({
                    classList: box.className,
                    fontSize: computed.fontSize,
                    initialPx: parseFloat(box.style.fontSize) || null,
                    boxW: box.clientWidth,
                    boxH: box.clientHeight,
                  });
                })();
                """.trimIndent(),
            ) { result ->
                // evaluateJavascript wraps strings in extra quotes + escapes; the inner
                // payload is JSON-encoded so just strip the outer JSON string layer.
                done(result.trim('"').replace("\\\"", "\""))
            }
        }

        val stateText = state ?: error("evaluateJavascript returned null")
        val classList = Regex("\"classList\":\"([^\"]*)\"").find(stateText)?.groupValues?.get(1)
        val fontSizePx = Regex("\"fontSize\":\"([0-9.]+)px\"").find(stateText)?.groupValues?.get(1)?.toFloat()
        val boxW = Regex("\"boxW\":(\\d+)").find(stateText)?.groupValues?.get(1)?.toInt()
        val boxH = Regex("\"boxH\":(\\d+)").find(stateText)?.groupValues?.get(1)?.toInt()

        assertNotNull("classList missing from result: $state", classList)
        assertNotNull("fontSize missing from result: $state", fontSizePx)
        assertNotNull("boxW missing from result: $state", boxW)
        assertNotNull("boxH missing from result: $state", boxH)

        // The box should be small (mokuro's reported 85×145 px in image coords, scaled to
        // the viewport). If the test ever runs in a giant viewport, the assertions below
        // would be wrong — guard.
        assertTrue("box too big — viewport too generous? $boxW x $boxH", boxW!! < 60 && boxH!! < 100)

        // The fallback must have switched the box to wrap mode. Without `.wrap`, the
        // box was either left as a tiny nowrap strip (regression of this fix) or grew
        // past its bounds (regression of the original min-width/min-height issue).
        assertTrue(
            "wrap-fallback did not add .wrap class. classList='$classList'",
            classList!!.contains("wrap"),
        )

        assertEquals("reflow must preserve the configured image-relative font", 22.0 * 411 / 1950,
            fontSizePx!!.toDouble(), 0.05)
    }

    /**
     * Regression for the "dictionary popup covers the tapped word" bug: mokuro's OCR box
     * has a FIXED height with `overflow: visible`, so when the revealed OCR text renders
     * taller than the box (trailing glyphs like ！？ spilling below), the popup — which is
     * positioned clear of the box — used to sit on top of the spill. The fix substitutes
     * the box's true painted extent (`window.hoshiOcrBoxExtent`, a Range over the box
     * contents) instead of `getBoundingClientRect()`. This can only be reproduced in a
     * real layout engine, so it lives here.
     */
    @Test
    fun ocrBoxExtentCapturesTextThatOverflowsTheFixedHeightBox() {
        // A deliberately short box (6px in image coords) with a normal font forces the
        // rendered text to overflow well past the border-box bottom.
        val overflowingBox = MokuroTextBox(
            left = 100, top = 100,
            width = 300, height = 6,
            fontSize = 40,
            vertical = false,
            lines = listOf("テストのテキストがはみ出る"),
        )
        val page = MokuroPage(
            index = 0,
            imagePath = "test.png",
            imageWidth = 1000,
            imageHeight = 1000,
            textBoxes = listOf(overflowingBox),
        )
        val html = MangaPageHtml.build(
            page = page,
            backgroundCssColor = "#ffffff",
            selectionScript = "",
            scanNonJapaneseText = false,
            eInkMode = false,
            viewportCssWidth = 411,
            viewportCssHeight = 844,
        )

        val state = runInWebView(html) { webView, done ->
            webView.evaluateJavascript(
                """
                (function() {
                  var box = document.querySelector('.ocr-box');
                  if (!box) return JSON.stringify({error: 'no box'});
                  box.classList.add('revealed');
                  var border = box.getBoundingClientRect();
                  var extent = window.hoshiOcrBoxExtent(box);
                  return JSON.stringify({
                    clientH: box.clientHeight,
                    scrollH: box.scrollHeight,
                    borderBottom: border.bottom,
                    extentBottom: extent.y + extent.height,
                  });
                })();
                """.trimIndent(),
            ) { result -> done(result.trim('"').replace("\\\"", "\"")) }
        }

        val stateText = state ?: error("evaluateJavascript returned null")
        val clientH = Regex("\"clientH\":(\\d+)").find(stateText)?.groupValues?.get(1)?.toInt()
        val scrollH = Regex("\"scrollH\":(\\d+)").find(stateText)?.groupValues?.get(1)?.toInt()
        val borderBottom = Regex("\"borderBottom\":([0-9.]+)").find(stateText)?.groupValues?.get(1)?.toFloat()
        val extentBottom = Regex("\"extentBottom\":([0-9.]+)").find(stateText)?.groupValues?.get(1)?.toFloat()

        assertNotNull("state missing fields: $stateText", clientH)
        assertNotNull(scrollH); assertNotNull(borderBottom); assertNotNull(extentBottom)

        // Precondition: the text really does overflow the fixed-height box.
        assertTrue("text did not overflow (scrollH=$scrollH clientH=$clientH)", scrollH!! > clientH!!)
        // The fix: the extent reaches past the border-box bottom to include the spill.
        assertTrue(
            "extent ($extentBottom) did not clear the overflow past the border box ($borderBottom)",
            extentBottom!! > borderBottom!! + 3f,
        )
    }

    private fun runFractionalFontFallback(initialPx: Double): JSONObject {
        val html = MangaPageHtml.build(
            page = MokuroPage(
                index = 0,
                imagePath = "test.png",
                imageWidth = 1000,
                imageHeight = 1500,
                textBoxes = listOf(
                    MokuroTextBox(
                        left = 100, top = 100,
                        width = 500, height = 85,
                        fontSize = 37,
                        vertical = false,
                        lines = listOf("食べる"),
                    ),
                ),
            ),
            backgroundCssColor = "#ffffff",
            selectionScript = "",
            scanNonJapaneseText = false,
            eInkMode = false,
            viewportCssWidth = 200,
            viewportCssHeight = 400,
        )
        val result = runInWebView(html) { webView, done ->
            webView.evaluateJavascript(
                """
                (function() {
                  var box = document.querySelector('.ocr-box');
                  if (!box) return JSON.stringify({error: 'no box'});
                  // Keep real Chromium measurements while controlling the overflow
                  // boundary: 13px fits, but the fractional upper bound 14.8px does not.
                  Object.assign(box.style, {
                    width: '100px', height: '15px', padding: '0px', lineHeight: '1.1'
                  });
                  box.classList.add('wrap');
                  function overflowsAt(size) {
                    box.style.fontSize = size + 'px';
                    return box.scrollWidth > box.clientWidth || box.scrollHeight > box.clientHeight;
                  }
                  var fits13 = !overflowsAt(13);
                  var overflows148 = overflowsAt(14.8);
                  if (!fits13 || !overflows148) {
                    return JSON.stringify({error: 'invalid overflow fixture', fits13: fits13, overflows148: overflows148});
                  }
                  box.style.fontSize = '${initialPx}px';
                  box.classList.remove('wrap');
                  delete box.dataset.wrapTried;

                  // Forward the native layout getter, but fail a stuck search promptly
                  // so a regression cannot leave the test renderer spinning forever.
                  var nativeGetter = Object.getOwnPropertyDescriptor(Element.prototype, 'scrollWidth').get;
                  var probes = 0;
                  Object.defineProperty(box, 'scrollWidth', {
                    configurable: true,
                    get: function() {
                      if (++probes > 100) throw new Error('font search did not terminate');
                      return nativeGetter.call(this);
                    }
                  });
                  var error = null;
                  try {
                    window.hoshiManga.tryWrapFallback(box);
                  } catch (failure) {
                    error = String(failure);
                  } finally {
                    delete box.scrollWidth;
                  }
                  return JSON.stringify({
                    error: error,
                    probes: probes,
                    fontSize: parseFloat(window.getComputedStyle(box).fontSize),
                    wrapped: box.classList.contains('wrap'),
                    fits: box.scrollWidth <= box.clientWidth && box.scrollHeight <= box.clientHeight
                  });
                })();
                """.trimIndent(),
            ) { value -> done(value) }
        }
        val decoded = JSONTokener(result ?: error("evaluateJavascript returned null")).nextValue()
        val state = JSONObject(decoded as? String ?: error("expected JSON string result: $result"))
        assertTrue("fractional font search failed: $state", state.isNull("error"))
        assertTrue("font search exceeded measurement budget: $state", state.getInt("probes") in 1..100)
        return state
    }

    /**
     * Boilerplate to load HTML into a WebView on the main thread and run an arbitrary
     * post-load block (typically `evaluateJavascript`). Mirrors the helper in
     * [MangaScreenshotCaptureInstrumentedTest] but parameterised on the JS payload so
     * a single helper covers multiple wrap-fallback assertions later.
     */
    private fun runInWebView(
        html: String,
        timeoutSeconds: Long = 10,
        viewport: Pair<Int, Int>? = null,
        block: (WebView, done: (String?) -> Unit) -> Unit,
    ): String? {
        var result: String? = null
        val latch = CountDownLatch(1)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val pageLoaded = CountDownLatch(1)
            lateinit var webView: WebView
            scenario.onActivity { activity ->
                webView = WebView(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(411 * 3, 844 * 3)
                    settings.javaScriptEnabled = true
                    settings.minimumFontSize = 1
                    settings.minimumLogicalFontSize = 1
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            // onPageFinished is enough — postVisualStateCallback adds an
                            // extra layout-completion wait that doesn't fire in this
                            // minimal Activity (no surface attached early enough).
                            pageLoaded.countDown()
                        }
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: android.webkit.WebResourceRequest,
                        ): android.webkit.WebResourceResponse? {
                            // The page references an image at https://hoshi.local/...; no
                            // bridge intercepts in this test, so return an empty 200
                            // instead of letting the request hang and delay onPageFinished.
                            if (request.url?.host == "hoshi.local") {
                                return android.webkit.WebResourceResponse(
                                    "image/png", "utf-8",
                                    java.io.ByteArrayInputStream(ByteArray(0)),
                                )
                            }
                            return null
                        }
                    }
                }
                if (viewport == null) {
                    activity.setContentView(webView)
                } else {
                    val density = activity.resources.displayMetrics.density
                    val container = FrameLayout(activity)
                    container.addView(webView, FrameLayout.LayoutParams(
                        (viewport.first * density).toInt(), (viewport.second * density).toInt(),
                    ))
                    activity.setContentView(container)
                }
                webView.loadDataWithBaseURL(
                    MangaPageHtml.BASE_URL,
                    html,
                    "text/html",
                    "utf-8",
                    null,
                )
            }
            try {
                assertTrue("page never loaded", pageLoaded.await(timeoutSeconds, TimeUnit.SECONDS))
                scenario.onActivity {
                    block(webView) { value ->
                        result = value
                        latch.countDown()
                    }
                }
                assertTrue("evaluateJavascript callback never fired", latch.await(timeoutSeconds, TimeUnit.SECONDS))
            } finally {
                // Later tests can terminate the shared renderer. A closed activity
                // alone leaves its WebView registered until garbage collection.
                scenario.onActivity {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView.destroy()
                }
            }
        }
        return result
    }
}
