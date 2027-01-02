package moe.antimony.hoshi.features.mangareader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.reader.ReaderSelectionBridgePayload
import moe.antimony.hoshi.features.reader.ReaderSelectionScripts
import moe.antimony.hoshi.mokuro.MokuroPage
import moe.antimony.hoshi.mokuro.MokuroTextBox
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.File

/** Real Chromium coverage: ruby layout and caret hit testing cannot be checked by HTML strings. */
@RunWith(AndroidJUnit4::class)
class MangaFuriganaInstrumentedTest {
    @Test fun verticalHighlightLeavesSpaceForAdjacentFurigana() {
        val text = "ヨルさんには悪い\nこうなってもう\n見つからんだろう"
        for (font in listOf(101, 60, 38)) for (eInk in listOf(false, true)) {
            val state = evaluate(
                boxes = listOf(MokuroTextBox(140, 50, 650, 900, font, true, text.split('\n'), blockIndex = 5)),
                furigana = mapOf(5 to listOf(MangaFuriganaSpan(text.indexOf('見'), 1, "み"))),
                eInkMode = eInk,
                script = """
                    const p = document.querySelector('.ocr-box p'), node = p.firstChild;
                    const start = node.data.indexOf('こう');
                    tapCharacter(node, start);
                    tapCharacter(node, start);
                    const sel = window.hoshiSelection;
                    const before = sel.selectionRects(2);
                    sel.highlightSelection(2);
                    const cells = sel.selectionCharacterRanges(2).map(r => r.getBoundingClientRect());
                    const ruby = p.querySelector('rt').getBoundingClientRect();
                    return {word:[...CSS.highlights.get('hoshi-selection')].join(''),
                        stable:JSON.stringify(before) === JSON.stringify(sel.selectionRects(2)),
                        scale:devicePixelRatio, em:parseFloat(getComputedStyle(p).fontSize),
                        left:cells[0].left, right:cells[0].right, top:cells[0].top,
                        bottom:cells[1].bottom, readingRight:ruby.right};
                """,
                checkPixels = { image, bounds ->
                    val scale = bounds.getDouble("scale")
                    fun px(key: String) = bounds.getDouble(key) * scale
                    val top = px("top").toInt() + 2
                    val bottom = px("bottom").toInt() - 2
                    // The backing fills most of each column even where glyphs are antialiased.
                    fun filled(x: Int) = (top until bottom).count { y ->
                        val pixel = image.getPixel(x, y)
                        if (eInk) Color.red(pixel) < 64 else Color.blue(pixel) < 64 && Color.green(pixel) > 150
                    } > (bottom - top) / 2
                    val columns = (px("left").toInt() - 1..px("right").toInt() + 1).filter(::filled)
                    assertTrue("Missing highlight: $bounds", columns.isNotEmpty())
                    val inset = minOf(0.16 * px("em"), maxOf(2.5 * scale, 0.11 * px("em")))
                    assertTrue("Highlight crowds the reading at ${columns.first()} (eInk=$eInk): $bounds",
                        columns.first() >= maxOf(px("readingRight"), px("left") + inset) - 1.5)
                    assertTrue("Lost the right edge: $bounds", columns.last() >= px("right") - 2.5)
                },
            )
            assertEquals("こう", state.getString("word"))
            assertTrue(state.getBoolean("stable"))
        }
    }

    @Test fun selectionIsContinuousWhereKanaMeetsRuby() {
        val text = "あの・・・\nこいつ\nひったくり犯\nなので"
        for (vertical in listOf(false, true)) for (eInk in listOf(false, true)) {
            // A 40.4 CSS px font puts the ruby boundary between device pixels at 420 dpi.
            val state = evaluate(
                boxes = listOf(MokuroTextBox(100, 110, 780, 720, 101, vertical, text.split('\n'), blockIndex = 5)),
                furigana = mapOf(5 to listOf(MangaFuriganaSpan(text.indexOf('犯'), 1, "はん"))),
                eInkMode = eInk,
                script = """
                    var box = document.querySelector('.ocr-box');
                    var node = box.querySelector('ruby').previousSibling;
                    var start = node.data.indexOf('ひ');
                    tapCharacter(node, start);
                    var query = tapCharacter(node, start);
                    var sel = window.hoshiSelection;
                    var before = window.hoshiOcrBoxExtent(box);
                    sel.highlightSelection(6);
                    var ranges = sel.selectionCharacterRanges(6);
                    var base = ranges[5].getBoundingClientRect();
                    var after = window.hoshiOcrBoxExtent(box);
                    var ruby = box.querySelector('ruby'), next = ruby.nextSibling;
                    var neighbor = document.createRange();
                    neighbor.setStart(next, next.data.indexOf('な'));
                    neighbor.setEnd(next, next.data.indexOf('な') + 1);
                    function bounds(r) { return [r.left, r.top, r.right, r.bottom]; }
                    return {query:query, word:ranges.map(r => r.toString()).join(''),
                        reading:bounds(ruby.querySelector('rt').getBoundingClientRect()),
                        neighbor:bounds(neighbor.getBoundingClientRect()),
                        stable:Object.keys(before).every(key => before[key] === after[key]),
                        x:base.left, y:base.top, w:base.width, h:base.height, scale:devicePixelRatio};
                """,
                checkPixels = { image, bounds ->
                    val scale = bounds.getDouble("scale")
                    val edge = (bounds.getDouble(if (vertical) "y" else "x") * scale).toInt()
                    val start = (bounds.getDouble(if (vertical) "x" else "y") * scale).toInt()
                    val size = (bounds.getDouble(if (vertical) "w" else "h") * scale).toInt()
                    // The reading may overlap the base at its inner edge. Its outer half
                    // and the unselected な must still show the white bubble behind the ink.
                    for (key in listOf("reading", "neighbor")) {
                        val rect = bounds.getJSONArray(key)
                        val (left, top, right, bottom) = List(4) { (rect.getDouble(it) * scale).toInt() }
                        val x0 = if (key == "reading" && vertical) (left + right) / 2 else left
                        val y1 = if (key == "reading" && !vertical) (top + bottom) / 2 else bottom
                        val white = (x0 until right).sumOf { x ->
                            (top until y1).count { y -> image.getPixel(x, y) == Color.WHITE }
                        }
                        assertTrue("Stray highlight on $key", white > (right - x0) * (y1 - top) / 4)
                    }
                    for (line in edge - 2..edge + 2) {
                        val filled = (start until start + size).count { cross ->
                            val pixel = if (vertical) image.getPixel(cross, line) else image.getPixel(line, cross)
                            // Horizontal OCR has an antialiased white text shadow.
                            if (eInk) Color.red(pixel) < 64 else Color.blue(pixel) < 64 && Color.green(pixel) > 150
                        }
                        assertTrue("Gap at り/犯, vertical=$vertical eInk=$eInk pixel=$line ($filled/$size)", filled > size / 2)
                    }
                },
            )
            assertTrue("Highlight moved the lookup anchor", state.getBoolean("stable"))
            assertEquals("ひったくり犯", state.getString("query"))
            assertEquals("ひったくり犯", state.getString("word"))
        }
    }

    @Test fun expandedMangaHighlightSkipsFuriganaAndUsesTheTappedOccurrence() {
        val text = "学校で学校に"
        for (vertical in listOf(true, false)) {
            val state = evaluate(
                singleTap = true, enlarge = false,
                boxes = listOf(box(text, vertical).copy(width = 450, height = 450)),
                furigana = mapOf(5 to listOf(MangaFuriganaSpan(3, 1, "がっ"))),
                script = """
                    const base = document.querySelector('ruby').nextSibling;
                    const tapped = tapCharacter(base, 0);
                    const sel = window.hoshiSelection;
                    sel.highlightSelection(2, '学');
                    const ranges = Array.from(CSS.highlights.get('hoshi-selection'));
                    return {tapped, start:testEvents.lookup.mangaOffset,
                        word:ranges.map(r => r.toString()).join(''),
                        correct:ranges[0].startContainer === document.querySelector('ruby').firstChild &&
                            ranges[1].startContainer === base,
                        wrong:sel.selectionCharacterRanges(2, '別').length,
                        original:sel.selectionCharacterRanges(1)[0].toString()};
                """,
            )
            assertEquals("校に", state.getString("tapped"))
            assertEquals(4, state.getInt("start"))
            assertEquals("学校", state.getString("word"))
            assertTrue(state.getBoolean("correct"))
            assertEquals(0, state.getInt("wrong"))
            assertEquals("校", state.getString("original"))
        }
    }

    @Test fun expandedMangaHighlightCrossesOnlySingleWraps() {
        val text = "学\n校に\n学\n\n校で"
        val state = evaluate(
            singleTap = true, enlarge = false,
            boxes = listOf(box(text, true).copy(width = 600, height = 450)),
            furigana = mapOf(5 to listOf(MangaFuriganaSpan(0, 1, "がっ"))),
            script = """
                const node = document.querySelector('ruby').nextSibling;
                const sel = window.hoshiSelection;
                tapCharacter(node, node.data.indexOf('校'));
                const word = sel.selectionCharacterRanges(2, '学').map(r => r.toString()).join('');
                tapCharacter(node, node.data.lastIndexOf('校'));
                return {word, next:sel.selectionCharacterRanges(1)[0].toString(),
                    acrossBlank:sel.selectionCharacterRanges(2, '学').length};
            """,
        )
        assertEquals("学校", state.getString("word"))
        assertEquals("校", state.getString("next"))
        assertEquals(0, state.getInt("acrossBlank"))
    }

    @Test fun verticalEllipsesUseOneCellAndPreserveOffsetsAroundRuby() {
        for (vertical in listOf(true, false)) {
            val text = "あ・・・学校・・・・猫"
            val state = evaluate(
                singleTap = true, enlarge = false,
                boxes = listOf(box(text, vertical).copy(width = 650, height = 650)),
                furigana = mapOf(5 to listOf(MangaFuriganaSpan(4, 2, "がっこう"))),
                script = """
                    const p = document.querySelector('.ocr-box p'), ruby = p.querySelector('ruby');
                    const em = parseFloat(getComputedStyle(p).fontSize);
                    function y(node, index) {
                      let r = document.createRange(); r.setStart(node, index); r.setEnd(node, index + 1);
                      return r.getBoundingClientRect().top;
                    }
                    const first = p.firstChild, last = p.lastChild, cat = last.data.indexOf('猫');
                    const before = tapCharacter(first, 0);
                    const triple = (y(ruby.firstChild, 0) - y(first, 0)) / em;
                    const pairs = (y(last, cat) - y(ruby.firstChild, 1)) / em;
                    const after = tapCharacter(last, cat);
                    return {before, after, offset:testEvents.lookup.mangaOffset,
                        source:testEvents.lookup.mangaBubbleText, triple, pairs};
                """,
            )
            assertTrue(state.getString("before").startsWith("あ"))
            assertEquals("猫", state.getString("after"))
            assertEquals(text.indexOf('猫'), state.getInt("offset"))
            assertEquals(text, state.getString("source"))
            if (vertical) {
                assertEquals("あ and one ellipsis", 2.0, state.getDouble("triple"), 0.15)
                assertEquals("校 and two pairs", 3.0, state.getDouble("pairs"), 0.15)
            }
        }
    }

    @Test fun selectionBackingClearsAndNeverCrossesColumns() {
        val state = evaluate(
            boxes = listOf(box("くり犯の\n日", vertical = true)),
            furigana = mapOf(5 to listOf(MangaFuriganaSpan(2, 1, "はん"), MangaFuriganaSpan(5, 1, "ひ"))),
            script = """
                var p = document.querySelector('.ocr-box p');
                var sel = window.hoshiSelection;
                function background() { return getComputedStyle(p).backgroundImage; }
                function heights() {
                    return getComputedStyle(p).backgroundSize.split(',').map(s => parseFloat(s.trim().split(' ')[1]));
                }
                tapCharacter(p.firstChild, 0);
                var initial = background();
                tapCharacter(p.firstChild, 0);
                sel.highlightSelection(3);
                var fullHeight = heights()[0];
                var intoRuby = background() !== initial && heights().length === 1;
                sel.highlightSelection(2);
                var shorter = heights().length === 1 && heights()[0] < fullHeight;
                tapCharacter(p.querySelector('ruby').firstChild, 0);
                sel.highlightSelection(2);
                var outOfRuby = background() !== initial &&
                    sel.selectionCharacterRanges(2).map(r => r.toString()).join('') === '犯の';
                sel.clearSelection();
                var cleared = background() === initial;
                tapCharacter(p.querySelector('ruby').nextSibling, 0);
                sel.highlightSelection(2);
                var separate = heights().length === 2 && heights().every(h => h < fullHeight / 2);
                return {intoRuby, outOfRuby, shorter, cleared, separate,
                    across:sel.selectionCharacterRanges(2).map(r => r.toString()).join('')};
            """,
        )
        assertEquals("の日", state.getString("across"))
        for (key in listOf("intoRuby", "outOfRuby", "shorter", "cleared", "separate")) {
            assertTrue(key, state.getBoolean(key))
        }
    }

    @Test fun offlineNameAndRangesUseBaseCharactersAcrossRubyAndLineBreaks() {
        val text = "𠮷野はアー\nニャだ\n\n別"
        for (vertical in listOf(false, true)) {
            val state = evaluate(
                singleTap = true,
                boxes = listOf(box(text, vertical)),
                furigana = mapOf(5 to listOf(MangaFuriganaSpan(0, 3, "よしの"))),
                script = """
                    var ruby = document.querySelector('.ocr-box ruby');
                    var query = tapCharacter(ruby.nextSibling, 1);
                    var highlights = window.hoshiSelection.selectionCharacterRanges(4);
                    return {query:query, payload:testEvents.lookup,
                        highlight:highlights.map(function(r) { return r.toString(); }).join('')};
                """,
            )
            val payload = state.getJSONObject("payload")
            assertEquals("p0b5", payload.getString("mangaBlockId"))
            assertEquals(text, payload.getString("mangaBubbleText"))
            assertEquals(4, payload.getInt("mangaOffset"))
            val selection = requireNotNull(ReaderSelectionBridgePayload.fromJson(payload.toString()))
            assertEquals("𠮷野はアーニャだ", selection.sentence)
            assertEquals("野は", selection.precedingContext())
            assertNull(selection.studySurface)
            val options = LookupPopupOptions(isVertical = vertical)
            assertNull(createLookupPopupItem(selection, options, emptyMap()) { _, _, _ -> emptyList() })
            val name = TermResult(
                "アーニャ", "あーにゃ", "", arrayOf(GlossaryEntry("JMnedict", "[]", "given", "")),
                emptyArray(), emptyArray(),
            )
            val (popup, count) = requireNotNull(
                createLookupPopupItem(selection, options, emptyMap()) { query, _, _ ->
                    assertEquals("アーニャだ", query)
                    listOf(LookupResult("アーニャ", "アーニャ", emptyArray(), name, 0))
                },
            )
            assertEquals("JMnedict", popup.state.results.first().term.glossaries.single().dictName)
            assertEquals(4, count)
            assertEquals("アーニャ", popup.state.results.first().matched)
            assertEquals("あーにゃ", popup.state.results.first().term.reading)
            assertEquals("アー", state.getString("query"))
            assertEquals("アー", payload.getString("text"))
            assertEquals("アーニャだ", payload.getString("mangaJoinedText"))
            assertEquals("アーニャ", state.getString("highlight"))
        }
    }

    @Test fun readingsAreEscapedAndInvalidOffsetsNeverChangeBaseText() {
        val canonical = "𠮷野<食&\n明日"
        val state = evaluate(
            boxes = listOf(box(canonical, blockIndex = 7)),
            furigana = mapOf(7 to listOf(
                MangaFuriganaSpan(1, 1, "invalid surrogate boundary"),
                MangaFuriganaSpan(4, 3, "invalid line crossing"),
                MangaFuriganaSpan(-1, 2, "invalid negative offset"),
                MangaFuriganaSpan(0, 3, "よしの"),
                MangaFuriganaSpan(7, 2, "<あ&す>"),
                MangaFuriganaSpan(Int.MAX_VALUE, Int.MAX_VALUE, "overflow"),
            )),
            script = """
                var box = document.querySelector('.ocr-box');
                var walker = window.hoshiSelection.createWalker(box.querySelector('p'));
                var base = '', node;
                while (node = walker.nextNode()) base += node.textContent;
                return {base:base, canonical:window.hoshiManga.bubbleText(box),
                  rubyCount:box.querySelectorAll('ruby').length,
                  readings:Array.from(box.querySelectorAll('rt')).map(function(rt) { return rt.textContent; }),
                  injected:box.querySelectorAll('img, script').length,
                  announced:box.getAttribute('aria-label')};
            """,
        )
        assertEquals(canonical, state.getString("base"))
        assertEquals(canonical, state.getString("canonical"))
        assertEquals(canonical, state.getString("announced"))
        assertEquals(2, state.getInt("rubyCount"))
        assertEquals("よしの", state.getJSONArray("readings").getString(0))
        assertEquals("<あ&す>", state.getJSONArray("readings").getString(1))
        assertEquals(0, state.getInt("injected"))
    }

    @Test fun revealLookupAnnotationTapsAndActionsKeepCanonicalOcr() {
        for (vertical in listOf(false, true)) {
            val state = evaluate(vertical = vertical, script = """
                var box = document.querySelector('.ocr-box');
                var ruby = box.querySelector('ruby');
                var hidden = getComputedStyle(ruby.querySelector('rt')).color;
                var first = tapCharacter(ruby.firstChild, 0);
                var revealed = box.classList.contains('revealed');
                var lookup = tapCharacter(ruby.firstChild, 0);
                var payload = testEvents.lookup;
                window.hoshiSelection.clearSelection();
                var annotationLookup = tapElement(ruby.querySelector('rt'));
                var annotationSentence = testEvents.lookup.sentence;
                tapElement(box.querySelector('.ocr-copy-btn'));
                tapElement(box.querySelector('.ocr-ai-btn'));
                var rtRect = ruby.querySelector('rt').getBoundingClientRect();
                var extent = window.hoshiOcrBoxExtent(box);
                var rect = payload.rect;
                var coversRuby = rect.x <= rtRect.left + 0.1 && rect.y <= rtRect.top + 0.1 &&
                  rect.x + rect.width >= rtRect.right - 0.1 && rect.y + rect.height >= rtRect.bottom - 0.1;
                window.hoshiManga.handleTap(398, 598, 16);
                return {first:first, revealed:revealed, lookup:lookup, annotationLookup:annotationLookup,
                  sentence:payload.sentence, sentenceOffset:payload.sentenceOffset,
                  annotationSentence:annotationSentence,
                  copied:testEvents.copied, ai:testEvents.ai, revealText:testEvents.revealed,
                  revealBlock:testEvents.revealedBlock, coversRuby:coversRuby,
                  hidden:hidden, hiddenAgain:getComputedStyle(ruby.querySelector('rt')).color,
                  cleared:!box.classList.contains('revealed')};
            """)
            assertEquals("__revealed__", state.getString("first"))
            assertTrue(state.getBoolean("revealed"))
            assertEquals("明日は学校へ行く", state.getString("lookup"))
            assertEquals("明日は学校へ行く", state.getString("annotationLookup"))
            assertEquals("明日は学校へ行く。", state.getString("sentence"))
            assertEquals(state.getString("sentence"), state.getString("annotationSentence"))
            assertEquals(0, state.getInt("sentenceOffset"))
            for (key in listOf("copied", "ai", "revealText")) assertEquals(TEXT, state.getString(key))
            assertEquals("p0b5", state.getString("revealBlock"))
            assertTrue("popup must clear ruby: $state", state.getBoolean("coversRuby"))
            assertEquals("rgba(0, 0, 0, 0)", state.getString("hidden"))
            assertEquals(state.getString("hidden"), state.getString("hiddenAgain"))
            assertTrue(state.getBoolean("cleared"))
        }
    }

    @Test fun singleTapLookupStillSelectsTheTappedBaseAfterRubyFits() {
        for (vertical in listOf(false, true)) {
            val state = evaluate(vertical = vertical, singleTap = true, script = """
                var box = document.querySelector('.ocr-box');
                var result = tapCharacter(box.querySelector('ruby').firstChild, 0);
                return {result:result, revealed:box.classList.contains('revealed'),
                  sentence:testEvents.lookup && testEvents.lookup.sentence, revealText:testEvents.revealed};
            """)
            assertEquals("明日は学校へ行く", state.getString("result"))
            assertEquals("明日は学校へ行く。", state.getString("sentence"))
            assertEquals(TEXT, state.getString("revealText"))
            assertTrue(state.getBoolean("revealed"))
        }
    }

    @Test fun annotatedBubblesFitBothOrientationsWithoutReducingGlyphSize() {
        for (vertical in listOf(false, true)) for (enlarge in listOf(false, true)) {
            val state = evaluate(vertical = vertical, enlarge = enlarge,
                screenshotName = "manga-furigana-${if (vertical) "vertical" else "horizontal"}-${if (enlarge) "enlarged" else "original"}.png",
                script = """
                var box = document.querySelector('.ocr-box');
                var before = parseFloat(getComputedStyle(box).fontSize);
                tapCharacter(box.querySelector('ruby').firstChild, 0);
                var border = box.getBoundingClientRect();
                var actions = box.querySelector('.ocr-actions').getBoundingClientRect();
                var range = document.createRange(); range.selectNodeContents(box.querySelector('p'));
                var text = range.getBoundingClientRect();
                var rtRects = Array.from(box.querySelectorAll('rt')).map(function(rt) { return rt.getBoundingClientRect(); });
                var inside = rtRects.every(function(r) {
                  return r.left >= -0.1 && r.top >= -0.1 && r.right <= 400.1 && r.bottom <= 600.1;
                });
                var textTop = Math.min.apply(null, [text.top].concat(rtRects.map(function(r) { return r.top; })));
                var textBottom = Math.max.apply(null, [text.bottom].concat(rtRects.map(function(r) { return r.bottom; })));
                var textLeft = Math.min.apply(null, [text.left].concat(rtRects.map(function(r) { return r.left; })));
                var textRight = Math.max.apply(null, [text.right].concat(rtRects.map(function(r) { return r.right; })));
                var clears = actions.bottom <= textTop - 2.8 || actions.top >= textBottom + 2.8 ||
                  actions.right <= textLeft - 2.8 || actions.left >= textRight + 2.8;
                return {before:before, after:parseFloat(getComputedStyle(box).fontSize), inside:inside,
                  clears:clears, localVertical:window.hoshiRubyGeometry.isVertical(box.querySelector('ruby').firstChild),
                  bodyVertical:window.hoshiRubyGeometry.isVertical(document.body),
                  boxInside:border.left >= 1.9 && border.top >= 1.9 && border.right <= 398.1 && border.bottom <= 598.1};
            """)
            assertTrue("ruby should fit the viewport: $state", state.getBoolean("inside"))
            assertTrue("plate should fit the viewport: $state", state.getBoolean("boxInside"))
            assertTrue("actions must clear readings: $state", state.getBoolean("clears"))
            assertTrue("font must preserve readability: $state", state.getDouble("after") >= state.getDouble("before") - 0.1)
            assertEquals(vertical, state.getBoolean("localVertical"))
            assertFalse(state.getBoolean("bodyVertical"))
        }
    }

    @Test fun verticalReadingsStayWithTheirColumnsWithoutWideningTheBubbleExcessively() {
        val text = "周到な準備\n学校\n働く人\n明日の朝\n志を持つ"
        val readings = listOf("周到" to "しゅうとう", "学校" to "がっこう", "働" to "はたら",
            "明日" to "あした", "志" to "こころざし")
        val state = evaluate(
            vertical = true, enlarge = false,
            boxes = listOf(box(text, vertical = true).copy(width = 260, height = 300, originalFontSize = 40)),
            furigana = mapOf(5 to readings.map { (base, kana) ->
                MangaFuriganaSpan(text.indexOf(base), base.length, kana)
            }),
            script = """
                var box = document.querySelector('.ocr-box');
                var em = parseFloat(getComputedStyle(box).fontSize);
                tapCharacter(box.querySelector('ruby').firstChild, 0);
                var plate = box.getBoundingClientRect();
                var readings = Array.from(box.querySelectorAll('rt'));
                var columns = readings.map(function(rt) {
                  var range = document.createRange();
                  range.selectNodeContents(rt.parentNode.firstChild);
                  var base = range.getBoundingClientRect();
                  var r = rt.getBoundingClientRect();
                  return { x:base.x + base.width / 2, kana:r.x + r.width / 2,
                    inside:r.right <= plate.right + 0.5 && r.left >= plate.left - 0.5 &&
                      r.top >= plate.top - 0.5 && r.bottom <= plate.bottom + 0.5,
                    size:parseFloat(getComputedStyle(rt).fontSize) / em, height:base.height / em };
                });
                var aligned = columns.every(function(c, i) {
                  return c.inside && c.kana - c.x >= 0.5 * em &&
                    (!i || columns[i - 1].x - c.kana >= 0.5 * em);
                });
                // The left side of 学 borders the next column's reading for 働.
                var edge = window.hoshiManga.handleTap(columns[1].x - 0.4 * em,
                    readings[1].getBoundingClientRect().top + 0.5 * em, 16);
                window.hoshiSelection.clearSelection();
                return {count:columns.length, width:plate.width / em, aligned:aligned, edge:edge,
                  scroll:box.classList.contains('furigana-scroll'), before:em,
                  after:parseFloat(getComputedStyle(box).fontSize), columns:columns,
                  selected:tapElement(readings[1])};
            """,
        )
        assertEquals(5, state.getInt("count"))
        assertEquals(state.getDouble("before"), state.getDouble("after"), 0.01)
        assertTrue("five compact columns including readings and padding: $state", state.getDouble("width") <= 7.6)
        assertTrue("readings fit between neighboring columns: $state", state.getBoolean("aligned"))
        assertFalse("ordinary bubbles should not scroll: $state", state.getBoolean("scroll"))
        val columns = state.getJSONArray("columns")
        assertEquals(2.0, columns.getJSONObject(0).getDouble("height"), 0.06)
        assertEquals(1.0, columns.getJSONObject(2).getDouble("height"), 0.06)
        assertTrue("long readings must stay legible: $state", columns.getJSONObject(4).getDouble("size") >= 0.33)
        assertEquals("学校", state.getString("edge"))
        assertEquals("学校", state.getString("selected"))
    }

    @Test fun verticalRubyDoesNotStealTheSecondKanjisOuterStroke() {
        val text = "学校\n予測\n新聞"
        val state = evaluate(
            vertical = true, enlarge = false, boxes = listOf(box(text, vertical = true).copy(width = 300)),
            furigana = mapOf(5 to listOf(
                MangaFuriganaSpan(0, 2, "がっこう"), MangaFuriganaSpan(3, 2, "よそく"),
                MangaFuriganaSpan(6, 2, "しんぶん"),
            )),
            script = """
                var box = document.querySelector('.ocr-box');
                box.style.fontSize = '16.5px';
                var em = parseFloat(getComputedStyle(box).fontSize);
                var ruby = box.querySelectorAll('ruby')[1], range = document.createRange();
                tapCharacter(ruby.firstChild, 0);
                range.setStart(ruby.firstChild, 1);
                range.setEnd(ruby.firstChild, 2);
                var c = range.getBoundingClientRect(), rt = ruby.querySelector('rt');
                function tap(dx) {
                  window.hoshiSelection.clearSelection();
                  return window.hoshiManga.handleTap(c.left + c.width/2 + dx * em, c.top + c.height/2, 16);
                }
                var left = tap(-0.48), right = tap(0.48);
                window.hoshiSelection.clearSelection();
                var kana = rt.getBoundingClientRect();
                return {left:left, right:right, kana:tapElement(rt),
                  c:[c.left,c.width,c.top,c.height],rt:[kana.left,kana.width]};
            """,
        )
        assertEquals(state.toString(), "測", state.optString("right"))
        assertEquals(state.toString(), "測", state.optString("left"))
        assertEquals(state.toString(), "予測", state.getString("kana"))
    }

    @Test fun tappingTheVisibleReadingOfAClippedWordRevealsItsBase() {
        val text = List(40) { "学校だ" }.joinToString("\n")
        val state = evaluate(
            vertical = true, enlarge = false,
            boxes = listOf(box(text, vertical = true).copy(originalFontSize = 46)),
            furigana = mapOf(5 to (text.indices step 4).map { MangaFuriganaSpan(it, 2, "がっこう") }),
            script = """
                var box = document.querySelector('.ocr-box');
                box.style.fontSize = '18.5px';
                var p = box.querySelector('p'), rt = Array.from(p.querySelectorAll('rt'));
                tapCharacter(rt[0].parentNode.firstChild, 0);
                var clip = p.getBoundingClientRect(), range = document.createRange();
                var margin = clip.right - rt[0].getBoundingClientRect().right;
                var first = tapElement(rt[0]);
                window.hoshiSelection.clearSelection();
                for (var offset = 0; offset < 42; offset++) {
                  p.scrollLeft = -offset;
                  for (var reading of rt) {
                    var r = reading.getBoundingClientRect();
                    // Keep the center of the reading visible. Its outside edge can
                    // legitimately belong to the stroke in the neighboring column.
                    var x = r.left + r.width / 2;
                    if (x <= clip.left || x >= clip.right) continue;
                    var node = reading.parentNode.firstChild;
                    range.selectNodeContents(node);
                    if (range.getBoundingClientRect().right > clip.left) continue;
                    var result = window.hoshiManga.handleTap(x, r.top + r.height / 2, 16);
                    var base = range.getBoundingClientRect();
                    return {selected:result, same: window.hoshiSelection.selection?.startNode === node,
                      visible:base.left >= clip.left - 0.5, distance:base.left-clip.left, margin:margin, first:first};
                  }
                }
                return {error:'no clipped base', margin:margin, first:first};
            """,
        )
        assertEquals(state.toString(), "学校だ", state.optString("selected"))
        assertTrue(state.toString(), state.getBoolean("same"))
        assertTrue(state.toString(), state.getBoolean("visible"))
        assertTrue(state.toString(), state.getDouble("margin") >= -0.1)
        assertEquals("学校だ", state.getString("first"))
    }

    @Test fun missingReadingsRetainThePlainOcrAndTapBehavior() {
        val state = evaluate(furigana = emptyMap(), script = """
            var box = document.querySelector('.ocr-box');
            var first = tapCharacter(box.querySelector('p').firstChild, 0);
            var second = tapCharacter(box.querySelector('p').firstChild, 0);
            return {first:first, second:second, rubyCount:box.querySelectorAll('ruby').length,
              canonical:window.hoshiManga.bubbleText(box)};
        """)
        assertEquals("__revealed__", state.getString("first"))
        assertEquals("明日は学校へ行く", state.getString("second"))
        assertEquals(0, state.getInt("rubyCount"))
        assertEquals(TEXT, state.getString("canonical"))
    }

    @Test fun edgeSingleTapPreservesSourceGlyphAndHidingRestoresItsOriginalHitRegion() {
        for (vertical in listOf(false, true)) {
            val state = evaluate(
                singleTap = true,
                boxes = listOf(box(vertical = vertical).copy(left = 850, top = 850, width = 150, height = 150)),
                script = """
                    var box = document.querySelector('.ocr-box');
                    var originalStyle = box.getAttribute('style');
                    var original = box.getBoundingClientRect();
                    var node = box.querySelector('ruby').firstChild;
                    var first = tapCharacter(node, 0);
                    window.hoshiManga.clearRevealed();
                    var restored = box.getBoundingClientRect();
                    var restoredStyle = box.getAttribute('style');
                    var second = tapCharacter(node, 0);
                    return {first:first, second:second, originalStyle:originalStyle, restoredStyle:restoredStyle,
                      drift:Math.abs(original.left-restored.left)+Math.abs(original.top-restored.top)+
                        Math.abs(original.width-restored.width)+Math.abs(original.height-restored.height)};
                """,
            )
            assertEquals("明日は学校へ行く", state.getString("first"))
            assertEquals("明日は学校へ行く", state.getString("second"))
            assertEquals(state.getString("originalStyle"), state.getString("restoredStyle"))
            assertEquals(0.0, state.getDouble("drift"), 0.01)
        }
    }

    @Test fun singleTapOnAnEdgeAnnotationKeepsItsBaseWordWhenThePlateMoves() {
        val state = evaluate(
            enlarge = false, singleTap = true,
            boxes = listOf(box(vertical = true).copy(left = 850, top = 850, width = 150,
                height = 150, originalFontSize = 40)),
            script = """
                var box = document.querySelector('.ocr-box');
                var annotation = box.querySelector('rt');
                var before = box.getBoundingClientRect();
                var annotationRect = annotation.getBoundingClientRect();
                var x = annotationRect.left + annotationRect.width / 2;
                var y = annotationRect.top + annotationRect.height / 2;
                var inside = x >= before.left && x <= before.right && y >= before.top && y <= before.bottom;
                var result = window.hoshiManga.handleTap(x, y, 16);
                var after = box.getBoundingClientRect();
                return {result:result, inside:inside, annotation:annotation.textContent,
                  moved:Math.abs(before.left-after.left)+Math.abs(before.top-after.top)};
            """,
        )
        assertEquals("あした", state.getString("annotation"))
        assertTrue("annotation tap must start within the hidden OCR box: $state", state.getBoolean("inside"))
        assertTrue("fixture must move the revealed plate: $state", state.getDouble("moved") > 1)
        assertEquals("明日は学校へ行く", state.getString("result"))
    }

    @Test fun hiddenRubyAndTextCannotCaptureArtworkTapsOutsideTheOriginalRectangle() {
        for (vertical in listOf(false, true)) {
            val state = evaluate(
                boxes = listOf(box(vertical = vertical).copy(width = 90, height = 90)),
                script = """
                    var box = document.querySelector('.ocr-box');
                    var bounds = box.getBoundingClientRect();
                    var walker = document.createTreeWalker(box.querySelector('p'), NodeFilter.SHOW_TEXT);
                    var node, point = null;
                    while (!point && (node = walker.nextNode())) {
                      for (var i = 0; i < node.length; i++) {
                        var range = document.createRange(); range.setStart(node,i); range.setEnd(node,i+1);
                        var r = range.getBoundingClientRect();
                        var x = r.left+r.width/2, y = r.top+r.height/2;
                        if ((x < bounds.left || x > bounds.right || y < bounds.top || y > bounds.bottom) &&
                            x > 0 && x < 400 && y > 0 && y < 600) { point={x:x,y:y}; break; }
                      }
                    }
                    if (!point) return {fixture:false};
                    function captures() {
                      var el = document.elementFromPoint(point.x,point.y);
                      return !!(el && el.closest('.ocr-box') === box);
                    }
                    var before = captures();
                    var result = window.hoshiManga.handleTap(point.x,point.y,16);
                    var revealedByArtwork = box.classList.contains('revealed');
                    window.hoshiManga.handleTap(bounds.left+1,bounds.top+1,16);
                    window.hoshiManga.clearRevealed();
                    return {fixture:true, before:before, after:captures(), result:result,
                      revealedByArtwork:revealedByArtwork, regions:testEvents.regions};
                """,
            )
            assertTrue("fixture needs overflowing descendants: $state", state.getBoolean("fixture"))
            assertFalse("hidden text stole artwork tap: $state", state.getBoolean("before"))
            assertFalse("hidden text stole artwork after hide: $state", state.getBoolean("after"))
            assertFalse(state.getBoolean("revealedByArtwork"))
            assertTrue(state.isNull("result"))
            assertEquals(0, state.getJSONArray("regions").length())
        }
    }

    @Test fun revealedExpandedTextReceivesTapsOverLaterHiddenBubbles() {
        val first = box().copy(left = 100, top = 100, width = 100, height = 100)
        val later = box("後ろの気泡", blockIndex = 9).copy(left = 205, top = 100, width = 350, height = 200)
        val state = evaluate(boxes = listOf(first, later), script = """
            var boxes = document.querySelectorAll('.ocr-box');
            var active = boxes[0], hidden = boxes[1];
            tapCharacter(active.querySelector('ruby').firstChild,0);
            var target = active.querySelectorAll('ruby')[1].firstChild;
            var range = document.createRange(); range.setStart(target,1); range.setEnd(target,2);
            var r=range.getBoundingClientRect(), x=r.left+r.width/2, y=r.top+r.height/2;
            var h=hidden.getBoundingClientRect();
            var overlap=x>=h.left && x<=h.right && y>=h.top && y<=h.bottom;
            var el=document.elementFromPoint(x,y);
            var topmost=!!(el && el.closest('.ocr-box') === active);
            var result=window.hoshiManga.handleTap(x,y,16);
            return {overlap:overlap, topmost:topmost, result:result, hiddenRevealed:hidden.classList.contains('revealed')};
        """)
        assertTrue("fixture needs overlap after expansion: $state", state.getBoolean("overlap"))
        assertTrue("visible text must be above hidden OCR: $state", state.getBoolean("topmost"))
        assertEquals("校へ行く", state.getString("result"))
        assertFalse(state.getBoolean("hiddenRevealed"))
    }

    @Test fun veryLongBubblesRemainReadableAndTheirLastAnnotatedWordIsReachable() {
        val text = "学校".repeat(500)
        for (vertical in listOf(false, true)) {
            val state = evaluate(
                enlarge = false,
                // At 30 image pixels all 500 words fit with compact vertical readings.
                // Force genuine overflow in both directions without changing the word count.
                boxes = listOf(box(text, vertical).copy(left = 20, top = 20, width = 150, height = 150,
                    originalFontSize = 40)),
                furigana = mapOf(5 to (text.indices step 2).map { MangaFuriganaSpan(it, 2, "がっこう") }),
                script = """
                    var box = document.querySelector('.ocr-box');
                    var before = parseFloat(getComputedStyle(box).fontSize);
                    tapCharacter(box.querySelector('ruby').firstChild, 0);
                    var paragraph = box.querySelector('p');
                    paragraph.scrollLeft = -paragraph.scrollWidth;
                    paragraph.scrollTop = paragraph.scrollHeight;
                    var last = paragraph.querySelector('ruby:last-of-type');
                    var rect = last.getBoundingClientRect();
                    var clip = paragraph.getBoundingClientRect();
                    var visible = rect.left >= clip.left - 0.1 && rect.right <= clip.right + 0.1 &&
                      rect.top >= clip.top - 0.1 && rect.bottom <= clip.bottom + 0.1;
                    window.hoshiSelection.clearSelection();
                    var selected = tapCharacter(last.firstChild, 0);
                    var extent = window.hoshiOcrBoxExtent(box);
                    window.hoshiSelection.highlightSelection(1);
                    var cell = window.hoshiSelection.selectionCharacterRanges(1)[0].getBoundingClientRect();
                    return {scrollable:box.classList.contains('furigana-scroll'), visible:visible, selected:selected,
                      cell:[cell.left, cell.top, cell.right, cell.bottom], scale:devicePixelRatio,
                      regions:testEvents.regions,
                      before:before, after:parseFloat(getComputedStyle(box).fontSize),
                      scrollWidth:paragraph.scrollWidth, clientWidth:paragraph.clientWidth,
                      scrollHeight:paragraph.scrollHeight, clientHeight:paragraph.clientHeight,
                      extentWidth:extent.width, extentHeight:extent.height};
                """,
                checkPixels = { image, bounds ->
                    val cell = bounds.getJSONArray("cell")
                    val (left, top, right, bottom) = List(4) { (cell.getDouble(it) * bounds.getDouble("scale")).toInt() }
                    val amber = (top until bottom).sumOf { y ->
                        (left until right).count { x ->
                            val pixel = image.getPixel(x, y)
                            Color.blue(pixel) < 64 && Color.green(pixel) > 150
                        }
                    }
                    assertTrue("Highlight lost after scrolling: $bounds", amber > (right - left) * (bottom - top) / 4)
                },
            )
            assertTrue("oversized bubble needs readable scrolling: $state", state.getBoolean("scrollable"))
            assertEquals("native gestures need the scrollable region: $state", 1, state.getJSONArray("regions").length())
            assertTrue("last word must be reachable: $state", state.getBoolean("visible"))
            assertEquals("学校", state.getString("selected"))
            assertEquals(state.getDouble("before"), state.getDouble("after"), 0.01)
            assertTrue("popup extent must use visible content: $state", state.getDouble("extentWidth") <= 400.1)
            assertTrue("popup extent must use visible content: $state", state.getDouble("extentHeight") <= 650.0)
        }
    }

    @Test fun reopeningAScrolledBubbleStartsAtItsFirstWordInSingleTapMode() {
        val text = "学校".repeat(500)
        for (vertical in listOf(false, true)) {
            val state = evaluate(
                enlarge = false, singleTap = true,
                boxes = listOf(box(text, vertical).copy(left = 20, top = 20, width = 150,
                    height = 150, fontSize = 80, originalFontSize = 80)),
                furigana = mapOf(5 to (text.indices step 2).map { MangaFuriganaSpan(it, 2, "がっこう") }),
                script = """
                    var box = document.querySelector('.ocr-box');
                    var firstNode = box.querySelector('ruby').firstChild;
                    var range = document.createRange(); range.setStart(firstNode,0); range.setEnd(firstNode,1);
                    var original = range.getBoundingClientRect();
                    var x = original.left + original.width/2, y = original.top + original.height/2;
                    var first = window.hoshiManga.handleTap(x,y,16);
                    var paragraph = box.querySelector('p');
                    paragraph.scrollLeft = -paragraph.scrollWidth;
                    paragraph.scrollTop = paragraph.scrollHeight;
                    var scrolled = Math.abs(paragraph.scrollLeft) + Math.abs(paragraph.scrollTop);
                    window.hoshiManga.clearRevealed();
                    var hiddenOffset = Math.abs(paragraph.scrollLeft) + Math.abs(paragraph.scrollTop);
                    var reopened = window.hoshiManga.handleTap(x,y,16);
                    var base = range.getBoundingClientRect();
                    var clip = paragraph.getBoundingClientRect();
                    return {first:first, reopened:reopened, scrolled:scrolled, hiddenOffset:hiddenOffset,
                      revealedOffset:Math.abs(paragraph.scrollLeft)+Math.abs(paragraph.scrollTop),
                      visible:base.left>=clip.left-0.1 && base.right<=clip.right+0.1 &&
                        base.top>=clip.top-0.1 && base.bottom<=clip.bottom+0.1,
                      payload:testEvents.lookup.text, sentence:testEvents.lookup.sentence,
                      canonical:window.hoshiManga.bubbleText(box)};
                """,
            )
            assertTrue("fixture must scroll away from the first word: $state", state.getDouble("scrolled") > 1)
            assertEquals("学校".repeat(8), state.getString("first"))
            assertEquals("学校".repeat(8), state.getString("reopened"))
            assertEquals(state.getString("reopened"), state.getString("payload"))
            assertEquals(text, state.getString("sentence"))
            assertEquals(text, state.getString("canonical"))
            assertEquals(0.0, state.getDouble("hiddenOffset"), 0.01)
            assertEquals(0.0, state.getDouble("revealedOffset"), 0.01)
            assertTrue("reopened first word must be on screen: $state", state.getBoolean("visible"))
        }
    }

    @Test fun zoomedRevealAndAnnotationLookupPreserveTextAndHostPopupCoordinates() {
        val state = evaluate(zoomFactor = 1.5f, script = """
            var box = document.querySelector('.ocr-box');
            tapCharacter(box.querySelector('ruby').firstChild, 0);
            var result = tapElement(box.querySelector('rt'));
            var extent = window.hoshiOcrBoxExtent(box);
            var expected = window.hoshiManga.hostRectFromViewportRect(extent);
            return {zoom:window.testNativeZoom, viewportScale:window.visualViewport.scale, result:result,
              canonical:window.hoshiManga.bubbleText(box),
              error:Math.abs(testEvents.lookup.rect.x-expected.x)+Math.abs(testEvents.lookup.rect.y-expected.y)+
                Math.abs(testEvents.lookup.rect.width-expected.width)+Math.abs(testEvents.lookup.rect.height-expected.height)};
        """)
        assertTrue("fixture must zoom the real WebView: $state", state.getDouble("zoom") > 1.2)
        assertEquals("明日は学校へ行く", state.getString("result"))
        assertEquals(TEXT, state.getString("canonical"))
        assertEquals(0.0, state.getDouble("error"), 0.01)
    }

    @Test fun zoomedMangaKeepsTheDictionaryAtItsHostSizeAndPosition() {
        val state = evaluate(zoomFactor = 2f, script = """
            var frame = document.createElement('iframe');
            frame.style.border = '0';
            document.body.appendChild(frame);
            var manga = window.hoshiManga;
            manga.placeDictionaryFrame(frame, {left: 64, top: 106, width: 210, height: 160});
            var host = manga.hostRectFromViewportRect(frame.getBoundingClientRect());
            var layoutWidth = frame.contentWindow.innerWidth;
            manga.clearDictionaryFrame(frame);
            return {host:host, layoutWidth:layoutWidth, cleared:manga.dictionaryFrame === null, zoom:manga.hostScale()};
        """)
        assertTrue("A real native zoom was required: $state", state.getDouble("zoom") > 1.5)
        val bounds = state.getJSONObject("host")
        assertEquals(64.0, bounds.getDouble("x"), 0.5)
        assertEquals(106.0, bounds.getDouble("y"), 0.5)
        assertEquals(210.0, bounds.getDouble("width"), 0.5)
        assertEquals(160.0, bounds.getDouble("height"), 0.5)
        assertEquals(210, state.getInt("layoutWidth"))
        assertTrue(state.getBoolean("cleared"))
    }

    private fun box(text: String = TEXT, vertical: Boolean = false, blockIndex: Int = 5) =
        MokuroTextBox(100, 120, if (vertical) 120 else 300, if (vertical) 300 else 120,
            40, vertical, text.split('\n'), blockIndex = blockIndex, originalFontSize = 30)

    private fun evaluate(
        vertical: Boolean = false,
        enlarge: Boolean = true,
        singleTap: Boolean = false,
        boxes: List<MokuroTextBox> = listOf(box(vertical = vertical)),
        furigana: Map<Int, List<MangaFuriganaSpan>> = mapOf(5 to listOf(
            MangaFuriganaSpan(0, 2, "あした"), MangaFuriganaSpan(3, 2, "がっこう"),
            MangaFuriganaSpan(6, 1, "い"), MangaFuriganaSpan(10, 1, "つぎ"),
        )),
        eInkMode: Boolean = false,
        screenshotName: String? = null,
        checkPixels: ((Bitmap, JSONObject) -> Unit)? = null,
        zoomFactor: Float = 1f,
        script: String,
    ): JSONObject {
        val bridges = """
            window.testEvents = {};
            window.HoshiTextSelection = {postMessage:function(json) { testEvents.lookup = JSON.parse(json); }};
            window.HoshiMangaTap = {
              bubbleRevealed:function(text, block) { testEvents.revealed=text; testEvents.revealedBlock=block; },
              scrollableBubbleRegions:function(page, json) { testEvents.regionPage=page; testEvents.regions=JSON.parse(json); }
            };
            window.HoshiMangaClipboard = {copyBubbleText:function(text) { testEvents.copied=text; }};
            window.HoshiMangaAi = {askAboutBubble:function(text) { testEvents.ai=text; }};
        """.trimIndent()
        val html = MangaPageHtml.build(
            MokuroPage(0, "test.png", 1000, 1000, boxes), "#ffffff", ReaderSelectionScripts.source(),
            false, eInkMode, 400, 600, singleTapLookup = singleTap, showCopyButton = true,
            enlargeSmallText = enlarge, furigana = furigana,
        ).replace("<head>", "<head><script>$bridges</script>")
        val loaded = CountDownLatch(1)
        val evaluated = CountDownLatch(1)
        var result: String? = null
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var webView: WebView
            scenario.onActivity { activity ->
                webView = WebView(activity).apply {
                    settings.javaScriptEnabled = true
                    settings.textZoom = 100
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.minimumFontSize = 1
                    settings.minimumLogicalFontSize = 1
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) { loaded.countDown() }
                        override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest) =
                            android.webkit.WebResourceResponse("image/png", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                }
                val density = activity.resources.displayMetrics.density
                activity.setContentView(FrameLayout(activity).apply {
                    addView(webView, ViewGroup.LayoutParams((400 * density).toInt(), (600 * density).toInt()))
                })
                webView.loadDataWithBaseURL(MangaPageHtml.BASE_URL, html, "text/html", "UTF-8", null)
            }
            try {
                assertTrue("Manga fixture did not load", loaded.await(15, TimeUnit.SECONDS))
                if (zoomFactor != 1f) {
                    val ready = CountDownLatch(1)
                    scenario.onActivity {
                        webView.postVisualStateCallback(3, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) { ready.countDown() }
                        })
                    }
                    assertTrue("Manga first frame did not become ready", ready.await(10, TimeUnit.SECONDS))
                    val zoomed = CountDownLatch(1)
                    scenario.onActivity {
                        webView.zoomBy(zoomFactor)
                        val deadline = android.os.SystemClock.uptimeMillis() + 9_000
                        fun awaitZoom() {
                            // Match production's native WebView zoom measurement. Chromium's
                            // visualViewport.scale can remain 1 under Android native zoom.
                            @Suppress("DEPRECATION")
                            val actualScale = webView.scale / webView.resources.displayMetrics.density
                            if (actualScale > 1.2f) {
                                webView.evaluateJavascript(
                                    "window.testNativeZoom=$actualScale; window.hoshiManga.setHostScale($actualScale);",
                                ) { zoomed.countDown() }
                            } else if (android.os.SystemClock.uptimeMillis() < deadline) {
                                webView.postDelayed({ awaitZoom() }, 50)
                            }
                        }
                        awaitZoom()
                    }
                    assertTrue("Manga zoom did not settle", zoomed.await(10, TimeUnit.SECONDS))
                }
                scenario.onActivity {
                    webView.evaluateJavascript("""
                        (function() {
                          function tapCharacter(node, offset) {
                            var range = document.createRange();
                            range.setStart(node, offset);
                            range.setEnd(node, offset + String.fromCodePoint(node.textContent.codePointAt(offset)).length);
                            var rect = range.getBoundingClientRect();
                            return window.hoshiManga.handleTap(rect.left + rect.width / 2, rect.top + rect.height / 2, 16);
                          }
                          function tapElement(element) {
                            var rect = element.getBoundingClientRect();
                            return window.hoshiManga.handleTap(rect.left + rect.width / 2, rect.top + rect.height / 2, 16);
                          }
                          $script
                        })();
                    """.trimIndent()) { value -> result = value; evaluated.countDown() }
                }
                assertTrue("Manga evaluation did not finish", evaluated.await(15, TimeUnit.SECONDS))
                if (screenshotName != null || checkPixels != null) {
                    val instrumentation = InstrumentationRegistry.getInstrumentation()
                    val painted = CountDownLatch(1)
                    scenario.onActivity {
                        webView.postVisualStateCallback(2, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                webView.postOnAnimation { webView.postOnAnimation { painted.countDown() } }
                            }
                        })
                    }
                    assertTrue("Manga compositor did not draw", painted.await(10, TimeUnit.SECONDS))
                    lateinit var screenshot: Bitmap
                    scenario.onActivity {
                        screenshot = Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
                        webView.draw(Canvas(screenshot))
                    }
                    try {
                        if (screenshotName != null) {
                            File(instrumentation.targetContext.getExternalFilesDir(null), screenshotName).outputStream().use {
                                screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
                            }
                        }
                        checkPixels?.invoke(screenshot, JSONObject(requireNotNull(result)))
                    } finally {
                        screenshot.recycle()
                    }
                }
            } finally {
                scenario.onActivity {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView.destroy()
                }
            }
        }
        return JSONObject(requireNotNull(result))
    }

    private companion object {
        const val TEXT = "明日は学校へ行く。\n次の行"
    }
}
