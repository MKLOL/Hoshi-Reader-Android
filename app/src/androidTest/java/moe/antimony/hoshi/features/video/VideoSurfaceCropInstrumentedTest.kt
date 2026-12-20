package moe.antimony.hoshi.features.video

import android.graphics.Color
import android.graphics.Paint
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoSurfaceCropInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun decoderSurfaceExcludesOverlaysAndScreenLetterboxing() {
        lateinit var video: SurfaceView
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                AndroidView(factory = { context ->
                    SurfaceView(context).apply {
                        holder.setFixedSize(480, 270)
                        video = this
                    }
                }, modifier = Modifier.fillMaxSize())
                // If the scanner samples the app window instead, this invalidates the crop.
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.White))
            }
        }
        compose.waitUntil(5000) { video.holder.surface.isValid && video.holder.surfaceFrame.width() == 480 }
        val detector = VideoBarDetection()
        runBlocking {
            withTimeout(10000) {
                withContext(Dispatchers.Main) {
                    repeat(3) { index ->
                        val canvas = video.holder.lockCanvas()
                        try {
                            canvas.drawColor(Color.BLACK)
                            val paint = Paint().apply { color = Color.rgb(100 + index * 50, 100, 100) }
                            canvas.drawRect(60f, 0f, 420f, 270f, paint)
                        } finally {
                            video.holder.unlockCanvasAndPost(canvas)
                        }
                        assertTrue(detector.sample(video))
                    }
                }
            }
        }
        assertEquals(VideoCrop(width = 0.75f), detector.crop(manual = false))
    }
}
