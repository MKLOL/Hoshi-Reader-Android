package moe.antimony.hoshi.features.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoPictureTest {
    private val stored = mutableMapOf<String, Any?>()
    private fun picture() = VideoPicturePreferences(MemoryPreferences(stored), "a")

    /** What releases up to 1.2.6 kept after an automatic scan. */
    private fun detectedBefore(width: Float, height: Float) {
        stored += mapOf("crop.a" to "detected", "cropWidth.a" to width, "cropHeight.a" to height)
    }

    @Test fun aCropMeasuredOnTheScreenIsDetectedAgain() {
        detectedBefore(width = 0.8f, height = 1f) // 16:9 on a 20:9 screen. The file does not tell its size.
        picture().checkDetected(WIDE, read = null)
        assertNull(picture().mode)
        assertEquals(VideoCrop(), picture().crop(WIDE))
        assertEquals(false, "cropWidth.a" in stored && stored["cropWidth.a"] != 1f)
    }

    @Test fun aCropMeasuredWithoutThePixelRatioIsDetectedAgain() {
        detectedBefore(width = 1f, height = 0.84f) // An anamorphic DVD picture: stored as 3:2, shown as 16:9.
        picture().checkDetected(WIDE, read = 720f / 480)
        assertNull(picture().mode)
    }

    @Test fun realBarsAndOwnChoicesStay() {
        detectedBefore(width = 0.75f, height = 1f)
        picture().checkDetected(WIDE, read = 1280f / 720)
        assertEquals(VideoCrop(width = 0.75f), picture().crop(WIDE))
        picture().run {
            frameAspect = WIDE
            select("detected", VideoCrop(width = 0.7f))
        }
        picture().checkDetected(WIDE, read = null)
        assertEquals("Its shape is recorded now", VideoCrop(width = 0.7f), picture().crop(WIDE))
        picture().select("4:3")
        picture().checkDetected(WIDE, read = null)
        assertEquals("4:3", picture().mode)
    }

    @Test fun theShownShapeIncludesPixelRatioAndRotation() {
        assertEquals(WIDE, shownAspect(1920, 1080, 1, 1, 0)!!, 0.001f)
        assertEquals(WIDE, shownAspect(720, 480, 32, 27, 0)!!, 0.001f)
        assertEquals(WIDE, shownAspect(1920, 1080, 0, 0, 0)!!, 0.001f)
        assertEquals(1f / WIDE, shownAspect(1920, 1080, 1, 1, 6)!!, 0.001f)
        assertNull(shownAspect(0, 0, 1, 1, 0))
    }

    private companion object { const val WIDE = 16f / 9 }
}
