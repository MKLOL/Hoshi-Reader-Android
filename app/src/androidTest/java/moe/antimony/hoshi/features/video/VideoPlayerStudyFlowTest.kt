package moe.antimony.hoshi.features.video

import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real player route, real media and imported sidecars. Use only on an isolated test image. */
@RunWith(AndroidJUnit4::class)
class VideoPlayerStudyFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Pick(val file: File) : VideoPick {
        override fun describe(signal: CancellationSignal) = file.name to file.length()
        override fun open(signal: CancellationSignal) = file.inputStream()
    }

    private fun control(label: Int) = compose.onNodeWithContentDescription(compose.activity.getString(label))
    private fun label(key: Int) = compose.onNodeWithText(compose.activity.getString(key))
    private fun waitForControl(label: Int) {
        val name = compose.activity.getString(label)
        compose.waitUntil(15000) { compose.onAllNodesWithContentDescription(name).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun shortPausedStepsKeepTheCurrentTranslationInBothDirections() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableVideoGate") == "true")
        val app = compose.activity.application as HoshiApplication
        val container = app.appContainer
        val area = File(app.cacheDir, "qa")
        val file = File(area, "01-h264.mp4")
        check(file.length() > 0)
        val repo = container.videoProgress.repository
        check(repo.list().isEmpty())
        val source = File(area, "01-h264.ja.srt")
        val notes = File(area, "01-h264.translated.srt")
        fun srt(a: String, b: String, c: String) =
            "1\n00:00:02,000 --> 00:00:02,250\n$a\n\n" +
            "2\n00:00:02,250 --> 00:00:02,500\n$b\n\n" +
            "3\n00:00:02,500 --> 00:00:02,750\n$c\n"
        source.writeText(srt("春", "夏", "秋"))
        notes.writeText(srt("Spring", "Summer", "Autumn"))
        val movie = repo.add(Pick(file), Pick(source), Pick(notes))
        val show = mutableStateOf(true)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                    if (show.value) VideoPlayerScreen(movie.id, { show.value = false })
                }
            }
            waitForControl(R.string.video_pause)
            control(R.string.video_pause).performClick()
            waitForControl(R.string.video_play)
            control(R.string.video_back).performClick()
            val next = R.string.video_next
            val previous = R.string.video_previous
            for ((direction, expected) in listOf(next to "Spring", next to "Summer", next to "Autumn",
                previous to "Summer", previous to "Spring")) {
                waitForControl(direction)
                control(direction).performClick()
                // Wait for at least two paused decoder polls before checking the selected cue.
                android.os.SystemClock.sleep(700)
                control(R.string.video_play).assertIsDisplayed()
                if (expected == "Spring") {
                    control(R.string.video_options).performClick()
                    label(R.string.video_recent).assertIsEnabled().performClick()
                } else {
                    compose.onNodeWithTag("video-translate").performClick()
                }
                compose.onNodeWithTag("video-recent").assertIsDisplayed()
                compose.waitUntil(5000) {
                    compose.onAllNodesWithText(expected, substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                label(R.string.action_done).performClick()
            }
            control(R.string.video_play).assertIsDisplayed()
        } finally {
            compose.runOnIdle { show.value = false }
            compose.waitForIdle()
            repo.remove(movie.id)
            source.delete()
            notes.delete()
        }
    }

    @Test fun pausedLookupsAndExportsSurviveActivityStops() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableVideoGate") == "true")
        val app = compose.activity.application as HoshiApplication
        val container = app.appContainer
        val area = File(app.cacheDir, "qa")
        val file = File(area, "01-h264.mp4")
        assumeTrue(file.isFile)
        val repo = container.videoProgress.repository
        assumeTrue(repo.list().isEmpty())
        val source = File(area, "01-h264.ja.srt")
        val notes = File(area, "01-h264.translated.srt")
        source.writeText("1\n00:00:00,000 --> 00:00:15,950\n東京駅\n")
        notes.writeText("1\n00:00:00,000 --> 00:00:15,950\nTokyo Station\n")
        val movie = repo.add(Pick(file), Pick(source), Pick(notes))
        val show = mutableStateOf(true)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                    if (show.value) VideoPlayerScreen(movie.id, { show.value = false })
                }
            }
            waitForControl(R.string.video_pause)
            control(R.string.video_pause).performClick()
            waitForControl(R.string.video_play)
            compose.onNodeWithTag("video-translate").performClick()
            compose.onNodeWithTag("video-recent").assertIsDisplayed()
            label(R.string.action_done).performClick()
            control(R.string.video_play).assertIsDisplayed()
            control(R.string.video_options).performClick()
            label(R.string.video_translations_archive).performClick()
            try {
                compose.waitUntil(15000) { compose.onAllNodesWithText("Tokyo Station", substring = true).fetchSemanticsNodes().isNotEmpty() }
            } catch (error: ComposeTimeoutException) {
                throw AssertionError(compose.onAllNodes(isRoot()).fetchSemanticsNodes().indices.joinToString {
                    compose.onAllNodes(isRoot())[it].printToString()
                }, error)
            }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            label(R.string.video_export_json).assertIsDisplayed()
            waitForControl(R.string.video_play)
            label(R.string.video_jump_here).performClick()
            control(R.string.video_play).assertIsDisplayed()
            control(R.string.video_play).performClick()
            waitForControl(R.string.video_pause)
            control(R.string.video_options).performClick()
            label(R.string.video_report).performScrollTo().performClick()
            label(R.string.video_attach).assertExists()
            label(R.string.action_done).performClick()
            waitForControl(R.string.video_play)
        } finally {
            compose.runOnIdle { show.value = false }
            compose.waitForIdle()
            repo.remove(movie.id)
            source.delete()
            notes.delete()
        }
    }
}
