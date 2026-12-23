package moe.antimony.hoshi.features.video

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.antimony.hoshi.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class VideoShowBrowserTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val episodes = (13..15).map { number ->
        val id = number.toString(16).padStart(64, '0')
        CloudVideo(id, "Frieren-e$number", 1_000_000, "mp4", id, id, id,
            show = "Frieren", season = 1, episode = number)
    }
    private val current = copyOf(episodes.first()).copy(positionMs = 30_000, durationMs = 100_000)
    private var state by mutableStateOf(VideoLibraryState(ready = true, movies = listOf(current)))
    private val downloads = mutableListOf<String>()
    private val cancellations = mutableListOf<String>()
    private val plays = mutableListOf<String>()
    private val uploads = mutableListOf<VideoSeries?>()
    private var requests = 0

    private fun copyOf(item: CloudVideo) = VideoMovie(item.id, item.title, File("test.mp4"),
        series = item.series, playable = true)

    private fun text(id: Int) = compose.activity.getString(id)
    private fun action(id: Int, item: CloudVideo) =
        compose.onNodeWithContentDescription(compose.activity.getString(id, item.title))

    private fun show(remove: (VideoMovie) -> Unit = {}) = compose.setContent { Browser(remove) }

    @Composable
    private fun Browser(remove: (VideoMovie) -> Unit = {}) {
        MaterialTheme {
            VideoShowBrowser(
                state = state, modifier = Modifier,
                onPlay = { plays.add(it) },
                onBrowse = { requests++; if (state.cloud == null) state = state.copy(cloud = episodes) },
                onDownload = {
                    downloads.add(it.id)
                    state = state.copy(downloads = mapOf(it.id to VideoDownload(progress = 0.42f)))
                },
                onCancel = { cancellations.add(it); state = state.copy(downloads = emptyMap()) },
                onAdd = {}, onSeparate = {}, onRemove = remove, onUpload = {},
            )
        }
    }

    @Test
    fun nextEpisodeButtonShowsMeasuredProgressAndTurnsIntoPlayOnlyAfterInstall() {
        val item = episodes[1]
        show()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        compose.onNodeWithText(text(R.string.video_up_next), substring = true).assertIsDisplayed()
        action(R.string.video_download_named, item).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNode(SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0.42f, 0f..1f)
        ), useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, requests)
            assertEquals(listOf(item.id), downloads)
            state = state.copy(downloads = mapOf(item.id to VideoDownload(progress = 1f)))
        }
        action(R.string.video_play_named, item).assertDoesNotExist()
        compose.runOnIdle {
            state = state.copy(movies = state.movies + copyOf(item), downloads = emptyMap())
        }
        action(R.string.video_play_named, item).assertIsDisplayed()
        compose.runOnIdle { assertTrue(plays.isEmpty()) }
        action(R.string.video_play_named, item).performClick()
        compose.runOnIdle { assertEquals(listOf(item.id), plays) }
    }

    @Test
    fun failedRefreshKeepsTheFolderAndTransferWithoutStaleUpNext() {
        show()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        val upNext = compose.onNodeWithText(text(R.string.video_up_next), substring = true)
        upNext.assertIsDisplayed()
        compose.runOnIdle { state = state.copy(listing = true) }
        upNext.assertDoesNotExist()
        compose.runOnIdle { state = state.copy(listing = false, listError = R.string.video_sync_failed) }
        compose.onNodeWithText("Frieren").assertIsDisplayed()
        action(R.string.video_download_named, episodes[1]).assertDoesNotExist()
        upNext.assertDoesNotExist()
        compose.runOnIdle { state = state.copy(listError = null) }
        upNext.assertIsDisplayed()
        action(R.string.video_download_named, episodes[1]).performClick()
        compose.runOnIdle { state = state.copy(listError = R.string.video_sync_failed) }
        action(R.string.video_cancel_named, episodes[1]).assertIsDisplayed()
        upNext.assertDoesNotExist()
    }

    @Test
    fun bothFoldersOpenAndCancellationAndRetryStayInsideTheShow() {
        val item = episodes.last()
        show()
        compose.onNodeWithText(current.title).assertDoesNotExist()
        compose.onNodeWithText("Frieren").performClick()
        compose.onNodeWithText(current.title).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        action(R.string.video_play_named, episodes.first()).assertIsDisplayed()
        action(R.string.video_download_named, item).performClick()
        action(R.string.video_cancel_named, item).performClick()
        compose.runOnIdle {
            assertEquals(listOf(item.id), cancellations)
            state = state.copy(downloads = mapOf(item.id to VideoDownload(error = R.string.video_sync_failed)))
        }
        action(R.string.video_retry_named, item).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.action_back)).performClick()
        action(R.string.video_cancel_named, item).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(item.id, item.id), downloads)
            state = state.copy(cloud = null, downloads = emptyMap(), listError = R.string.video_no_account)
        }
        compose.onNodeWithText(text(R.string.video_no_account)).assertIsDisplayed()
        compose.onNodeWithText("Frieren").assertDoesNotExist()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun playingFromTheShowRowOffersTheNextEpisodeOnReturn() {
        val item = episodes[1]
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Browser() }
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        action(R.string.video_download_named, item).performClick()
        compose.runOnIdle { state = state.copy(movies = state.movies + copyOf(item), downloads = emptyMap()) }
        action(R.string.video_play_named, item).performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(listOf(item.id), plays)
            state = state.copy(movies = listOf(current, copyOf(item).copy(positionMs = 100_000, durationMs = 100_000)))
        }
        action(R.string.video_download_named, episodes[2]).assertIsDisplayed()
        action(R.string.video_play_named, item).assertDoesNotExist()
    }

    @Test
    fun abandonedFailureLeavesTheShowRowToTheNextEpisode() {
        state = state.copy(cloud = episodes, downloads = mapOf(episodes[0].id to VideoDownload(error = R.string.video_sync_failed)))
        show()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        action(R.string.video_download_named, episodes[1]).assertIsDisplayed()
        action(R.string.video_play_named, episodes[0]).assertDoesNotExist()
    }

    @Test
    fun damagedVideoCanBeRemoved() {
        val damaged = VideoMovie("d".repeat(64), "", File("movie.json"), playable = false)
        val removed = mutableListOf<VideoMovie>()
        state = state.copy(movies = listOf(damaged))
        show { removed.add(it) }
        compose.onNodeWithText(text(R.string.video_damaged)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.video_actions)).performClick()
        compose.onNodeWithText(text(R.string.video_remove)).performClick()
        compose.runOnIdle { assertEquals(listOf(damaged), removed) }
    }

    @Test
    fun rowsWithoutWatchHistoryExplainTheMissingSuggestion() {
        state = state.copy(cloud = episodes.map { it.copy(historyKnown = false) }, historyFailed = true)
        show()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        compose.onNodeWithText(text(R.string.video_history_failed)).assertIsDisplayed()
        compose.onNodeWithText("Frieren").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.video_up_next), substring = true).assertDoesNotExist()
    }

    /** The other episodes were watched and removed. Book Sync still knows the show. */
    @Test
    fun uploadOfTheOnlyEpisodeOnThisDeviceStartsAtItsShowAndAFilmStaysOpen() {
        var undecided = 0
        var movie by mutableStateOf(VideoMovie("e".repeat(64), "Frieren 17", File("clip.mp4")))
        state = state.copy(cloud = episodes, movies = listOf(movie))
        compose.setContent {
            MaterialTheme { key(movie) { VideoUploadDialog(movie, state, {}, {}, { undecided++ }) { uploads.add(it) } } }
        }
        compose.onNodeWithText(text(R.string.video_upload)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(VideoSeries("Frieren", null, 17)), uploads)
            movie = VideoMovie("d".repeat(64), "Paper Moon 3", File("clip.mp4"))
        }
        compose.onNodeWithText(text(R.string.video_standalone)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.video_upload)).performClick()
        compose.runOnIdle { assertEquals(1 to 1, uploads.size to undecided) }
    }

    private fun editUpload() {
        val clip = VideoMovie("f".repeat(64), "New clip", File("clip.mp4"))
        state = state.copy(cloud = episodes)
        compose.setContent {
            MaterialTheme { VideoUploadDialog(clip, state, {}, {}) { uploads.add(it) } }
        }
        compose.onNodeWithText(text(R.string.video_standalone)).performClick()
    }

    @Test
    fun addingToAnExistingShowSuggestsTheFollowingEpisodeAndRequiresConfirmation() {
        editUpload()
        compose.onNodeWithText("Frieren").performClick()
        compose.runOnIdle { assertTrue(uploads.isEmpty()) }
        compose.onNodeWithText(text(R.string.video_upload)).performClick()
        compose.runOnIdle { assertEquals(listOf(VideoSeries("Frieren", 1, 16)), uploads) }
    }

    @Test
    fun newShowRequiresADistinctNameAndAcceptsSeasonAndEpisode() {
        editUpload()
        compose.onNodeWithText(text(R.string.video_new_show)).performClick()
        val upload = compose.onNodeWithText(text(R.string.video_upload))
        val fields = compose.onAllNodes(hasSetTextAction())
        upload.assertIsNotEnabled()
        fields[0].performTextReplacement(" frieren ")
        upload.assertIsNotEnabled()
        fields[0].performTextReplacement("New show name")
        fields[1].performTextReplacement("2")
        fields[2].performTextReplacement("4")
        upload.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(VideoSeries("New show name", 2, 4)), uploads) }
    }
}
