package moe.antimony.hoshi.features.anki

import java.util.Base64
import moe.antimony.hoshi.R
import moe.sui.anki.StudyNote as CoreStudyNote
import moe.sui.booksync.STUDY_PICTURE_BYTES
import moe.sui.booksync.STUDY_SOUND_BYTES
import moe.sui.booksync.StudyAttachment
import moe.sui.booksync.StudyRecord
import moe.sui.booksync.studyNoteId

internal class StudySaveFailure(val resource: Int = R.string.study_card_failed) : Exception()

internal val AnkiSettings.studyDeck get() = selectedDeckName.orEmpty().ifBlank { "Mining" }

internal fun studyNote(
    payload: AnkiMiningPayload, context: AnkiMiningContext, settings: AnkiSettings,
    video: AnkiVideoFields?, picture: ByteArray?, sentenceAudio: ByteArray?, wordAudio: ByteArray?,
    preview: Boolean = false,
): StudyRecord {
    val word = CoreStudyNote.normalize(payload.expression)
    val id = studyNoteId(word)
    val media = mutableListOf<StudyAttachment>()
    fun attach(label: String, data: ByteArray?, image: Boolean = false): String {
        if (data == null) return ""
        if (data.size !in 1..(if (image) STUDY_PICTURE_BYTES else STUDY_SOUND_BYTES)) throw StudySaveFailure()
        val name = "seiun_" + id + "_" + label + if (image) ".jpg" else ".m4a"
        media += StudyAttachment(name, if (image) "image/jpeg" else "audio/mp4", Base64.getEncoder().encodeToString(data))
        return if (image) "<img src=\"$name\">" else "[sound:$name]"
    }
    if (!preview && video != null && picture == null) throw StudySaveFailure(R.string.anki_video_frame_failed)
    if (!preview && video != null && sentenceAudio == null) throw StudySaveFailure(R.string.study_card_video_audio_failed)
    if (context.mangaBubble != null && picture == null) throw StudySaveFailure(R.string.study_card_manga_failed)
    val selection = payload.popupSelectionText.takeIf { it.isNotBlank() }?.ankiVideoText().orEmpty()
    val meaning = selection.ifBlank {
        AnkiHandlebarRenderer.render("{selected-glossary}", payload, context)
            .ifBlank { payload.glossaryFirst }.ifBlank { payload.glossary }
    }
    val fields = linkedMapOf(
        "Expression" to word.ankiVideoText(),
        "ExpressionReading" to payload.reading.ankiVideoText(),
        "ExpressionFurigana" to payload.furiganaPlain.ankiVideoText(),
        "Glossary" to payload.glossary.ifBlank { payload.glossaryFirst },
        "MainDefinition" to meaning,
        "SelectionText" to selection,
        "Sentence" to AnkiHandlebarRenderer.render("{sentence}", payload, context.copy(videoFields = video)),
        "SentenceFurigana" to video?.readings.orEmpty(),
        "SentenceTranslation" to video?.translation.orEmpty(),
        "DocumentTitle" to (video?.sourceTitle ?: context.documentTitle.orEmpty().ankiVideoText()),
        "Picture" to attach("picture", picture, image = true),
        "SentenceAudio" to attach("sentence", sentenceAudio),
        "ExpressionAudio" to attach("word", wordAudio),
        "PitchPosition" to payload.pitchPositions,
        "Frequency" to payload.frequenciesHtml,
    ).filterValues { it.isNotBlank() }
    return StudyRecord(
        v = 1, id = id, created = System.currentTimeMillis(),
        deck = settings.studyDeck,
        model = "Seiun",
        source = when {
            video != null -> "video"
            context.mangaBubble != null -> "manga"
            else -> "reader"
        },
        word = word, reading = payload.reading,
        meaning = meaning,
        sentence = video?.sentence ?: context.sentence, fields = fields, media = media,
    )
}
