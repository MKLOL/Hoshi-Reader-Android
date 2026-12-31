package moe.antimony.hoshi.features.anki

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiRecordingInstrumentedTest {
    @Test fun requiresASampleRatherThanAnAudioExtensionOrHeader() {
        val wave = ByteBuffer.allocate(44 + 1600).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(1636).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(1600).array()
        assertTrue(hasAudioSample(wave))
        assertFalse(hasAudioSample(wave.copyOf(20)))
        assertFalse(hasAudioSample("<html>No such recording</html>".toByteArray()))
        assertFalse(hasAudioSample(ByteArray(0)))
    }
}
