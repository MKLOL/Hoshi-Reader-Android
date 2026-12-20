package moe.antimony.hoshi.features.video

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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

    private fun showCaption() {
        val container = (compose.activity.application as HoshiApplication).appContainer
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme {
                    VideoCaption(
                        cue.value,
                        showTranslation = true,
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
        compose.onNodeWithText("A book.").performClick()
        compose.runOnIdle {
            assertEquals(listOf(true), transitions)
            cue.value = VideoCue(1000, 2000, "次", "Next.")
        }
        compose.onNodeWithText("Grammar: Noun.", substring = true).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.action_close)).performClick()
        compose.onNodeWithText("Next.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(true, false), transitions) }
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
