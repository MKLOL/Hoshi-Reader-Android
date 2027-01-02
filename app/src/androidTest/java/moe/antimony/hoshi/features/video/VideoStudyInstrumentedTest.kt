package moe.antimony.hoshi.features.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import moe.antimony.hoshi.features.anki.AnkiDeck
import moe.antimony.hoshi.features.anki.AnkiNoteType
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import moe.antimony.hoshi.features.anki.AnkiMiningPayload
import moe.antimony.hoshi.features.anki.AnkiSettings
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.ai.AiChatPopupView
import moe.antimony.hoshi.features.ai.AiChatUiState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class VideoStudyInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun introExpiresAfterTenSecondsAndReturnsWhilePausedOrAfterTouch() {
        val playing = mutableStateOf(true)
        val touch = mutableStateOf(0)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (!rememberIntroExpired(playing.value, touch.value, 90_000L, 1L).value) {
                androidx.compose.material3.Text("Skip")
            }
        }
        val offer = compose.onNodeWithText("Skip")
        compose.mainClock.advanceTimeBy(9_900L)
        offer.assertExists()
        compose.mainClock.advanceTimeBy(200L)
        offer.assertDoesNotExist()
        compose.runOnIdle { touch.value++ }
        compose.mainClock.advanceTimeBy(100L)
        offer.assertExists()
        compose.mainClock.advanceTimeBy(10_100L)
        offer.assertDoesNotExist()
        compose.runOnIdle { playing.value = false }
        compose.mainClock.advanceTimeBy(20_000L)
        offer.assertExists()
        compose.runOnIdle { playing.value = true }
        compose.mainClock.advanceTimeBy(10_100L)
        offer.assertDoesNotExist()
    }

    @Test fun queuedCardUsesThePopupGlossaryAndOriginalSurface() = runBlocking {
        val hit = LookupResult("飼ってる", "飼う", emptyArray(),
            TermResult("飼う", "かう", "v5u",
                arrayOf(GlossaryEntry("Example", """["keep as a pet"]""", "v5u", "")),
                emptyArray(), emptyArray()), 0)
        val raw = videoWordPayload(compose.activity, VideoWordHit(0, hit), AnkiSettings())
        val fields = AnkiMiningPayload.fromJson(raw)
        assertEquals("飼う", fields.expression)
        assertEquals("飼ってる", fields.matched)
        assertTrue(fields.glossaryFirst.contains("keep as a pet"))
    }

    @Test fun savedPreviewRequiresConsentToChangeDeckAndInvalidatesItWhenSettingsChange() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("disposableVideoGate") == "true")
        val container = (compose.activity.application as HoshiApplication).appContainer
        val queue = container.videoSavedStudy
        val settings = container.ankiSettingsRepository
        val original = runBlocking { settings.settings.first() }
        val testSettings = AnkiSettings(
            selectedDeckId = 1, selectedDeckName = "Sample deck", availableDecks = listOf(AnkiDeck(1, "Sample deck")),
            selectedNoteTypeId = 2, selectedNoteTypeName = "Basic",
            availableNoteTypes = listOf(AnkiNoteType(2, "Basic", listOf("Front", "Back"))),
            fieldMappings = mapOf("Front" to "{expression}", "Back" to "{video-screenshot}{sasayaki-audio}"),
        )
        val cue = VideoCue(200, 1400, "駅です")
        val line = SavedSubtitle("example", "Lesson", cue, 0, 2000, 0, 1, "ja")
        val mark = VideoMark(line, SavedWord("駅", "えき", "駅", 0, "station"), destination = "old")
        val raw = """{"expression":"駅","reading":"えき","matched":"駅","glossaryFirst":"station"}"""
        val context = compose.activity
        fun ready(tag: String) = compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            runBlocking {
                check(withTimeout(5000) { queue.state.filterNotNull().first() }.items.isEmpty())
                settings.update { testSettings }
                assertTrue(queue.add(mark, raw))
            }
            compose.setContent {
                CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                    MaterialTheme { VideoSavedStudyView(VideoLibraryState(ready = true), {}) }
                }
            }
            compose.onNodeWithText("station").performClick()
            val front = context.getString(R.string.video_front)
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText(front) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(front).performClick()
            compose.onNodeWithText(context.getString(R.string.video_back_of_card)).assertExists()
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithText(context.getString(R.string.video_select_matching)).performClick()
            ready("video-batch-add")
            compose.onNodeWithTag("video-batch-add").performClick()
            val confirm = compose.onNodeWithText(context.getString(R.string.action_confirm))
            confirm.assertIsNotEnabled()
            val label = context.getString(R.string.video_batch_anki, testSettings.backendKind.name, "Sample deck", "Basic")
            compose.onNodeWithText(context.getString(R.string.video_batch_retarget, label)).performClick()
            confirm.assertIsEnabled()
            runBlocking { settings.update { it.copy(tags = "changed") } }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.study_card_destination_changed)).fetchSemanticsNodes().isNotEmpty()
            }
            confirm.assertIsNotEnabled()
            compose.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
            assertEquals(listOf(mark), queue.state.value?.items)
        } finally {
            runBlocking {
                settings.update { original }
                queue.remove(mark)
            }
        }
    }

    @Test fun theDailyBatchCountNamesTheSourceOfTheCards() {
        val resources = compose.activity.resources
        for (count in listOf(1, 2)) {
            val summary = resources.getQuantityString(R.plurals.video_batch_today, count, count)
            assertTrue(summary.contains(resources.getString(R.string.video_saved_study)))
        }
    }

    @Test fun recentSubtitleReadingsFollowThePlayerSwitch() {
        val readings = mutableStateOf(true)
        compose.setContent {
            MaterialTheme { RecentJapanese(VideoCue(0, 1000, "駅（えき）"), readings.value) }
        }
        compose.onNodeWithTag("preview-ruby-0", useUnmergedTree = true).assertExists()
        compose.runOnIdle { readings.value = false }
        compose.onNodeWithTag("preview-ruby-0", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("preview-text", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun recentPanelKeepsItsBoundsWithRealSoftwareKeyboard() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        compose.waitUntil(10_000) { compose.activity.hasWindowFocus() }
        val cue = VideoCue(0, 2000, "駅", "Station")
        val page = requireNotNull(VideoRecent.snapshot(listOf(cue), listOf(cue), 750, 0))
        val container = (compose.activity.application as HoshiApplication).appContainer
        val study = VideoStudy(VideoMovie("sample", "Sample", File("movie")), {})
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme { VideoRecentPanel(page, false, {}, {}, study) }
            }
        }
        val panel = compose.onNodeWithTag("video-recent")
        compose.waitUntil(10_000) { !compose.activity.hasWindowFocus() }
        val before = panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        withStudyKeyboard(compose) {
            assertEquals(before, panel.fetchSemanticsNode().boundsInRoot)
        }
        assertEquals(before, panel.fetchSemanticsNode().boundsInRoot)
    }

    @Test fun arrowsAndEnterSelectTheCorrectRecentLine() {
        val cues = List(90) { VideoCue(it * 1000L, it * 1000L + 950, "駅", "Explanation $it") }
        val page = requireNotNull(VideoRecent.snapshot(cues, emptyList(), 75_400L, 200))
        val container = (compose.activity.application as HoshiApplication).appContainer
        val study = VideoStudy(VideoMovie("sample", "Sample", File("movie")), {})
        var played: VideoCue? = null
        var closed = false
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme { VideoRecentPanel(page, false, { closed = true }, { played = it }, study) }
            }
        }
        val dialog = compose.onNodeWithTag("video-recent")
        dialog.assertIsDisplayed().performKeyInput { pressKey(Key.DirectionUp); pressKey(Key.DirectionUp); pressKey(Key.DirectionDown) }
        compose.onNodeWithText(compose.activity.getString(R.string.video_back_to_pause, videoTime(page.position))).assertExists()
        dialog.performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertSame(cues[74], played) }
        dialog.performKeyInput { pressKey(Key.X) }
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test fun aLessonOpensAboveRecentAndBackLeavesTheSameLineOpen() {
        // Opening two dialogs during ActivityScenario's launch transition can leave the
        // emulator drawing the empty host instead of the first dialog.
        compose.waitUntil(10_000) { compose.activity.hasWindowFocus() }
        val cue = VideoCue(0, 950, "駅", "Sample subtitle")
        val page = requireNotNull(VideoRecent.snapshot(listOf(cue), listOf(cue), 400, 0))
        val container = (compose.activity.application as HoshiApplication).appContainer
        val study = VideoStudy(VideoMovie("sample", "Sample", File("movie")), {})
        val lesson = VideoLesson(1, "Example link", "**Sample article**")
        val digest = videoGrammarLine(cue.translation!!)
        val grammar = mutableStateOf(VideoGrammar(mapOf(digest to listOf(VideoLessonLink(lesson, "Sample note"))), "episode"))
        var closed = false
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme { VideoRecentPanel(page, false, { closed = true }, { closed = true }, study, grammar.value) }
            }
        }
        compose.waitUntil(10_000) {
            !compose.activity.hasWindowFocus() && compose.onAllNodesWithText("Example link").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithText("Example link").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Sample article").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("video-lesson").assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.video_grammar_here)).assertExists()
        compose.onNodeWithText("Sample article").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            grammar.value = VideoGrammar(mapOf(digest to listOf(VideoLessonLink(lesson, "Revised note"))), "episode")
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Revised note").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("video-lesson").assertIsDisplayed()
        compose.onNodeWithText("Sample article").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("video-lesson").assertDoesNotExist()
        compose.onNodeWithTag("video-recent").assertIsDisplayed()
        compose.onNode(hasText("Sample subtitle") and !hasTestTag("video-recent-translation"),
            useUnmergedTree = true).assertExists()
        compose.runOnIdle { assertFalse(closed) }
    }

    @Test fun mangaLessonOpensAboveCachedTranslationAndClearsForAccountOrLiveReply() {
        compose.waitUntil(10_000) { compose.activity.hasWindowFocus() }
        val entry = AiChatEntry("駅", "", "offline", "Example response", 0.0)
        val lesson = VideoLesson(1, "Example link", "Sample article")
        val links = mapOf(videoGrammarLine(entry.response) to listOf(VideoLessonLink(lesson, "Bubble note")))
        val grammar = mutableStateOf(VideoGrammar(links, "accountA/book"))
        val cached = mutableStateOf(true)
        var closed = false
        compose.setContent {
            MaterialTheme {
                AiChatPopupView(
                    state = AiChatUiState.Loaded(entry, pretranslated = cached.value),
                    onDismiss = { closed = true },
                    onRetry = {},
                    lessons = { VideoGrammarLinks(grammar.value, it.bubbleText, it.response) },
                )
            }
        }
        fun open() {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Example link").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Example link").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Sample article").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("video-lesson").assertIsDisplayed()
        }
        open()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithText("Example response").assertExists()
        compose.runOnIdle { assertFalse(closed) }
        open()
        compose.runOnIdle { grammar.value = VideoGrammar(links, "accountB/book") }
        compose.onNodeWithTag("video-lesson").assertDoesNotExist()
        compose.runOnIdle { cached.value = false }
        compose.onNodeWithText("Example link").assertDoesNotExist()
        compose.onNodeWithText("Example response").assertExists()
    }

    @Test fun japaneseRecognitionCanReadOnlyTheSelectedPartOfTheFrame() = runBlocking<Unit> {
        val image = Bitmap.createBitmap(1200, 520, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 116f
            color = Color.BLACK
            textLocale = Locale.JAPAN
            typeface = Typeface.DEFAULT
        }
        Canvas(image).apply {
            drawColor(Color.WHITE)
            drawText("東京駅", 80f, 160f, paint)
            drawText("北海道", 80f, 435f, paint)
        }
        val result = withTimeout(30000) { recognizeFrame(image, Rect(0f, 0f, 1f, .5f)) }.orEmpty().replace(" ", "")
        assertTrue(result, result.contains("東京"))
        assertFalse(result, result.contains("北海道"))
        image.recycle()
    }
}

@androidx.annotation.RequiresApi(30)
internal fun withStudyKeyboard(
    compose: androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, ComponentActivity>, verify: () -> Unit,
) {
    // Inject a focus target into this dialog to exercise real IME insets without
    // requiring keyboard input in the reader itself.
    val field = compose.runOnIdle {
        val root = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .first { it.hasWindowFocus() && it !== compose.activity.window.decorView } as android.view.ViewGroup
        android.widget.EditText(root.context).apply {
            root.addView(this, android.view.ViewGroup.LayoutParams(8, 8))
            requestFocus()
            windowInsetsController?.show(android.view.WindowInsets.Type.ime())
        }
    }
    fun keyboardVisible() = field.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
    try {
        compose.waitUntil(12_000) { keyboardVisible() }
        compose.waitForIdle()
        verify()
        compose.runOnIdle { field.windowInsetsController?.hide(android.view.WindowInsets.Type.ime()) }
        compose.waitUntil(10_000) { !keyboardVisible() }
        compose.waitForIdle()
    } finally {
        compose.runOnIdle { (field.parent as? android.view.ViewGroup)?.removeView(field) }
    }
}
