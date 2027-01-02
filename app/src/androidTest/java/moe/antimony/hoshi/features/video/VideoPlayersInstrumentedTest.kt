package moe.antimony.hoshi.features.video

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Short silent clips in the real players: files that cannot seek, break off, or need libVLC. */
@RunWith(AndroidJUnit4::class)
class VideoPlayersInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val saved = mutableListOf<VideoCheckpoint>()
    private val moved get() = saved.filter { it.changedAtMs != null }.map { it.positionMs }
    private lateinit var session: VideoPlayback
    private var shown by mutableStateOf<VideoPlayback?>(null)

    @Before fun clearSettings() = clear()

    @After fun close() {
        if (::session.isInitialized) compose.runOnUiThread { session.stop() }
        clear()
    }

    private fun clear() {
        val settings = context.getSharedPreferences("video-viewer", Context.MODE_PRIVATE)
        settings.edit().apply { settings.all.keys.filter { it.endsWith(".$ID") }.forEach(::remove) }.commit()
    }

    private fun copy(clip: String) = File(context.cacheDir, clip).also { file ->
        InstrumentationRegistry.getInstrumentation().context.assets.open("video/$clip").use { input ->
            file.outputStream().use(input::copyTo)
        }
    }

    private fun open(clip: String, at: Long = 0, length: Long = 0, start: Boolean = true,
        panelBeforeStart: Boolean = false, onSoftwarePlaced: (() -> Unit)? = null) {
        val file = if (clip.startsWith("qa/")) File(context.cacheDir, clip) else copy(clip)
        val movie = VideoMovie(ID, clip, file, positionMs = at, durationMs = length)
        session = VideoPlayback(movie, VideoPreferences(context, ID), start) { _, checkpoint -> saved += checkpoint }
        if (shown == null) compose.setContent {
            // Not the shape of any clip, so that a player has to letterbox.
            Box(Modifier.size(240.dp, 200.dp)) {
                shown?.let { playback -> key(playback) {
                    val modifier = if (onSoftwarePlaced != null && playback.software != null)
                        Modifier.onPlaced { onSoftwarePlaced() } else Modifier
                    VideoSurface(playback, modifier)
                } }
            }
        }
        compose.runOnUiThread { shown = session }
        compose.runOnUiThread {
            if (panelBeforeStart) session.panel(true)
            session.start(context, VideoResume(movie, null))
        }
    }

    /** Runs the session as the screen does, in real time. */
    private fun until(what: String, seconds: Int = 30, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + seconds * 1000L
        while (true) {
            var done = false
            compose.runOnUiThread {
                session.tick()
                done = condition()
            }
            if (done) return
            check(SystemClock.elapsedRealtime() < deadline) {
                "$what: at ${session.position} of ${session.duration}, playing ${session.playing}, saved $moved"
            }
            compose.waitForIdle()
            SystemClock.sleep(40)
        }
    }

    private fun onUi(action: () -> Unit) = compose.runOnUiThread(action)

    @Test fun pauseBeforeVlcReportsPlayingStillYieldsACapturableSavedFrame() {
        var paused = false
        open("ten-bit.mkv", at = 3_000, length = 6_000) {
            // First placement follows bind() on the same UI turn, before Playing or Vout.
            if (!paused) {
                paused = true
                session.panel(true)
                assertFalse(session.playing)
                assertTrue(session.waiting)
            }
        }
        until("paused picture from the opening seek") {
            paused && !session.playing && !session.waiting && session.software?.settling == false
        }
        assertTrue("Saved place was ${session.position}", session.position in 2_500L..3_500L)
        val bitmap = runBlocking { withTimeout(4500) { session.captureFrame() } }
        assertNotNull(bitmap)
        bitmap?.recycle()
        onUi { session.panel(false) }
        until("play after the panel closes") { session.playing && session.position > 3_500 }
    }

    @Test fun aSubtitleAlertBeforeStartPreservesAutoplayUnlessHeadphonesDisconnect() {
        for (lost in listOf(false, true)) {
            open("long-subtitle.mkv", panelBeforeStart = true)
            until("ready behind the alert") { !session.waiting && !session.playing }
            onUi {
                if (lost) session.audioOutputLost()
                session.panel(false)
            }
            if (lost) {
                assertFalse(session.wantsToPlay)
                assertFalse(session.playing)
            } else until("starting after alert dismissal") { session.playing && session.position > 300 }
            onUi { session.stop() }
        }
    }

    @Test fun aVlcOpenFailureSurvivesAPanelAndHeadphoneLoss() {
        // An absent local file makes both players fail before the first frame.
        open("qa/unavailable-${SystemClock.elapsedRealtime()}.mkv")
        until("VLC failed to open the missing file") { session.software != null && session.failed }
        onUi {
            session.panel(true)
            assertTrue(session.failed)
            assertFalse(session.waiting)
            session.audioOutputLost()
            session.panel(false)
            assertTrue(session.failed)
            assertFalse(session.waiting)
            assertFalse(session.playing)
        }
    }

    @Test fun pausingForStudyDoesNotReopenOrResumeAfterRouteLoss() {
        open("dub.mkv")
        until("first video frame") { session.playing && session.position > 300 && session.surface != null }
        val original = session.player ?: session.software
        onUi { session.panel(true) }
        until("paused") { !session.playing && !session.waiting }
        val bitmap = runBlocking { withTimeout(4500) { session.captureFrame() } }
        assertNotNull(bitmap)
        bitmap?.recycle()
        onUi {
            session.audioOutputLost()
            session.panel(false)
            assertFalse(session.playing)
            session.panel(true)
            session.playFromPanel(500L)
            session.panel(false)
        }
        until("resumed") { session.playing && session.position > 700 }
        assertTrue(original === (session.player ?: session.software))
    }

    /** Optional real footage, supplied only to the private QA device. */
    @Test fun realFootageStudyResumeSeekAndCapture() {
        val name = InstrumentationRegistry.getArguments().getString("videoFixture")
        assumeTrue(name in setOf("01-h264.mp4", "02-dual.mkv", "03-camera.mov", "04-hevc.mp4", "05-vp9.mkv", "06-silent.wmv"))
        open("qa/" + name)
        until("visible video") { session.playing && session.position > 350 && session.surface != null }
        val engine = session.player ?: session.software
        if (name == "06-silent.wmv") assertNotNull(session.software)
        var previous: android.graphics.Bitmap? = null
        for (point in listOf(2400L, 9100L, 4100L, 11800L)) {
            onUi { session.panel(true) }
            until("study pause") { !session.playing && !session.waiting }
            onUi { session.seek(point) }
            until("paused seek") {
                !session.waiting && session.software?.settling != true && kotlin.math.abs(point - session.position) < 600
            }
            val captured = requireNotNull(runBlocking { withTimeout(5000) { session.captureFrame() } })
            val thumb = android.graphics.Bitmap.createScaledBitmap(captured, 60, 36, true)
            if (captured !== thumb) captured.recycle()
            previous?.let { assertFalse("Stale paused frame at " + point, it.sameAs(thumb)); it.recycle() }
            previous = thumb
            onUi { session.panel(false) }
            until("resume") { session.playing && session.position > point + 300L }
            assertTrue(engine === (session.player ?: session.software))
            assertFalse(session.failed)
        }
        previous?.recycle()
    }

    @Test fun aFileWithoutAnIndexSeeksAndResumes() {
        open("no-index.mkv", at = 9_000)
        until("Resuming") { session.playing && session.position in 9_100L..11_000L }
        onUi { session.seek(14_000) }
        until("Seeking on") { session.position in 14_100L..16_000L }
        onUi { session.seek(4_000) }
        until("Seeking back") { session.position in 4_100L..6_000L }
        onUi { session.toggle() }
        assertTrue("$moved", moved.last() in 4_000L..7_000L)
        assertTrue("Nothing before 0:04 was chosen or seen: $moved", moved.all { it >= 4_000L })
    }

    @Test fun aDamagedFileIsNotFinished() {
        open("damaged.mkv")
        until("Playing") { session.position > 1_000 }
        until("Breaking off", 40) { session.brokeOff }
        // About eight of twenty seconds are there. Media3's own clock runs on to the end.
        assertTrue("${session.position}", session.position in 5_000L..11_000L)
        assertEquals(session.position, moved.last())
        assertTrue("$moved", moved.all { it < 12_000L })
        onUi { session.toggle() }
        until("Trying again from there") { session.brokeOff }
        assertTrue("$moved", moved.all { it in 1L..12_000L })
    }

    @Test fun subtitlesThatOutlastThePictureDoNotMakeAFileIncomplete() {
        // Six seconds of picture, a subtitle until 0:12. The first clip plays in Media3, the second in libVLC.
        for (clip in listOf("long-subtitle.mkv", "long-subtitle-ten-bit.mkv")) {
            open(clip)
            until("Playing $clip") { session.position > 3_100 && session.duration > 11_000 }
            onUi { session.contentEndsAt(videoContentEnd(File(context.cacheDir, clip))) }
            until("Ending $clip", 40) { moved.lastOrNull() == session.duration }
            assertFalse(session.brokeOff)
            onUi { session.stop() }
            saved.clear()
        }
        assertNull(videoContentEnd(copy("damaged.mkv")))
    }

    @Test fun aWholeFileIsFinishedAndStartsOver() {
        open("ten-bit.mkv")
        until("Ending") { moved.lastOrNull() == session.duration }
        assertFalse(session.brokeOff)
        onUi { session.toggle() }
        until("Starting over") { session.playing && session.position in 300L..3_000L }
    }

    @Test fun japaneseSoundThatThePlatformCannotDecodeIsStillPlayed() {
        open("dub.mkv")
        until("Listing audio") { session.audio.size == 2 && session.audio.any { it.selected } }
        assumeTrue("This device decodes AC-3", session.software != null || session.audio.any { !it.supported })
        until("Japanese") { session.software != null && session.audio.indexOfFirst { it.selected } == 0 }
        until("Playing") { session.position > 500 }
    }

    @Test fun aPausedPlaceIsShownAgainAfterReturning() {
        for (clip in listOf("dub.mkv", "ten-bit.mkv")) {
            open(clip, at = 3_000, length = 6_000, start = false)
            until("Showing the picture of $clip") { !session.waiting && session.software != null }
            // The clock must come from the picture, so give a wrong one time to appear.
            val until = SystemClock.elapsedRealtime() + 2_500
            until("Waiting", 5) { SystemClock.elapsedRealtime() > until }
            assertTrue("$clip shows ${session.position}", session.position in 2_500L..4_000L)
            assertFalse(session.playing)
            assertEquals(emptyList<Long>(), moved)
            onUi { session.toggle() }
            until("Going on in $clip") { session.position in 3_300L..5_500L }
            onUi { session.stop() }
            saved.clear()
        }
    }

    @Test fun theChosenAudioTrackSurvivesAReplay() {
        open("ten-bit.mkv")
        until("Listing audio") { session.software != null && session.audio.size == 2 && session.position > 300 }
        onUi { session.selectAudio(session.audio[1]) }
        until("Switching") { session.audio.indexOfFirst { it.selected } == 1 }
        until("Ending") { !session.playing && session.position == session.duration }
        onUi { session.toggle() }
        until("Starting over") { session.playing && session.position in 300L..4_000L }
        assertEquals(1, session.audio.indexOfFirst { it.selected })
    }

    @Test fun softwarePlaybackGoesOnAfterACall() {
        open("ten-bit.mkv")
        until("Playing") { session.software != null && session.position > 300 }
        val audio = context.getSystemService(AudioManager::class.java)
        val call = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setOnAudioFocusChangeListener {}.build()
        audio.requestAudioFocus(call)
        until("Pausing for the call") { !session.playing }
        audio.abandonAudioFocusRequest(call)
        until("Going on") { session.playing }
    }

    @Test fun thePlayersOwnLetterboxIsNotABlackBar() {
        open("wide.wmv")
        until("Showing the picture") { session.software != null && session.position > 500 }
        assertEquals(16f / 9, session.pictureAspect, 0.02f)
        val picture = session.options.picture
        until("Fitting") { picture.frameAspect > 0f }
        onUi { session.toggle() }
        SystemClock.sleep(1_500) // The surface follows the new size.
        onUi { picture.request = session.position }
        until("Checking for bars") { picture.request == null }
        assertNull("${picture.crop(16f / 9)}", picture.mode)
        assertNotNull(session.software)
    }

    private companion object { const val ID = "players-test" }
}
