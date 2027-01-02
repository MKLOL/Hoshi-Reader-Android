package moe.antimony.hoshi.features.dictionary

import android.content.Context
import de.manhhao.hoshi.LookupResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.anki.AnkiPopupSettings
import java.util.Locale

internal data class LookupPopupAssets(
    val popupJs: String,
    val popupCss: String,
    val selectionJs: String = "",
    val readerPopupHostJs: String = "",
) {
    companion object {
        @Volatile
        private var cached: LookupPopupAssets? = null

        fun load(context: Context): LookupPopupAssets =
            cached ?: synchronized(this) {
                cached ?: read(context.applicationContext).also { cached = it }
            }

        private fun read(context: Context): LookupPopupAssets {
            val shared = moe.antimony.hoshi.core.shared.HoshiCore.call("dictionary.popup", buildJsonObject {
                put("platform", "android")
            }) as JsonObject
            fun part(key: String) = (shared.getValue(key) as JsonPrimitive).content + "\n"
            return LookupPopupAssets(
                popupJs = part("script") + context.assets.open("hoshi-popup/popup.js")
                    .bufferedReader()
                    .use { it.readText() },
                popupCss = part("style") + context.assets.open("hoshi-popup/popup.css")
                    .bufferedReader()
                    .use { it.readText() },
                selectionJs = context.assets.open("hoshi-popup/selection.js")
                    .bufferedReader()
                    .use { it.readText() },
                readerPopupHostJs = context.assets.open("hoshi-popup/reader-popup-host.js")
                    .bufferedReader()
                    .use { it.readText() },
            )
        }
    }
}

internal object LookupPopupHtml {
    fun render(
        results: List<LookupResult>,
        assets: LookupPopupAssets? = null,
        dictionaryStyles: Map<String, String> = emptyMap(),
        topSpacerPx: Int = 0,
        settings: DictionarySettings = DictionarySettings(),
        swipeToDismiss: Boolean = false,
        swipeThreshold: Int = 40,
        reducedMotionScrolling: Boolean = false,
        reducedMotionScrollPercent: Int = 100,
        reducedMotionSwipeThreshold: Int = 40,
        darkMode: Boolean = false,
        eInkMode: Boolean = false,
        audioSettings: AudioSettings = AudioSettings(),
        ankiSettings: AnkiPopupSettings = AnkiPopupSettings(),
        fontFaceCss: String = "",
        popupScale: Double = 1.0,
        uiScale: Double = 1.0,
        fontScale: Double = 1.0,
        documentGeneration: Long = 0L,
        reusableRoot: Boolean = false,
        labels: PopupLabels? = null,
    ): String {
        val entryCount = results.size
        // The selected word is ready when native lookup completes. Deliver it with the document
        // and leave subsequent entries on the lazy bridge. Escape '<' inside inline script data.
        val initialEntries = if (assets == null) results.take(1) else results
        val entries = initialEntries.joinToString(prefix = "[", postfix = "]") {
            entryJsonString(it).escapeInlineScriptJson()
        }
        val styles = dictionaryStylesJson(dictionaryStyles).toString().escapeInlineScriptJson()
        val normalizedSettings = settings.normalized()
        val collapsedDictionaries = dictionaryNamesJson(normalizedSettings.collapsedDictionaries).escapeInlineScriptJson()
        val effectiveSwipeThreshold = if (swipeToDismiss) swipeThreshold.coerceAtLeast(0) else 0
        val effectiveReducedMotionScrollScale = reducedMotionScrollPercent.coerceIn(40, 100) / 100.0
        val effectiveReducedMotionSwipeThreshold = reducedMotionSwipeThreshold.coerceAtLeast(0)
        val colorScheme = if (darkMode) "dark" else "light"
        val popupCss = assets?.let { """<style>${it.popupCss}</style>""" }
            ?: """<link rel="stylesheet" href="$PopupAssetBaseUrl/popup.css">"""
        val popupTypographyCss = """
            <style>
                ${fontFaceCss.trim()}
                html { zoom: ${popupCssNumber(popupScale.coerceIn(0.5, 3.0) * uiScale)}; --hoshi-popup-font-scale: ${popupCssNumber(fontScale.coerceIn(0.5, 3.0))}; }
            </style>
        """.trimIndent()
        val customCss = customCssStyle(normalizedSettings.customCSS)
        val fontPrewarmScript = if (entryCount == 0) "" else """<script>${popupFontPrewarmScript()}</script>"""
        val eInkCss = if (eInkMode) """<style>$eInkPopupCss</style>""" else ""
        val selectionJs = assets?.let { """<script>${it.selectionJs}</script>""" }
            ?: """<script src="$PopupAssetBaseUrl/selection.js"></script>"""
        val popupJs = assets?.let { """<script>${it.popupJs}</script>""" }
            ?: """<script src="$PopupAssetBaseUrl/popup.js"></script>"""
        val topSpacer = if (topSpacerPx > 0) {
            """<div style="height: ${topSpacerPx}px;"></div>"""
        } else {
            ""
        }
        val entriesContainer = if (topSpacerPx > 0) {
            """<div id="entries-container" style="min-height: 100vh;"></div>"""
        } else {
            """<div id="entries-container"></div>"""
        }
        val warmAttribute = if (reusableRoot) """ data-hoshi-warm="parked" """ else ""
        val warmStyle = if (reusableRoot) """
            <style>
              html[data-hoshi-warm="parked"], html[data-hoshi-warm="parked"] body {
                background: transparent !important;
                visibility: hidden !important;
              }
              html[data-hoshi-warm="parked"] body {opacity: 0 !important}
              html[data-hoshi-warm="shown"]::after {
                content:"";position:fixed;inset:0;pointer-events:none;z-index:2147483647;
                border:1px solid ${if (eInkMode) "currentColor" else if (darkMode) "#3a3a3c" else "#d1d1d6"};
                border-radius:${if (eInkMode) "0" else "8px"};
              }
            </style><script>window.nativePopupButtons = false;</script>
        """ else ""
        return """
            <!DOCTYPE html>
            <html data-hoshi-color-scheme="$colorScheme" data-hoshi-eink-mode="$eInkMode"$warmAttribute>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                $popupCss
                <style>$androidColorSchemeCss</style>
                $popupTypographyCss
                $customCss
                $fontPrewarmScript
                $eInkCss
                $warmStyle
                $selectionJs
                $popupJs
            </head>
            <body>
                <script>
                    window.hoshiPopupGeneration = $documentGeneration;
                    const nativePopup = ${if (reusableRoot) "parent.hoshiMangaDictionary?.native ?? window.HoshiPopup" else "window.HoshiPopup"};
                    window.HoshiAndroidPopup = window.HoshiAndroidPopup || (function() {
                        var nextMessageId = 1;
                        var pendingMessages = {};
                        function postMessage(name, body, id) {
                            try {
                                if (nativePopup && nativePopup.postMessage) {
                                    nativePopup.postMessage(JSON.stringify({ name: name, id: id || null, body: body || null, documentGeneration: window.hoshiPopupGeneration,
                                        viewportWidth: name === 'contentReady' ? (window.visualViewport?.width ?? window.innerWidth) : undefined }));
                                    return;
                                }
                            } catch (e) {
                                console.warn('HoshiPopup bridge failed', e);
                            }
                            if (name === 'tapOutside' || name === 'swipeDismiss') {
                                window.location.href = 'hoshi-popup://' + name;
                            }
                        }
                        return {
                            postMessage: postMessage,
                            requestMessage: function(name, body) {
                                return new Promise(function(resolve) {
                                    var id = String(nextMessageId++);
                                    pendingMessages[id] = resolve;
                                    postMessage(name, body, id);
                                });
                            },
                            cancelPending: function() {
                                var previous = pendingMessages;
                                pendingMessages = {};
                                Object.values(previous).forEach(resolve => resolve(null));
                            },
                            resolveMessage: function(id, result) {
                                var resolve = pendingMessages[id];
                                if (!resolve) return;
                                delete pendingMessages[id];
                                resolve(result);
                            }
                        };
                    })();
                    window.webkit = {
                        messageHandlers: {
                            openLink: { postMessage: function(url) { window.HoshiAndroidPopup.postMessage('openLink', url); } },
                            textSelected: { postMessage: function(selection) { window.HoshiAndroidPopup.postMessage('textSelected', selection); } },
                            tapOutside: { postMessage: function() { window.HoshiAndroidPopup.postMessage('tapOutside'); } },
                            swipeDismiss: { postMessage: function() { window.HoshiAndroidPopup.postMessage('swipeDismiss'); } },
                            playWordAudio: { postMessage: function(content) {
                                content.automatic = window.hoshiAudioAutomatic === true;
                                window.HoshiAndroidPopup.postMessage('playWordAudio', content);
                            } },
                            buttonFrames: { postMessage: function(frames) { window.HoshiAndroidPopup.postMessage('buttonFrames', frames); } },
                            visualStateButtonFrames: { postMessage: function(frames) { window.HoshiAndroidPopup.postMessage('visualStateButtonFrames', frames); } },
                            contentReady: { postMessage: function(frames) {
                                window.hoshiNativeContentReady = true;
                                if (document.documentElement.hasAttribute('data-hoshi-warm')) {
                                    const width = window.visualViewport?.width ?? window.innerWidth;
                                    if (!window.entryCount || Math.abs(width - window.hoshiExpectedWidth) > 1) return;
                                    const surface = parent.hoshiMangaDictionary;
                                    if (surface && !surface.reveal(window.hoshiPopupGeneration)) return;
                                    document.documentElement.dataset.hoshiWarm = 'shown';
                                    const frame = window.frameElement;
                                    if (frame) {
                                        frame.inert = false;
                                        frame.style.visibility = 'visible';
                                        frame.style.pointerEvents = 'auto';
                                        frame.removeAttribute('aria-hidden');
                                    }
                                }
                                window.HoshiAndroidPopup.postMessage('contentReady', frames);
                            } },
                            popupScrolled: { postMessage: function() { window.HoshiAndroidPopup.postMessage('popupScrolled'); } },
                            mineEntry: { postMessage: function(content) { return window.HoshiAndroidPopup.requestMessage('mineEntry', content); } },
                            duplicateCheck: { postMessage: function(expression) { return window.HoshiAndroidPopup.requestMessage('duplicateCheck', expression); } },
                            getEntry: { postMessage: async function(index) {
                                if (nativePopup && nativePopup.getEntry) {
                                    var entryJson = await nativePopup.getEntry(index, window.hoshiPopupGeneration);
                                    return entryJson ? JSON.parse(entryJson) : null;
                                }
                                return window.lookupEntries[index];
                            } },
                            lookupRedirect: { postMessage: async function(query) {
                                if (nativePopup && nativePopup.lookupRedirect) {
                                    return nativePopup.lookupRedirect(query, window.hoshiPopupGeneration);
                                }
                                return 0;
                            } }
                        }
                    };
                    window.scanNonJapaneseText = ${normalizedSettings.scanNonJapaneseText};
                    window.scanLength = ${normalizedSettings.scanLength};
                    window.collapseMode = "${normalizedSettings.collapseMode.rawValue}";
                    window.expandFirstDictionary = ${normalizedSettings.expandFirstDictionary};
                    window.collapsedDictionaries = $collapsedDictionaries;
                    window.compactGlossaries = ${normalizedSettings.compactGlossaries};
                    window.showExpressionTags = ${normalizedSettings.showExpressionTags};
                    window.harmonicFrequency = ${normalizedSettings.harmonicFrequency};
                    window.deduplicatePitchAccents = ${normalizedSettings.deduplicatePitchAccents};
                    window.compactPitchAccents = ${normalizedSettings.compactPitchAccents};
                    window.audioSources = ${audioSourcesJson(audioSettings).escapeInlineScriptJson()};
                    window.audioRequestEndpoint = "https://hoshi.local/audio";
                    window.dictionaryMediaRequestEndpoint = "https://hoshi.local/image";
                    window.disablePopupImageViewportMaxHeight = true;
                    window.hoshiPopupLabels = ${labels?.toJson()?.escapeInlineScriptJson()};
                    window.audioEnableAutoplay = ${audioSettings.enableAutoplay};
                    window.audioPlaybackMode = "${audioSettings.playbackMode.rawValue}";
                    window.needsAudio = ${ankiSettings.needsAudio};
                    window.useBookSync = ${ankiSettings.useBookSync};
                    window.allowDupes = ${ankiSettings.allowDupes};
                    window.useAnkiConnect = ${ankiSettings.useAnkiConnect};
                    window.embedMedia = ${ankiSettings.embedMedia};
                    window.compactGlossariesAnki = ${ankiSettings.compactGlossaries};
                    window.customCSS = ${JsonPrimitive(normalizedSettings.customCSS).toString().escapeInlineScriptJson()};
                    window.swipeThreshold = $effectiveSwipeThreshold;
                    window.reducedMotionScrolling = $reducedMotionScrolling;
                    window.reducedMotionScrollScale = $effectiveReducedMotionScrollScale;
                    window.reducedMotionSwipeThreshold = $effectiveReducedMotionSwipeThreshold;
                    window.dictionaryStyles = $styles;
                    window.lookupEntries = $entries;
                    window.entryCount = $entryCount;
                </script>
                <script>${popupGestureScript()}</script>
                $topSpacer
                $entriesContainer
                <div class="overlay">
                    <div class="overlay-close" onclick="closeOverlay()">×</div>
                    <div class="overlay-content"></div>
                </div>
                <script>
                    (function() {
                        // Chromium may finish a layout at its previous width before consuming
                        // the native View resize. Report the new layout when it arrives.
                        function resized() {
                            if (window.hoshiNativeContentReady) {
                                webkit.messageHandlers.contentReady.postMessage(collectButtonFrames());
                            }
                        }
                        window.addEventListener('resize', resized);
                        window.visualViewport?.addEventListener('resize', resized);
                        window.hoshiNativeViewport = function(generation, width) {
                            if (generation !== window.hoshiPopupGeneration) return;
                            window.hoshiExpectedWidth = width;
                            resized();
                        };
                        window.hoshiNativeSwap = function(generation, count, first, styles, zoom, fontScale, width) {
                            if (generation <= window.hoshiPopupGeneration) return;
                            window.hoshiPopupGeneration = generation;
                            window.hoshiNativeContentReady = false;
                            document.documentElement.dataset.hoshiWarm = 'parked';
                            window.hoshiExpectedWidth = width;
                            window.HoshiAndroidPopup.cancelPending();
                            window.hoshiSelection?.clearSelection();
                            if (!count) {
                                window.resetPopupResults();
                                return;
                            }
                            if (styles) window.dictionaryStyles = styles;
                            document.documentElement.style.zoom = zoom;
                            document.documentElement.style.setProperty('--hoshi-popup-font-scale', fontScale);
                            window.replacePopupResults(count, [first]);
                        };
                        if (window.entryCount) window.renderPopup();
                    })();
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    /** The already-painted manga document owns both card geometry and content. */
    fun installMangaFrame(document: String, shellGeneration: Long, initialWidth: Double, initialHeight: Double, title: String): String = """
        (() => {
            window.hoshiMangaDictionary?.dispose();
            const card = document.createElement('iframe');
            card.id = 'hoshi-manga-dictionary';
            card.title = ${JsonPrimitive(title)};
            card.style.cssText = 'position:fixed;z-index:2147483600;border:0;background:transparent;visibility:hidden;pointer-events:none';
            card.style.width = '${initialWidth}px';
            card.style.height = '${initialHeight}px';
            card.setAttribute('aria-hidden','true');
            card.inert = true;
            document.documentElement.appendChild(card);
            const place = (width, left, top, height) => {
                if (window.hoshiManga?.placeDictionaryFrame) {
                    window.hoshiManga.placeDictionaryFrame(card, {left, top, width, height});
                } else {
                    Object.assign(card.style, {left:left+'px',top:top+'px',width:width+'px',height:height+'px'});
                }
            };
            let latestGeneration = $shellGeneration;
            let sourceSelection = null;
            let binding = null;
            function discardSelection() {
                if (!sourceSelection && !binding) return;
                if (binding) binding.finish(false);
                binding = null;
                sourceSelection = null;
                card.inert = true;
                card.style.visibility = 'hidden';
                card.style.pointerEvents = 'none';
                card.setAttribute('aria-hidden','true');
                window.hoshiManga?.clearDictionaryFrame?.(card);
            }
            // The local lookup supplies the complete first entry in the tap event. Native action
            // handlers attach just afterwards. Forward early requests only for that same word.
            function afterBinding(action) {
                const selection = sourceSelection;
                if (!selection) return null;
                const pending = binding;
                return pending ? pending.ready.then(bound => bound && sourceSelection === selection ? action() : null) : action();
            }
            window.hoshiMangaDictionary = {
                shell: $shellGeneration,
                discardSelection,
                // A synchronously written about:blank child can run before Android injects
                // JavaScript interfaces into its global. Call the reader's registered interface.
                native: {
                    postMessage: message => afterBinding(() => window.HoshiPopup.postMessage(message)),
                    getEntry: (index,generation) => afterBinding(() => window.HoshiPopup.getEntry(index,generation)),
                    lookupRedirect: (query,generation) => afterBinding(() => window.HoshiPopup.lookupRedirect(query,generation))
                },
                close(previous,generation) {
                    if (latestGeneration === previous) this.swap(false,generation,0,null,null,1,1,0);
                },
                presentTap(args) {
                    if (args.length) this.swap(true, ...args);
                },
                adopt(generation,width,left,top,height) {
                    if (binding?.generation !== generation) return;
                    const rect = sourceSelection?.rect;
                    if (rect && (rect[0] !== width || rect[1] !== left || rect[2] !== top || rect[3] !== height)) {
                        this.frame(generation,width,left,top,height);
                    }
                    binding.finish(true);
                    binding = null;
                },
                swap(awaitBinding,generation,count,first,styles,zoom,fontScale,width,left,top,height,selectionSequence,highlightCount,prefix) {
                    // Android sends the styles once per page, so a superseded card must still leave them here.
                    if (styles) card.contentWindow.dictionaryStyles = styles;
                    if (generation <= latestGeneration) return;
                    if (count && selectionSequence != null && window.hoshiSelection?.selection?.mangaSelectionSequence !== selectionSequence) return;
                    latestGeneration = generation;
                    discardSelection();
                    const w = card.contentWindow;
                    if (!count) {
                        w.hoshiNativeSwap(generation,0,null,null,zoom,fontScale,0);
                        return;
                    }
                    if (awaitBinding) {
                        let finish;
                        const ready = new Promise(resolve => { finish = resolve; });
                        binding = {generation, ready, finish};
                    }
                    sourceSelection = { generation, selectionSequence, highlightCount, prefix, rect:[width,left,top,height] };
                    place(...sourceSelection.rect);
                    w.hoshiNativeSwap(generation,count,first,styles,zoom,fontScale,width);
                },
                reveal(generation) {
                    if (sourceSelection?.generation !== generation) return false;
                    const seq = sourceSelection.selectionSequence;
                    if (seq != null && window.hoshiSelection?.selection?.mangaSelectionSequence !== seq) return false;
                    if (seq != null && sourceSelection.highlightCount > 0) {
                        window.hoshiSelection.highlightSelection(sourceSelection.highlightCount, sourceSelection.prefix);
                        sourceSelection.highlightCount = 0;
                    }
                    return true;
                },
                frame(generation,width,left,top,height) {
                    if (sourceSelection?.generation !== generation) return;
                    sourceSelection.rect = [width,left,top,height];
                    if (generation !== card.contentWindow.hoshiPopupGeneration) return;
                    place(width,left,top,height);
                    card.contentWindow.hoshiNativeViewport(generation,width);
                },
                dispose() {
                    discardSelection();
                    card.remove();
                    delete window.hoshiMangaDictionary;
                }
            };
            const doc = card.contentDocument;
            doc.open();
            doc.write(${JsonPrimitive(document)});
            doc.close();
        })()
    """.trimIndent()

    fun renderIframeDocument(
        assets: LookupPopupAssets? = null,
        dictionaryStyles: Map<String, String> = emptyMap(),
        settings: DictionarySettings = DictionarySettings(),
        swipeToDismiss: Boolean = false,
        swipeThreshold: Int = 40,
        reducedMotionScrolling: Boolean = false,
        reducedMotionScrollPercent: Int = 100,
        reducedMotionSwipeThreshold: Int = 40,
        darkMode: Boolean = false,
        eInkMode: Boolean = false,
        audioSettings: AudioSettings = AudioSettings(),
        ankiSettings: AnkiPopupSettings = AnkiPopupSettings(),
        fontFaceCss: String = "",
        popupScale: Double = 1.0,
        uiScale: Double = 1.0,
        fontScale: Double = 1.0,
        labels: PopupLabels? = null,
    ): String {
        val normalizedSettings = settings.normalized()
        val collapsedDictionaries = dictionaryNamesJson(normalizedSettings.collapsedDictionaries).escapeInlineScriptJson()
        val effectiveSwipeThreshold = if (swipeToDismiss) swipeThreshold.coerceAtLeast(0) else 0
        val effectiveReducedMotionScrollScale = reducedMotionScrollPercent.coerceIn(40, 100) / 100.0
        val effectiveReducedMotionSwipeThreshold = reducedMotionSwipeThreshold.coerceAtLeast(0)
        val colorScheme = if (darkMode) "dark" else "light"
        val styles = dictionaryStylesJson(dictionaryStyles).toString().escapeInlineScriptJson()
        val popupCss = assets?.let { """<style>${it.popupCss}</style>""" }
            ?: """<link rel="stylesheet" href="$PopupAssetBaseUrl/popup.css">"""
        val popupTypographyCss = """
            <style>
                ${fontFaceCss.trim()}
                html { zoom: ${popupCssNumber(popupScale.coerceIn(0.5, 3.0) * uiScale)}; --hoshi-popup-font-scale: ${popupCssNumber(fontScale.coerceIn(0.5, 3.0))}; }
            </style>
        """.trimIndent()
        val customCss = customCssStyle(normalizedSettings.customCSS)
        val fontPrewarmScript = """<script>${popupFontPrewarmScript()}</script>"""
        val eInkCss = if (eInkMode) """<style>$eInkPopupCss</style>""" else ""
        val selectionJs = assets?.let { """<script>${it.selectionJs}</script>""" }
            ?: """<script src="$PopupAssetBaseUrl/selection.js"></script>"""
        val popupJs = assets?.let { """<script>${it.popupJs}</script>""" }
            ?: """<script src="$PopupAssetBaseUrl/popup.js"></script>"""
        return """
            <!DOCTYPE html>
            <html data-hoshi-color-scheme="$colorScheme" data-hoshi-eink-mode="$eInkMode">
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                $popupCss
                <style>$androidColorSchemeCss</style>
                $popupTypographyCss
                $customCss
                $fontPrewarmScript
                $eInkCss
                <style>
                    html,
                    body {
                        overscroll-behavior: none;
                    }
                </style>
                <script>
                    window.nativePopupButtons = false;
                    window.HoshiAndroidPopup = window.HoshiAndroidPopup || (function() {
                        var nextMessageId = 1;
                        var pendingMessages = {};
                        function postMessage(name, body, id) {
                            try {
                                window.parent.postMessage({
                                    source: 'hoshi-popup-iframe',
                                    popupId: window.popupId || null,
                                    name: name,
                                    id: id || null,
                                    body: body === undefined ? null : body
                                }, 'https://hoshi.local');
                            } catch (e) {
                                console.warn('Hoshi reader popup bridge failed', e);
                            }
                        }
                        return {
                            postMessage: postMessage,
                            requestMessage: function(name, body) {
                                return new Promise(function(resolve) {
                                    var id = String(nextMessageId++);
                                    pendingMessages[id] = resolve;
                                    postMessage(name, body, id);
                                });
                            },
                            cancelPending: function() {
                                const previous = pendingMessages;
                                pendingMessages = {};
                                Object.values(previous).forEach(resolve => resolve(null));
                            },
                            resolveMessage: function(id, result) {
                                var resolve = pendingMessages[id];
                                if (!resolve) return;
                                delete pendingMessages[id];
                                resolve(result);
                            }
                        };
                    })();
                    window.webkit = {
                        messageHandlers: {
                            openLink: { postMessage: function(url) { window.HoshiAndroidPopup.postMessage('openLink', url); } },
                            textSelected: { postMessage: function(selection) { window.HoshiAndroidPopup.postMessage('textSelected', selection); } },
                            tapOutside: { postMessage: function() { window.HoshiAndroidPopup.postMessage('tapOutside'); } },
                            swipeDismiss: { postMessage: function() { window.HoshiAndroidPopup.postMessage('swipeDismiss'); } },
                            playWordAudio: { postMessage: function(content) {
                                content.automatic = window.hoshiAudioAutomatic === true;
                                window.HoshiAndroidPopup.postMessage('playWordAudio', content);
                            } },
                            buttonFrames: { postMessage: function() {} },
                            visualStateButtonFrames: { postMessage: function() {} },
                            shellReady: { postMessage: function() { window.HoshiAndroidPopup.postMessage('shellReady'); } },
                            contentReady: { postMessage: function(frames) { window.HoshiAndroidPopup.postMessage('contentReady', frames); } },
                            popupScrolled: { postMessage: function() { window.HoshiAndroidPopup.postMessage('popupScrolled'); } },
                            mineEntry: { postMessage: function(content) { return window.HoshiAndroidPopup.requestMessage('mineEntry', content); } },
                            duplicateCheck: { postMessage: function(expression) { return window.HoshiAndroidPopup.requestMessage('duplicateCheck', expression); } },
                            getEntry: { postMessage: function(index) { return window.HoshiAndroidPopup.requestMessage('getEntry', index); } },
                            lookupRedirect: { postMessage: function(query) { return window.HoshiAndroidPopup.requestMessage('lookupRedirect', query); } }
                        }
                    };
                    window.scanNonJapaneseText = ${normalizedSettings.scanNonJapaneseText};
                    window.scanLength = ${normalizedSettings.scanLength};
                    window.collapseMode = "${normalizedSettings.collapseMode.rawValue}";
                    window.expandFirstDictionary = ${normalizedSettings.expandFirstDictionary};
                    window.collapsedDictionaries = $collapsedDictionaries;
                    window.compactGlossaries = ${normalizedSettings.compactGlossaries};
                    window.showExpressionTags = ${normalizedSettings.showExpressionTags};
                    window.harmonicFrequency = ${normalizedSettings.harmonicFrequency};
                    window.deduplicatePitchAccents = ${normalizedSettings.deduplicatePitchAccents};
                    window.compactPitchAccents = ${normalizedSettings.compactPitchAccents};
                    window.audioSources = ${audioSourcesJson(audioSettings).escapeInlineScriptJson()};
                    window.audioRequestEndpoint = "https://hoshi.local/audio";
                    window.dictionaryMediaRequestEndpoint = "https://hoshi.local/image";
                    window.disablePopupImageViewportMaxHeight = true;
                    window.hoshiPopupLabels = ${labels?.toJson()?.escapeInlineScriptJson()};
                    window.audioEnableAutoplay = ${audioSettings.enableAutoplay};
                    window.audioPlaybackMode = "${audioSettings.playbackMode.rawValue}";
                    window.needsAudio = ${ankiSettings.needsAudio};
                    window.useBookSync = ${ankiSettings.useBookSync};
                    window.allowDupes = ${ankiSettings.allowDupes};
                    window.useAnkiConnect = ${ankiSettings.useAnkiConnect};
                    window.embedMedia = ${ankiSettings.embedMedia};
                    window.compactGlossariesAnki = ${ankiSettings.compactGlossaries};
                    window.customCSS = ${JsonPrimitive(normalizedSettings.customCSS).toString().escapeInlineScriptJson()};
                    window.swipeThreshold = $effectiveSwipeThreshold;
                    window.reducedMotionScrolling = $reducedMotionScrolling;
                    window.reducedMotionScrollScale = $effectiveReducedMotionScrollScale;
                    window.reducedMotionSwipeThreshold = $effectiveReducedMotionSwipeThreshold;
                    window.dictionaryStyles = $styles;
                    window.lookupEntries = [];
                    window.entryCount = 0;
                    window.popupId = null;
                </script>
                $selectionJs
                $popupJs
            </head>
            <body>
                <script>${popupGestureScript()}</script>
                <div id="entries-container"></div>
                <div class="overlay">
                    <div class="overlay-close" onclick="closeOverlay()">×</div>
                    <div class="overlay-content"></div>
                </div>
                <script>
                    (function() {
                        window.addEventListener('message', function(event) {
                            if (event.origin !== 'https://hoshi.local') return;
                            var message = event.data || {};
                            if (message.type === 'reply') {
                                window.HoshiAndroidPopup.resolveMessage(message.id, message.body);
                                return;
                            }
                            if (message.type === 'highlightSelection') {
                                window.hoshiSelection?.highlightSelection(message.count || 0);
                                return;
                            }
                            if (message.type === 'clearSelection') {
                                window.hoshiSelection?.clearSelection();
                                return;
                            }
                            if (message.type === 'resetPopup') {
                                window.HoshiAndroidPopup.cancelPending();
                                window.popupId = null;
                                closeOverlay();
                                window.hoshiSelection?.clearSelection();
                                window.resetPopupResults?.();
                                return;
                            }
                            if (message.type === 'renderPopup') {
                                window.HoshiAndroidPopup.cancelPending();
                                window.popupId = message.popupId || null;
                                closeOverlay();
                                window.entryCount = message.entriesCount || 0;
                                var initialEntries = [];
                                if (message.initialEntryJson) {
                                    try {
                                        initialEntries[0] = JSON.parse(message.initialEntryJson);
                                    } catch (e) {
                                        initialEntries = [];
                                    }
                                }
                                if (window.replacePopupResults) {
                                    window.replacePopupResults(window.entryCount, initialEntries);
                                } else {
                                    window.lookupEntries = initialEntries;
                                    window.renderPopup();
                                }
                                return;
                            }
                            if (message.type === 'navigateBack') {
                                window.navigateBack?.();
                                return;
                            }
                            if (message.type === 'navigateForward') {
                                window.navigateForward?.();
                            }
                        });
                        webkit.messageHandlers.shellReady.postMessage(null);
                    })();
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    internal fun entryJsonString(result: LookupResult): String = result.toEntryJson().toString()

    internal fun dictionaryStylesJson(styles: Map<String, String>): JsonObject =
        buildJsonObject {
            styles.forEach { (dictionary, css) ->
                put(dictionary, css)
            }
        }

    private fun dictionaryNamesJson(names: Set<String>): String =
        buildJsonArray {
            names.sorted().forEach { add(JsonPrimitive(it)) }
        }.toString()

    private fun audioSourcesJson(settings: AudioSettings): String =
        buildJsonArray {
            settings.audioSources
                .filter { it.isEnabled }
                .forEach { source ->
                    add(JsonPrimitive(if (source == AudioSettings.LocalAudioSource) AudioSettings.InternalLocalAudioUrl else source.url))
                }
        }.toString()

    private fun popupCssNumber(value: Double): String {
        val formatted = String.format(Locale.US, "%.2f", value).trimEnd('0')
        return if (formatted.endsWith('.')) "${formatted}0" else formatted
    }

    private fun customCssStyle(css: String): String {
        val content = css.trim()
        if (content.isEmpty()) return ""
        return """<style id="popup-custom-css">${content.styleElementContentEscaped()}</style>"""
    }

    private fun String.styleElementContentEscaped(): String =
        replace(Regex("</style", RegexOption.IGNORE_CASE), "<\\/style")

    /** Escape `<` inside JSON literals embedded in inline `<script>` elements so `</script>` cannot break out. */
    private fun String.escapeInlineScriptJson(): String =
        replace("<", "\\u003c")

    private fun popupFontPrewarmScript(): String = """
        (function() {
            var prewarmedFaces = typeof WeakSet === 'function' ? new WeakSet() : null;
            function rememberFace(face) {
                if (!face) return false;
                if (prewarmedFaces) {
                    if (prewarmedFaces.has(face)) return false;
                    prewarmedFaces.add(face);
                }
                return true;
            }
            function syncAfterFontLoad() {
                if (typeof scheduleButtonFrameSyncAtVisualState === 'function') {
                    scheduleButtonFrameSyncAtVisualState();
                } else if (typeof scheduleButtonFrameSync === 'function') {
                    scheduleButtonFrameSync();
                }
            }
            window.hoshiPopupPrewarmFonts = function() {
                if (!document.fonts) return;
                var loads = [];
                try {
                    document.fonts.forEach(function(face) {
                        if (!rememberFace(face) || face.status !== 'unloaded' || typeof face.load !== 'function') {
                            return;
                        }
                        try {
                            loads.push(face.load().catch(function() {}));
                        } catch (e) {}
                    });
                } catch (e) {}
                if (!loads.length) return;
                Promise.all(loads).then(syncAfterFontLoad, syncAfterFontLoad);
            };
            window.hoshiPopupPrewarmFonts();
            setTimeout(window.hoshiPopupPrewarmFonts, 0);
            setTimeout(window.hoshiPopupPrewarmFonts, 100);
        })();
    """.trimIndent()

    private fun popupGestureScript(): String = """
        (function() {
            if (window.reducedMotionScrolling) {
                var reducedMotionStartY = 0;
                var root = function() {
                    return document.scrollingElement || document.documentElement || document.body;
                };
                var scrollByPopupHeight = function(direction) {
                    var scrollRoot = root();
                    var popupHeight = document.documentElement.clientHeight || window.innerHeight || scrollRoot.clientHeight;
                    var maxScroll = Math.max(0, scrollRoot.scrollHeight - popupHeight);
                    var current = scrollRoot.scrollTop || window.scrollY || 0;
                    var target = Math.max(0, Math.min(maxScroll, current + popupHeight * window.reducedMotionScrollScale * direction));
                    scrollRoot.scrollTop = target;
                    window.scrollTo(0, target);
                };
                document.addEventListener('touchstart', function(e) {
                    if (e.touches.length === 1) {
                        reducedMotionStartY = e.touches[0].clientY;
                    }
                }, { passive: true });
                document.addEventListener('touchmove', function(e) {
                    if (e.touches.length === 1 && e.cancelable) {
                        e.preventDefault();
                    }
                }, { passive: false });
                document.addEventListener('touchend', function(e) {
                    if (!e.changedTouches.length) return;
                    var delta = reducedMotionStartY - e.changedTouches[0].clientY;
                    var threshold = window.reducedMotionSwipeThreshold;
                    if (delta > threshold) {
                        scrollByPopupHeight(1);
                    } else if (delta < -threshold) {
                        scrollByPopupHeight(-1);
                    }
                }, { passive: true });
                document.addEventListener('wheel', function(e) {
                    if (e.deltaY === 0) return;
                    scrollByPopupHeight(e.deltaY > 0 ? 1 : -1);
                    e.preventDefault();
                }, { passive: false });
            }
            if (!window.swipeThreshold) {
                return;
            }
            var startX, startY;
            document.addEventListener('touchstart', function(e) {
                startX = e.touches[0].clientX;
                startY = e.touches[0].clientY;
            });
            document.addEventListener('touchend', function(e) {
                var dx = e.changedTouches[0].clientX - startX;
                var dy = e.changedTouches[0].clientY - startY;
                var absDx = Math.abs(dx);
                var absDy = Math.abs(dy);
                var isHorizontalDismiss = absDx > window.swipeThreshold && absDx > absDy * 1.75;
                var hasSelection = window.getSelection().toString();
                if (isHorizontalDismiss && !hasSelection) {
                    webkit.messageHandlers.swipeDismiss.postMessage(null);
                }
            });
        })();
    """.trimIndent()

    private fun LookupResult.toEntryJson(): JsonObject = buildJsonObject {
        put("expression", term.expression)
        put("reading", term.reading)
        put("matched", matched)
        putJsonArray("deinflectionTrace") {
            process.reversedArray().forEach { transformGroup ->
                add(
                    buildJsonObject {
                        put("name", transformGroup.name)
                        put("description", transformGroup.description)
                    },
                )
            }
        }
        putJsonArray("glossaries") {
            term.glossaries.forEach { glossary ->
                add(
                    buildJsonObject {
                        put("dictionary", glossary.dictName)
                        put("content", glossary.glossary)
                        put("definitionTags", glossary.definitionTags)
                        put("termTags", glossary.termTags)
                    },
                )
            }
        }
        putJsonArray("frequencies") {
            term.frequencies.forEach { frequency ->
                add(
                    buildJsonObject {
                        put("dictionary", frequency.dictName)
                        putJsonArray("frequencies") {
                            frequency.frequencies.forEach { tag ->
                                add(
                                    buildJsonObject {
                                        put("value", tag.value)
                                        put("displayValue", tag.displayValue)
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
        putJsonArray("pitches") {
            term.pitches.forEach { pitch ->
                add(
                    buildJsonObject {
                        put("dictionary", pitch.dictName)
                        putJsonArray("pitchPositions") {
                            pitch.pitchPositions.distinct().forEach { add(JsonPrimitive(it)) }
                        }
                    },
                )
            }
        }
        putJsonArray("rules") {
            term.rules.splitToSequence(' ')
                .filter { it.isNotBlank() }
                .forEach { add(JsonPrimitive(it)) }
        }
    }

    private const val androidColorSchemeCss = """
        html[data-hoshi-color-scheme="light"],
        html[data-hoshi-color-scheme="light"] body {
            --background-color: #fff;
            --background-color-light: #fff;
            --text-color: #000;
            color-scheme: light;
            background-color: #fff !important;
        }

        html[data-hoshi-color-scheme="light"] .overlay {
            background: #eee;
            color: #000;
        }

        html[data-hoshi-color-scheme="dark"],
        html[data-hoshi-color-scheme="dark"] body {
            --background-color: #000;
            --background-color-light: #000;
            --text-color: #fff;
            --text-color-light1: #aaaaaa;
            --text-color-light2: #999999;
            --text-color-light3: #888888;
            --text-color-light4: #777777;
            --background-color-dark1: #333333;
            color-scheme: dark;
            background-color: #000 !important;
        }

        html[data-hoshi-color-scheme="dark"] .overlay {
            background: #000;
            color: #fff;
        }

        html[data-hoshi-color-scheme="dark"] .glossary-group > div[data-dictionary] {
            color: var(--text-color) !important;
        }
    """

    private const val eInkPopupCss = """
        /*
         * Adapted from E Ink CSS for Yomitan:
         * https://github.com/Mansive/yomitan-eink-css
         */
        html[data-hoshi-eink-mode="true"],
        html[data-hoshi-eink-mode="true"] body {
            --background-color: #fff;
            --background-color-light: #fff;
            --text-color: #000;
            --text-color-light1: #000;
            --text-color-light2: #000;
            --text-color-light3: #000;
            --text-color-light4: #000;
            --background-color-dark1: #fff;
            color-scheme: light;
        }

        html[data-hoshi-eink-mode="true"] *,
        html[data-hoshi-eink-mode="true"] *::before,
        html[data-hoshi-eink-mode="true"] *::after {
            transition: none !important;
            animation-duration: 0s !important;
            box-shadow: none !important;
            text-shadow: none !important;
        }

        html[data-hoshi-eink-mode="true"] ::highlight(hoshi-selection) {
            background-color: transparent !important;
            color: inherit;
            text-decoration-line: underline;
            text-decoration-color: #000;
            text-decoration-thickness: 1.5px;
            text-underline-offset: 2px;
        }

        html[data-hoshi-eink-mode="true"] .deinflection-tag,
        html[data-hoshi-eink-mode="true"] .expr-tag,
        html[data-hoshi-eink-mode="true"] .glossary-tag,
        html[data-hoshi-eink-mode="true"] .pitch-dict-label {
            background-color: #fff !important;
            color: #000 !important;
            border: 1px solid #000 !important;
            border-radius: 0 !important;
        }

        html[data-hoshi-eink-mode="true"] .frequency-group {
            background-color: #fff !important;
            color: #000 !important;
            border: 1px solid #000 !important;
            border-radius: 0 !important;
        }

        html[data-hoshi-eink-mode="true"] .frequency-dict-label {
            background-color: #fff !important;
            color: #000 !important;
            border-right: 1px solid #000 !important;
        }

        html[data-hoshi-eink-mode="true"] .frequency-values {
            background-color: #fff !important;
            color: #000 !important;
        }

        html[data-hoshi-eink-mode="true"] .button-slot {
            border-radius: 0 !important;
            background-color: transparent !important;
            color: #000 !important;
            opacity: 1 !important;
        }

        html[data-hoshi-eink-mode="true"] .button-slot:active {
            background-color: #fff !important;
            outline: 1px solid #000 !important;
            outline-offset: -1px !important;
        }

        html[data-hoshi-eink-mode="true"] .glossary-group > summary::before {
            opacity: 1 !important;
        }

        html[data-hoshi-eink-mode="true"] .dict-label {
            opacity: 1 !important;
        }

        html[data-hoshi-eink-mode="true"] .overlay {
            background: #fff !important;
            color: #000 !important;
            border-top: 1px solid #000 !important;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"],
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] body {
            --background-color: #000;
            --background-color-light: #000;
            --text-color: #fff;
            --text-color-light1: #fff;
            --text-color-light2: #fff;
            --text-color-light3: #fff;
            --text-color-light4: #fff;
            --background-color-dark1: #000;
            color-scheme: dark;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .deinflection-tag,
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .expr-tag,
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .glossary-tag,
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .pitch-dict-label,
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .frequency-group {
            background-color: #000 !important;
            color: #fff !important;
            border: 1px solid #fff !important;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] ::highlight(hoshi-selection) {
            text-decoration-color: #fff;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .frequency-dict-label {
            background-color: #000 !important;
            color: #fff !important;
            border-right: 1px solid #fff !important;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .frequency-values,
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .button-slot,
        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .overlay {
            background-color: #000 !important;
            color: #fff !important;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .button-slot:active {
            outline: 1px solid #fff !important;
        }

        html[data-hoshi-color-scheme="dark"][data-hoshi-eink-mode="true"] .overlay {
            border-top: 1px solid #fff !important;
        }
    """

    private const val PopupAssetBaseUrl = "https://hoshi.local/popup"
}
