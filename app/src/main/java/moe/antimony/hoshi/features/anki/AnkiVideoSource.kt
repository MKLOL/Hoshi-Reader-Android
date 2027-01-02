package moe.antimony.hoshi.features.anki

import android.content.Context
import moe.sui.anki.AnkiFieldMapper

/** A lookup carries a reference to the paused cue. Only mining requests actual media. */
interface AnkiVideoSource {
    fun attempted() {}
    fun failed() {}
    /** Every [attempted] card ends here, whether it was added or not. */
    fun finished() {}
    fun pronounced(automatic: Boolean) {}
    suspend fun isCurrent(): Boolean
    fun fields(): AnkiVideoFields
    fun studyFields(matched: String, sentenceOffset: Int?): AnkiVideoFields = fields()
    suspend fun frameJpeg(): ByteArray?
    suspend fun sentenceAudio(context: Context): ByteArray?
    suspend fun didMine()
}

/** Caption text is plain text. Title, readings and translation are already safe for Anki HTML. */
data class AnkiVideoFields(
    val sentence: String,
    val sourceTitle: String,
    val readings: String,
    val translation: String,
    val picture: String? = null,
) {
    internal fun highlight(matched: String, offset: Int?): String {
        if (matched.isBlank()) return sentence.ankiVideoText()
        val i = offset?.takeIf { sentence.startsWith(matched, it) } ?: sentence.indexOf(matched)
        if (i < 0) return sentence.ankiVideoText()
        return sentence.substring(0, i).ankiVideoText() + "<b>" + matched.ankiVideoText() + "</b>" +
            sentence.substring(i + matched.length).ankiVideoText()
    }
}

/** Never treat markup from a third-party subtitle as HTML in the recipient's deck. */
internal fun String.ankiVideoText(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&#39;").replace("[", "&#91;")
    .replace("\r\n", "\n").replace("\n", "<br>")

/** Resolve defaults for this card only. A custom template, including an explicitly cleared
 *  field, always wins and the saved mapping is never mutated. */
internal fun AnkiNoteType.videoMappings(
    configured: Map<String, String>, hasTranslation: Boolean,
): Map<String, String> {
    if (configured.isEmpty()) return configured
    val defaults = AnkiFieldMapper.automaticMappings(name, fields)
    val comparable = configured.mapValues { (field, template) ->
        if (template.trim() == "{video-screenshot}" && defaults[field] == "{book-cover}") "{book-cover}" else template
    }
    if (name == "Basic" && fields == listOf("Front", "Back")) {
        val audio = defaults + ("Back" to "{reading}<br>{glossary}{audio}{sasayaki-audio}")
        if (configured == defaults || configured == audio) {
            return audio + ("Back" to audio.getValue("Back") + "<br>{video-screenshot}")
        }
    }
    if (comparable != defaults) return configured
    if (name == "Seiun Audio" && fields == listOf("Word", "Reading", "Meaning", "Sentence", "Word Audio", "Sentence Audio")) {
        return configured + ("Sentence" to "{sentence}<br>{video-screenshot}")
    }
    if (!isLapis()) return configured
    fun field(role: String) = fields.firstOrNull { AnkiFieldMapper.role(it) == role }
    return configured.toMutableMap().apply {
        field("SentenceFurigana")?.let { put(it, "{sentence-furigana}") }
        if (hasTranslation) {
            val translation = field("SentenceTranslation")
            if (translation != null) put(translation, "{sentence-translation}")
            else field("Glossary")?.let { put(it, "{glossary}<br><b>Sentence translation</b><br>{sentence-translation}") }
        }
    }
}
