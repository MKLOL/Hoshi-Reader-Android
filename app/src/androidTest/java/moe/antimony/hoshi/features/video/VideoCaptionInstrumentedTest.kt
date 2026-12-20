package moe.antimony.hoshi.features.video

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoCaptionInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val cue = mutableStateOf(VideoCue(0, 1000, "本", "A book.\n**Grammar:** Noun."))
    private val transitions = mutableListOf<Boolean>()

    private fun showCaption(sign: VideoCue? = null) {
        val container = (compose.activity.application as HoshiApplication).appContainer
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme {
                    val lines = listOfNotNull(sign, cue.value)
                    VideoCaption(
                        requireNotNull(captionFor(lines, lines.indices.toList())),
                        onLookupChanged = { transitions += it },
                        showFurigana = false,
                    )
                }
            }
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
    fun switchingWordsBeforeDismissalKeepsTheOriginalPause() {
        showCaption()
        repeat(2) {
            compose.onNodeWithTag("sentence-text", useUnmergedTree = true).performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(listOf(true), transitions) }
        }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
    }
}
