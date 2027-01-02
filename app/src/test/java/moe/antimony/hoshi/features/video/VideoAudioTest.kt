package moe.antimony.hoshi.features.video

import android.media.AudioManager
import moe.antimony.hoshi.features.video.VideoFocus.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAudioTest {
    private fun track(language: String?, supported: Boolean) =
        VideoAudio(language.orEmpty(), selected = false, language = language, supported = supported)

    private val silentJapanese = listOf(track("ja", false), track("en", true))

    @Test fun anEnglishDubDoesNotReplaceJapaneseThatThePlatformCannotDecode() {
        assertTrue(needsSoftwareAudio(silentJapanese, chosen = -1))
        assertTrue(needsSoftwareAudio(silentJapanese.reversed(), chosen = -1))
        assertTrue(needsSoftwareAudio(listOf(track("jpn", false), track("ja-JP", false), track("en", true)), -1))
        assertTrue("Unnamed tracks: the original comes first", needsSoftwareAudio(listOf(track("und", false), track(null, true)), -1))
        assertTrue(needsSoftwareAudio(listOf(track("en", false)), -1))
    }

    @Test fun thePlatformKeepsWhatItCanPlay() {
        assertFalse(needsSoftwareAudio(emptyList(), -1))
        assertFalse(needsSoftwareAudio(listOf(track("ja", true), track("en", false)), -1))
        assertFalse(needsSoftwareAudio(listOf(track("ja", false), track("ja", true)), -1))
        assertFalse("No Japanese in this file", needsSoftwareAudio(listOf(track("en", false), track("en", true)), -1))
        assertFalse("English was chosen", needsSoftwareAudio(silentJapanese, chosen = 1))
        assertTrue(needsSoftwareAudio(listOf(track("ja", true), track("en", false)), chosen = 1))
    }

    @Test fun playbackGoesOnAfterACall() {
        val focus = VideoFocus()
        assertEquals(Step.Wait, focus.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true))
        assertEquals("Another sound during the call", Step.Nothing, focus.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, false))
        assertEquals(Step.Resume, focus.change(AudioManager.AUDIOFOCUS_GAIN, playing = false))
        assertEquals("A repeated gain cannot start playback twice", Step.Nothing,
            focus.change(AudioManager.AUDIOFOCUS_GAIN, playing = false))
    }

    @Test fun permanentLossSupersedesTheRequestToResumeAfterACall() {
        val focus = VideoFocus()
        assertEquals(Step.Wait, focus.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, true))
        assertEquals(Step.Pause, focus.change(AudioManager.AUDIOFOCUS_LOSS, false))
        assertEquals(Step.Nothing, focus.change(AudioManager.AUDIOFOCUS_GAIN, false))
    }

    @Test fun aCallDoesNotStartWhatWasPausedOrTakenOver() {
        val focus = VideoFocus()
        focus.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = false)
        assertEquals("Paused before the call", Step.Nothing, focus.change(AudioManager.AUDIOFOCUS_GAIN, false))
        focus.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true)
        focus.decided()
        assertEquals("Paused during the call", Step.Nothing, focus.change(AudioManager.AUDIOFOCUS_GAIN, false))
        assertEquals("Another app plays now", Step.Pause, focus.change(AudioManager.AUDIOFOCUS_LOSS, true))
        assertEquals(Step.Nothing, focus.change(AudioManager.AUDIOFOCUS_GAIN, false))
    }
}
