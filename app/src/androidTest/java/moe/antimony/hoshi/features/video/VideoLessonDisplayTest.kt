package moe.antimony.hoshi.features.video

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoLessonDisplayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun bothThemesShowNativeReadingsAndScrollableTablesInANarrowLesson() {
        val dark = mutableStateOf(false)
        val lesson = videoLessonBlocks("### 2\n\n駅（えき）です。\nA station.\n\n" +
            "| Word | Reading | Romaji | Meaning |\n| --- | --- | --- | --- |\n| 駅 | えき | eki | Station |")
        compose.setContent {
            MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) {
                Surface {
                    Column(Modifier.width(180.dp).verticalScroll(rememberScrollState())) { LessonArticle(lesson) }
                }
            }
        }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark.value = night }
            compose.onNodeWithText(compose.activity.getString(R.string.video_grammar_part, "2")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("video-lesson-example").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("sentence-ruby-0", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("A station.").performScrollTo().assertIsDisplayed()
            val table = compose.onNodeWithTag("video-lesson-table").performScrollTo().assertIsDisplayed()
            val range = table.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
            compose.runOnIdle { assertTrue(range.maxValue() > 0f) }
            compose.onNodeWithText("Station").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun selectedHistoryStaysVisibleWithLongPreviewsAndMovingAnchor() {
        val decor = compose.activity.window.decorView
        val scale = compose.activity.resources.displayMetrics.density
        org.junit.Assume.assumeTrue(decor.width / scale >= 620 && decor.height / scale >= 330)
        val cues = List(12) { i ->
            VideoCue(i * 1000L, i * 1000L + 900, "長い文章です。".repeat(10), "Translation $i. ".repeat(10))
        }
        val page = requireNotNull(VideoRecent.snapshot(cues, listOf(cues.last()), 11200, 0))
        val container = (compose.activity.application as HoshiApplication).appContainer
        val study = VideoStudy(VideoMovie("sample", "Sample", File("movie")), {})
        fun button(x: Float) = androidx.compose.ui.geometry.Rect(x, 260 * scale, x + 48 * scale, 308 * scale)
        val target = mutableStateOf(button(decor.width - 88 * scale))
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme { VideoRecentPanel(page, false, {}, {}, study, translateButton = target.value) }
            }
        }
        fun checkItem(i: Int) {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("video-recent-translation") and
                    hasAnyAncestor(hasTestTag("video-recent-item-$i")), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("video-recent-item-$i").assertIsDisplayed()
            val close = compose.onNodeWithTag("video-recent-close").fetchSemanticsNode().boundsInWindow
            assertTrue(kotlin.math.abs(close.center.x - target.value.center.x) < 2)
        }
        checkItem(11)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.video_previous)).performClick()
        checkItem(10)
        compose.runOnIdle { target.value = button(decor.width * 0.6f) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.video_next)).performClick()
        checkItem(11)
    }

    @Test fun historyShowsSavedDialogueWithoutGrammarAndCanSelectIt() {
        val cues = listOf(
            VideoCue(0, 950, "駅", "**Station.**\nGrammar: noun"),
            VideoCue(1000, 1950, "駅", null),
        )
        val page = requireNotNull(VideoRecent.snapshot(cues, listOf(cues.last()), 1400, 0))
        val container = (compose.activity.application as HoshiApplication).appContainer
        val study = VideoStudy(VideoMovie("sample", "Sample", File("movie")), {})
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme { VideoRecentPanel(page, false, {}, {}, study) }
            }
        }
        val menu = compose.activity.getString(R.string.video_recent)
        if (compose.onAllNodesWithContentDescription(menu).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription(menu).performClick()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("video-recent-translation", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("video-recent-translation", useUnmergedTree = true)
            .assertTextEquals("Station.").assertIsDisplayed()
        compose.onNode(hasText("Station.") and hasClickAction()).performClick()
        compose.onNodeWithText("Grammar: noun", substring = true).assertExists()
    }
}
