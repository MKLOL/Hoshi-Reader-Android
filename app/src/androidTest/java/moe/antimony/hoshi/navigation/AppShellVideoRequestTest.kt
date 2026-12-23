package moe.antimony.hoshi.navigation

import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.video.VideoFormats
import moe.antimony.hoshi.skipFullScreenHint
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A navigation entry keeps the content it was created with. When that content held the request itself,
 * the Video tab still saw it after it was handled: returning from the player imported and opened the
 * same file again, for ever, and a request for a tab that was already open never arrived.
 *
 * Runs without a Compose rule, whose test dispatcher would use the player off the main thread.
 */
class AppShellVideoRequestTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container get() = (context.applicationContext as HoshiApplication).appContainer
    private val files = mutableListOf<File>()
    private var pending by mutableStateOf<Uri?>(null)
    @Volatile private var handled = 0

    @Before fun videosOnly() = assumeTrue(BuildConfig.VIDEO_PLAYER)

    @After fun removeWhatWasAdded() = runBlocking {
        for (file in files) {
            container.videoProgress.repository.remove(VideoFormats.movieId(file))
            file.delete()
        }
    }

    @Test fun anOpenTabSeesThatItsRequestWasHandledAndTheNextOneArrive() {
        skipFullScreenHint()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                        HoshiReaderTheme(darkTheme = false, dynamicColor = false) {
                            AppShell(
                                pendingVideoUri = pending, onPendingVideoConsumed = { handled++; pending = null },
                                readerSettings = ReaderSettings(), onReaderSettingsChange = {}, modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
            for (request in 1..2) {
                val uri = video("request$request")
                instrumentation.runOnMainSync { pending = uri }
                waitUntil("request $request to be handled") { handled >= request }
                waitUntil("the player") { isInstalled(files.last()) && playerShows() }
                // A key pressed while the player is still sliding in is not taken.
                waitUntil("the library", every = 2_000, { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) }) {
                    libraryShows() && !playerShows()
                }
                // Long enough to import and open these few bytes once more.
                repeat(20) {
                    SystemClock.sleep(100)
                    assertFalse("the player came back on ${screen()}", playerShows())
                }
                assertEquals("handled once", request, handled)
            }
        }
    }

    /** Not a real video: only its name and its bytes matter until it is played. */
    private fun video(name: String): Uri {
        val folder = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        val file = File(folder, "$name-${UUID.randomUUID()}.mp4").apply { writeText("$name ${UUID.randomUUID()}") }
        files += file
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    private fun isInstalled(file: File) = runBlocking {
        container.videoProgress.repository.list().any { it.id == VideoFormats.movieId(file) }
    }

    private fun libraryShows() = find(context.getString(R.string.video_add), instrumentation.uiAutomation.rootInActiveWindow)

    /** The files are no real videos, so the player says that it cannot play them. */
    private fun playerShows() = find(context.getString(R.string.video_unsupported), instrumentation.uiAutomation.rootInActiveWindow)

    private fun find(label: String, node: AccessibilityNodeInfo?): Boolean = node != null &&
        (node.contentDescription?.toString() == label || node.text?.toString() == label ||
            (0 until node.childCount).any { find(label, node.getChild(it)) })

    /** What a failure should tell: the window and every label in it. */
    private fun screen(): String {
        val labels = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo?) {
            node ?: return
            listOfNotNull(node.text, node.contentDescription).forEach { labels += it.toString() }
            repeat(node.childCount) { collect(node.getChild(it)) }
        }
        val root = instrumentation.uiAutomation.rootInActiveWindow
        collect(root)
        return "${root?.packageName}: $labels, handled $handled, pending $pending"
    }

    private fun waitUntil(what: String, every: Long = Long.MAX_VALUE, action: () -> Unit = {}, condition: () -> Boolean) {
        val start = SystemClock.uptimeMillis()
        var acted = 0
        while (!condition()) {
            val waited = SystemClock.uptimeMillis() - start
            assertTrue("Timed out waiting for $what on ${screen()}", waited < 20_000)
            if (waited / every >= acted) { action(); acted++ }
            SystemClock.sleep(50)
        }
    }
}
