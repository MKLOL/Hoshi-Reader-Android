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

    @Test fun onlyOpeningAVideoStartsIt() {
        val restoration = StateRestorationTester(compose)
        lateinit var session: VideoPlayback
        restoration.setContent {
            session = rememberVideoPlayback(
                VideoMovie("restore-test", "Lesson", File("a.mkv")),
                VideoPreferences(LocalContext.current, "restore-test"),
            ) { _, _ -> }
        }
        val first = compose.runOnIdle { session }
        assertTrue(first.startPlaying)
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue("The screen was rebuilt", session !== first)
            assertFalse(session.startPlaying)
        }
    }
}
