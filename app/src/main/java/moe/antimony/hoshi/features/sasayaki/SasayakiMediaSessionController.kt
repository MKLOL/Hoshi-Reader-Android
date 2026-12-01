package moe.antimony.hoshi.features.sasayaki

import android.content.Context
import androidx.media3.common.Player
import java.io.File

interface SasayakiMediaSessionHandle {
    fun activate()

    fun update(
        isPlaying: Boolean,
        currentTimeMs: Long,
        durationMs: Long,
        rate: Float,
    )

    fun release()
}

class AndroidSasayakiMediaSessionHandle(
    context: Context,
    player: Player,
    title: String,
    artworkFile: File?,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onSkipToPrevious: () -> Unit,
    onSkipToNext: () -> Unit,
    onSeekTo: (Long) -> Unit,
) : SasayakiMediaSessionHandle {
    private val session = SasayakiMediaSession(
        context = context,
        player = player,
        title = title,
        artworkFile = artworkFile,
        onPlay = onPlay,
        onPause = onPause,
        onSkipToPrevious = onSkipToPrevious,
        onSkipToNext = onSkipToNext,
        onSeekTo = onSeekTo,
    )

    override fun activate() {
        session.activate()
    }

    override fun update(
        isPlaying: Boolean,
        currentTimeMs: Long,
        durationMs: Long,
        rate: Float,
    ) {
        // Media3 observes the session player and updates its playback notification directly.
    }

    override fun release() {
        session.release()
    }
}
