package moe.antimony.hoshi.features.video

import android.content.Context
import android.media.MediaMetadataRetriever
import java.io.FileInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.*
import moe.antimony.hoshi.features.sync.http.CardDestination
import moe.antimony.hoshi.features.sync.http.UnresolvedCardDestination
import moe.sui.booksync.DuplicateStudyWord

/** Read the middle of this *cue*, including delay, never a frame from the current playback cursor. */
internal fun SavedSubtitle.picture(context: Context, movie: VideoMovie): ByteArray? {
    if (movie.id != movieId || range == null) return null
    val stream = if (movie.externalUri != null) context.checkedVideoStream(movie.playbackUri(), movie.id)
        else FileInputStream(movie.file)
    return stream.use { input ->
        if (movie.externalUri == null && VideoFormats.movieId(input.channel) != movie.id) return@use null
        val source = MediaMetadataRetriever()
        try {
            source.setDataSource(input.fd)
            val frame = source.getScaledFrameAtTime(midpoint * 1000L, MediaMetadataRetriever.OPTION_CLOSEST,
                1280, 1280) ?: return@use null
            try { frame.videoJpeg() } finally { frame.recycle() }
        } finally { source.release() }
    }
}

internal fun SavedSubtitle.videoFields(word: SavedWord): AnkiVideoFields {
    val sentence = videoCaptionSentence(cue)
    return AnkiVideoFields(
        sentence.text, title.ankiVideoText() + " · " + videoTime(start),
        sentence.withVideoReadings().ankiReadings(word.matched, word.offset),
        ankiTranslation(cue.translation.orEmpty()),
    )
}

internal fun HoshiAppContainer.videoDestinations() =
    httpSyncSettingsRepository.namedCardDestination.combine(ankiRepository.settings) { (account, name), settings ->
        VideoDestination(account, settings, name)
    }

internal data class VideoDestination(
    val account: CardDestination, val settings: AnkiSettings, val username: String? = null,
) {
    // Bind a queued word to the selected library and deck without saving a URL or credentials.
    val key: String by lazy {
        val parts = if (account.useBookSync) listOf("sync", account.activeAccount, settings.studyDeck) else
            listOf(settings.backendKind.name, settings.ankiConnectUrl.takeIf { settings.backendKind == AnkiBackendKind.AnkiConnect },
                settings.selectedDeckId?.toString(), settings.selectedDeckName, settings.selectedNoteTypeId?.toString(),
                settings.selectedNoteTypeName)
        grammarDigest(parts.joinToString("") { part -> if (part == null) "-" else "${part.length}:$part" }.encodeToByteArray())
    }

    fun needsRetarget(items: List<VideoMark>) = items.any { it.destination != key }

    val problem: Int? get() {
        if (account.needsChoice) return R.string.study_card_choose
        if (account.useBookSync) return if (account.activeAccount == null) R.string.study_card_choose else null
        val type = settings.findSelectedNoteType(settings.availableNoteTypes) ?: return R.string.anki_not_set_up
        if (settings.needsNoteTypeConfirmation || settings.needsDeckSelection || settings.catalogBeforeSwitch != null ||
            settings.findSelectedDeck(settings.availableDecks) == null || settings.missingFirstField(type)
        ) return R.string.anki_not_set_up
        val fields = type.videoMappings(settings.fieldMappings.filterKeys { it in type.fields }, true)
        if (!fields.referencesAnkiHandlebar("{sasayaki-audio}") ||
            !(fields.referencesAnkiHandlebar("{video-screenshot}") || fields.referencesAnkiHandlebar("{book-cover}"))
        ) return R.string.video_batch_mapping
        return null
    }
    val ready get() = problem == null
}

/** Preserve the same destination, dictionary fields, audio track, clip and frame as the preview.
 * Only the application-owned batch calls this, on the IO dispatcher. */
internal suspend fun exportVideoMark(
    context: Context, repository: AnkiRepository, destination: VideoDestination, movies: List<VideoMovie>,
    mark: VideoMark, raw: String,
): VideoCardResult {
    return videoSubmission { submitted, receipt ->
        val word = mark.word ?: return@videoSubmission
        val line = mark.subtitle
        val movie = movies.firstOrNull { it.id == line.movieId && it.playable } ?: return@videoSubmission
        if (!line.hasAudio) return@videoSubmission
        val range = line.range ?: return@videoSubmission
        suspend fun current() = repository.cardDestination.first() == destination.account &&
            repository.settings.first() == destination.settings
        if (!current() || !destination.ready) return@videoSubmission
        val fields = line.videoFields(word)
        val payload = AnkiMiningPayload.fromJson(raw)
        if (payload.expression != word.expression || payload.matched != word.matched || payload.reading != word.reading ||
            !fields.sentence.startsWith(word.matched, word.offset)) return@videoSubmission
        val source = object : AnkiVideoSource {
            override suspend fun isCurrent() = current()
            override fun fields() = fields
            override suspend fun frameJpeg() = line.picture(context, movie)
            override suspend fun sentenceAudio(context: Context) =
                exportVideoAudio(context, movie.playbackUri(), range, line.audio, line.trackCount, line.language,
                    movie.id.takeIf { movie.externalUri != null }, minOf(line.cue.endMs + line.delay, range.endMs) - range.startMs)
            override suspend fun didMine() = Unit
        }
        val settings = destination.settings
        repository.mineEntry(raw, AnkiMiningContext(fields.sentence, line.title,
            sentenceOffset = word.offset, videoMining = source), settings.availableDecks, settings.availableNoteTypes,
            expectedAccount = destination.account.activeAccount,
            batchSubmitted = submitted, batchReceipt = receipt)
    }
}

/** A backend can return false after a dropped reply or throw on sync *after* a successful add.
 * Only a durable outbox receipt or positive note acknowledgement resolves an attempt. */
internal suspend fun videoSubmission(
    submit: suspend (beforeAdd: () -> Unit, received: (Boolean) -> Unit) -> Unit,
): VideoCardResult {
    var submitted = false
    var receipt: VideoCardResult? = null
    fun outcome() = receipt ?: if (submitted) VideoCardResult.Unconfirmed else VideoCardResult.Failed
    return try {
        submit({ submitted = true }, { receipt = if (it) VideoCardResult.Added else VideoCardResult.Offline })
        outcome()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: DuplicateAnkiNote) {
        VideoCardResult.Failed
    } catch (_: DuplicateStudyWord) {
        VideoCardResult.Failed
    } catch (_: UnresolvedCardDestination) {
        VideoCardResult.Failed
    } catch (_: StudySaveFailure) {
        VideoCardResult.Failed
    } catch (_: Exception) {
        // A dropped reply is never evidence that the note was rejected. Force sync can fail *after* addNote.
        outcome()
    }
}
