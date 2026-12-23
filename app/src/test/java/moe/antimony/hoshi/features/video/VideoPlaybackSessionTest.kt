package moe.antimony.hoshi.features.video

import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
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
        VideoPreferences(emptyPreferences(), "a"), autoplay) { _, checkpoint -> saved += checkpoint }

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

    @Test fun aHandoverThatStartsAtZeroKeepsTheSavedPlace() {
        val session = session(at = 43_296)
        session.play(0L..5_000L step 250)
        session.softwareState(play = false, buffer = false)
        assertEquals(emptyList<Long>(), moved)
        session.seek(10_000)
        assertEquals("A choice counts", listOf(10_000L), moved)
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

        fun emptyPreferences() = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int) = preferences
        }

        private val editor: SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, _ -> if (method.name == "commit") true else if (method.name == "apply") null else proxy }
            as SharedPreferences.Editor
        private val preferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, arguments -> if (method.name == "edit") editor else arguments?.getOrNull(1) } as SharedPreferences
    }
}
