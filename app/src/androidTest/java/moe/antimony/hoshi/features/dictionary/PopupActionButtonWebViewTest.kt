package moe.antimony.hoshi.features.dictionary

import android.graphics.Rect
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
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
    fun offscreenResultsStayIdleAndRemainAvailableAfterDictionaryNavigation() {
        val assets = LookupPopupAssets.load(InstrumentationRegistry.getInstrumentation().targetContext)
        verifyPopupFixture("""
            <!doctype html><meta name="viewport" content="width=device-width">
            <style>${assets.popupCss}
                .glossary-content { min-height: 200vh; }
            </style>
            <body><div id="entries-container"></div><div class="overlay"></div>
            <script>${assets.popupJs}</script>
            <script>$offscreenResultsTest</script>
        """.trimIndent())
    }

    @Test
    fun firstEntryWaitsForItsVisibleHeadwordRubyAndDefinitionFonts() {
        val assets = LookupPopupAssets.load(InstrumentationRegistry.getInstrumentation().targetContext)
        verifyPopupFixture("""
            <!doctype html><style>${assets.popupCss}</style>
            <body><div id="entries-container"></div><script>${assets.popupJs}</script>
            <script>$firstEntryFontsTest</script>
        """.trimIndent())
    }

    @Test
    fun structuredDictionaryContentKeepsFormattingAndRestrictsElementsAndLinks() {
        val assets = LookupPopupAssets.load(InstrumentationRegistry.getInstrumentation().targetContext)
        verifyPopupFixture("""
            <!doctype html><body><div id="definitions"></div><script>${assets.popupJs}</script>
            <script>$structuredDictionaryTest</script>
        """.trimIndent())
    }

    @Test
    fun parkingOrReplacingAnEpubPopupFinishesItsAbandonedBridgeRequests() {
        val assets = LookupPopupAssets.load(InstrumentationRegistry.getInstrumentation().targetContext)
        val fixture = """
            <script>
            (async () => {
                for (const type of ['resetPopup', 'renderPopup']) {
                    const outstanding = window.HoshiAndroidPopup.requestMessage('getEntry', 1);
                    window.dispatchEvent(new MessageEvent('message', {
                        origin: 'https://hoshi.local', data: {type, popupId:'next', entriesCount:0}
                    }));
                    if (await outstanding !== null) throw Error(type + ' returned a stale entry');
                }
                Fixture.finish('ok');
            })().catch(error => Fixture.finish(String(error)));
            </script>
        """.trimIndent()
        verifyPopupFixture(LookupPopupHtml.renderIframeDocument(assets).replace("</body>", "$fixture</body>"))
    }

    private fun verifyPopupFixture(html: String) {
        val done = CountDownLatch(1)
        val result = AtomicReference<String>()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { activity ->
                web = WebView(activity)
                activity.setContentView(web)
                web.settings.javaScriptEnabled = true
                web.addJavascriptInterface(object {
                    @JavascriptInterface
                    fun finish(outcome: String) {
                        result.set(outcome)
                        done.countDown()
                    }
                }, "Fixture")
                web.loadDataWithBaseURL("https://hoshi.local/popup/", html, "text/html", "UTF-8", null)
            }
            try {
                assertTrue("WebView did not finish the popup fixture", done.await(15, TimeUnit.SECONDS))
                assertEquals("ok", result.get())
            } finally {
                scenario.onActivity { activity ->
                    activity.setContentView(View(activity))
                    web.destroy()
                }
            }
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


private val offscreenResultsTest = """
    (async () => {
        const frame = () => new Promise(resolve => requestAnimationFrame(resolve));
        const check = (ok, reason) => { if (!ok) throw Error(reason); };
        const until = async (predicate, reason) => {
            for (let i = 0; i < 90; i++) {
                if (predicate()) return;
                await frame();
            }
            throw Error(reason);
        };
        const first = {
            expression: '来る', reading: 'くる', glossaries: [
                {dictionary: 'First', content: JSON.stringify({tag: 'a', href: '?query=test', content: 'link'})},
                {dictionary: 'Second', content: 'additional meaning'}
            ]
        };
        const term = name => ({expression: name, reading: name, glossaries: [{dictionary: 'First', content: name}]});
        let source = [first, term('い'), term('う')];
        const fetched = [], duplicates = [];
        let nativeFrames = 0, finishFirstCheck, finishRedirectEntry;
        window.nativePopupButtons = false;
        window.webkit = {messageHandlers: {
            buttonFrames: {postMessage() { nativeFrames++; }},
            visualStateButtonFrames: {postMessage() { nativeFrames++; }},
            getEntry: {postMessage: async index => {
                const entry = source[index];
                fetched.push(entry.expression);
                if (entry.expression === 'え') return new Promise(resolve => { finishRedirectEntry = () => resolve(entry); });
                return entry;
            }},
            duplicateCheck: {postMessage: async word => {
                duplicates.push(word);
                if (duplicates.length === 1) return new Promise(resolve => { finishFirstCheck = resolve; });
                return false;
            }},
            lookupRedirect: {postMessage: async () => { source = [term('え')]; return source.length; }},
            popupScrolled: {postMessage() {}},
            contentReady: {postMessage() {}},
        }};
        const headwords = () => Array.from(document.querySelectorAll('.expression'), el => el.textContent);
        const bottom = () => window.scrollTo(0, document.scrollingElement.scrollHeight);
        window.replacePopupResults(source.length, [first]);
        check(headwords().length === 1 && document.querySelector('.glossary-content a'), 'first definition delayed');
        const mine = getButtonSlot('mine', 0);
        const appearance = button => [getComputedStyle(button).opacity, getComputedStyle(button).color,
            button.querySelector('path').getAttribute('d')].join('|');
        check(mine.disabled, 'pending duplicate check allowed mining');
        const initialInk = appearance(mine);
        await frame(); await frame(); await frame();
        check(fetched.length === 0 && duplicates.length === 1, 'offscreen native work before scrolling');
        check(document.querySelectorAll('.glossary-group').length === 1, 'offscreen dictionary already rendered');
        check(constructGlossaryHtml(0).includes('additional meaning'), 'mining missed offscreen dictionary');

        const priorWords = headwords().join();
        document.querySelector('.glossary-content a').click();
        await until(() => !!finishRedirectEntry, 'linked word was never requested');
        for (let i = 0; i < 4; i++) {
            await frame();
            check(headwords().join() === priorWords && document.querySelector('.glossary-content a'),
                'linked lookup lost its visible definition before the replacement arrived');
        }
        finishRedirectEntry();
        await until(() => headwords().join() === 'え', 'redirect did not open');
        check(fetched.join() === 'い,う,え', 'redirect did not preserve the original result set');
        finishFirstCheck(true);
        await Promise.resolve();
        window.navigateBack();
        await until(() => !getButtonSlot('mine', 0).disabled, 'history left a pending Anki button disabled');
        check(appearance(getButtonSlot('mine', 0)) === initialInk, 'Anki icon changed after lookup became available');
        check(document.scrollingElement.scrollTop === 0, 'restored incorrect scroll position');
        check(document.querySelectorAll('.glossary-group').length === 2, 'history lost part of the first entry');
        bottom();
        await until(() => headwords().length === 2, 'scroll did not render the second result');
        check(headwords()[1] === 'い', 'restored result came from the redirect');
        bottom();
        await until(() => headwords().length === 3, 'scroll did not render the third result');
        const scroll = document.scrollingElement.scrollTop;
        window.navigateForward();
        check(headwords().join() === 'え', 'forward restored the wrong result');
        window.navigateBack();
        check(headwords()[2] === 'う' && Math.abs(document.scrollingElement.scrollTop - scroll) <= 1,
            'back lost results or scroll position');
        check(fetched.join() === 'い,う,え', 'history fetched results again');

        source = [first];
        window.replacePopupResults(1, [first]);
        finishRedirectEntry = null;
        document.querySelector('.glossary-content a').click();
        await until(() => !!finishRedirectEntry, 'superseded linked word was never requested');
        window.replacePopupResults(1, [term('今')]);
        finishRedirectEntry();
        await frame();
        check(headwords().join() === '今', 'late linked result replaced a newer word');
        window.replacePopupResults(3, [first]);
        window.resetPopupResults();
        await frame(); await frame();
        check(headwords().length === 0 && fetched.join() === 'い,う,え,え', 'background work survived close');
        // Short definitions all fit. Their dictionaries and next headword must be ready
        // before the next paint, even if no IntersectionObserver callback has run.
        const compact = document.createElement('style');
        compact.textContent = '.glossary-content { min-height: 0 !important; }';
        document.head.append(compact);
        window.IntersectionObserver = class {
            observe() { throw Error('visible content waited for an observer'); }
            disconnect() {}
        };
        source = [first, term('い')];
        window.replacePopupResults(2, [first]);
        await frame();
        check(headwords().length === 2 && document.querySelectorAll('.glossary-group').length === 3,
            'first paint missed a visible dictionary or headword');
        check(nativeFrames === 0, 'DOM actions posted native button geometry');
        Fixture.finish('ok');
    })().catch(error => Fixture.finish(String(error.stack || error)));
""".trimIndent()

private val structuredDictionaryTest = """
    (() => {
        try {
            const root = document.getElementById('definitions');
            const draw = nodes => renderStructuredContent(root, nodes, 'ja', 'fixture');
            const check = (ok, why) => { if (!ok) throw Error(why); };
            draw([
                {tag:'ruby', content:['来', {tag:'rt', content:'く'}]},
                {tag:'table', content:{tag:'tr', content:{tag:'td', colSpan:2, content:'value'}}},
                {tag:'details', content:[{tag:'summary', content:'gloss'}, {tag:'ul', content:{tag:'li', content:'item'}}]},
                {tag:'a', href:'?query=来る', content:'internal'},
                {tag:'a', href:'https://example.org/meaning', content:'external'},
                {tag:'span', href:'https://example.org', content:'text only'}
            ]);
            check(root.querySelector('ruby rt').textContent === 'く', 'ruby');
            check(root.querySelector('table tr td').colSpan === 2, 'table');
            check(root.querySelector('details summary') && root.querySelector('details ul li'), 'lists and disclosure');
            check(root.querySelectorAll('a[href]').length === 2 && !root.querySelector('span[href]'), 'valid links');
            root.replaceChildren();
            for (const tag of ['script','style','iframe','object','embed','link','base']) {
                draw({tag, content:'text'});
            }
            check(!root.querySelector('script,style,iframe,object,embed,link,base'), 'active element in dictionary');
            for (const href of ['file:', 'data:', 'javascript:', '//example.org', 'other-page?query=word']) {
                draw({tag:'a', href, content:'text'});
            }
            check(!root.querySelector('[href]'), 'unsupported dictionary URL');
            Fixture.finish('ok');
        } catch(error) { Fixture.finish(String(error)); }
    })();
""".trimIndent()

private val firstEntryFontsTest = """
    (async () => {
        const check = (ok, why) => { if (!ok) throw Error(why); };
        const container = document.getElementById('entries-container');
        const entry = document.createElement('div');
        entry.className = 'entry';
        entry.appendChild(createHeadwordHeader({expression:'来る', reading:'くる'}));
        const definition = el('div', {className:'glossary-content', textContent:'to come'});
        entry.appendChild(definition);
        const collapsed = document.createElement('details');
        collapsed.appendChild(document.createElement('summary'));
        collapsed.appendChild(el('span', {textContent:'collapsed definition'}));
        entry.appendChild(collapsed);
        const offscreen = el('div', {textContent:'outside the card'});
        offscreen.style.marginTop = '200vh';
        entry.appendChild(offscreen);
        container.appendChild(entry);
        const ready = [];
        window.webkit = {messageHandlers:{contentReady:{postMessage: () => ready.push(true)}}};
        document.fonts.check = () => { throw Error('probed a system font'); };
        reportFirstEntryReady(entry, renderGeneration);
        check(ready.length === 1, 'system fonts must be ready in the current turn');

        const faces = new Set([{status:'loading'}]);
        Object.defineProperty(document, 'fonts', {value:faces, configurable:true});
        const css = document.createElement('style');
        css.textContent = '.expression {font-family:FixtureBase} .expression rt {font-family:FixtureRuby} .glossary-content {font-family:FixtureGloss}';
        document.head.append(css);
        const requests = [];
        document.fonts.check = () => false;
        document.fonts.load = (font, glyphs) => new Promise((resolve, reject) => {
            requests.push({font, glyphs, resolve, reject});
        });
        reportFirstEntryReady(entry, renderGeneration);
        check(ready.length === 1, 'announced an unfinished entry');
        check(requests.length === 3 && requests[0].font.includes('FixtureBase') && requests[0].glyphs === '来る'
            && requests[1].font.includes('FixtureRuby') && requests[1].glyphs === 'く'
            && requests[2].font.includes('FixtureGloss') && requests[2].glyphs === 'to come', 'incorrect visible font runs: '+JSON.stringify(requests));
        requests[0].resolve([]);
        await Promise.resolve();
        check(ready.length === 1, 'base font alone revealed the headword');
        requests[1].reject(Error('font unavailable'));
        await new Promise(resolve => setTimeout(resolve, 0));
        check(ready.length === 1, 'revealed the card before the definition font settled');
        requests[2].resolve([]);
        await new Promise(resolve => setTimeout(resolve, 0));
        check(ready.length === 2, 'failed ruby font left lookup stuck');
        Fixture.finish('ok');
    })().catch(error => Fixture.finish(String(error.stack || error)));
""".trimIndent()
