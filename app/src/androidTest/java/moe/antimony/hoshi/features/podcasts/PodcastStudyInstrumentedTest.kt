package moe.antimony.hoshi.features.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.video.GoalCard
import moe.antimony.hoshi.features.video.VideoDashboard
import moe.antimony.hoshi.features.video.VideoStudyMetrics
import moe.antimony.hoshi.features.video.MediaStudyItem
import moe.antimony.hoshi.features.video.VideoStudy
import moe.antimony.hoshi.features.video.VideoStatistics
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.Rule
import org.junit.Test

class PodcastStudyInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun goalSliderKeepsSelectionUntilSaveSucceedsOrFails() {
        val goal = mutableStateOf(30)
        val busy = mutableStateOf(false)
        compose.setContent {
            val dashboard = VideoDashboard.build(java.time.LocalDate.of(2027, 1, 3), emptyMap(), goal.value,
                emptyList(), true, 0, false)
            HoshiReaderTheme { GoalCard(dashboard, VideoStudyMetrics(), busy.value) { busy.value = true } }
        }
        fun expect(minutes: Int) {
            val label = compose.activity.getString(R.string.statistics_streak_goal_minutes_format, minutes)
            compose.onNodeWithText(label).assertExists()
        }
        val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        expect(30)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(60f) }
        expect(60)
        compose.runOnIdle { check(busy.value); goal.value = 60; busy.value = false }
        expect(60)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(90f) }
        expect(90)
        compose.runOnIdle { check(busy.value); busy.value = false }
        expect(60)
    }

    @Test fun hiddenControlsSuspendPausedTimeEvenIfStillComposed() {
        val study = PodcastStudy { VideoStudy(it, {}) }
        val covered = mutableStateOf(false)
        compose.runOnUiThread { study.open("track", MediaStudyItem("id", "Episode")) }
        compose.setContent {
            Column(Modifier.size(100.dp).verticalScroll(rememberScrollState())) {
                Box(Modifier.size(90.dp).testTag("player").podcastPlayerStudy(study, covered.value))
                Box(Modifier.size(200.dp))
                Box(Modifier.size(90.dp).testTag("last"))
            }
        }
        fun visible(expected: Boolean) = compose.waitUntil(5000) {
            compose.runOnUiThread { (study.target("track") != null) == expected }
        }
        visible(true)
        compose.onNodeWithTag("last").performScrollTo()
        visible(false)
        compose.onNodeWithTag("player").performScrollTo()
        visible(true)
        compose.runOnUiThread { covered.value = true }
        visible(false)
        compose.runOnUiThread { study.close() }
    }

    @Test fun podcastDashboardUsesListeningLabelsAndSeparateEpisodeHistory() {
        val activity = compose.activity
        val container = (activity.application as HoshiApplication).appContainer
        val study = PodcastStudy { error("Viewing statistics must not start a player") }
        val showPodcast = mutableStateOf<Boolean?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                HoshiReaderTheme {
                    when (showPodcast.value) {
                        true -> PodcastStatistics(study) { showPodcast.value = null }
                        false -> VideoStatistics { showPodcast.value = null }
                        null -> Unit
                    }
                }
            }
        }
        val episodes = activity.getString(R.string.video_stats_episodes)
        val done = activity.getString(R.string.action_done)
        // Reopen with warm SQLite connections. An immediate reply must update the first frame.
        repeat(4) { index ->
            val podcast = index % 2 == 0
            compose.runOnIdle { showPodcast.value = podcast }
            compose.waitUntil(8000) { compose.onAllNodesWithText(episodes).fetchSemanticsNodes().isNotEmpty() }
            val title = if (podcast) R.string.podcasts_stats_title else R.string.video_stats_title
            val metric = if (podcast) R.string.podcasts_stats_listening else R.string.video_stats_watch
            compose.onNodeWithText(activity.getString(title)).assertIsDisplayed()
            // Today and All time can both be visible on a tablet.
            compose.onAllNodesWithText(activity.getString(metric))[0].assertIsDisplayed()
            if (podcast) {
                compose.onNodeWithText(episodes).performClick()
                compose.onNodeWithText(activity.getString(R.string.podcasts_stats_empty)).assertIsDisplayed()
            }
            compose.onNodeWithText(done).performClick()
            compose.onNodeWithText(episodes).assertDoesNotExist()
        }
    }
}
