package moe.antimony.hoshi.features.video

import android.media.AudioManager
import androidx.media3.common.Tracks

/**
 * One audio track, in the order of the file. Both players must list the same tracks, because the
 * viewer's choice is stored as a position in this list and has to survive a handover.
 */
internal data class VideoAudio(
    val name: String, val selected: Boolean,
    val group: Tracks.Group? = null, val track: Int = 0, val id: Int = -1,
    val language: String? = null,
    /** False if this device cannot decode it. The software player can. */
    val supported: Boolean = true,
) {
    fun isSameTrack(other: VideoAudio) =
        id == other.id && track == other.track && group?.mediaTrackGroup == other.group?.mediaTrackGroup

    val isJapanese get() = language?.substringBefore('-')?.lowercase() in setOf("ja", "jpn")
}

/**
 * Whether the platform would leave out the sound the viewer wants. It silently falls back to any
 * track it can decode, such as an English dub, when it cannot decode the Japanese one.
 */
internal fun needsSoftwareAudio(tracks: List<VideoAudio>, chosen: Int): Boolean {
    if (tracks.isEmpty()) return false
    val wanted = tracks.getOrNull(chosen)?.let(::listOf)
        ?: tracks.filter { it.isJapanese }.ifEmpty { null }
        // Without a language, the first track is the original more often than not.
        ?: tracks.first().takeIf { it.language == null || it.language == "und" }?.let(::listOf)
        ?: tracks
    return wanted.none { it.supported }
}

/** What losing or regaining the speaker means for the software player. Media3 handles its own. */
internal class VideoFocus {
    enum class Step { Nothing, Pause, Wait, Resume }

    private var waiting = false

    fun change(change: Int, playing: Boolean): Step = when {
        change == AudioManager.AUDIOFOCUS_GAIN && waiting -> {
            waiting = false
            Step.Resume
        }
        change == AudioManager.AUDIOFOCUS_LOSS -> {
            waiting = false
            Step.Pause
        }
        // A call or an alarm. Playback goes on afterwards, unless the viewer decides otherwise.
        change < 0 && playing -> {
            waiting = true
            Step.Wait
        }
        else -> Step.Nothing
    }

    /** Playing or pausing for any other reason replaces the wait. */
    fun decided() { waiting = false }
}
