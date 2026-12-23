package moe.antimony.hoshi.features.video

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session as the software player drives it. No engine is started here. */
class VideoPlaybackSessionTest {
    private val saved = mutableListOf<VideoCheckpoint>()
    private val moved get() = saved.filter { it.changedAtMs != null }.map { it.positionMs }

    private fun session(at: Long = 0, autoplay: Boolean = true) = VideoPlayback(
        VideoMovie("a", "Lesson", File("a.mkv"), positionMs = at, durationMs = LENGTH),
        VideoPreferences(MemoryPreferences(), "a"), autoplay) { _, checkpoint -> saved += checkpoint }

    private fun VideoPlayback.play(range: LongProgression) {
        softwareState(play = true, buffer = false)
        range.forEach { softwareTime(it, LENGTH) }
    }

    @Test fun aFileThatBreaksOffKeepsThePlaceAndSaysSo() {
        val session = session()
        session.play(250L..81_000L step 250)
        session.softwareState(play = false, buffer = false, ended = true)
        assertEquals(listOf(81_000L), moved)
        assertEquals(81_000L, session.position)
        assertTrue(session.brokeOff)
        assertFalse(session.failed)
        session.stop()
        assertEquals(81_000L, moved.last())
    }

    @Test fun pausingAgainAfterTheEndStillStartsOver() {
        val session = session(at = 170_000)
        session.play(170_000L..179_000L step 250)
        session.softwareState(play = false, buffer = false, ended = true)
        session.softwareState(play = false, buffer = false) // A panel opens.
        session.save(true)
        assertEquals(listOf(LENGTH), moved)
        session.play(250L..3_000L step 250) // The new playback before any choice was recorded.
        session.softwareState(play = false, buffer = false)
        assertEquals("Playback alone never goes back", listOf(LENGTH), moved)
    }

    @Test fun aFinishedFileIsSavedAsFinished() {
        val session = session(at = 170_000)
        session.play(170_000L..179_000L step 250)
        session.softwareState(play = false, buffer = false, ended = true)
        assertEquals(listOf(LENGTH), moved)
        assertEquals(LENGTH, session.position)
        assertFalse(session.brokeOff)
    }

    @Test fun aClockPastTheEndDoesNotFinishTheVideo() {
        val session = session()
        session.play(250L..30_000L step 250)
        session.softwareTime(9_000_000, LENGTH)
        session.softwareState(play = false, buffer = false)
        assertEquals(30_000L, session.position)
        assertEquals(listOf(30_000L), moved)
    }

    @Test fun aPausedClockNearZeroDoesNotMoveTheViewer() {
        val session = session(at = 90_000, autoplay = false)
        session.softwareState(play = false, buffer = false)
        assertFalse(session.softwareTime(10, LENGTH))
        assertEquals("The place on screen", 90_000L, session.position)
        session.seek(session.position + 10_000)
        assertEquals(listOf(100_000L), moved)
        assertTrue("The clock near the place counts", session.softwareTime(99_700, LENGTH))
    }

    @Test fun aHandoverThatStartsAtZeroKeepsTheSavedPlace() {
        val session = session(at = 43_296)
        session.play(0L..5_000L step 250)
        session.softwareState(play = false, buffer = false)
        assertEquals(emptyList<Long>(), moved)
        session.seek(10_000)
        assertEquals("A choice counts", listOf(10_000L), moved)
    }

    @Test fun aFileThatTurnsOutToBeWholeIsNotCalledIncomplete() {
        val session = session()
        session.play(250L..160_000L step 250)
        session.softwareState(play = false, buffer = false, ended = true)
        assertTrue(session.brokeOff)
        session.contentEndsAt(161_000) // Subtitles run on for another 19 seconds.
        assertFalse(session.brokeOff)
        assertEquals(LENGTH, session.position)
        assertEquals(listOf(160_000L, LENGTH), moved)
    }

    @Test fun onlyAPlayingVideoGoesOnInARebuiltScreen() {
        val continuation = VideoContinuation()
        val playing = session().apply { play(250L..1_000L step 250) }
        continuation.leave(playing, rebuilding = false)
        assertFalse("Home, or a restarted process", continuation.take("a"))
        continuation.leave(playing, rebuilding = true)
        playing.stop()
        continuation.leave(playing, rebuilding = true) // The screen may report leaving twice.
        assertTrue(continuation.take("a"))
        assertFalse("Only once", continuation.take("a"))
        val paused = session(autoplay = false)
        continuation.leave(paused, rebuilding = true)
        assertFalse(continuation.take("a"))
        continuation.leave(session(), rebuilding = true)
        assertFalse("Another video", continuation.take("b"))
    }

    @Test fun leavingBeforeThePlayerStartsDoesNotPlayOnReturn() {
        val session = session()
        assertTrue(session.startPlaying)
        session.stop()
        assertFalse(session.startPlaying)
        assertFalse(session(autoplay = false).startPlaying)
    }

    private companion object {
        const val LENGTH = 180_000L
    }
}
