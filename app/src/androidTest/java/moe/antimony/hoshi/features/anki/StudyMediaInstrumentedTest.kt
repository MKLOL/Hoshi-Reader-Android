package moe.antimony.hoshi.features.anki

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.video.VideoMiningRange
import moe.antimony.hoshi.features.video.exportVideoAudio
import moe.sui.booksync.STUDY_PICTURE_BYTES
import org.junit.Assert.*
import org.junit.Test

class StudyMediaInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun capturesTheOriginalBubbleAtScaledCoordinatesAsCompactJpeg() {
        val page = File.createTempFile("bubble", ".png", context.cacheDir)
        try {
            val pixels = Bitmap.createBitmap(1600, 400, Bitmap.Config.ARGB_8888)
            pixels.eraseColor(Color.RED)
            android.graphics.Canvas(pixels).drawRect(800f, 0f, 1600f, 400f, android.graphics.Paint().apply { color = Color.BLUE })
            page.outputStream().use { pixels.compress(Bitmap.CompressFormat.PNG, 100, it) }
            pixels.recycle()
            val bytes = requireNotNull(bubblePicture(page, BubbleCrop(page.name, 400, 0, 800, 200, 800, 200)))
            assertTrue(bytes.size <= STUDY_PICTURE_BYTES)
            assertEquals(255, bytes.first().toInt() and 255)
            val cropped = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(800, cropped.width)
            assertEquals(400, cropped.height)
            assertTrue(Color.blue(cropped.getPixel(30, 30)) > 240)
            cropped.recycle()
            val full = requireNotNull(studyFrame(page.readBytes()))
            val resized = BitmapFactory.decodeByteArray(full, 0, full.size)
            assertEquals(1280, resized.width)
            resized.recycle()
        } finally {
            page.delete()
        }
    }

    @Test fun turnsStereoWaveIntoSmallMonoAacWithoutPlayback() = runBlocking<Unit> {
        val wave = ByteBuffer.allocate(44 + 176400).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(176436).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(176400).array()
        val encoded = requireNotNull(compactStudyAudio(context, wave))
        assertTrue(encoded.size < 16000)
        checkAudio(encoded, 44100, 800000L..1250000L)
        assertNull(compactStudyAudio(context, "<html>bad audio</html>".toByteArray()))
    }

    @Test fun preservesTheSelectedVideoLanguageAndTimeRangeWhileCompressing() = runBlocking<Unit> {
        val source = File.createTempFile("study-dub", ".mkv", context.cacheDir)
        try {
            instrumentation.context.assets.open("video/dub.mkv").use { source.outputStream().use(it::copyTo) }
            val clip = requireNotNull(exportVideoAudio(context, Uri.fromFile(source), VideoMiningRange(1500, 2900), 1, 2, null))
            val encoded = requireNotNull(compactStudyAudio(context, clip))
            checkAudio(encoded, 22050, 1150000L..1750000L)
        } finally {
            source.delete()
        }
    }

    private fun checkAudio(bytes: ByteArray, sampleRate: Int, duration: LongRange) {
        val file = File.createTempFile("compact-speech", ".m4a", context.cacheDir)
        val extractor = MediaExtractor()
        try {
            file.writeBytes(bytes)
            extractor.setDataSource(file.path)
            assertEquals(1, extractor.trackCount)
            val audio = extractor.getTrackFormat(0)
            assertEquals("audio/mp4a-latm", audio.getString(MediaFormat.KEY_MIME))
            assertEquals(1, audio.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            assertEquals(sampleRate, audio.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            assertTrue(audio.getLong(MediaFormat.KEY_DURATION) in duration)
        } finally {
            extractor.release()
            file.delete()
        }
    }
}
