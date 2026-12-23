package moe.antimony.hoshi.features.video

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A saved place must be one the viewer reached or chose, whatever the player's clock says. */
class VideoCheckpointsTest {
    @get:Rule val temp = TemporaryFolder()
    private var now = 1_798_000_000_000L

    private fun opened(at: Long, length: Long = LENGTH, known: Boolean = true) =
        VideoCheckpoints(VideoResume(VideoMovie("a", "Lesson", File("a.mkv"), positionMs = at, durationMs = length), null, known))
            .apply { active = true }

    private fun VideoCheckpoints.play(range: LongProgression) = range.forEach { now += 250; observe(it, now) }

    /** The position this would store, or null if the stored one stays. */
    private fun VideoCheckpoints.save(force: Boolean = true, ended: Boolean = false, failed: Boolean = false): Long? =
        capture(place, LENGTH, 0, failed, ended, force, now)?.takeIf { it.changedAtMs != null }?.positionMs

    @Test fun playbackThatRestartsAtZeroKeepsThePlaceUntilItIsPassed() {
        val player = opened(at = 43_296)
        player.play(0L..11_000L step 250)
        assertEquals(43_296L, player.place)
        assertNull(player.save())
        player.play(42_500L..44_000L step 250)
        assertEquals(44_000L, player.save())
    }

    @Test fun aSeekThatNeverArrivesReturnsToTheLastPlaceSeen() {
        val player = opened(at = 0)
        player.play(250L..30_000L step 250)
        assertEquals(30_000L, player.save())
        player.seek(100_000, now)
        assertNull("A regular save waits for the picture", player.save(force = false))
        assertEquals("Leaving now keeps the choice", 100_000L, player.save())
        player.play(30_250L..46_000L step 250)
        assertEquals("The player went on where it was", 46_000L, player.save())
    }

    @Test fun aSeekThatRestartsTheFileDoesNotSaveTheBeginning() {
        val player = opened(at = 0)
        player.play(250L..9_974L step 124)
        player.seek(19_974, now)
        assertEquals(19_974L, player.save())
        player.play(0L..20_000L step 250)
        // 9950 is the last place seen before the seek, and playback has passed it again.
        assertEquals(20_000L, player.save())
    }

    @Test fun seeksThatArriveAreSavedInBothDirections() {
        val player = opened(at = 60_000)
        player.seek(20_000, now)
        player.play(60_000L..60_500L step 250) // The clock still describes the old picture.
        assertEquals(20_000L, player.place)
        player.play(20_100L..21_000L step 100)
        assertEquals(21_000L, player.save(force = false))
        player.seek(90_000, now)
        player.play(89_600L..91_000L step 200)
        assertEquals(91_000L, player.save(force = false))
        player.seek(0, now)
        player.play(100L..300L step 100)
        assertEquals(300L, player.save(force = false))
    }

    @Test fun repeatingTheRequestedTimeIsNotArriving() {
        val player = opened(at = 0)
        player.play(250L..30_000L step 250)
        player.seek(100_000, now)
        repeat(200) { now += 250; player.observe(100_000, now) } // Paused: libVLC echoes the request.
        player.play(30_250L..31_000L step 250)
        assertEquals(31_000L, player.save())
    }

    @Test fun aDamagedFileThatStopsEarlyIsNotFinished() {
        val player = opened(at = 0)
        player.play(250L..81_000L step 250)
        assertEquals(81_000L, player.save(ended = true))
        assertNull(player.save(ended = true))
    }

    @Test fun seekingPastTheEndOfADamagedFileReturnsToThePlace() {
        val player = opened(at = 0)
        player.play(250L..30_000L step 250)
        player.seek(58_000, now)
        assertEquals(58_000L, player.save())
        assertEquals(30_000L, player.save(ended = true))
    }

    @Test fun afterBreakingOffOnlyAPictureProvesThatThereIsMore() {
        val player = opened(at = 0)
        player.play(250L..36_000L step 250)
        player.save(ended = true)
        player.seek(46_000, now)
        assertNull("Leaving before anything is shown", player.save())
        player.seek(20_000, now)
        assertEquals("Going back always counts", 20_000L, player.save())
        player.seek(46_000, now)
        player.play(46_100L..47_000L step 100)
        assertEquals("It was only a gap", 47_000L, player.save())
    }

    @Test fun theEndCountsWithinTwoSeconds() {
        val player = opened(at = 170_000)
        player.play(170_000L..178_500L step 250)
        assertEquals(LENGTH, player.save(ended = true))
        val chosen = opened(at = 0)
        chosen.seek(LENGTH, now)
        assertEquals("Moving to the end finishes the video", LENGTH, chosen.save(ended = true))
        val unknown = opened(at = 0)
        unknown.play(250L..5_000L step 250)
        assertEquals(5_000L, unknown.capture(5_000, 0, 0, false, true, true, now)?.positionMs)
    }

    @Test fun aWholeFileWithALongerStatedLengthIsFinishedAtItsLastPicture() {
        val player = opened(at = 0)
        player.contentEnd = 160_000
        player.play(250L..159_000L step 250)
        assertEquals(LENGTH, player.save(ended = true))
        val broken = opened(at = 0)
        broken.contentEnd = 160_000
        broken.play(250L..81_000L step 250)
        assertEquals("Damaged in the middle", 81_000L, broken.save(ended = true))
    }

    @Test fun aJumpThatNeverHappenedIsNotStoredOnLeaving() {
        val player = opened(at = 0)
        player.play(250L..11_000L step 250)
        player.seek(50_000, now)
        assertEquals("Paused, the target counts", 50_000L, player.save())
        player.play(11_250L..14_500L step 250)
        assertEquals("The file played on where it was", 11_000L, player.save())
        player.play(14_750L..15_000L step 250)
        assertEquals(15_000L, player.save())
    }

    @Test fun aFailureAfterASeekGivesTheOldPlaceBack() {
        val player = opened(at = 0)
        player.play(250L..30_000L step 250)
        player.save()
        player.seek(100_000, now)
        assertEquals(100_000L, player.save())
        assertEquals(30_000L, player.save(failed = true))
    }

    @Test fun finishedVideoStartsOverAndCountsAgain() {
        val player = opened(at = LENGTH)
        assertEquals(0L, player.place)
        assertNull(player.save())
        player.play(250L..3_000L step 250)
        assertEquals(3_000L, player.save())
    }

    @Test fun aPlaceThatCouldNotBeReadIsNotReplacedByPlayingFromTheStart() = runBlocking {
        val player = opened(at = 0, length = 0, known = false)
        player.play(250L..8_000L step 250)
        assertNull(player.save())
        player.seek(50_000, now)
        player.play(50_100L..51_000L step 100)
        assertEquals("A choice counts", 51_000L, player.save())

        val library = VideoRepository(temp.newFolder("library"))
        val id = "a".repeat(64)
        File(temp.root, "library/$id/movie.json").apply { parentFile?.mkdirs(); mkdir() } // Cannot be read.
        val sync = VideoProgressSync(library) { moe.antimony.hoshi.features.sync.http.ContentAddressedKv("account-a") }
        assertFalse(sync.resume(VideoMovie(id, "Lesson", File("a.mkv"), positionMs = 9_000), this).known)
        assertTrue(sync.resume(VideoMovie("b".repeat(64), "Lesson", File("a.mkv")), this).known)
    }

    @Test fun aClockWithoutPicturesOrSoundIsNotPlayback() {
        val supply = VideoSupply()
        assertEquals(0L, supply.gap(count = 0, position = 43_000))
        assertEquals(50L, supply.gap(0, 43_050))
        assertEquals(0L, supply.gap(1, 43_100))
        assertEquals("A still picture or missing data", 6_000L, supply.gap(1, 49_100))
        assertEquals("Moving back", 0L, supply.gap(1, 20_000))
        supply.reset()
        assertEquals("Moving on", 0L, supply.gap(1, 90_000))
    }

    private companion object { const val LENGTH = 180_000L }
}
