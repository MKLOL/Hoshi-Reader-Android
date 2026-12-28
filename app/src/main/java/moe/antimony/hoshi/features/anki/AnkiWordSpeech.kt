package moe.antimony.hoshi.features.anki

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.features.storage.StorageCleanupWork

internal fun pronunciationText(expression: String, reading: String): String? {
    // A supplied kana reading is less ambiguous than the kanji, especially for names.
    val kana = reading.trim().takeIf { text ->
        text.isNotEmpty() && text.length <= 128 && text.all { it in 'ぁ'..'ヿ' || it in 'ｦ'..'ﾟ' || it.isWhitespace() }
    }
    return kana ?: expression.trim().takeIf { text ->
        text.length in 1..128 && text.none { it == '<' || it == '>' || it.isISOControl() }
    }
}

internal fun ByteArray.isWordWave(): Boolean = size in 45..4_194_304 &&
    String(this, 0, 4, Charsets.US_ASCII) == "RIFF" && String(this, 8, 4, Charsets.US_ASCII) == "WAVE"

/** Only installed, offline Japanese voices. Synthesis writes a temporary WAV, never speaking
 * aloud or changing playback. A missing language pack must not prevent text-only mining. */
internal suspend fun japaneseWordAudio(context: Context, word: String): ByteArray? = runCatching {
    withTimeoutOrNull(8_000L) {
        val ready = CompletableDeferred<Boolean>()
        val done = CompletableDeferred<Boolean>()
        val tts = TextToSpeech(context.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }
        try {
            if (!ready.await()) return@withTimeoutOrNull null
            val voice = tts.voices.orEmpty().filter {
                it.locale.language == "ja" && !it.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }.maxByOrNull { it.quality } ?: return@withTimeoutOrNull null
            if (tts.setVoice(voice) != TextToSpeech.SUCCESS) return@withTimeoutOrNull null
            val id = UUID.randomUUID().toString()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { if (utteranceId == id) done.complete(true) }
                @Deprecated("Compatibility callback for older engines")
                override fun onError(utteranceId: String?) { done.complete(false) }
                override fun onError(utteranceId: String?, errorCode: Int) { done.complete(false) }
            })
            val output = File.createTempFile("word-", ".wav", File(context.cacheDir, "anki-media").apply { mkdirs() })
            val lease = StorageCleanupWork.hold(output)
            try {
                if (tts.synthesizeToFile(word, Bundle(), output, id) != TextToSpeech.SUCCESS ||
                    !done.await() || output.length() !in 45L..4_194_304L
                ) return@withTimeoutOrNull null
                output.readBytes().takeIf { it.isWordWave() }
            } finally {
                output.delete()
                lease.close()
            }
        } finally {
            try { tts.stop() } finally { tts.shutdown() }
        }
    }
}.getOrElse { if (it is CancellationException) throw it else null }
