package moe.antimony.hoshi.features.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class VideoStudyInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun arrowsAndEnterSelectTheCorrectRecentLine() {
        val cues = List(90) { VideoCue(it * 1000L, it * 1000L + 950, "駅", "Explanation $it") }
        val page = requireNotNull(VideoRecent.snapshot(cues, emptyList(), 75_400L, 200))
        val container = (compose.activity.application as HoshiApplication).appContainer
        val study = VideoStudy(VideoMovie("sample", "Sample", File("movie")), {})
        var played: VideoCue? = null
        var closed = false
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                MaterialTheme { VideoRecentPanel(page, false, { closed = true }, { played = it }, study) }
            }
        }
        val dialog = compose.onNodeWithTag("video-recent")
        dialog.assertIsDisplayed().performKeyInput { pressKey(Key.DirectionUp); pressKey(Key.DirectionUp); pressKey(Key.DirectionDown) }
        compose.onNodeWithText(compose.activity.getString(R.string.video_back_to_pause, videoTime(page.position))).assertExists()
        dialog.performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertSame(cues[74], played) }
        dialog.performKeyInput { pressKey(Key.X) }
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test fun japaneseRecognitionCanReadOnlyTheSelectedPartOfTheFrame() = runBlocking<Unit> {
        val image = Bitmap.createBitmap(1200, 520, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 116f
            color = Color.BLACK
            textLocale = Locale.JAPAN
            typeface = Typeface.DEFAULT
        }
        Canvas(image).apply {
            drawColor(Color.WHITE)
            drawText("東京駅", 80f, 160f, paint)
            drawText("北海道", 80f, 435f, paint)
        }
        val result = withTimeout(30000) { recognizeFrame(image, Rect(0f, 0f, 1f, .5f)) }.orEmpty().replace(" ", "")
        assertTrue(result, result.contains("東京"))
        assertFalse(result, result.contains("北海道"))
        image.recycle()
    }
}
