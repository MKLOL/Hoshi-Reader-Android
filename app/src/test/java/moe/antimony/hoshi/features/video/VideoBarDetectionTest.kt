package moe.antimony.hoshi.features.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoBarDetectionTest {
    private fun VideoBarDetection.zoom(viewportRatio: Float): Float {
        if (!viewportRatio.isFinite() || viewportRatio <= 0f) return 1f
        val crop = crop(manual = false) ?: return 1f
        val ratio = 480f / 270
        return crop.layout(ratio, viewportRatio, 1f, 1f).canvasHeight / minOf(1f, viewportRatio / ratio)
    }

    @Test fun manualScanAcceptsOneLitSceneAndPreservesTheChoiceAcrossRotation() {
        val bars = VideoBarDetection()
        bars.frame(xs = 60..419)
        assertEquals(null, bars.crop(manual = false))
        val picture = requireNotNull(bars.crop(manual = true))
        val landscape = picture.layout(16f / 9, 1920f, 1080f, 1f)
        val portrait = picture.layout(16f / 9, 1080f, 1920f, 1f)
        assertEquals(1440f, landscape.width, 0.01f)
        assertEquals(1920f, landscape.canvasWidth, 0.01f)
        assertEquals(1080f, portrait.width, 0.01f)
        assertEquals(16f / 9, portrait.canvasWidth / portrait.canvasHeight, 0.0001f)
    }

    @Test fun aspectPresetsCropInsteadOfStretchingAndZoomIsIndependent() {
        val four = VideoCrop.aspect(16f / 9, 4f / 3).layout(16f / 9, 1920f, 1080f, 1.5f)
        assertEquals(1440f, four.width, 0.01f)
        assertEquals(1080f, four.height, 0.01f)
        assertEquals(2880f, four.canvasWidth, 0.01f)
        assertEquals(1620f, four.canvasHeight, 0.01f)
        val wide = VideoCrop.aspect(4f / 3, 16f / 9).layout(4f / 3, 1920f, 1080f, 1f)
        assertEquals(1920f, wide.width, 0.01f)
        assertEquals(1080f, wide.height, 0.01f)
        assertEquals(1440f, wide.canvasHeight, 0.01f)
    }

    private fun VideoBarDetection.frame(
        xs: IntRange = 0..479,
        ys: IntRange = 0..269,
        color: Int = 0xffdddddd.toInt(),
    ) {
        // TV black can be just above zero. Textured dark pixels should not be treated as bars.
        val pixels = IntArray(480 * 270) { if (it % 480 in xs && it / 480 in ys) color else 0xff101010.toInt() }
        add(480, 270, pixels)
    }

    @Test fun pillarboxedFourThreeEnlargesOnlyWhenTheWholeHeightStillFits() {
        val bars = VideoBarDetection()
        repeat(3) { bars.frame(xs = 60..419) }
        assertEquals(480f / 360f, bars.zoom(4f / 3), 0.0001f)
        assertEquals(480f / 360f, bars.zoom(9f / 16), 0.0001f)
        assertEquals(1f, bars.zoom(16f / 9), 0.0001f)
        assertEquals(1f, bars.zoom(21f / 9), 0.0001f)
    }

    @Test fun firstPlayRecoversFourThreeFromMixedLightingWithoutTrimmingThePicture() {
        // 1920 × 1080 with 240px pillars, sampled at quarter resolution.
        val bars = VideoBarDetection()
        bars.frame(color = 0xff181818.toInt()) // fade at the black threshold
        bars.frame(xs = 60..372, ys = 18..269, color = 0xff202020.toInt())
        bars.frame(xs = 110..419, ys = 0..197)
        assertNull(bars.crop(manual = false)) // only two lit samples
        bars.frame(xs = 60..419, ys = 32..269)
        val crop = requireNotNull(bars.crop(manual = false))
        assertEquals(VideoCrop(width = 0.75f), crop)
        val portrait = crop.layout(16f / 9, 1080f, 1920f, 1f)
        assertEquals(810f, portrait.height, 0.01f)
        assertEquals(1440f, portrait.canvasWidth, 0.01f)
    }

    @Test fun aFullDarkPictureIsAConclusiveNoCropEvenOnTheFirstFrame() {
        val bars = VideoBarDetection()
        bars.frame(color = 0xff191919.toInt())
        assertTrue(bars.complete)
        assertEquals(VideoCrop(), bars.crop(manual = false))
    }

    @Test fun blankAndCreditsOnlySamplesLeaveTheChoiceOpenForAnotherPlayback() {
        val bars = VideoBarDetection()
        repeat(2) { bars.frame(color = 0xff101010.toInt()) }
        repeat(4) { bars.frame(xs = 90..389, ys = (100 + it * 8)..(108 + it * 8)) }
        assertNull(bars.crop(manual = false))
    }

    @Test fun aBrightDetailInTheLastSceneVetoesAnApparentSideCrop() {
        val bars = VideoBarDetection()
        repeat(3) { bars.frame(xs = 60..419) }
        // A narrow lit strip at just one edge is enough to reject a centered crop.
        bars.frame(xs = 0..3, ys = 118..150)
        assertTrue(bars.complete)
        assertEquals(VideoCrop(), bars.crop(manual = false))
    }

    @Test fun letterboxingIsLimitedByBothThePictureAndTheAvailableWidth() {
        val bars = VideoBarDetection()
        repeat(3) { bars.frame(ys = 35..234) }
        assertEquals(270f / 200f, bars.zoom(2.5f), 0.0001f)
        assertEquals(1.125f, bars.zoom(2f), 0.0001f)
        assertEquals(1f, bars.zoom(0.6f), 0.0001f)
    }

    @Test fun fullFrameOrAsymmetricPaddingDoesNotLoseAVisibleEdge() {
        val bars = VideoBarDetection()
        repeat(3) { bars.frame(xs = 80..429) }
        assertEquals(480f / 382f, bars.zoom(1f), 0.0001f)
        bars.frame()
        assertTrue(bars.complete)
        assertEquals(1f, bars.zoom(1f), 0f)
    }

    @Test fun blanksAndSmallHighlightsDoNotJustifyACrop() {
        val bars = VideoBarDetection()
        repeat(3) { bars.frame(color = 0xff111111.toInt()) }
        assertEquals(1f, bars.zoom(1f), 0f)
        repeat(3) { bars.frame(200..279, 110..159) }
        assertEquals(1f, bars.zoom(1f), 0f)
        bars.frame(xs = 60..419)
        assertEquals(480f / 360f, bars.zoom(1f), 0.0001f)
    }

    @Test fun uncertainSamplesAndInvalidViewportsKeepTheOriginalFrame() {
        val bars = VideoBarDetection()
        repeat(2) { bars.frame(xs = 60..419) }
        assertEquals(1f, bars.zoom(1f), 0f)
        bars.frame(xs = 60..419)
        assertEquals(1f, bars.zoom(Float.NaN), 0f)
        assertEquals(1f, bars.zoom(0f), 0f)
        bars.add(270, 480, IntArray(270 * 480) { -1 })
        assertEquals(1f, bars.zoom(1f), 0f)
    }

    @Test fun thinEncoderPaddingAndDarkButVisibleContentRemainUncropped() {
        val bars = VideoBarDetection()
        repeat(3) { bars.frame(xs = 2..477, color = 0xff202020.toInt()) }
        assertEquals(1f, bars.zoom(1f), 0f)
    }
}
