package moe.antimony.hoshi.features.video

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A new theme, font size or language, or a restarted process, rebuilds the screen from its saved state. */
@RunWith(AndroidJUnit4::class)
class VideoSessionRestoreTest {
    @get:Rule val compose = createComposeRule()

    private val continuation = VideoContinuation()

    private fun rebuilt(leave: (VideoPlayback) -> Unit): VideoPlayback {
        val restoration = StateRestorationTester(compose)
        lateinit var session: VideoPlayback
        restoration.setContent {
            session = rememberVideoPlayback(
                VideoMovie("restore-test", "Lesson", File("a.mkv")),
                VideoPreferences(LocalContext.current, "restore-test"), continuation,
            ) { _, _ -> }
        }
        val first = compose.runOnIdle { session }
        assertTrue("Opening a video plays it", first.startPlaying)
        compose.runOnIdle { leave(first) }
        restoration.emulateSavedInstanceStateRestore()
        assertTrue("The screen was rebuilt", compose.runOnIdle { session !== first })
        return session
    }

    @Test fun aRestartedProcessComesBackPaused() {
        assertFalse(rebuilt { continuation.leave(it, rebuilding = false) }.startPlaying)
    }

    @Test fun aPausedVideoStaysPausedInANewWindow() {
        assertFalse(rebuilt {
            it.stop()
            continuation.leave(it, rebuilding = true)
        }.startPlaying)
    }

    @Test fun aPlayingVideoGoesOnInANewWindow() {
        assertTrue(rebuilt {
            continuation.leave(it, rebuilding = true)
            it.stop()
        }.startPlaying)
    }
}
