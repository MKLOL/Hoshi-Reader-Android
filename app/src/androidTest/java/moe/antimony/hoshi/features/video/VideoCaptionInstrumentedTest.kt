package moe.antimony.hoshi.features.video

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.sentence.SentenceRubyBaseBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class VideoCaptionInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val cue = mutableStateOf(VideoCue(0, 1000, "本", "A book.\n**Grammar:** Noun."))
    private val transitions = mutableListOf<Boolean>()
    private val viewportWidth = mutableStateOf(380.dp)
    private val showFurigana = mutableStateOf(false)
    private val fullWidthCards = mutableStateOf(false)
    private val popupBounds = AtomicReference<List<ReaderSelectionRect>>(emptyList())
    private val lookedUp = AtomicReference<String>()
    private val density get() = compose.activity.resources.displayMetrics.density

    private fun showCaption(
        sign: VideoCue? = null,
        furigana: Boolean = false,
        fullWidth: Boolean = false,
        noMatch: Boolean = false,
        captionHeight: Dp = 200.dp,
        matchLength: Int = 1,
        beforeLookup: (String) -> Unit = {},
    ) {
        val container = (compose.activity.application as HoshiApplication).appContainer
        showFurigana.value = furigana
        fullWidthCards.value = fullWidth
        val lookup: (String, Int, Int) -> List<LookupResult> = { query, _, _ ->
            val word = query.take(matchLength)
            lookedUp.set(word)
            beforeLookup(word)
            val term = TermResult(
                word, "", "", arrayOf(GlossaryEntry("Test", "noun", "n", "")), emptyArray(), emptyArray(),
            )
            if (noMatch) emptyList() else listOf(LookupResult(word, word, emptyArray(), term, 0))
        }
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme {
                    val lines = listOfNotNull(sign, cue.value)
                    val epoch = remember { mutableIntStateOf(0) }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.widthIn(max = viewportWidth.value).heightIn(max = 460.dp)
                            .background(Color.Black).testTag("video-test-viewport")) {
                            key(epoch.intValue) {
                                VideoCaption(
                                    requireNotNull(captionFor(lines, lines.indices.toList())),
                                    onLookupChanged = { transitions += it },
                                    modifier = Modifier.padding(bottom = 16.dp).heightIn(max = captionHeight),
                                    headerBottomPx = (72 * density).toInt(),
                                    onLookupResize = { epoch.intValue++ },
                                    showFurigana = showFurigana.value,
                                    fullWidthOverride = fullWidthCards.value,
                                    onPopupBoundsChanged = popupBounds::set,
                                    lookup = lookup,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun authoredTwoLineCaptionFitsWithWideReadingInNarrowPane() {
        cue.value = VideoCue(0, 1000, "私(わたし)も直撃(ちょくげき)を食(く)らっていたら\n危(あぶ)ないところでした", "A close call.")
        viewportWidth.value = 410.dp
        showCaption(furigana = true, captionHeight = 300.dp)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("sentence-ruby-1", true).fetchSemanticsNodes().isNotEmpty()
        }
        val pane = compose.activity.resources.configuration.screenWidthDp
        val widths = if (pane >= 406) (406..minOf(pane, 430) step 3).toList() + listOf(690).filter { it <= pane }
        else {
            // Keep the same ruby-heavy first line within the size floor on smaller phones.
            cue.value = VideoCue(0, 1000, "私(わたし)も直撃(ちょくげき)を食(く)らった\n危(あぶ)なかった", "A close call.")
            listOf(pane)
        }
        for (width in widths) {
            compose.runOnIdle { viewportWidth.value = width.dp }
            val results = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("sentence-text", true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            val text = layout.layoutInput.text.text
            assertEquals("Width $width at ${layout.layoutInput.style.fontSize} split the original line", 2, layout.lineCount)
            assertEquals(text.indexOf('\n') + 1, layout.getLineStart(1))
            assertEquals(text.length, layout.getLineEnd(1))
            assertTrue(layout.layoutInput.style.fontSize.value in 24.5f..28f)
            if (width == 690) assertEquals(28f, layout.layoutInput.style.fontSize.value, 0.01f)
            assertTranslateBesideText()
        }
    }

    @Test
    fun translationKeepsItsOriginalTextWhenTheClockCrossesACueBoundary() {
        showCaption()
        val reveal = compose.onNodeWithContentDescription(compose.activity.getString(R.string.video_caption_notes))
        compose.onNodeWithText("A book.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Grammar:", substring = true).assertDoesNotExist()
        reveal.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(true), transitions)
            cue.value = VideoCue(1000, 2000, "次", "Next.")
        }
        compose.onNodeWithText("Grammar: Noun.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("A book.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Next.", substring = true).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.action_done)).performClick()
        compose.onNodeWithText("A book.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Next.", substring = true).assertDoesNotExist()
        reveal.assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
    }

    @Test
    fun overlappingUntranslatedSignStaysOutOfTheStudySheet() {
        showCaption(VideoCue(0, 1000, "入口"))
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.video_caption_notes)).performClick()
        compose.onNodeWithText("本").assertIsDisplayed()
        compose.onNodeWithText("A book.", substring = true).assertIsDisplayed()
        compose.onNode(hasAnyAncestor(isDialog()) and hasText("入口", substring = true)).assertDoesNotExist()
    }

    @Test
    fun untranslatedCueHasNoTranslationButton() {
        cue.value = VideoCue(0, 1000, "本")
        showCaption()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.video_caption_notes)).assertDoesNotExist()
    }

    @Test
    fun subtitleListDoesNotRevealTranslation() {
        compose.setContent {
            MaterialTheme { VideoTranscript(listOf(cue.value), 100, 0L, true, {}, {}) }
        }
        compose.onNodeWithText("本").assertIsDisplayed()
        compose.onNodeWithText("A book.", substring = true).assertDoesNotExist()
    }

    @Test
    fun switchingBetweenBaseAndReadingThenTranslatingKeepsOnePauseAndBothReadings() {
        cue.value = VideoCue(0, 1000, "本(ほん)と猫(ねこ)", "A book and a cat.")
        showCaption(furigana = true)
        assertTranslateBesideText()
        val gap = bounds("video-translate").left - bounds("sentence-ruby-1").right
        assertTrue("Translate must follow even a short line", gap in 0f..(32 * density))
        val before = listOf(readingInk(0), readingInk(1))
        tapRuby(0)
        awaitCardAboveRow("本")
        assertReadingsStillPainted(before)
        compose.runOnIdle { cue.value = VideoCue(1000, 2000, "次", "Next.") }
        tapRuby(1, reading = true)
        awaitCardAboveRow("猫")
        assertReadingsStillPainted(before)
        compose.onNodeWithTag("video-translate", useUnmergedTree = true).performTouchInput { click(center) }
        compose.onNodeWithText("A book and a cat.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Next.", substring = true).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(true), transitions) }
        compose.onNodeWithText(compose.activity.getString(R.string.action_done)).performClick()
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
    }

    @Test
    fun preparedLineHasItsReadingsInTheFirstFrame() {
        val next = VideoCue(1000, 2000, "学校に行く")
        captionSentence(listOf(next), MangaFurigana::annotations)
        showCaption(furigana = true)
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { cue.value = next }
        compose.mainClock.advanceTimeByFrame()
        val base = compose.onNodeWithTag("sentence-ruby-0", useUnmergedTree = true).fetchSemanticsNode()
            .config[SentenceRubyBaseBounds]
        assertTrue("The reading needs its room above 学校 at once", base.top > 0f)
    }

    @Test
    fun tappingPunctuationKeepsTheCardOpenAndTheVideoPaused() {
        cue.value = VideoCue(0, 1000, "本(ほん)、猫(ねこ)", "A book, a cat.")
        showCaption(furigana = true)
        tapRuby(0)
        awaitCardAboveRow("本")
        val node = compose.onNodeWithTag("sentence-text", useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        node.performTouchInput { click(layouts.single().getBoundingBox(1).center) }
        compose.runOnIdle {
            assertEquals(listOf(true), transitions)
            assertEquals("The card stays open", 1, popupBounds.get().size)
        }
        tapRuby(1)
        awaitCardAboveRow("猫")
        compose.runOnIdle { assertEquals(listOf(true), transitions) }
    }

    @Test
    fun mixedWordHighlightStopsAtTheBaseAboveKana() {
        cue.value = VideoCue(0, 1000, "近(ちか)いし", "It’s close.")
        showCaption(furigana = true, matchLength = 2)
        val node = compose.onNodeWithTag("sentence-text", useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val ruby = requireNotNull(layout.placeholderRects.single())
        val before = node.captureToImage().toPixelMap()
        tapRuby(0)
        awaitCardAboveRow("近い")
        val after = node.captureToImage().toPixelMap()

        // Compare painted rows, excluding the glyph ink and edges shared with neighbours.
        fun changedRows(box: androidx.compose.ui.geometry.Rect) = (0 until before.height).filter { y ->
            (box.left.toInt() + 2 until box.right.toInt() - 2).any { x ->
                after[x, y].red - before[x, y].red > 0.1f
            }
        }
        val kanji = changedRows(ruby)
        val kana = changedRows(layout.getBoundingBox(1))
        assertTrue("Both characters must be highlighted", kanji.isNotEmpty() && kana.isNotEmpty())
        assertTrue("The reading must stay clear", kanji.first() > ruby.top + ruby.height * 0.2f)
        assertEquals("No highlight above い", kanji.first().toFloat(), kana.first().toFloat(), 1f)
        assertEquals("Match the bottom of 近", kanji.last().toFloat(), kana.last().toFloat(), 1f)
        assertTrue("し is outside the match", changedRows(layout.getBoundingBox(2)).isEmpty())
    }

    @Test
    fun fullWidthCardClearsWrappedCaptionAndButtonEvenWhenTappingTheLowerLine() {
        viewportWidth.value = 248.dp
        cue.value = VideoCue(0, 1000, "本(ほん)と猫(ねこ)と犬(いぬ)と鳥(とり)", "Book, cat, dog, bird.")
        showCaption(furigana = true, fullWidth = true)
        assertTranslateBesideText()
        assertTrue("Caption must wrap", bounds("sentence-ruby-3").top > bounds("sentence-ruby-0").center.y)
        val before = listOf(readingInk(0), readingInk(1), readingInk(2), readingInk(3))
        tapRuby(3)
        awaitCardAboveRow("鳥")
        assertReadingsStillPainted(before)
        compose.runOnIdle { viewportWidth.value = 310.dp }
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
        assertTranslateBesideText()
        tapRuby(0)
        awaitCardAboveRow("本")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(listOf(true, false, true, false), transitions) }
    }

    /** Stored card settings load after the first caption is drawn. */
    @Test
    fun cardUsesSettingsThatArriveWhileTheCaptionIsShown() {
        fun cardWidth() = popupBounds.get().single().width
        showCaption(furigana = true)
        tapRuby(0)
        awaitCardAboveRow("本")
        val before = cardWidth()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { fullWidthCards.value = true }
        tapRuby(0)
        awaitCardAboveRow("本")
        assertTrue("The card kept its old width of $before", cardWidth() > before)
    }

    @Test
    fun missKeepsScrollingCaptionAndButtonInPlace() {
        cue.value = VideoCue(0, 1000, "本(ほん)\n猫(ねこ)\n犬(いぬ)", "Book, cat, dog.")
        showCaption(furigana = true, noMatch = true, captionHeight = 72.dp)
        val row = bounds("video-caption-row")
        val button = bounds("video-translate")
        val reading = readingInk(0)
        tapRuby(0)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("video-no-match", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(bounds("video-no-match").bottom <= row.top)
        assertEquals(row, bounds("video-caption-row"))
        assertEquals(button, bounds("video-translate"))
        assertReadingsStillPainted(listOf(reading))
        compose.onNodeWithTag("video-translate").performTouchInput { click() }
        compose.onNodeWithText("Book, cat, dog.", substring = true).assertIsDisplayed()
    }

    @Test
    fun generatedReadingsSurviveLookupOnAnAlreadyDisplayedCue() {
        cue.value = VideoCue(0, 1000, "ちょっと前までは\n全国的に有名な猫の話", "A famous cat.")
        showCaption(furigana = true)
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("sentence-ruby-2", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        // 全国的 can have a separate ruby group for the suffix 的.
        val index = (0..4).first { i ->
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("sentence-ruby-$i", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            layouts.single().layoutInput.text.text == "有名"
        }
        val before = (0..index).map(::readingInk)
        val ruby = compose.onNodeWithTag("sentence-ruby-$index", useUnmergedTree = true)
        val base = ruby.fetchSemanticsNode().config[SentenceRubyBaseBounds]
        ruby.performTouchInput { click(Offset(base.left + base.width / 4, base.center.y)) }
        awaitCardAboveRow("有")
        assertReadingsStillPainted(before)
        tapRuby(0, reading = true)
        awaitCardAboveRow("前")
        assertReadingsStillPainted(before)
    }

    @Test
    fun offlineReadingCanArriveAfterTheCaptionIsAlreadyPinned() {
        showCaption()
        compose.onNodeWithTag("sentence-text", useUnmergedTree = true).performTouchInput { click(center) }
        awaitCardAboveRow("本")
        // Trigger the same asynchronous tokenizer deterministically after the first tap.
        compose.runOnIdle { showFurigana.value = true }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("sentence-ruby-0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        readingInk(0)
        awaitCardAboveRow("本")
        compose.runOnIdle { assertEquals(listOf(true), transitions) }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
    }

    @Test
    fun secondTapDoesNotWaitForAnUnfinishedLookupOrResumePlayback() {
        cue.value = VideoCue(0, 1000, "本(ほん)と猫(ねこ)", "A book and a cat.")
        val releaseFirst = CountDownLatch(1)
        showCaption(furigana = true) { if (it == "本") releaseFirst.await(20, TimeUnit.SECONDS) }
        try {
            tapRuby(0)
            compose.waitUntil(5_000) { lookedUp.get() == "本" }
            tapRuby(1)
            awaitCardAboveRow("猫")
        } finally {
            releaseFirst.countDown()
        }
        compose.runOnIdle { assertEquals(listOf(true), transitions) }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    private fun assertTranslateBesideText() {
        val button = bounds("video-translate")
        val text = bounds("sentence-text")
        val viewport = bounds("video-test-viewport")
        assertEquals(48 * density, button.width, 1f)
        assertEquals(48 * density, button.height, 1f)
        assertTrue("Translate must stay on screen and clear the text", button.left >= text.right - 1 && button.right <= viewport.right + 1)
        assertEquals("Translate must sit at the lower right", bounds("video-caption-row").bottom, button.bottom, 1f)
    }

    private fun tapRuby(index: Int, reading: Boolean = false) {
        val ruby = compose.onNodeWithTag("sentence-ruby-$index", useUnmergedTree = true)
        val base = ruby.fetchSemanticsNode().config[SentenceRubyBaseBounds]
        popupBounds.set(emptyList())
        ruby.performTouchInput { click(if (reading) Offset(base.center.x, base.top / 2) else base.center) }
    }

    private fun awaitCardAboveRow(word: String) {
        try {
            compose.waitUntil(15_000) { popupBounds.get().size == 1 }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Expected card for $word, looked up " + lookedUp.get() +
                ", transitions " + transitions + ", cards " + popupBounds.get() +
                ", row " + bounds("video-caption-row") + ", text " + bounds("sentence-text") +
                ", viewport " + bounds("video-test-viewport"), error)
        }
        assertEquals(word, lookedUp.get())
        val viewport = bounds("video-test-viewport")
        val rowTop = (minOf(bounds("video-caption-row").top, bounds("video-translate").top,
            bounds("sentence-text").top) - viewport.top) / density
        val card = popupBounds.get().single()
        assertTrue("Card must clear the player header", card.y >= 71.0)
        assertTrue("Native card $card must clear the entire row at $rowTop", card.y + card.height <= rowTop + 1)
    }

    // Read the actual white glyphs above the measured base. A surviving semantics tag
    // alone would also pass if highlighting had erased the canvas or a card covered it.
    private fun readingInk(index: Int): Int {
        val ruby = compose.onNodeWithTag("sentence-ruby-$index", useUnmergedTree = true)
        val top = ruby.fetchSemanticsNode().config[SentenceRubyBaseBounds].top.toInt()
        val pixels = ruby.captureToImage().toPixelMap()
        var count = 0
        for (y in 0 until minOf(top, pixels.height)) for (x in 0 until pixels.width) {
            if (pixels[x, y].red > 0.75f) count++
        }
        assertTrue("Reading $index should be visible above its base", count > 0)
        return count
    }

    private fun assertReadingsStillPainted(before: List<Int>) {
        before.forEachIndexed { index, count ->
            assertEquals("Reading $index changed on tap", count.toDouble(), readingInk(index).toDouble(), count * 0.10)
        }
    }
}
