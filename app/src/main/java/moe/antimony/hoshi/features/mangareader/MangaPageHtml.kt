package moe.antimony.hoshi.features.mangareader

import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.ui.theme.largeScreenUiScale
import moe.antimony.hoshi.mokuro.MangaSmallTextRules
import moe.antimony.hoshi.mokuro.MokuroPage
import moe.antimony.hoshi.mokuro.MokuroTextBox

/**
 * Generates the self-contained HTML document for a single mokuro manga page.
 *
 * Layout strategy — chosen so the absolutely-positioned OCR boxes line up with the image
 * at *any* rendered size, including the letterboxing from `object-fit: contain`:
 *
 *  - Every size is a definite pixel value baked into the CSS, computed in [build] from the
 *    host WebView's viewport size (`viewportCssWidth`/`viewportCssHeight`). Nothing depends
 *    on the CSS layout viewport (`vw`/`vh`, `%`, `position: fixed` + `inset`) or on a JS
 *    `window.innerWidth` read: a WebView resolves those against its layout viewport, which
 *    it can report wrong — and `WebView.draw()` snapshots the page at that wrong size, which
 *    is what made an animated page turn capture a mis-sized, mis-centred outgoing page.
 *  - `.page` is a pixel-sized flexbox covering the viewport that centres a `.frame`.
 *  - `.frame` is the largest box with the image's aspect ratio that fits the viewport. The
 *    background `<img>` fills `.frame` exactly (`object-fit: contain`).
 *  - Every OCR box is a child of `.frame` positioned with **percentages** of the image's
 *    intrinsic pixel size, so it tracks `.frame`'s rendered size. The host reloads the page
 *    with fresh dimensions when the viewport actually changes (rotation), so the baked
 *    sizes are always correct for the current viewport.
 *
 * The OCR text is real, selectable DOM text (`<p>` per box). Every box is invisible by
 * default — the reader sees only the artwork — but it stays present and hit-testable.
 * Tapping a hidden box adds `.revealed`, which paints its text on a translucent plate; a
 * *second* tap on that revealed box runs the shared selection bridge to look the tapped word
 * up. When looking up a word, the popup uses the opposite side of the bubble from its
 * action row where space permits. Tapping empty artwork hides every revealed box again. A revealed
 * box also shows action buttons — ask ChatGPT about the bubble and, when the Copy setting is
 * on, copy the whole bubble's OCR text. All of these outcomes are routed through `window.hoshiManga.handleTap`
 * (see the page script) so a single tap path decides between them. `<p>` is used because
 * the shared selection script ([moe.antimony.hoshi.features.reader.ReaderSelectionScripts])
 * scopes its sentence scan to the nearest `p`, which conveniently bounds a scan to one box.
 *
 * This deliberately does **not** reuse `ReaderContentStyles` / the EPUB pagination JS:
 * those inject `column-width` / `writing-mode` / `!important` rules that fight absolute
 * positioning. The CSS here is minimal and manga-specific.
 *
 * Image URLs are emitted relative to the `https://hoshi.local/manga/` base URL so
 * [MangaWebResourceBridge] can intercept them via `WebViewClient.shouldInterceptRequest`.
 */
internal object MangaPageHtml {
    const val BASE_URL: String = "https://hoshi.local/manga/"

    /**
     * Builds the full HTML document for [page].
     *
     * @param backgroundCssColor CSS colour for the letterbox area around the image.
     * @param selectionScript JS to inject (the shared selection mechanism); injected verbatim
     *   inside a `<script>` tag so the page's `HoshiTextSelection` interface works on tap.
     * @param scanNonJapaneseText forwarded to `window.scanNonJapaneseText`, mirroring the
     *   EPUB reader so the selection scanner respects the dictionary setting.
     * @param eInkMode picks a high-contrast matched-word highlight (black-on-white) instead
     *   of the colour highlight, which is indistinct on a greyscale e-ink display.
     * @param viewportCssWidth the host WebView's viewport width in CSS pixels. Every layout
     *   size is computed from this and baked into the CSS as a definite px value, so nothing
     *   depends on the WebView's (unreliable) self-reported layout viewport — see the class
     *   doc for why `WebView.draw()` snapshots made that matter.
     * @param viewportCssHeight the host WebView's viewport height in CSS pixels (see
     *   [viewportCssWidth]).
     */
    fun build(
        page: MokuroPage,
        backgroundCssColor: String,
        selectionScript: String,
        scanNonJapaneseText: Boolean,
        eInkMode: Boolean,
        viewportCssWidth: Int,
        viewportCssHeight: Int,
        /**
         * When `true`, the tap handler combines reveal + lookup on the first tap. Default
         * `false` preserves the two-tap-to-lookup behaviour: first reveal, then look up.
         */
        singleTapLookup: Boolean = false,
        /**
         * When `true`, emits `font-family: 'Noto Sans JP', sans-serif` on `.ocr-box`,
         * matching the Gnathonic mokuro-reader web app. Default `false` inherits the
         * platform's system sans-serif (no inline `font-family` rule).
         */
        useNotoSansJpFont: Boolean = false,
        /**
         * When `true`, a revealed bubble shows Copy beside the ChatGPT button, both compact.
         * When `false` (the default, matching ReaderSettings.mangaShowCopyButton), only the
         * ChatGPT button is shown, drawn larger.
         */
        showCopyButton: Boolean = false,
        enlargeSmallText: Boolean = true,
        smallTextAmount: Int = MangaSmallTextRules.defaults.amount,
        smallTextThreshold: Int = MangaSmallTextRules.defaults.threshold,
        textSizePreview: Boolean = false,
        imageUrl: String = encodeImagePath(page.imagePath),
        translateLabel: String = "",
        copyLabel: String = "",
        furigana: Map<Int, List<MangaFuriganaSpan>> = emptyMap(),
        scanLength: Int = DictionarySettings().scanLength,
    ): String {
        val imageWidth = page.imageWidth.coerceAtLeast(1)
        val imageHeight = page.imageHeight.coerceAtLeast(1)
        // The largest box with the image's aspect ratio that fits the viewport — the
        // `object-fit: contain` fit, computed here so it can be baked into the CSS as a
        // definite px size (no `vw`/`vh`, no JS, no layout-viewport dependency).
        val viewportWidth = viewportCssWidth.coerceAtLeast(1)
        val viewportHeight = viewportCssHeight.coerceAtLeast(1)
        val fitScale = minOf(
            viewportWidth.toDouble() / imageWidth,
            viewportHeight.toDouble() / imageHeight,
        )
        val frameWidthCss = formatNumber(imageWidth * fitScale)
        val frameHeightCss = formatNumber(imageHeight * fitScale)
        val actionButtons = actionButtonsHtml(showCopyButton, translateLabel, copyLabel)
        val sizes = MangaSmallTextRules.fontSizes(page.textBoxes.map { it.originalFontSize },
            enlargeSmallText, smallTextAmount, smallTextThreshold)
        val boxes = page.textBoxes.zip(sizes).joinToString("\n") { (box, fontSize) ->
            textBoxHtml(box, imageWidth, imageHeight, actionButtons, fontSize, page.index,
                enlargeSmallText, furigana[box.blockIndex].orEmpty())
        }
        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="frame-src 'self'; object-src 'none'; form-action 'none'">
            <meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=5, user-scalable=yes">
            <style>
            ${pageCss(backgroundCssColor, eInkMode, viewportWidth, viewportHeight, frameWidthCss, frameHeightCss, useNotoSansJpFont)}
            </style>
            </head>
            <body class="${if (textSizePreview) "text-size-preview" else ""}">
            <div class="page">
              <div class="frame" data-page-index="${page.index}" data-image-width="$imageWidth" data-image-height="$imageHeight">
                <img class="page-image" src="${escapeAttribute(imageUrl)}" alt="">
                <div class="ocr-layer">
            $boxes
                </div>
              </div>
            </div>
            <script>
            window.scanNonJapaneseText = $scanNonJapaneseText;
            (function() {
              // Place the dictionary popup clear of the whole OCR text box (the sentence
              // being read), not just the tapped character. The shared selection script
              // reports the tapped character's tiny rect; here HoshiTextSelection.postMessage
              // is wrapped so the containing .ocr-box's PAINTED extent is substituted before
              // the payload reaches the bridge. The tapped glyph gives the card a closer
              // anchor when the bubble spans most of the viewport.
              //
              // The extent is taken from a Range over the box contents, NOT
              // box.getBoundingClientRect(): the OCR box has a FIXED height (needed for
              // wrap-fallback overflow detection) but revealed OCR text can render taller
              // than mokuro's detected region, so trailing glyphs (e.g. ！？) overflow past
              // the box edge with overflow:visible. getBoundingClientRect() measures only
              // the border-box, so the popup would clear the box yet still cover the spilled
              // ！？. The Range captures the painted text extent; union with the box rect
              // so the dictionary avoids the entire bubble.
              // Exposed on window so it can be exercised directly in the instrumented
              // WebView test (a real layout engine is the only way to reproduce the
              // text-overflow this guards against).
              window.hoshiOcrTextExtent = function(box) {
                var text = box.querySelector('p');
                var left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
                try {
                  var range = document.createRange();
                  range.selectNodeContents(text);
                  var rects = [range.getBoundingClientRect()];
                  text.querySelectorAll('rt').forEach(function(rt) {
                    Array.from(rt.getClientRects()).forEach(function(rect) { rects.push(rect); });
                  });
                  rects.forEach(function(cr) {
                    if (!cr || !(cr.width > 0 || cr.height > 0)) return;
                    left = Math.min(left, cr.left);
                    top = Math.min(top, cr.top);
                    right = Math.max(right, cr.right);
                    bottom = Math.max(bottom, cr.bottom);
                  });
                } catch (e) {}
                if (!isFinite(left)) return text.getBoundingClientRect();
                if (box.classList.contains('furigana-scroll')) {
                  var clip = text.getBoundingClientRect();
                  left = Math.max(left, clip.left); top = Math.max(top, clip.top);
                  right = Math.min(right, clip.right); bottom = Math.min(bottom, clip.bottom);
                }
                return {left:left, top:top, right:right, bottom:bottom};
              }
              window.hoshiOcrBoxExtent = function(box) {
                var r = box.getBoundingClientRect();
                var text = window.hoshiOcrTextExtent(box);
                var left = Math.min(r.left, text.left), top = Math.min(r.top, text.top);
                var right = Math.max(r.right, text.right), bottom = Math.max(r.bottom, text.bottom);
                return { x: left, y: top, width: right - left, height: bottom - top };
              };
              var selectionSequence = 0;
              var native = window.HoshiTextSelection;
              if (native) {
                window.HoshiTextSelection = {
                  postMessage: function(json) {
                    try {
                      var sel = window.hoshiSelection && window.hoshiSelection.selection;
                      var node = sel && sel.startNode;
                      var el = node && (node.nodeType === 1 ? node : node.parentElement);
                      var box = el && el.closest && el.closest('.ocr-box');
                      if (box) {
                        var manga = window.hoshiManga;
                        var extent = window.hoshiOcrBoxExtent(box);
                        var data = JSON.parse(json);
                        data.mangaLoadSequence = window.hoshiMangaLoadSequence;
                        sel.mangaSelectionSequence = ++selectionSequence;
                        data.mangaSelectionSequence = selectionSequence;
                        if (manga) {
                          data.mangaPopupOnLeft = manga.dictionaryOnLeft(extent);
                          if (data.rect) data.mangaLookupGlyphRect = manga.hostRectFromViewportRect(data.rect);
                        }
                        data.rect = manga ? manga.hostRectFromViewportRect(extent) : extent;
                        if (manga) {
                          var text = box.querySelector('p');
                          // Keep the exact location in base OCR text. The sentence offset
                          // resets at each line and cannot distinguish repeated phrases.
                          if (text && window.hoshiSelection.createWalker) {
                            var walker = window.hoshiSelection.createWalker(text);
                            var offset = sel.startOffset, current;
                            while ((current = walker.nextNode()) && current !== node) {
                              offset += current.textContent.length;
                            }
                            if (current === node) {
                              data.mangaBlockId = box.dataset.hoshiBlock;
                              data.mangaBubbleText = manga.bubbleText(box);
                              data.mangaOffset = offset;
                            }
                          }
                          manga.lookupAnchor = {
                            box: box, rect: data.rect, scrollLeft: text.scrollLeft, scrollTop: text.scrollTop
                          };
                        }
                        json = JSON.stringify(data);
                      }
                    } catch (e) {}
                    window.hoshiMangaDictionary?.discardSelection();
                    var presentation = native.postMessage(json);
                    if (presentation) window.hoshiMangaDictionary?.presentTap(JSON.parse(presentation));
                  }
                };
              }
            })();
            $selectionScript
            $MANGA_TAP_HANDLER_SCRIPT
            window.hoshiManga && window.hoshiManga.setSingleTapLookup($singleTapLookup);
            if ($textSizePreview) {
              window.hoshiManga.revealPreview = function() {
                this.clearRevealed();
                document.querySelectorAll('.ocr-box').forEach(function(box) {
                  var vv = window.visualViewport, r = box.getBoundingClientRect();
                  if (!vv || (r.right > vv.offsetLeft && r.left < vv.offsetLeft + vv.width &&
                              r.bottom > vv.offsetTop && r.top < vv.offsetTop + vv.height)) {
                    window.hoshiManga.layoutReveal(box);
                  }
                  box.classList.add('revealed');
                  box.setAttribute('aria-pressed', 'true');
                });
                this.notifyScrollableBubbleRegions();
              };
              window.hoshiManga.revealPreview();
              var previewFitTimer;
              function refitPreviewAfterViewportChange() {
                clearTimeout(previewFitTimer);
                previewFitTimer = setTimeout(function() { window.hoshiManga.revealPreview(); }, 120);
              }
              if (window.visualViewport) {
                window.visualViewport.addEventListener('resize', refitPreviewAfterViewportChange);
                window.visualViewport.addEventListener('scroll', refitPreviewAfterViewportChange);
              }
            } else {
              window.hoshiManga && window.hoshiManga.installTapListener($scanLength);
            }
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun pageCss(
        backgroundCssColor: String,
        eInkMode: Boolean,
        viewportCssWidth: Int,
        viewportCssHeight: Int,
        frameWidthCss: String,
        frameHeightCss: String,
        useNotoSansJpFont: Boolean,
    ): String {
        // On a greyscale e-ink display a colour highlight is nearly indistinguishable from
        // the OCR plate, so the matched word is shown inverted (black plate, white text) for
        // maximum contrast; on a colour display it gets the usual amber highlight.
        val wordBackground = if (eInkMode) "#000" else "#ffd400"
        val wordForeground = if (eInkMode) "#fff" else "#000"
        // Optional explicit `font-family` on the OCR text. When the setting is off (the
        // default), this is an empty string so the rendered CSS is identical to before
        // the setting existed — Android resolves the system sans-serif to its built-in
        // Noto Sans CJK JP for Japanese characters anyway.
        val ocrBoxFontFamilyRule = if (useNotoSansJpFont) {
            "font-family: 'Noto Sans JP', 'Noto Sans CJK JP', sans-serif;"
        } else {
            ""
        }
        return """
        /* Chromium draws a tap-highlight flash on every press of the page (the page has a
           document click listener); on an e-ink screen each flash is a full panel refresh,
           even for a tap that changes nothing. Suppress it. */
        * { margin: 0; padding: 0; box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
        html, body {
          width: 100%;
          height: 100%;
          background: $backgroundCssColor;
          overflow: hidden;
          -webkit-text-size-adjust: 100%;
        }
        .page {
          /* OCR text may extend beyond the artwork. Keep it from making a fitted page
             horizontally scrollable, which would block page-turn swipes. */
          overflow: hidden;
          /* A definite pixel-sized box covering the viewport, sized from the host-provided
             viewport (see build()). It deliberately does not pin itself with viewport-edge
             insets: those resolve against the CSS layout viewport, which a WebView can
             report wrong — and WebView.draw() then snapshots the page at that wrong size
             and centring, which made an animated page turn slide a mis-sized outgoing page. */
          position: absolute;
          top: 0;
          left: 0;
          width: ${viewportCssWidth}px;
          height: ${viewportCssHeight}px;
          background: $backgroundCssColor;
          display: flex;
          align-items: center;
          justify-content: center;
        }
        .frame {
          position: relative;
          /* The largest aspect-correct box that fits the viewport, computed in build() and
             baked in as a definite pixel size — that is what makes the percentage-positioned
             OCR boxes and the cqw font units resolve, and inline-size containment makes
             cqw = 1% of .frame's width. */
          width: ${frameWidthCss}px;
          height: ${frameHeightCss}px;
          container-type: inline-size;
        }
        .page-image {
          display: block;
          width: 100%;
          height: 100%;
          object-fit: contain;
          -webkit-user-select: none;
          user-select: none;
          pointer-events: none;
        }
        .ocr-layer {
          position: absolute;
          inset: 0;
        }
        .ocr-box {
          position: absolute;
          line-height: 1.1;
          /* Invisible by default: the OCR text stays in the DOM (so a tap can hit-test a
             word and the box itself is hit-testable) but transparent, so the reader sees
             only the artwork. A tap adds `.revealed`, which paints the text on a solid
             white plate. Selectable so a tap looks the word up in the dictionary.

             The box has *fixed* width/height in `textBoxHtml` (not `min-*`) so a runtime
             pass can detect overflow via `scrollWidth > clientWidth`. The parser's
             adaptive font-size clamp (`MokuroBookParser.clampMokuroFontSize`) is what
             keeps the text inside the OCR-detected box at the default nowrap layout;
             without it, mokuro's frequently-overshooting `font_size` would spill past
             the white plate as invisible black-on-black text over dark artwork.

             `white-space: pre` preserves the literal `\n` we use to separate mokuro
             lines (see textBoxHtml) without permitting soft wrap, so each line keeps its
             own row/column at mokuro's intended layout. The MANGA_TAP_HANDLER_SCRIPT's
             wrap-fallback may add `.wrap` per-box at first reveal — when mokuro mis-
             detected a tall narrow bubble as horizontal, the un-wrapped text is a tiny
             single-row strip; switching to wrap mode and scaling up gets a larger,
             readable compact block that visually reads like vertical Japanese. */
          white-space: pre;
          color: transparent;
          background: transparent;
          border-radius: 3px;
          padding: 0.08em;
          $ocrBoxFontFamilyRule
          -webkit-user-select: text;
          user-select: text;
        }
        .ocr-box.wrap {
          /* See the wrap-fallback in MANGA_TAP_HANDLER_SCRIPT: enabled per-box when
             wrapping permits a meaningfully larger font than nowrap. `pre-wrap` keeps the
             `\n` row separators meaningful while allowing additional soft-wrap, and
             `word-break: break-all` is what makes a Japanese string break at every
             character (the default `normal` won't, because the document has no `lang`
             hint and CJK soft-wrap opportunities aren't inferred). */
          white-space: pre-wrap;
          word-break: break-all;
          overflow-wrap: anywhere;
        }
        .ocr-box.revealed {
          /* A solid white plate behind the black OCR text, plus a white halo on the glyphs
             as a safety net for anything that still pokes past the plate. */
          color: #000;
          background: #fff;
          z-index: 1;
          text-shadow:
            1px 1px 1px #fff, -1px 1px 1px #fff, 1px -1px 1px #fff, -1px -1px 1px #fff,
            2px 0 2px #fff, -2px 0 2px #fff, 0 2px 2px #fff, 0 -2px 2px #fff;
        }
        .ocr-box.vertical {
          writing-mode: vertical-rl;
          text-orientation: upright;
        }
        /* The marks retain their individual OCR offsets but share a single vertical cell. */
        .ocr-box.vertical .ocr-dots {
          text-combine-upright: all;
          -webkit-text-fill-color: transparent;
          text-shadow: none;
          background: radial-gradient(circle, currentColor 0.04em, transparent 0.065em)
                      center top / 100% 33.333333% repeat-y;
        }
        .ocr-box.vertical .ocr-dots.pair { background-size: 100% 50%; }
        .ocr-box p {
          margin: 0;
        }
        /* Ruby inherits transparency until reveal. A taller line box reserves room above
           each horizontal row, or to the right of each vertical column, for the reading. */
        .ocr-box.has-furigana {
          line-height: 1.7;
          padding: 0.5em 0.15em 0.15em;
        }
        /* Keep the printed column rhythm. Chromium adds ruby ascent even with a tight
           line-height. Reclaim its side bearings and reserve the outer gutter inside
           the paragraph so it also survives when a large bubble scrolls. */
        .ocr-box.has-furigana.vertical {
          line-height: 1.35;
          padding: 0.08em 0 0.08em 0.08em;
          text-shadow: none;
        }
        .ocr-box.has-furigana.vertical p { padding-right: 0.32em; }
        /* Hidden OCR remains hit-testable only in its original mokuro rectangle. Ruby
           and long base text must not create invisible targets over nearby artwork. */
        .ocr-box.has-furigana:not(.revealed) { overflow: hidden; }
        .ocr-box.has-furigana ruby { ruby-position: over; }
        .ocr-box.has-furigana rt {
          font-size: 0.5em;
          line-height: 1;
          -webkit-user-select: none;
          user-select: none;
        }
        .ocr-box.revealed.has-furigana p {
          --word-color: $wordBackground;
          background: var(--word-runs, none) #fff;
        }
        .ocr-box.revealed.has-furigana rt { background: #fff; }
        .ocr-box.has-furigana.vertical rt {
          font-size: clamp(0.34em, var(--ruby-fit, 0.4em), 0.4em);
          margin: 0 -0.16em;
          background: transparent;
        }
        /* A pathological OCR bubble may exceed a whole screen at its original glyph size.
           Keep it readable and scroll only its text; the action row stays outside the clip. */
        .ocr-box.furigana-scroll p { width: 100%; height: 100%; overflow: auto; }
        /* Action buttons (copy, ChatGPT): shown only on a revealed box, in a row floated
           just *above* the box's top-right corner — never over the text. (A box tightly
           bounds its OCR text, and a vertical-rl bubble even starts in the top-right
           corner, so any in-box placement covers characters.) The manga tap handler routes
           a hit on one of these to its native bridge instead of a word lookup. Buttons are
           sized in `em` so they track the box's text, with a px floor so they stay usable
           tap targets on small bubbles. The row resets vertical text-box writing mode so
           the buttons stay side-by-side, then reverses visual order so ChatGPT sits to the
           right of copy. */
        .ocr-actions {
          display: none;
          position: absolute;
          bottom: 100%;
          right: 0;
          margin-bottom: 3px;
          transform-origin: top left;
          writing-mode: horizontal-tb;
          text-orientation: mixed;
          flex-direction: row-reverse;
          gap: 3px;
          z-index: 2;
        }
        .ocr-box.revealed .ocr-actions {
          display: flex;
        }
        .text-size-preview .ocr-actions {
          visibility: hidden;
          pointer-events: none;
        }
        .ocr-action-btn {
          zoom: ${largeScreenUiScale(viewportCssWidth.toDouble(), viewportCssHeight.toDouble())};
          box-sizing: border-box;
          width: 1.7em;
          height: 1.7em;
          min-width: 20px;
          min-height: 20px;
          padding: 0.3em;
          display: flex;
          align-items: center;
          justify-content: center;
          border: none;
          border-radius: 5px;
          background: #1b1b1b;
          color: #fff;
          cursor: pointer;
          -webkit-user-select: none;
          user-select: none;
        }
        /* 1.14 times each paired dimension gives approximately 30% more area. Keep the
           em size and minimum in the same proportion, including on tiny OCR bubbles. */
        .ocr-actions.solo .ocr-action-btn {
          width: 1.938em;
          height: 1.938em;
          min-width: 22.8px;
          min-height: 22.8px;
          padding: 0.342em;
          border-radius: 5.7px;
        }
        .ocr-action-btn svg {
          width: 100%;
          height: 100%;
          display: block;
          /* Let elementFromPoint resolve to the button itself, not the inner SVG. */
          pointer-events: none;
        }
        ::selection { background: rgba(70, 130, 220, 0.45); }
        /* The dictionary-matched word is highlighted through the CSS Custom Highlight API
           (the shared selection script does CSS.highlights.set('hoshi-selection', ...)).
           Without this rule the highlight paints nothing, so a tap gives no feedback about
           which word it landed on — this makes the matched word visibly light up. */
        ::highlight(hoshi-selection) { background: $wordBackground; color: $wordForeground; }
        /* A vertical ruby selection paints one inset background per column. Keep the
           native foreground (including white text on E-ink) and the original ranges. */
        .ocr-box.vertical.has-furigana.revealed p.word-painted::highlight(hoshi-selection),
        .ocr-box.vertical.has-furigana.revealed p.word-painted *::highlight(hoshi-selection) {
          background-color: transparent;
        }
    """.trimIndent()
    }

    private fun textBoxHtml(
        box: MokuroTextBox,
        imageWidth: Int,
        imageHeight: Int,
        actionButtons: String,
        fontSize: Int,
        pageIndex: Int? = null,
        enlargeSmallText: Boolean = true,
        furigana: List<MangaFuriganaSpan> = emptyList(),
    ): String {
        val leftPct = percent(box.left, imageWidth)
        val topPct = percent(box.top, imageHeight)
        val widthPct = percent(box.width, imageWidth)
        val heightPct = percent(box.height, imageHeight)
        // Font size is in image pixels; express it relative to image width so it scales
        // with the rendered frame (cqw = 1% of the container's width).
        val fontCqw = percent(fontSize, imageWidth)
        val verticalClass = if (box.vertical) " vertical" else ""
        // Join with literal `\n` so the existing shared selection scanner
        // (ReaderSelectionScripts.kt) sees mokuro's line boundaries as sentence
        // delimiters. The `\n` is preserved by `.ocr-box`'s `white-space: pre` default
        // (and `pre-wrap` once wrap-fallback promotes the box), so it renders as a real
        // line break — `<br>` would render the same but produces a separate text node
        // that the scanner's `TreeWalker(SHOW_TEXT)` skips. The selection bridge
        // verifies continuations against this box before joining wrapped words.
        val canonicalText = box.lines.joinToString("\n")
        val text = rubyHtml(canonicalText, furigana, box.vertical)
        val furiganaClass = if (text.hasFurigana) " has-furigana" else ""
        // Fixed width/height (not `min-*`) so the wrap-fallback can detect text overflow
        // via `scrollWidth > clientWidth`. The parser's font-size clamp (see
        // MokuroBookParser.clampMokuroFontSize) guarantees the un-wrapped text already
        // fits at this OCR-box size, so going from `min-*` to fixed doesn't visibly change
        // any normal bubble — it just exposes the overflow signal the fallback needs.
        // role/aria/tabindex expose the bubble to TalkBack as a toggleable button. The text
        // inside the <p> is announced as the button's accessible name; aria-pressed flips
        // when the .revealed class is added/removed (see handleTap + clearRevealed below).
        // The bubble's mokuro address, used to look up its pre-computed offline translation.
        // Same form on every platform and in the desktop tool: `p{pageIndex}b{blockIndex}`.
        val blockAttribute = if (pageIndex != null) {
            """ data-enlarge-text="$enlargeSmallText" data-hoshi-block="p${pageIndex}b${box.blockIndex}""""
        } else {
            ""
        }
        return """    <div class="ocr-box$verticalClass$furiganaClass"$blockAttribute role="button" tabindex="0" """ +
            """data-ocr-text="${escapeAttribute(canonicalText)}" aria-label="${escapeAttribute(canonicalText)}" """ +
            """aria-pressed="false" style="left: $leftPct%; top: $topPct%; """ +
            """width: $widthPct%; height: $heightPct%; font-size: ${fontCqw}cqw;">""" +
            """<p>${text.html}</p>$actionButtons</div>"""
    }

    private data class RubyHtml(val html: String, val hasFurigana: Boolean)

    private val repeatedDots = Regex("[.．・･·]{2,}")

    private fun StringBuilder.appendBase(text: String, vertical: Boolean) {
        var cursor = 0
        if (vertical) for (run in repeatedDots.findAll(text)) {
            append(escapeHtmlText(text.substring(cursor, run.range.first)))
            cursor = run.range.first
            while (cursor <= run.range.last) {
                // Four marks use two pairs, so a run never leaves a stray single mark.
                val left = run.range.last + 1 - cursor
                val count = if (left == 2 || left == 4) 2 else 3
                append(if (count == 2) """<span class="ocr-dots pair">""" else """<span class="ocr-dots">""")
                append(text, cursor, cursor + count)
                append("</span>")
                cursor += count
            }
        }
        append(escapeHtmlText(text.substring(cursor)))
    }

    /** Treat readings as data: offsets must preserve complete Unicode characters and lines. */
    private fun rubyHtml(text: String, spans: List<MangaFuriganaSpan>, vertical: Boolean): RubyHtml {
        fun validBoundary(offset: Int): Boolean = offset == 0 || offset == text.length ||
            !(text[offset].isLowSurrogate() && text[offset - 1].isHighSurrogate())
        var cursor = 0
        var annotated = false
        val html = buildString {
            for (span in spans.sortedBy { it.start }) {
                val end = span.start.toLong() + span.length.toLong()
                if (span.start < cursor || span.start < 0 || span.length <= 0 || end > text.length ||
                    !validBoundary(span.start) || !validBoundary(end.toInt()) ||
                    span.reading.isBlank() || span.reading.any { it.isISOControl() } ||
                    text.substring(span.start, end.toInt()).any { it == '\n' || it == '\r' }) continue
                appendBase(text.substring(cursor, span.start), vertical)
                append("<ruby>")
                val base = text.substring(span.start, end.toInt())
                append(escapeHtmlText(base))
                // Fit long kana to their base without counting a supplementary kanji twice.
                val fit = base.codePointCount(0, base.length).toDouble() /
                    span.reading.codePointCount(0, span.reading.length)
                if (fit < 0.4) append("""<rt style="--ruby-fit:${fit}em">""") else append("<rt>")
                append(escapeHtmlText(span.reading))
                append("</rt></ruby>")
                cursor = end.toInt()
                annotated = true
            }
            appendBase(text.substring(cursor), vertical)
        }
        return RubyHtml(html, annotated)
    }

    /**
     * The action buttons baked into every box; CSS keeps them hidden until the box is
     * `.revealed`. A tap on one is recognised by [MANGA_TAP_HANDLER_SCRIPT], which routes it
     * to a native bridge instead of starting a word lookup:
     *
     *  - the ChatGPT button (a sparkles glyph) -> `HoshiMangaAi`;
     *  - the copy button (the standard two-rectangle glyph) -> `HoshiMangaClipboard`, only
     *    when [showCopyButton] is on. Without it the row is marked `solo` and the ChatGPT
     *    button is drawn larger.
     */
    private fun actionButtonsHtml(showCopyButton: Boolean, translateLabel: String, copyLabel: String): String {
        val buttons = aiButtonHtml(translateLabel)
        return if (showCopyButton) {
            """<div class="ocr-actions">$buttons${copyButtonHtml(copyLabel)}</div>"""
        } else {
            """<div class="ocr-actions solo">$buttons</div>"""
        }
    }

    private fun aiButtonHtml(label: String): String =
        """<button class="ocr-action-btn ocr-ai-btn" type="button" aria-label="${escapeAttribute(label)}">""" +
        """<svg viewBox="0 0 24 24" fill="currentColor">""" +
        """<path d="M11 2.5l1.8 4.7L17.5 9l-4.7 1.8L11 15.5l-1.8-4.7L4.5 9l4.7-1.8L11 2.5z"></path>""" +
        """<path d="M18 13l.95 2.05L21 16l-2.05.95L18 19l-.95-2.05L15 16l2.05-.95L18 13z"></path>""" +
        """</svg></button>"""

    private fun copyButtonHtml(label: String): String =
        """<button class="ocr-action-btn ocr-copy-btn" type="button" """ +
        """aria-label="${escapeAttribute(label)}">""" +
        """<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" """ +
        """stroke-linecap="round" stroke-linejoin="round">""" +
        """<rect x="9" y="9" width="11" height="11" rx="2"></rect>""" +
        """<path d="M5 15V5a2 2 0 0 1 2-2h10"></path></svg></button>"""

    /**
     * The single tap entry point for the manga page, called by [MangaReaderWebView.selectAt].
     * It inspects the element under the tap and picks one of four outcomes:
     *
     *  - ChatGPT button -> hand the whole bubble's OCR text to `HoshiMangaAi`, returning
     *    `'__ai__'` so the caller leaves the lookup popup untouched;
     *  - copy button -> copy the whole bubble's OCR text via `HoshiMangaClipboard`, and
     *    return `'__copied__'` so the caller leaves the lookup popup untouched;
     *  - a not-yet-revealed text box -> add `.revealed` to paint that bubble's text and show
     *    its action buttons, returning `'__revealed__'` so the caller dismisses any prior
     *    lookup; the next tap looks up the word;
     *  - an already-revealed text box -> run the shared `selectText` so the tapped word is
     *    looked up (its return value flows back out);
     *  - empty artwork -> strip `.revealed` from every box and clear the active selection,
     *    returning `null` so the caller dismisses the lookup popup.
     */
    private val MANGA_TAP_HANDLER_SCRIPT: String = """
        (function() {
          window.hoshiManga = {
            // Chromium's native vertical highlight extends into the next column's
            // readings. Merge only base cells in the same visual column, including
            // single-node words. Never modify the text, selection or tap rectangles.
            verticalWordRuns: function(p, ranges) {
              var columns = [];
              for (var range of ranges) {
                for (var cell of range.getClientRects()) {
                  if (cell.width <= 0 || cell.height <= 0) continue;
                  var last = columns[columns.length - 1];
                  var centre = cell.left + cell.width / 2;
                  if (last && centre > last.left && centre < last.right) {
                    columns[columns.length - 1] = window.hoshiRubyGeometry.unionRect(last, cell);
                  } else {
                    columns.push(cell);
                  }
                }
              }
              // Start with Seiun's iOS inset. Chromium ruby bearings can be wider,
              // so also leave a pixel of air beside any reading touching this run.
              var em = parseFloat(getComputedStyle(p).fontSize);
              var inset = Math.min(0.16 * em, Math.max(2.5, 0.11 * em));
              var readings = Array.from(p.querySelectorAll('rt'), rt => rt.getBoundingClientRect());
              return columns.map(function(r) {
                var left = r.left + inset;
                for (var rt of readings) {
                  if (rt.left < r.left && rt.right < r.left + r.width / 2 &&
                      rt.top < r.bottom && rt.bottom > r.top) {
                    left = Math.max(left, rt.right + 1 / devicePixelRatio);
                  }
                }
                return {right:r.right, top:r.top, width:r.right - left, height:r.height};
              });
            },
            // Horizontal text keeps its native highlight. Only bridge the seams
            // where Chromium rounds two neighboring ruby and kana cells separately.
            horizontalWordJoins: function(ranges) {
              var joins = [];
              for (var i = 1; i < ranges.length; i++) {
                if (ranges[i - 1].startContainer === ranges[i].startContainer) continue;
                var a = ranges[i - 1].getBoundingClientRect(), b = ranges[i].getBoundingClientRect();
                var centre = b.top + b.height / 2;
                if (centre > a.top && centre < a.bottom) joins.push(window.hoshiRubyGeometry.unionRect(a, b));
              }
              return joins;
            },
            paintWordBackground: function(ranges) {
              this.highlightedParagraph?.style.removeProperty('--word-runs');
              this.highlightedParagraph?.classList.remove('word-painted');
              this.highlightedParagraph = null;
              if (!ranges?.length) return;
              var p = ranges[0].startContainer.parentElement.closest('.ocr-box.has-furigana p');
              if (!p) return;
              var vertical = p.parentElement.classList.contains('vertical');
              var runs = vertical ? this.verticalWordRuns(p, ranges) : this.horizontalWordJoins(ranges);
              if (!runs.length) return;
              var origin = p.getBoundingClientRect();
              var layers = runs.map(function(r) {
                // Vertical-rl scrolls from the right, with a negative scrollLeft.
                var x = vertical ? 'right ' + (origin.right - r.right - p.scrollLeft)
                                 : 'left ' + (r.left - origin.left + p.scrollLeft);
                var y = r.top - origin.top + p.scrollTop;
                return 'linear-gradient(var(--word-color), var(--word-color)) ' + x + 'px top ' + y + 'px / ' +
                  r.width + 'px ' + r.height + 'px no-repeat local';
              });
              p.style.setProperty('--word-runs', layers.join(','));
              if (vertical) p.classList.add('word-painted');
              this.highlightedParagraph = p;
            },
            hostScaleValue: 1,
            actionInsets: [0, 0, 0, 0],
            lookupAnchor: null,
            dictionaryFrame: null,
            placeDictionaryFrame: function(iframe, rect) {
              this.dictionaryFrame = { element: iframe, rect: rect };
              var scale = this.hostScale();
              var viewport = window.visualViewport;
              var style = iframe.style;
              // The iframe keeps the native card width for text layout at every manga zoom.
              style.position = 'fixed';
              style.left = ((viewport ? viewport.offsetLeft : 0) + rect.left / scale) + 'px';
              style.top = ((viewport ? viewport.offsetTop : 0) + rect.top / scale) + 'px';
              style.width = rect.width + 'px';
              style.height = rect.height + 'px';
              style.transformOrigin = 'top left';
              style.transform = scale === 1 ? 'none' : 'scale(' + (1 / scale) + ')';
            },
            clearDictionaryFrame: function(iframe) {
              if (this.dictionaryFrame && this.dictionaryFrame.element === iframe) this.dictionaryFrame = null;
            },
            // When true, the first tap on a bubble both reveals and looks up immediately.
            // Default false preserves the two-tap-to-lookup model.
            singleTapLookupValue: false,
            setHostScale: function(scale, insets) {
              if (typeof scale === 'number' && isFinite(scale) && scale > 0) {
                this.hostScaleValue = scale;
                if (insets) this.actionInsets = insets;
                refreshActions();
              }
            },
            setSingleTapLookup: function(enabled) {
              this.singleTapLookupValue = !!enabled;
            },
            hostScale: function() {
              var scale = this.hostScaleValue;
              return isFinite(scale) && scale > 0 ? scale : 1;
            },
            hostRectFromViewportRect: function(rect) {
              var scale = this.hostScale();
              var viewport = window.visualViewport;
              var offsetLeft = viewport && typeof viewport.offsetLeft === 'number'
                ? viewport.offsetLeft
                : 0;
              var offsetTop = viewport && typeof viewport.offsetTop === 'number'
                ? viewport.offsetTop
                : 0;
              return {
                x: (rect.x - offsetLeft) * scale,
                y: (rect.y - offsetTop) * scale,
                width: rect.width * scale,
                height: rect.height * scale
              };
            },
            imageCropFromHostRect: function(left, top, right, bottom, hostWidth, hostHeight) {
              var frame = document.querySelector('.frame');
              if (!frame) return null;
              var viewport = window.visualViewport;
              var scale = this.hostScale();
              var viewportWidth = viewport && typeof viewport.width === 'number'
                ? viewport.width
                : window.innerWidth / scale;
              var viewportHeight = viewport && typeof viewport.height === 'number'
                ? viewport.height
                : window.innerHeight / scale;
              var offsetLeft = viewport && typeof viewport.offsetLeft === 'number'
                ? viewport.offsetLeft
                : 0;
              var offsetTop = viewport && typeof viewport.offsetTop === 'number'
                ? viewport.offsetTop
                : 0;
              var frameRect = frame.getBoundingClientRect();
              var pageIndex = parseInt(frame.dataset.pageIndex || '-1', 10);
              var imageWidth = parseInt(frame.dataset.imageWidth || '0', 10);
              var imageHeight = parseInt(frame.dataset.imageHeight || '0', 10);
              if (!isFinite(scale) || scale <= 0 ||
                  !isFinite(hostWidth) || hostWidth <= 0 ||
                  !isFinite(hostHeight) || hostHeight <= 0 ||
                  !isFinite(viewportWidth) || viewportWidth <= 0 ||
                  !isFinite(viewportHeight) || viewportHeight <= 0 ||
                  !isFinite(pageIndex) || pageIndex < 0 ||
                  !isFinite(imageWidth) || imageWidth <= 0 ||
                  !isFinite(imageHeight) || imageHeight <= 0 ||
                  frameRect.width <= 0 || frameRect.height <= 0) {
                return null;
              }
              function hostX(x) { return x / hostWidth * viewportWidth + offsetLeft; }
              function hostY(y) { return y / hostHeight * viewportHeight + offsetTop; }
              var cropLeft = Math.min(hostX(left), hostX(right));
              var cropRight = Math.max(hostX(left), hostX(right));
              var cropTop = Math.min(hostY(top), hostY(bottom));
              var cropBottom = Math.max(hostY(top), hostY(bottom));
              cropLeft = Math.max(cropLeft, frameRect.left);
              cropRight = Math.min(cropRight, frameRect.right);
              cropTop = Math.max(cropTop, frameRect.top);
              cropBottom = Math.min(cropBottom, frameRect.bottom);
              if (cropRight <= cropLeft || cropBottom <= cropTop) return null;
              return {
                pageIndex: pageIndex,
                left: Math.max(0, Math.floor((cropLeft - frameRect.left) / frameRect.width * imageWidth)),
                top: Math.max(0, Math.floor((cropTop - frameRect.top) / frameRect.height * imageHeight)),
                right: Math.min(imageWidth, Math.ceil((cropRight - frameRect.left) / frameRect.width * imageWidth)),
                bottom: Math.min(imageHeight, Math.ceil((cropBottom - frameRect.top) / frameRect.height * imageHeight))
              };
            },
            clearRevealed: function() {
              this.lookupAnchor = null;
              var revealed = document.querySelectorAll('.ocr-box.revealed');
              for (var i = 0; i < revealed.length; i++) {
                // Chromium can retain a paragraph's offset after overflow is removed.
                // Reset while it still has scrollable layout so the next reveal starts
                // at its first word and single-tap lookup keeps that word on screen.
                if (revealed[i].classList.contains('furigana-scroll')) {
                  var paragraph = revealed[i].querySelector('p');
                  paragraph.scrollLeft = 0;
                  paragraph.scrollTop = 0;
                }
                revealed[i].classList.remove('revealed');
                revealed[i].setAttribute('aria-pressed', 'false');
                if (typeof revealed[i].dataset.furiganaOriginalStyle === 'string') {
                  revealed[i].setAttribute('style', revealed[i].dataset.furiganaOriginalStyle);
                  revealed[i].classList.toggle('wrap', revealed[i].dataset.furiganaOriginalWrap === '1');
                  revealed[i].classList.remove('furigana-scroll');
                  delete revealed[i].dataset.furiganaOriginalStyle;
                  delete revealed[i].dataset.furiganaOriginalWrap;
                  delete revealed[i].dataset.furiganaFitted;
                  delete revealed[i].dataset.wrapTried;
                }
              }
              if (window.hoshiSelection) {
                window.hoshiSelection.clearSelection();
              }
              this.notifyScrollableBubbleRegions();
            },
            notifyScrollableBubbleRegions: function() {
              if (!window.HoshiMangaTap || !window.HoshiMangaTap.scrollableBubbleRegions) return;
              var frame = document.querySelector('.frame');
              if (!frame) return;
              var vv = window.visualViewport;
              var left = vv ? vv.offsetLeft : 0, top = vv ? vv.offsetTop : 0;
              var right = left + (vv ? vv.width : window.innerWidth);
              var bottom = top + (vv ? vv.height : window.innerHeight);
              var regions = [];
              document.querySelectorAll('.ocr-box.revealed.furigana-scroll p').forEach(function(p) {
                if (p.scrollWidth <= p.clientWidth + 1 && p.scrollHeight <= p.clientHeight + 1) return;
                var rect = p.getBoundingClientRect();
                var x = Math.max(left, rect.left), y = Math.max(top, rect.top);
                var r = Math.min(right, rect.right), b = Math.min(bottom, rect.bottom);
                if (r > x && b > y) regions.push(window.hoshiManga.hostRectFromViewportRect({x:x,y:y,width:r-x,height:b-y}));
              });
              window.HoshiMangaTap.scrollableBubbleRegions(parseInt(frame.dataset.pageIndex, 10), JSON.stringify(regions));
            },
            bubbleText: function(box) {
              if (!box) return '';
              if (typeof box.dataset.ocrText === 'string') return box.dataset.ocrText;
              var paragraph = box.querySelector('p');
              if (!paragraph) return '';
              var walker = window.hoshiSelection.createWalker(paragraph);
              var result = '', node;
              while (node = walker.nextNode()) result += node.textContent;
              return result;
            },
            layoutReveal: function(box) {
              if (box.classList.contains('has-furigana')) {
                box.dataset.furiganaOriginalStyle = box.getAttribute('style') || '';
                box.dataset.furiganaOriginalWrap = box.classList.contains('wrap') ? '1' : '0';
              }
              this.tryWrapFallback(box);
              this.fitFurigana(box);
            },
            // Ruby takes extra block space. Grow the revealed plate instead of shrinking
            // the parser's glyph size; only wrap when the text would leave the viewport.
            // This also applies with Enlarge small text off, preserving the original font.
            fitFurigana: function(box) {
              if (!box.classList.contains('has-furigana') || box.dataset.furiganaFitted === '1') return;
              box.dataset.furiganaFitted = '1';
              var text = box.querySelector('p');
              var vv = window.visualViewport;
              var viewLeft = (vv ? vv.offsetLeft : 0) + 2;
              var viewTop = (vv ? vv.offsetTop : 0) + 2;
              var viewWidth = Math.max(1, (vv ? vv.width : window.innerWidth) - 4);
              var actions = box.querySelector('.ocr-actions');
              var actionHeight = 0;
              if (actions) {
                var previousDisplay = actions.style.display;
                actions.style.display = 'flex';
                actionHeight = actions.getBoundingClientRect().height;
                actions.style.display = previousDisplay;
              }
              // Leave one action row available even when text needs the whole screen.
              var viewHeight = Math.max(1, (vv ? vv.height : window.innerHeight) - 10 - actionHeight);
              var vertical = box.classList.contains('vertical');
              var range = document.createRange();
              range.selectNodeContents(text);
              function paintedRect() {
                var r = range.getBoundingClientRect();
                var result = { left:r.left, top:r.top, right:r.right, bottom:r.bottom };
                text.querySelectorAll('rt').forEach(function(rt) {
                  Array.from(rt.getClientRects()).forEach(function(rect) {
                    result.left = Math.min(result.left, rect.left);
                    result.top = Math.min(result.top, rect.top);
                    result.right = Math.max(result.right, rect.right);
                    result.bottom = Math.max(result.bottom, rect.bottom);
                  });
                });
                return result;
              }
              var painted = paintedRect();
              if ((!vertical && painted.right - painted.left > viewWidth) ||
                  (vertical && painted.bottom - painted.top > viewHeight)) {
                box.classList.add('wrap');
                if (vertical) box.style.height = viewHeight + 'px';
                else box.style.width = viewWidth + 'px';
              }
              // Resizing a vertical plate moves its right-anchored text, so remeasure
              // after each axis settles. The number of passes is bounded.
              for (var i = 0; i < 3; i++) {
                var rect = box.getBoundingClientRect();
                painted = paintedRect();
                var style = window.getComputedStyle(box);
                var width = Math.max(rect.width, vertical
                  ? rect.right - painted.left + parseFloat(style.paddingLeft)
                  : painted.right - rect.left + parseFloat(style.paddingRight));
                var height = Math.max(rect.height, painted.bottom - rect.top + parseFloat(style.paddingBottom));
                box.style.width = Math.min(viewWidth, width) + 'px';
                box.style.height = Math.min(viewHeight, height) + 'px';
              }
              var rect = box.getBoundingClientRect();
              var left = Math.max(viewLeft, Math.min(rect.left, viewLeft + viewWidth - rect.width));
              var top = Math.max(viewTop, Math.min(rect.top, viewTop + viewHeight - rect.height));
              box.style.left = (box.offsetLeft + left - rect.left) + 'px';
              box.style.top = (box.offsetTop + top - rect.top) + 'px';
              painted = paintedRect();
              rect = box.getBoundingClientRect();
              if (painted.left < rect.left - 0.5 || painted.top < rect.top - 0.5 ||
                  painted.right > rect.right + 0.5 || painted.bottom > rect.bottom + 0.5) {
                box.classList.add('furigana-scroll');
                text.scrollLeft = 0;
                text.scrollTop = 0;
              }
            },
            characterRange: function(hit) {
              var range = document.createRange();
              range.setStart(hit.node, hit.offset);
              range.setEnd(hit.node, hit.offset + String.fromCodePoint(hit.node.textContent.codePointAt(hit.offset)).length);
              return range;
            },
            // Chromium's rt bounds include side bearings that can cover a stroke in
            // either neighboring column. Probe toward the column center at the same
            // height, then accept only a base cell that contains the original tap.
            verticalBaseAtReadingEdge: function(box, reading, x, y) {
              var center = reading.left + reading.width / 2;
              // Keep the central two thirds of the kana available for whole-word taps.
              if (Math.abs(x - center) < reading.width / 3) return null;
              var half = parseFloat(getComputedStyle(box).fontSize) / 2;
              var probeX = x < center ? x - half : x + half;
              var hit = window.hoshiSelection.getCharacterAtPoint(probeX, y);
              if (!hit || !box.contains(hit.node)) return null;
              return window.hoshiSelection.inCharRange(this.characterRange(hit), x, y) ? hit : null;
            },
            annotationBaseHit: function(box, x, y) {
              var clip = box.querySelector('.furigana-scroll p')?.getBoundingClientRect();
              if (clip && (x < clip.left || x > clip.right || y < clip.top || y > clip.bottom)) return null;
              var annotations = box.querySelectorAll('rt');
              var vertical = box.classList.contains('vertical');
              for (var i = 0; i < annotations.length; i++) {
                var rects = annotations[i].getClientRects();
                for (var j = 0; j < rects.length; j++) {
                  var r = rects[j];
                  if (y < r.top || y > r.bottom) continue;
                  // Caret hit testing rounds fractional bounds at the reading edge.
                  if (vertical && x >= r.left - 0.5 && x <= r.right + 0.5) {
                    var hit = this.verticalBaseAtReadingEdge(box, r, x, y);
                    if (hit) return hit;
                  }
                  if (x < r.left || x > r.right) continue;
                  // A tap on the reading itself starts lookup at the whole word.
                  var ruby = annotations[i].closest('ruby');
                  var walker = window.hoshiSelection.createWalker(ruby);
                  var node = walker.nextNode();
                  if (!node || !node.textContent) continue;
                  return {node:node, offset:0};
                }
              }
              return null;
            },
            selectBaseHit: function(hit, maxLength) {
              var range = this.characterRange(hit);
              var rect = range.getBoundingClientRect();
              // At a scroll boundary the reading can be visible without its kanji.
              // Reveal the character inside this paragraph without moving the page.
              var p = hit.node.parentElement.closest('.furigana-scroll p');
              if (p) {
                var clip = p.getBoundingClientRect();
                var dx = rect.left < clip.left ? rect.left - clip.left : Math.max(0, rect.right - clip.right);
                var dy = rect.top < clip.top ? rect.top - clip.top : Math.max(0, rect.bottom - clip.bottom);
                if (dx || dy) {
                  p.scrollBy(dx, dy);
                  rect = range.getBoundingClientRect();
                }
              }
              return window.hoshiSelection.selectText(rect.left + rect.width / 2, rect.top + rect.height / 2, maxLength);
            },
            dictionaryOnLeft: function(bubble) {
              var viewport = window.visualViewport;
              var center = viewport ? viewport.offsetLeft + viewport.width / 2 : window.innerWidth / 2;
              return bubble.x + bubble.width / 2 >= center;
            },
            // Reserve opposite sides when the bubble is revealed. A lookup never changes
            // the action row. If the edge is tight, tuck the row above or below that edge.
            updateActionPlacement: function(box) {
              if (!box || !box.classList.contains('revealed')) return;
              var actions = box.querySelector('.ocr-actions');
              var text = box.querySelector('p');
              if (!actions || !text) return;
              actions.style.transform = '';
              var bubble = window.hoshiOcrBoxExtent(box);
              var top = bubble.y, bottom = bubble.y + bubble.height;
              var left = bubble.x, right = bubble.x + bubble.width;
              var row = actions.getBoundingClientRect();
              var margin = 3;
              var vv = window.visualViewport;
              var viewTop = vv ? vv.offsetTop : 0;
              var viewLeft = vv ? vv.offsetLeft : 0;
              var viewBottom = viewTop + (vv ? vv.height : window.innerHeight);
              var viewRight = viewLeft + (vv ? vv.width : window.innerWidth);
              var hostScale = this.hostScale();
              viewLeft += this.actionInsets[0] / hostScale;
              viewTop += this.actionInsets[1] / hostScale;
              viewRight -= this.actionInsets[2] / hostScale;
              viewBottom -= this.actionInsets[3] / hostScale;
              // Keep the whole row on its side at pinch zoom.
              var scale = Math.min(1, (viewRight - viewLeft) / (2 * row.width), (viewBottom - viewTop) / row.height);
              var width = row.width * scale, height = row.height * scale;
              var onRight = this.dictionaryOnLeft(bubble);
              var targetX = onRight ? right + margin : left - margin - width;
              var targetY = top;
              if (targetX < viewLeft || targetX + width > viewRight) {
                var above = top - height - margin;
                targetY = above >= viewTop ? above : bottom + margin;
              }
              targetX = Math.max(viewLeft, Math.min(targetX, viewRight - width));
              targetY = Math.max(viewTop, Math.min(targetY, viewBottom - height));
              actions.style.transform = 'translate(' + (targetX - row.left) + 'px,' +
                (targetY - row.top) + 'px) scale(' + scale + ')';
            },
            // The configured image-space size is authoritative. Mis-tagged horizontal
            // bubbles can benefit from reflow, but geometry must never add another boost.
            // Keep wrap only when the measured layout has ample room at the configured
            // size. Runs once per horizontal bubble; vertical CJK needs no such reflow.
            tryWrapFallback: function(box) {
              if (box.dataset.enlargeText === 'false' || box.dataset.wrapTried === '1') return;
              box.dataset.wrapTried = '1';
              if (box.classList.contains('vertical')) return;
              var initialPx = parseFloat(window.getComputedStyle(box).fontSize);
              if (!isFinite(initialPx) || initialPx <= 0) return;
              var clientW = box.clientWidth;
              var clientH = box.clientHeight;
              if (clientW <= 0 || clientH <= 0) return;
              var MIN_FS = 1;
              var MAX_FS = 400;
              var originalInlineFontSize = box.style.fontSize;
              function overflowing() {
                return box.scrollWidth > box.clientWidth ||
                  box.scrollHeight > box.clientHeight;
              }
              function setFs(px) { box.style.fontSize = px + 'px'; }
              // Find the largest font size in [MIN_FS, MAX_FS] that doesn't overflow.
              // Two phases: (1) if start fits, double up to find an overflowing upper
              // bound; (2) binary-search between the largest fitting size and the
              // smallest overflowing size. Mirrors Gnathonic's mokuro-reader algorithm.
              function findMaxFitting(start) {
                // Computed cqw sizes are fractional. Integer bounds ensure the floored
                // midpoint always advances, even when high - low is between 1 and 2.
                start = Math.floor(start);
                if (start < MIN_FS) start = MIN_FS;
                if (start > MAX_FS) start = MAX_FS;
                setFs(start);
                var low, high;
                if (!overflowing()) {
                  low = start;
                  high = Math.min(start * 2, MAX_FS);
                  setFs(high);
                  while (!overflowing() && high < MAX_FS) {
                    low = high;
                    high = Math.min(high * 2, MAX_FS);
                    setFs(high);
                  }
                  if (!overflowing()) {
                    return Math.floor(high);
                  }
                } else {
                  // start overflows; search downward from start.
                  setFs(MIN_FS);
                  if (overflowing()) return MIN_FS;
                  low = MIN_FS;
                  high = start;
                }
                while (high - low > 1) {
                  var mid = Math.floor((low + high) / 2);
                  setFs(mid);
                  if (overflowing()) {
                    high = mid;
                  } else {
                    low = mid;
                  }
                }
                return Math.floor(low);
              }
              // Largest wrap font that fits the box. CJK breaks at every character
              // via `.ocr-box.wrap`'s CSS so multi-row layouts are reachable.
              box.classList.add('wrap');
              var wrapFs = findMaxFitting(initialPx);
              // Compare against the parser's nowrap size (initialPx). We deliberately
              // do *not* re-fit nowrap to find its max — that would grow few-char
              // bubbles to fill their box and shrink many-char bubbles to fit theirs,
              // making the same drawn glyph render at different sizes in different
              // bubbles, which is exactly what the parser-side zoom is designed to
              // avoid.
              var WRAP_WIN_RATIO = 1.3;
              if (wrapFs >= initialPx * WRAP_WIN_RATIO) {
                // Preserve the configured cqw size, including across viewport resizes.
                box.style.fontSize = originalInlineFontSize;
              } else {
                // Keep the parser-set size as-is. Restoring the original cqw inline
                // value (rather than setting an absolute px) keeps the box responsive
                // to container resizes (e.g. orientation change).
                box.classList.remove('wrap');
                box.style.fontSize = originalInlineFontSize;
              }
            },
            installTapListener: function(maxLength) {
              if (this.tapListenerInstalled) return;
              this.tapListenerInstalled = true;
              document.addEventListener('click', function(event) {
                if (!window.hoshiManga) return;
                event.preventDefault();
                var hadSelection = !!window.hoshiSelection?.selection;
                var result = window.hoshiManga.handleTap(event.clientX, event.clientY, maxLength);
                if ((result == null || (hadSelection && result === '__revealed__')) && window.HoshiMangaTap) {
                  window.HoshiMangaTap.selectedNothing(window.hoshiMangaLoadSequence || 0,
                    !event.target.closest?.('.ocr-box'));
                }
              }, true);
            },
            handleTap: function(x, y, maxLength) {
              var el = document.elementFromPoint(x, y);
              var aiBtn = el && el.closest && el.closest('.ocr-ai-btn');
              if (aiBtn) {
                var aiBox = aiBtn.closest('.ocr-box');
                var aiText = aiBox && aiBox.querySelector('p');
                if (aiText && window.HoshiMangaAi) {
                  var aiBlockId = (aiBox && aiBox.dataset && aiBox.dataset.hoshiBlock) || '';
                  window.HoshiMangaAi.askAboutBubble(window.hoshiManga.bubbleText(aiBox), aiBlockId);
                }
                return '__ai__';
              }
              var copyBtn = el && el.closest && el.closest('.ocr-copy-btn');
              if (copyBtn) {
                var copyBox = copyBtn.closest('.ocr-box');
                var copyText = copyBox && copyBox.querySelector('p');
                if (copyText && window.HoshiMangaClipboard) {
                  window.HoshiMangaClipboard.copyBubbleText(window.hoshiManga.bubbleText(copyBox));
                }
                return '__copied__';
              }
              window.hoshiMangaDictionary?.discardSelection();
              var box = el && el.closest && el.closest('.ocr-box');
              if (box) {
                var alreadyRevealed = box.classList.contains('revealed');
                var initialHit = !alreadyRevealed && window.hoshiManga.singleTapLookupValue
                  ? (window.hoshiManga.annotationBaseHit(box, x, y) || window.hoshiSelection.getCharacterAtPoint(x, y)) : null;
                if (!alreadyRevealed) {
                  window.hoshiManga.layoutReveal(box);
                  box.classList.add('revealed');
                  box.setAttribute('aria-pressed', 'true');
                  window.hoshiManga.updateActionPlacement(box);
                  window.hoshiManga.notifyScrollableBubbleRegions();
                  if (window.HoshiMangaTap && window.HoshiMangaTap.bubbleRevealed) {
                    var revealedBlock = (box.dataset && box.dataset.hoshiBlock) || '';
                    window.HoshiMangaTap.bubbleRevealed(window.hoshiManga.bubbleText(box), revealedBlock, window.hoshiMangaLoadSequence || 0);
                  }
                }
                // Default two-tap mode reveals the bubble before looking up a word.
                if (alreadyRevealed || window.hoshiManga.singleTapLookupValue) {
                  // Fitting ruby can move a vertical column or an edge bubble. Keep the
                  // original tapped base character when reveal and lookup share one tap.
                  var hit = initialHit || this.annotationBaseHit(box, x, y);
                  return hit ? this.selectBaseHit(hit, maxLength) : window.hoshiSelection.selectText(x, y, maxLength);
                }
                window.hoshiSelection?.clearSelection();
                return '__revealed__';
              }
              window.hoshiManga.clearRevealed();
              return null;
            }
          };
          var placementFrame = null;
          function refreshActions() {
            if (placementFrame !== null) return;
            placementFrame = requestAnimationFrame(function() {
              placementFrame = null;
              var manga = window.hoshiManga;
              var frame = manga.dictionaryFrame;
              if (frame && frame.element.isConnected) manga.placeDictionaryFrame(frame.element, frame.rect);
              document.querySelectorAll('.ocr-box.revealed').forEach(function(box) {
                manga.updateActionPlacement(box);
              });
              var anchor = manga.lookupAnchor;
              if (anchor && window.hoshiSelection && window.hoshiSelection.selection) {
                var current = manga.hostRectFromViewportRect(window.hoshiOcrBoxExtent(anchor.box));
                var text = anchor.box.querySelector('p');
                // Panning or scrolling the selected text invalidates its native anchor.
                var moved = ['x', 'y', 'width', 'height'].some(function(key) {
                  return Math.abs(current[key] - anchor.rect[key]) > 0.5;
                }) || text.scrollLeft !== anchor.scrollLeft || text.scrollTop !== anchor.scrollTop;
                if (moved) {
                  manga.lookupAnchor = null;
                  window.hoshiMangaDictionary?.discardSelection();
                  window.hoshiSelection.clearSelection();
                  if (window.HoshiMangaTap) window.HoshiMangaTap.selectedNothing(window.hoshiMangaLoadSequence || 0, false);
                }
              }
              manga.notifyScrollableBubbleRegions();
            });
          }
          window.addEventListener('resize', refreshActions);
          document.addEventListener('scroll', refreshActions, true);
          if (window.visualViewport) {
            window.visualViewport.addEventListener('resize', refreshActions);
            window.visualViewport.addEventListener('scroll', refreshActions);
          }
          window.hoshiManga.notifyScrollableBubbleRegions();
          if (document.fonts) document.fonts.ready.then(refreshActions);
        })();
    """.trimIndent()

    private fun percent(value: Int, total: Int): String =
        formatNumber(percentValue(value, total))

    private fun percentValue(value: Int, total: Int): Double =
        if (total <= 0) 0.0 else value.toDouble() * 100.0 / total.toDouble()

    private fun formatNumber(value: Double): String {
        val rounded = Math.round(value * 1000.0) / 1000.0
        return if (rounded == rounded.toLong().toDouble()) {
            rounded.toLong().toString()
        } else {
            rounded.toString()
        }
    }

    private fun escapeHtmlText(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun escapeAttribute(value: String): String =
        value.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    /**
     * Percent-encodes a book-root-relative image path (per `/`-separated segment) so it
     * survives URL resolution against [BASE_URL]: a `#`, `?`, `%` or space in an image
     * filename would otherwise be parsed as URL syntax and the image would fail to load.
     * [MangaWebResourceBridge] resolves the request back through `URI.path`, which
     * percent-decodes, so the encoded form round-trips to the original on-disk path.
     */
    internal fun encodeImagePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            buildString {
                for (byte in segment.toByteArray(Charsets.UTF_8)) {
                    val code = byte.toInt() and 0xFF
                    val ch = code.toChar()
                    if (ch in PATH_SEGMENT_SAFE) {
                        append(ch)
                    } else {
                        append('%')
                        append(HEX_DIGITS[code shr 4])
                        append(HEX_DIGITS[code and 0x0F])
                    }
                }
            }
        }

    private const val HEX_DIGITS = "0123456789ABCDEF"

    /** RFC 3986 unreserved characters — safe to leave un-encoded in a URL path segment. */
    private val PATH_SEGMENT_SAFE: Set<Char> =
        (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_', '.', '~')).toSet()
}
