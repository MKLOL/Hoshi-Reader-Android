package moe.antimony.hoshi.features.sasayaki

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** Dedicated-emulator coverage of atomic replacement on Android app-private storage. */
@RunWith(AndroidJUnit4::class)
class SasayakiAudioRepositoryInstrumentedTest {
    @Test
    fun exportsADecodableAacCueWithTheDeviceCodec() = kotlinx.coroutines.runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "cue-export-test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val sampleRate = 44_100
            val pcmBytes = sampleRate * 2
            val wav = java.nio.ByteBuffer.allocate(44 + pcmBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36 + pcmBytes).put("WAVEfmt ".toByteArray()).putInt(16)
            wav.putShort(1).putShort(1).putInt(sampleRate).putInt(pcmBytes).putShort(2).putShort(16)
            wav.put("data".toByteArray()).putInt(pcmBytes)
            val recording = File(directory, "silent.wav").apply { writeBytes(wav.array()) }
            val cue = moe.antimony.hoshi.epub.SasayakiMatch("cue", 0.1, 0.4, "word", 0, 0, 4)
            val clip = requireNotNull(SasayakiCueAudioExporter(context, directory).export(
                SasayakiPlaybackSource.PrivateFile(recording), cue, SasayakiCueAudioRange(0.1, 0.4),
            ))
            val extractor = android.media.MediaExtractor()
            try {
                extractor.setDataSource(clip.path)
                assertEquals(1, extractor.trackCount)
                val format = extractor.getTrackFormat(0)
                assertEquals("audio/mp4a-latm", format.getString(android.media.MediaFormat.KEY_MIME))
                assertEquals(sampleRate, format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE))
                extractor.selectTrack(0)
                org.junit.Assert.assertTrue(extractor.readSampleData(java.nio.ByteBuffer.allocate(8192), 0) > 0)
            } finally { extractor.release() }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun failedAndCompletedCopiesPreserveOldAudioUntilMetadataCommits() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bookRoot = File(context.cacheDir, "sasayaki-copy-test-${UUID.randomUUID()}")
        try {
            val repository = SasayakiAudioRepository(bookRoot)
            val audioFile = bookRoot.resolve("Sasayaki/sasayaki_audio.m4b")
            audioFile.parentFile!!.mkdirs()
            audioFile.writeText("existing audiobook")
            val failingInput = object : InputStream() {
                private var reads = 0
                override fun read(): Int {
                    if (reads++ < 10) return 1
                    throw IOException("Provider disconnected")
                }
            }

            assertThrows(IOException::class.java) {
                failingInput.use { repository.copyAudio(it, "m4b") }
            }
            assertEquals("existing audiobook", audioFile.readText())
            assertEquals(listOf(audioFile.name), audioFile.parentFile!!.list()!!.toList())

            val copiedName = "replacement audiobook".byteInputStream().use {
                repository.copyAudio(it, "m4b")
            }
            org.junit.Assert.assertNotEquals(audioFile.name, copiedName)
            assertEquals("existing audiobook", audioFile.readText())
            assertEquals("replacement audiobook", File(audioFile.parentFile, copiedName).readText())
        } finally {
            bookRoot.deleteRecursively()
        }
    }
}
