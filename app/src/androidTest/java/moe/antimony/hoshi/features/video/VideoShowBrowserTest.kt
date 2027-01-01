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
    private val candidates = mutableListOf<VideoMovie>()
    private val marks = mutableListOf<Pair<String, Boolean>>()
    private var requests = 0
    private var actions: VideoLibraryActions? = null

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
                onCancelUpload = { cancellations.add(it); state = state.copy(uploads = state.uploads - it) },
                onAdd = {}, onSeparate = {}, onRemove = remove, onUpload = { candidates.add(it) },
                onSetWatched = { movie, watched ->
                    marks.add(movie.id to watched)
                    state = state.copy(movies = state.movies.map {
                        if (it.id == movie.id) it.copy(positionMs = if (watched) it.durationMs else 0L) else it
                    })
                },
                actions = actions,
            )
        }
    }

    @Test
    fun uploadProgressDoesNotBlockPlayOrNavigationAndOnlyCancelsTheSelectedJob() {
        val other = copyOf(episodes[1])
        state = state.copy(movies = listOf(current, other), uploads = mapOf(
            current.id to VideoUpload(current.title, progress = 0.25f),
            other.id to VideoUpload(other.title),
        ))
        show()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.video_upload_progress, 25)).assertIsDisplayed()
        action(R.string.video_continue_named, episodes[0]).performClick()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        action(R.string.video_cancel_upload, episodes[0]).performClick()
        compose.onNodeWithText(text(R.string.video_upload_queued)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(current.id), cancellations)
            assertEquals(listOf(current.id), plays)
            state = state.copy(uploads = mapOf(other.id to VideoUpload(other.title, error = R.string.video_sync_failed)))
        }
        action(R.string.video_retry_upload, episodes[1]).performClick()
        compose.runOnIdle { assertEquals(listOf(other), candidates) }
    }

    @Test
    fun cloudOffersOnlyMissingPlayableUploadsAfterASuccessfulListing() {
        val missing = copyOf(episodes[1])
        state = state.copy(cloud = emptyList(), movies = listOf(current, missing, copyOf(episodes[2]).copy(playable = false)),
            listing = true)
        show()
        compose.onNodeWithContentDescription(text(R.string.video_sync)).performClick()
        val section = compose.onNodeWithText(text(R.string.video_upload_from_device))
        val empty = compose.onNodeWithText(text(R.string.video_cloud_empty))
        section.assertDoesNotExist()
        empty.assertDoesNotExist()
        compose.runOnIdle { state = state.copy(listing = false, listError = R.string.video_sync_failed) }
        section.assertDoesNotExist()
        empty.assertDoesNotExist()
        compose.runOnIdle { state = state.copy(listError = null) }
        empty.assertIsDisplayed()
        section.assertIsDisplayed()
        action(R.string.video_upload_named, episodes[2]).assertDoesNotExist()
        action(R.string.video_upload_named, episodes[1]).performClick()
        compose.runOnIdle {
            assertEquals(listOf(missing), candidates)
            state = state.copy(cloud = listOf(episodes[0]))
        }
        action(R.string.video_upload_named, episodes[0]).assertDoesNotExist()
        compose.onNodeWithText("Frieren").performClick()
        section.assertDoesNotExist()
        action(R.string.video_more_options_named, episodes[0]).performClick()
        compose.onNodeWithText(text(R.string.video_upload_again)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(missing, current), candidates)
            assertTrue(plays.isEmpty())
            state = state.copy(listing = true)
        }
        action(R.string.video_more_options_named, episodes[0]).assertDoesNotExist()
    }

    @Test
    fun localRootSortsByLastWatchAndFindsEpisodesByMetadata() {
        val older = current.copy(title = "First", series = null, watchedAtMs = 1)
        val newer = copyOf(episodes[1]).copy(title = "Second", series = null, watchedAtMs = 2)
        val numbered = copyOf(episodes[2]).copy(title = "Third", series = VideoSeries("Lesson", 2, 4))
        state = state.copy(movies = listOf(older, newer, numbered))
        show()
        val second = compose.onNodeWithText(newer.title).fetchSemanticsNode().boundsInRoot.top
        val first = compose.onNodeWithText(older.title).fetchSemanticsNode().boundsInRoot.top
        assertTrue(second < first)
        compose.onNode(hasSetTextAction()).performTextReplacement("S2 E4")
        compose.onNodeWithText(numbered.title).assertIsDisplayed()
        compose.onNodeWithText(older.title).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextReplacement("S02E04")
        compose.onNodeWithText(numbered.title).assertIsDisplayed()
    }

    @Test
    fun pendingFirstEpisodeHasLocalProgressCancelAndRetryWithoutOpeningTheCatalogue() {
        val episode = episodes[1]
        state = state.copy(movies = emptyList(), downloads = mapOf(episode.id to VideoDownload(progress = 0.42f)))
        show()
        compose.onNodeWithText(text(R.string.video_transfers)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.bookshelf_cloud_downloading_format, 42)).assertIsDisplayed()
        action(R.string.video_cancel_named, episode).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, requests)
            state = state.copy(downloads = mapOf(episode.id to VideoDownload(error = R.string.video_sync_failed)))
        }
        action(R.string.video_retry_named, episode).performClick()
        action(R.string.video_cancel_named, episode).performClick()
        compose.onNodeWithText(text(R.string.video_transfers)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(episode.id), downloads)
            assertEquals(listOf(episode.id), cancellations)
            assertTrue(plays.isEmpty())
        }
    }

    @Test
    fun emptyLibraryOffersDriveAndOnlyLinkedRowsOfferReconnect() {
        val reconnected = mutableListOf<String>()
        var drive = 0
        actions = VideoLibraryActions(
            statistics = {}, history = {}, syncPositions = {}, drive = { drive++ }, folder = {},
            reconnect = { reconnected.add(it) }, artwork = VideoShowArtwork(compose.activity),
            choose = {}, publish = {}, remove = {},
        )
        state = state.copy(movies = emptyList())
        show()
        compose.onNodeWithText(text(R.string.video_link_drive)).performScrollTo().performClick()
        val linked = current.copy(series = null, externalUri = "content://drive/movie")
        compose.runOnIdle {
            assertEquals(1, drive)
            state = state.copy(movies = listOf(linked))
        }
        compose.onNodeWithContentDescription(text(R.string.video_actions)).performClick()
        compose.onNodeWithText(text(R.string.video_reconnect)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(linked.id), reconnected)
            assertTrue(plays.isEmpty())
            state = state.copy(movies = listOf(linked.copy(externalUri = null)))
        }
        compose.onNodeWithContentDescription(text(R.string.video_actions)).performClick()
        compose.onNodeWithText(text(R.string.video_reconnect)).assertDoesNotExist()
    }

    @Test
    fun localShowContinuesMostRecentlyWatchedEpisodeWithoutEnteringTheFolderOrDownloading() {
        val newer = copyOf(episodes[1]).copy(positionMs = 4_000, durationMs = 100_000, watchedAtMs = 400)
        state = state.copy(movies = listOf(current.copy(watchedAtMs = 300), newer))
        show()
        action(R.string.video_continue_named, episodes[1]).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(newer.id), plays)
            assertTrue(downloads.isEmpty())
            assertEquals(0, requests)
            state = state.copy(movies = listOf(current, newer.copy(positionMs = 100_000)))
        }
        action(R.string.video_continue_named, episodes[1]).assertDoesNotExist()
        action(R.string.video_continue_named, episodes[0]).assertIsDisplayed()
        compose.onNodeWithText("Frieren").performClick()
        compose.onNodeWithText(newer.title).assertIsDisplayed()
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
    fun episodeSwipesOnlyRevealActionsAndTheMenuCanUndoAMark() {
        val removed = mutableListOf<VideoMovie>()
        show { removed.add(it) }
        compose.onNodeWithText("Frieren").performClick()
        val episode = compose.onNodeWithText(current.title)
        val badge = compose.onNodeWithContentDescription(text(R.string.video_episode_watched))
        val remove = compose.onNodeWithContentDescription(text(R.string.video_remove))
        episode.performTouchInput { swipeRight() }
        remove.assertDoesNotExist()
        compose.runOnIdle { assertTrue(marks.isEmpty() && plays.isEmpty()) }
        compose.onNodeWithContentDescription(text(R.string.video_episode_mark_watched)).performClick()
        badge.assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.video_actions)).performClick()
        compose.onNodeWithText(text(R.string.video_episode_mark_unwatched)).performClick()
        badge.assertDoesNotExist()
        episode.performTouchInput { swipeLeft() }
        compose.onNodeWithContentDescription(text(R.string.video_episode_mark_watched)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(current.id to true, current.id to false), marks)
            assertTrue(removed.isEmpty() && plays.isEmpty())
        }
        remove.performClick()
        compose.runOnIdle {
            assertEquals(listOf(current.copy(positionMs = 0L)), removed)
            assertTrue(plays.isEmpty())
        }
    }

    @Test
    fun standaloneRowsOfferTheSameActionsAndDoNotPlayOnClosingASwipe() {
        val film = current.copy(series = null, standalone = true, positionMs = current.durationMs)
        state = state.copy(movies = listOf(film))
        show()
        val row = compose.onNodeWithText(film.title)
        row.performTouchInput { swipeLeft() }
        val mark = compose.onNodeWithContentDescription(text(R.string.video_episode_mark_unwatched))
        mark.assertIsDisplayed()
        row.performClick()
        mark.assertDoesNotExist()
        compose.runOnIdle { assertTrue(plays.isEmpty() && marks.isEmpty()) }
        row.performTouchInput { swipeLeft() }
        mark.performClick()
        compose.runOnIdle { assertEquals(listOf(film.id to false), marks) }
        row.performClick()
        compose.runOnIdle { assertEquals(listOf(film.id), plays) }
    }

    @Test
    fun damagedVideoCanBeRemoved() {
        val damaged = VideoMovie("d".repeat(64), "", File("movie.json"), playable = false)
        val removed = mutableListOf<VideoMovie>()
        state = state.copy(movies = listOf(damaged))
        show { removed.add(it) }
        compose.onNodeWithText(text(R.string.video_damaged)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.video_actions)).performClick()
        compose.onNodeWithText(text(R.string.video_episode_mark_watched)).assertDoesNotExist()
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
