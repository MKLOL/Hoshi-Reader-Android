package moe.antimony.hoshi.features.sasayaki

import moe.antimony.hoshi.epub.SasayakiPlaybackData

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope

class SasayakiPlaybackPersistenceState(
    private val playbackRepository: SasayakiPlaybackRepository,
    private val audioSourceRepository: SasayakiAudioRepository,
    initialPlayback: SasayakiPlaybackData?,
    private val persistenceScope: CoroutineScope,
) {
    var playback by mutableStateOf(initialPlayback ?: SasayakiPlaybackData(lastPosition = 0.0))
        private set

    val delay: Double get() = playback.delay
    val rate: Float get() = playback.rate
    val audioStorageSummary: String
        get() = audioSourceRepository.storageSummary(playback)

    fun setDelay(value: Double) {
        playback = playback.copy(delay = value)
        save()
    }

    fun setRate(value: Float) {
        playback = playback.copy(rate = value)
        save()
    }

    fun importAudio(audioUri: Uri, copiedAudioFileName: String?, afterSave: suspend () -> Unit = {}) {
        playback = audioSourceRepository.importedPlayback(playback, audioUri, copiedAudioFileName)
        save(afterSave)
    }

    fun clearAudioMetadata(afterSave: suspend () -> Unit = {}) {
        playback = playback.copy(
            lastPosition = 0.0,
            audioUri = null,
            audioFileName = null,
        )
        save(afterSave)
    }

    fun savePosition(seconds: Double) {
        playback = playback.copy(lastPosition = seconds)
        save()
    }

    private fun save(afterSave: (suspend () -> Unit)? = null) {
        val write = playbackRepository.enqueueSave(playback, persistenceScope)
        if (afterSave != null) write.invokeOnCompletion { error ->
            if (error == null) persistenceScope.launch(Dispatchers.IO) { afterSave() }
        }
    }
}
