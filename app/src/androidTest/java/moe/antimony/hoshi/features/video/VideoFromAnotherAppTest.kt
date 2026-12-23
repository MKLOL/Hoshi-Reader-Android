package moe.antimony.hoshi.features.video

import android.net.Uri
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** "Open with Seiun" in the library. AppShellVideoRequestTest covers the way there. */
class VideoFromAnotherAppTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container get() = (context.applicationContext as HoshiApplication).appContainer
    private val files = mutableListOf<File>()
    private var pending by mutableStateOf<Uri?>(null)
    private var handled = 0

    @Before fun videosOnly() = assumeTrue(BuildConfig.VIDEO_PLAYER)

    @After fun removeWhatWasAdded() = runBlocking {
        for (file in files) {
            container.videoProgress.repository.remove(VideoFormats.movieId(file))
            file.delete()
        }
    }

    /** Not a real video: only its name, its size and its bytes matter until it is played. */
    private fun video(name: String): Uri {
        val folder = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        val file = File(folder, "$name-${UUID.randomUUID()}.mp4").apply { writeText("$name ${UUID.randomUUID()}") }
        files += file
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    private fun inLibrary(): Boolean = runBlocking {
        val installed = container.videoProgress.repository.list().map { it.id }
        installed.containsAll(files.map(VideoFormats::movieId))
    }

    /**
     * The first import ends and the next file is taken in one pass. The collected state is then a step
     * behind and still names the first video, which opened paused at 0:00 while the second one imported.
     */
    @Test fun aSecondFileOpenedDuringAnImportIsTheOneThatPlays() {
        val first = video("first")
        val second = video("second")
        val played = mutableListOf<String>()
        pending = first
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                HoshiReaderTheme(darkTheme = false, dynamicColor = false) {
                    VideoLibrary(Modifier.fillMaxSize(), pending, consume = {
                        // Called as the first import starts, so the second file always arrives during it.
                        handled++
                        pending = second.takeIf { handled == 1 }
                    }, onPlay = { played += it })
                }
            }
        }
        compose.waitUntil(20_000) { inLibrary() && played.isNotEmpty() }
        compose.waitForIdle()
        assertEquals(2, handled)
        assertEquals(listOf(VideoFormats.movieId(files[1])), played)
    }

    /** What finds a video that is here already without copying it: the same samples, read through the other app. */
    @Test fun aSharedFileIsRecognizedInPlace() {
        val uri = video("shared")
        val file = files.single()
        val signal = CancellationSignal()
        file.writeBytes(ByteArray(3_500_000) { (it * 31 / 7).toByte() })
        val pick = ContentPick(context.contentResolver, uri)
        assertEquals(file.length(), pick.describe(signal)?.second)
        assertEquals(VideoFormats.movieId(file), pick.movieId(signal))
    }
}
