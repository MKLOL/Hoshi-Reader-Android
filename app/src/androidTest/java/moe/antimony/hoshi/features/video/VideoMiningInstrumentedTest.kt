package moe.antimony.hoshi.features.video

import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise Media3 against a real two-track movie, without starting or displaying a player. */
@RunWith(AndroidJUnit4::class)
class VideoMiningInstrumentedTest {
    @Test fun sentenceContainsOnlyTheChosenAudioAndOnlyTheSelectedTime() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val source = File.createTempFile("video-mining-test-", ".mkv", context.cacheDir)
        val clip = File.createTempFile("video-mining-test-", ".m4a", context.cacheDir)
        try {
            // Track 0 is 32 kHz AC-3. Track 1 is 22.05 kHz AAC.
            instrumentation.context.assets.open("video/dub.mkv").use { source.outputStream().use(it::copyTo) }
            val range = VideoMiningRange(1500, 2900)
            val bytes = requireNotNull(exportVideoAudio(context, Uri.fromFile(source), range, 1, 2, null))
            clip.writeBytes(bytes)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(clip.path)
                assertEquals(1, extractor.trackCount)
                val audio = extractor.getTrackFormat(0)
                assertEquals("audio/mp4a-latm", audio.getString(MediaFormat.KEY_MIME))
                assertEquals(22_050, audio.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                assertTrue(audio.toString(), audio.getLong(MediaFormat.KEY_DURATION) in 1_250_000L..1_550_000L)
                extractor.selectTrack(0)
                assertTrue(extractor.readSampleData(ByteBuffer.allocate(8192), 0) > 0)
            } finally {
                extractor.release()
            }

            // Do not substitute a different track when the chosen index disappears.
            assertNull(exportVideoAudio(context, Uri.fromFile(source), range, 2, 2, null))
        } finally {
            source.delete()
            clip.delete()
        }
    }
}
