package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.SasayakiPlaybackData

import android.content.ContentResolver
import android.net.Uri

class SasayakiAudioCommandCoordinator(
    private val audioSourceRepository: SasayakiAudioRepository,
    private val playbackPersistence: SasayakiPlaybackPersistenceState,
    private val playbackState: SasayakiPlaybackStateCoordinator,
    private val audioAvailability: SasayakiAudioAvailabilityState,
    private val contentResolver: ContentResolver,
) {
    fun importAudio(
        audioUri: Uri,
        copiedAudioFileName: String?,
        teardownPlayer: (clearCue: Boolean) -> Unit,
        restoreAudio: () -> Unit,
    ) {
        teardownPlayer(false)
        val previous = playbackPersistence.playback
        val stale = previous.copy(
            audioFileName = previous.audioFileName.takeUnless { it == copiedAudioFileName },
            audioUri = previous.audioUri.takeUnless { copiedAudioFileName == null && it == audioUri.toString() },
        )
        playbackPersistence.importAudio(audioUri, copiedAudioFileName) {
            audioSourceRepository.clearAudioSource(stale, contentResolver)
        }
        restoreAudio()
    }

    fun clearAudio(
        playback: SasayakiPlaybackData,
        teardownPlayer: (clearCue: Boolean) -> Unit,
    ) {
        teardownPlayer(true)
        playbackPersistence.clearAudioMetadata { audioSourceRepository.clearAudioSource(playback, contentResolver) }
        playbackState.clearAudioState()
        audioAvailability.markAudioCleared()
    }
}
