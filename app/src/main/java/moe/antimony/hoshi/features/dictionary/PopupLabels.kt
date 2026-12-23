package moe.antimony.hoshi.features.dictionary

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R

/** Spoken names for the buttons that a card's web page draws itself. */
@Serializable
internal data class PopupLabels(
    val playAudio: String,
    val addToAnki: String,
    val back: String,
    val forward: String,
    val close: String,
    val replayCue: String,
    val playCue: String,
    val pauseCue: String,
    val playFromCue: String,
) {
    fun toJson(): String = Json.encodeToString(serializer(), this)

    companion object {
        fun from(context: Context) = PopupLabels(
            playAudio = context.getString(R.string.dictionary_play_audio),
            addToAnki = context.getString(R.string.dictionary_add_to_anki),
            back = context.getString(R.string.action_back),
            forward = context.getString(R.string.action_forward),
            close = context.getString(R.string.action_close),
            replayCue = context.getString(R.string.sasayaki_replay_cue),
            playCue = context.getString(R.string.sasayaki_play),
            pauseCue = context.getString(R.string.sasayaki_pause),
            playFromCue = context.getString(R.string.sasayaki_play_from_cue),
        )
    }
}
