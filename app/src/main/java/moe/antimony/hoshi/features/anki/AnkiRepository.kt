package moe.antimony.hoshi.features.anki

import moe.antimony.hoshi.features.audio.AudioRequestHandler
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.readRemoteAudio
import moe.antimony.hoshi.features.audio.audioSettingsRepository
import android.content.Context
import android.util.Log
import androidx.core.content.FileProvider
import de.manhhao.hoshi.HoshiDicts
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audio.LocalAudioFile
import moe.antimony.hoshi.features.audio.LocalAudioRepository
import moe.antimony.hoshi.features.audio.LocalAudioResolver
import moe.antimony.hoshi.ui.UiText
import java.io.File
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import moe.antimony.hoshi.features.sync.http.CardDestination
import moe.antimony.hoshi.features.sync.http.HttpSyncBackgroundSync
import moe.antimony.hoshi.features.sync.http.HttpSyncNetwork
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.http.UnresolvedCardDestination
import moe.sui.booksync.BookSyncMining
import moe.sui.booksync.DuplicateStudyWord
import moe.sui.booksync.StudyOutbox
import moe.sui.booksync.StudyConflict
import moe.sui.booksync.StudyPending
import kotlinx.coroutines.withContext

private class AnkiVideoFrameFailure : Exception()

class AnkiRepository(
    private val context: Context,
    private val backend: AnkiBackend,
    private val settingsRepository: AnkiSettingsRepository,
    private val localAudioRepository: LocalAudioRepository = LocalAudioRepository.fromContext(context),
    private val ankiConnectBackendFactory: (String) -> AnkiBackend = { endpoint -> AnkiConnectBackend(endpoint) },
    private val loadDictionaryMedia: (DictionaryMedia) -> ByteArray? = { media ->
        HoshiDicts.getMediaFile(HoshiDicts.lookupObject, media.dictionary, media.path)
    },
    private val loadAudioSettings: suspend () -> AudioSettings = { context.audioSettingsRepository().settings.first() },
    private val findWordAudio: (AudioSettings, term: String, reading: String) -> String? = { settings, term, reading ->
        AudioRequestHandler(localAudioRepository, settings = { settings }).findWordAudio(term, reading)
    },
    private val synthesizeWord: suspend (String) -> ByteArray? = { japaneseWordAudio(context, it) },
    private val validRecording: (ByteArray) -> Boolean = ::hasAudioSample,
    private val bookSync: HttpSyncSettingsRepository? = null,
    private val studyClient: suspend () -> HttpSyncKvTransport? = { bookSync?.currentStudyTransport() },
    private val networkPresent: () -> Boolean = { HttpSyncBackgroundSync.currentNetwork(context) != HttpSyncNetwork.None },
    private val requestStudyFlush: () -> Unit = { StudyOutboxWorker.schedule(context) },
    private val onQueuedBatchDelivery: suspend () -> Unit = {},
    private val showMessage: (UiText) -> Unit = {},
) {
    val settings: Flow<AnkiSettings> = settingsRepository.settings
    val cardDestination = bookSync?.cardDestination ?: flowOf(CardDestination())

    suspend fun setCardDestination(account: String, useBookSync: Boolean) {
        try {
            bookSync?.setCardDestination(account, useBookSync)
        } catch (_: java.io.IOException) {
            showMessage(UiText.Resource(R.string.study_card_destination_failed))
        }
    }

    private val study = BookSyncMining()
    private val studyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outbox by lazy { StudyOutbox(context.noBackupFilesDir.resolve("study-outbox"), study, onQueuedBatchDelivery) }

    private val retryingAccounts = MutableStateFlow(emptySet<String>())
    internal val studyUploads by lazy {
        cardDestination.combine(outbox.changes) { destination, _ ->
            val account = destination.account
            val pending = account?.let { outbox.status(it, includeWords = true) } ?: StudyPending()
            account to pending
        }.flowOn(Dispatchers.IO).combine(retryingAccounts) { (account, pending), retrying ->
            StudyUploadState(account, pending, account != null && account in retrying)
        }
    }

    internal val pendingStudyCards get() = studyUploads.map { it.pending }

    internal fun discardStudyDuplicate(account: String, item: StudyConflict) {
        studyScope.launch {
            try {
                if (cardDestination.first().account != account) return@launch
                if (outbox.discardConflict(account, item)) return@launch
            } catch (_: java.io.IOException) {
                // If the current account cannot be verified, leave the copy alone.
            }
            withContext(Dispatchers.Main.immediate) {
                showMessage(UiText.Resource(R.string.study_discard_failed))
            }
        }
    }

    // Finish an explicit retry even if the user closes the status row.
    internal fun retryStudyCards(account: String) {
        // Coalesce double taps per library. A second login can still request its own retry.
        if (account in retryingAccounts.getAndUpdate { it + account }) return
        studyScope.launch {
            try {
                val message = when {
                    !flushStudyCards(retryForAccount = account) -> R.string.study_upload_retry_later
                    outbox.status(account).conflicts > 0 -> R.string.study_retry_duplicates
                    else -> return@launch
                }
                if (cardDestination.first().account == account) {
                    withContext(Dispatchers.Main.immediate) { showMessage(UiText.Resource(message)) }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                scheduleStudyFlush()
            } finally {
                retryingAccounts.update { it - account }
            }
        }
    }

    /** Also covers process death between committing the file and requesting a worker. */
    internal suspend fun recoverStudyCards(
        currentTransport: suspend () -> HttpSyncKvTransport? = { bookSync?.currentTransport() },
    ) {
        cardDestination.map { it.account }.distinctUntilChanged().collect { account ->
            if (account == null || outbox.status(account).queued == 0) return@collect
            // A previously backed-off worker can belong to another login. Drain this
            // account immediately without retrying conflicts or cancelling an active PUT.
            val drained = try {
                val client = if (networkPresent()) currentTransport() else null
                client != null && client.cacheIdentity == account && outbox.flush(client)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!drained) scheduleStudyFlush()
        }
    }

    private fun scheduleStudyFlush() {
        // A work scheduler outage must never turn a durable save into a failed tap.
        runCatching { requestStudyFlush() }
    }

    /** Destination switches affect future taps. Outstanding cards stay with their original library. */
    internal suspend fun flushStudyCards(retryForAccount: String? = null): Boolean = withContext(Dispatchers.IO) {
        val transport = bookSync?.currentTransport() ?: return@withContext true
        if (retryForAccount != null && retryForAccount != transport.cacheIdentity) return@withContext true
        val done = outbox.flush(transport, retryConflicts = retryForAccount != null)
        if (!done && retryForAccount != null) scheduleStudyFlush()
        done
    }

    suspend fun updateSettings(transform: (AnkiSettings) -> AnkiSettings) {
        settingsRepository.update(transform)
    }

    fun isAnkiDroidAvailable(): Boolean = backend.isAvailable()

    suspend fun fetchConfiguration(): AnkiFetchResult = withContext(Dispatchers.IO) {
        val currentSettings = settings.first()
        val activeBackend = activeBackendOrError(currentSettings).getOrElse { error ->
            return@withContext AnkiFetchResult.Error(
                error.message?.let(UiText::Literal) ?: UiText.Resource(R.string.anki_fetch_configure_failed),
            )
        }
        val fetched = runCatching {
            if (!activeBackend.isAvailable()) {
                return@withContext AnkiFetchResult.Error(
                    message = if (currentSettings.backendKind == AnkiBackendKind.AnkiDroid) {
                        UiText.Resource(AnkiFetchFailure.ApiUnavailable.userMessageRes)
                    } else {
                        UiText.Resource(R.string.anki_fetch_connect_ankiconnect_failed)
                    },
                    failure = if (currentSettings.backendKind == AnkiBackendKind.AnkiDroid) {
                        AnkiFetchFailure.ApiUnavailable
                    } else {
                        null
                    },
                )
            }
            activeBackend.fetchDecks() to activeBackend.fetchNoteTypes()
        }.getOrElse { error ->
            if (error is AnkiFetchException) {
                logAnkiFetchFailure("Unable to fetch Anki configuration: ${error.failure}", error)
                return@withContext AnkiFetchResult.Error(
                    message = if (error.message != error.failure.userMessage) {
                        UiText.Literal(error.message ?: error.failure.userMessage)
                    } else if (
                        currentSettings.backendKind == AnkiBackendKind.AnkiConnect &&
                        error.failure == AnkiFetchFailure.ProviderFailure
                    ) {
                        UiText.Resource(R.string.anki_fetch_ankiconnect_provider_failure)
                    } else {
                        UiText.Resource(error.failure.userMessageRes)
                    },
                    failure = error.failure,
                )
            }
            logAnkiFetchFailure("Unable to fetch Anki configuration.", error)
            return@withContext AnkiFetchResult.Error(
                if (currentSettings.backendKind == AnkiBackendKind.AnkiDroid) {
                    UiText.Resource(AnkiFetchFailure.ProviderFailure.userMessageRes)
                } else {
                    error.message?.let(UiText::Literal)
                        ?: UiText.Resource(R.string.anki_fetch_ankiconnect_provider_failure)
                },
            )
        }
        val (decks, noteTypes) = fetched
        if (decks.isEmpty()) {
            return@withContext AnkiFetchResult.Error(
                if (currentSettings.backendKind == AnkiBackendKind.AnkiDroid) {
                    UiText.Resource(R.string.anki_fetch_no_ankidroid_decks)
                } else {
                    UiText.Resource(R.string.anki_fetch_no_ankiconnect_decks)
                },
            )
        }
        if (noteTypes.isEmpty()) {
            return@withContext AnkiFetchResult.Error(
                if (currentSettings.backendKind == AnkiBackendKind.AnkiDroid) {
                    UiText.Resource(R.string.anki_fetch_no_ankidroid_note_types)
                } else {
                    UiText.Resource(R.string.anki_fetch_no_ankiconnect_note_types)
                },
            )
        }
        var applied = false
        settingsRepository.update { current ->
            // A slow response must never replace the next provider's saved settings.
            applied = current.sameProviderAs(currentSettings)
            if (!applied) return@update current
            val selectedDeck = selectDeckAfterFetch(decks, current)
            current.copy(availableDecks = decks, availableNoteTypes = noteTypes, catalogBeforeSwitch = null)
                .selectDeck(selectedDeck)
        }
        if (applied) AnkiFetchResult.Success(decks, noteTypes) else AnkiFetchResult.Superseded
    }

    suspend fun pingAnkiConnect(): AnkiConnectConnectionResult = withContext(Dispatchers.IO) {
        val currentSettings = settings.first()
        val endpoint = runCatching {
            AnkiConnectUrlValidator.requireValidEndpoint(currentSettings.ankiConnectUrl).toString()
        }.getOrElse { error ->
            return@withContext AnkiConnectConnectionResult.Error(
                error.message?.let(UiText::Literal) ?: UiText.Resource(R.string.anki_connect_invalid_url),
            )
        }
        if (ankiConnectBackendFactory(endpoint).isAvailable()) {
            AnkiConnectConnectionResult.Connected
        } else {
            AnkiConnectConnectionResult.Error(UiText.Resource(R.string.anki_fetch_connect_ankiconnect_failed))
        }
    }

    suspend fun mineEntry(
        rawPayload: String,
        context: AnkiMiningContext,
        decks: List<AnkiDeck>,
        noteTypes: List<AnkiNoteType>,
        expectedAccount: String? = null,
        batchSubmitted: (() -> Unit)? = null,
        batchReceipt: ((uploaded: Boolean, missingPronunciation: Boolean) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val settings = settings.first()
        val client = studyClient()
        // An account change or a late /me response must never silently redirect a tap in either direction.
        if (client?.cacheIdentity != expectedAccount) throw StudySaveFailure(R.string.study_card_destination_changed)
        if (client != null) return@withContext mineIntoStudy(client, AnkiMiningPayload.fromJson(rawPayload), context, settings, batchSubmitted, batchReceipt)
        if (settings.needsNoteTypeConfirmation || settings.catalogBeforeSwitch != null) return@withContext false
        val activeBackend = activeBackendOrError(settings).getOrElse { return@withContext false }
        val availableDecks = decks.ifEmpty { activeBackend.fetchDecks() }
        val availableNoteTypes = noteTypes.ifEmpty { activeBackend.fetchNoteTypes() }
        val deck = settings.findSelectedDeck(availableDecks) ?: return@withContext false
        val noteType = settings.findSelectedNoteType(availableNoteTypes) ?: return@withContext false
        if (settings.missingFirstField(noteType)) return@withContext false
        val configured = settings.fieldMappings.filterKeys { it in noteType.fields }
        val payload = runCatching { AnkiMiningPayload.fromJson(rawPayload) }.getOrNull()
            ?: return@withContext false
        val source = context.videoMining
        suspend fun stillCurrent() = source == null ||
            (source.isCurrent() && this@AnkiRepository.settings.first() == settings)
        if (!stillCurrent()) return@withContext false
        val video = source?.fields()
        val fieldMappings = if (video != null) noteType.videoMappings(configured, video.translation.isNotBlank())
            else configured
        val needsCover = fieldMappings.referencesAnkiHandlebar("{book-cover}")
        val needsSasayakiAudio = fieldMappings.referencesAnkiHandlebar("{sasayaki-audio}")
        val needsAudio = fieldMappings.referencesAnkiHandlebar("{audio}")
        val needsFrame = source != null && (needsCover || fieldMappings.referencesAnkiHandlebar("{video-screenshot}"))
        // Get a paused frame before any slow operations. Never attach another cue's media
        // or send it to a different provider after switching settings.
        val frame = if (needsFrame) source?.frameJpeg()?.takeIf { it.isNotEmpty() } ?: throw AnkiVideoFrameFailure() else null
        val clip = if (needsSasayakiAudio) source?.sentenceAudio(this@AnkiRepository.context)?.takeIf { it.isNotEmpty() } else null
        if (!stillCurrent()) return@withContext false
        val picture = frame?.let {
            addMediaBytes(it, "seiun_frame_${sha1Hex(it)}.jpg", "image/jpeg", activeBackend, settings.backendKind)
                ?.takeIf(String::isNotBlank) ?: return@withContext false // Anki refused it. Another frame would not help.
        }
        val sentenceAudio = clip?.let {
            addMediaBytes(it, "seiun_sentence_${sha1Hex(it)}.m4a", "audio/mp4", activeBackend, settings.backendKind)
        }
        if (batchReceipt != null && source != null && (picture.isNullOrBlank() || sentenceAudio.isNullOrBlank())) {
            return@withContext false
        }
        val mediaContext = AnkiMiningContext(
            sentence = context.sentence,
            documentTitle = video?.sourceTitle ?: context.documentTitle,
            coverPath = if (source != null) picture else context.coverPath?.takeIf { needsCover }?.let {
                addHashedMediaFile(it, "hoshi_cover", activeBackend, settings.backendKind)
            },
            sasayakiAudioPath = if (source != null) sentenceAudio else context.sasayakiAudioPath?.takeIf { needsSasayakiAudio }?.let {
                addHashedMediaFile(it, "hoshi_sasayaki", activeBackend, settings.backendKind)
            },
            sentenceOffset = context.sentenceOffset,
            videoFields = video?.copy(picture = picture),
        )
        // A link can be missing when the user taps + before the card finishes looking for audio.
        val audioSettings = if (!needsAudio) null else try {
            loadAudioSettings()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Never use an unconfigured provider. A note with just its text is still useful.
            null
        }
        val wantsVoice = needsAudio && (source != null || payload.audio.isNotBlank() ||
            audioSettings == null || audioSettings.audioSources.any { it.isEnabled })
        val mediaPayload = payload.copy(
            audio = if (wantsVoice && audioSettings != null) {
                val reading = payload.reading.ifBlank { payload.expression }
                val sources = audioSettings.audioSources.filter { it.isEnabled }
                val urls = sequence {
                    if (payload.audio.isNotBlank()) yield(payload.audio)
                    if (payload.audio.isBlank() || sources.size > 1) {
                        for (provider in sources) {
                            val settingsForSource = audioSettings.copy(audioSources = listOf(provider))
                            runCatching { findWordAudio(settingsForSource, payload.expression, reading) }.getOrNull()
                                ?.takeIf(String::isNotBlank)?.let { yield(it) }
                        }
                    }
                }
                urls.distinct().firstNotNullOfOrNull { url ->
                    addRemoteAudio(url, audioSettings, activeBackend, settings.backendKind)?.takeIf(String::isNotBlank)
                } ?: pronunciationText(payload.expression, payload.reading)?.let { synthesizeWord(it) }?.let {
                    addMediaBytes(it, "seiun_voice_${sha1Hex(it)}.wav", "audio/wav", activeBackend, settings.backendKind)
                }.orEmpty()
            } else "",
        )
        val dictionaryMediaTags = payload.dictionaryMedia.associate { media ->
            media.filename to addDictionaryMedia(media, activeBackend, settings.backendKind).orEmpty()
        }.filterValues { it.isNotBlank() }
        val fields = fieldMappings.mapValues { (_, template) ->
            dictionaryMediaTags.entries.fold(
                AnkiHandlebarRenderer.render(template, mediaPayload, mediaContext),
            ) { value, (filename, tag) -> value.replace(filename, tag) }
                .let(::normalizeAnkiDictionaryHtml)
        }.filterValues { it.isNotBlank() }

        // A configured template may still render empty, e.g. a missing reading or audio clip.
        if (fields[noteType.fields.first()].isNullOrBlank() || !stillCurrent()) return@withContext false
        val added = activeBackend.addNote(
            deck = deck,
            noteType = noteType,
            fieldsByName = fields,
            tags = settings.tags.split(Regex("\\s+")).filter { it.isNotBlank() }.toSet(),
            allowDupes = settings.allowDupes,
            duplicateScope = settings.duplicateScope,
            checkDuplicatesAcrossAllModels = settings.checkDuplicatesAcrossAllModels,
            beforeWrite = batchSubmitted,
        )
        if (added) {
            batchReceipt?.invoke(true, wantsVoice && mediaPayload.audio.isBlank())
            source?.didMine()
            val wantsSentence = needsSasayakiAudio &&
                (source != null || context.sasayakiAudioRequested || context.sasayakiAudioPath != null)
            if (batchReceipt == null && (wantsSentence && mediaContext.sasayakiAudioPath.isNullOrBlank() ||
                wantsVoice && mediaPayload.audio.isBlank())) {
                withContext(Dispatchers.Main.immediate) {
                    showMessage(UiText.Resource(R.string.anki_video_audio_missing))
                }
            }
            when (settings.backendKind) {
                AnkiBackendKind.AnkiConnect -> if (settings.ankiConnectForceSync) activeBackend.sync()
                AnkiBackendKind.AnkiDroid -> if (settings.ankiDroidForceSync) activeBackend.sync()
            }
        }
        added
    }

    private suspend fun mineIntoStudy(
        client: HttpSyncKvTransport,
        payload: AnkiMiningPayload,
        selection: AnkiMiningContext,
        settings: AnkiSettings,
        batchSubmitted: (() -> Unit)?,
        batchReceipt: ((Boolean, Boolean) -> Unit)?,
    ): Boolean {
        val source = selection.videoMining
        suspend fun checkCurrent() {
            if (source != null && !source.isCurrent()) throw StudySaveFailure(R.string.anki_video_frame_failed)
        }
        checkCurrent()
        // Freeze the actual player frame before audio resolution or a network lookup. The
        // video source pins cue, delay, revision and language for the entire operation.
        val picture = when {
            source != null -> source.frameJpeg()?.let(::studyFrame) ?: throw StudySaveFailure(R.string.anki_video_frame_failed)
            selection.mangaBubble != null -> selection.mangaBubble.invoke() ?: throw StudySaveFailure(R.string.study_card_manga_failed)
            else -> null
        }
        checkCurrent()
        val video = source?.studyFields(payload.matched, selection.sentenceOffset)
        val clip = if (source != null) source.sentenceAudio(context) else {
            selection.sasayakiAudioPath?.let(::File)?.takeIf { it.isFile && it.length() in 1L..8_388_608L }?.readBytes()
        }
        val sentenceAudio = clip?.let { compactStudyAudio(context, it) }
        if (source != null && sentenceAudio == null) throw StudySaveFailure(R.string.study_card_video_audio_failed)
        checkCurrent()
        val online = networkPresent()
        val wordAudio = boundedStudyPronunciation(payload, online)
        val note = studyNote(payload, selection, settings, video, picture, sentenceAudio, wordAudio)
        checkCurrent()
        var durable = false
        val uploaded = try {
            outbox.add(client, note, tryNow = online, batch = batchReceipt != null) {
                durable = true
                batchSubmitted?.invoke()
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // A popup can disappear after persist but before the first server reply.
            if (durable) scheduleStudyFlush()
            throw cancelled
        }
        batchReceipt?.invoke(uploaded, wordAudio == null)
        if (!uploaded) scheduleStudyFlush()
        source?.didMine()
        if (batchReceipt != null) return true
        val missing = wordAudio == null || (selection.sasayakiAudioRequested && sentenceAudio == null)
        val message = when {
            !uploaded && missing -> R.string.study_card_queued_missing
            !uploaded -> R.string.study_card_queued
            missing -> R.string.study_card_saved_missing
            else -> R.string.study_card_saved
        }
        withContext(Dispatchers.Main.immediate) { showMessage(UiText.Resource(message)) }
        return true
    }

    /** Synchronous DNS or HTTP may outlive cancellation. Give local files and offline
     * synthesis their own bounded attempt only if the online attempt actually timed out. */
    private suspend fun boundedStudyPronunciation(payload: AnkiMiningPayload, online: Boolean): ByteArray? {
        for (allowNetwork in if (online) listOf(true, false) else listOf(false)) {
            val recording = studyScope.async { studyPronunciation(payload, allowNetwork) }
            var audio: ByteArray? = null
            try {
                val completed = withTimeoutOrNull(1_800L) { audio = recording.await() }
                if (completed != null) return audio
            } finally {
                recording.cancel()
            }
        }
        return null
    }

    private suspend fun studyPronunciation(payload: AnkiMiningPayload, online: Boolean): ByteArray? =
        try {
            val audio = loadAudioSettings()
            val job = currentCoroutineContext()
            val reading = payload.reading.ifBlank { payload.expression }
            val urls = sequence {
                if (payload.audio.isNotBlank() && (online || LocalAudioResolver.parseAudioUrl(payload.audio) != null)) {
                    yield(payload.audio)
                }
                for (provider in audio.audioSources.filter { it.isEnabled }) {
                    job.ensureActive()
                    if (!online && provider != AudioSettings.LocalAudioSource) continue
                    val single = audio.copy(audioSources = listOf(provider))
                    runCatching { findWordAudio(single, payload.expression, reading) }.getOrNull()
                        ?.takeIf(String::isNotBlank)?.let { yield(it) }
                }
            }
            var recorded: ByteArray? = null
            for (url in urls.distinct()) {
                job.ensureActive()
                if (!online && LocalAudioResolver.parseAudioUrl(url) == null) continue
                val data = runCatching {
                    readAnkiAudioBytes(url, localAudioRepository::loadAudio, audio::readRemoteAudio)
                }.getOrNull() ?: continue
                job.ensureActive()
                recorded = compactStudyAudio(context, data)
                if (recorded != null) break
            }
            job.ensureActive()
            recorded ?: pronunciationText(payload.expression, payload.reading)?.let { synthesizeWord(it) }
                ?.let { compactStudyAudio(context, it) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    /** Tells the user why [mineEntry] added nothing. The card itself only offers its button again. */
    suspend fun reportMiningFailure(error: Throwable?) {
        val message = withContext(Dispatchers.IO) {
            if (error is UnresolvedCardDestination) return@withContext R.string.study_card_choose
            if (error is DuplicateStudyWord) return@withContext R.string.study_card_duplicate
            if (error is StudySaveFailure) return@withContext error.resource
            if (cardDestination.first().useBookSync) return@withContext R.string.study_card_failed
            val settings = settings.first()
            val available = activeBackendOrError(settings).mapCatching { it.isAvailable() }.getOrDefault(false)
            when {
                error is AnkiVideoFrameFailure -> R.string.anki_video_frame_failed
                !available && settings.backendKind == AnkiBackendKind.AnkiConnect -> R.string.anki_fetch_connect_ankiconnect_failed
                !available -> AnkiFetchFailure.ApiUnavailable.userMessageRes
                error is AnkiFetchException -> error.failure.userMessageRes
                settings.selectedDeckId == null || settings.selectedNoteTypeId == null ||
                    settings.needsNoteTypeConfirmation || settings.catalogBeforeSwitch != null -> R.string.anki_not_set_up
                settings.findSelectedNoteType(settings.availableNoteTypes)?.let(settings::missingFirstField) == true ->
                    R.string.anki_first_field_required
                else -> R.string.anki_add_failed
            }
        }
        showMessage(UiText.Resource(message))
    }

    suspend fun isDuplicate(
        expression: String,
        decks: List<AnkiDeck>,
        noteTypes: List<AnkiNoteType>,
    ): Boolean = withContext(Dispatchers.IO) {
        studyClient()?.let { client ->
            if (!networkPresent()) return@withContext false
            return@withContext withTimeoutOrNull(1_500L) { study.isDuplicate(client, expression) } ?: false
        }
        val settings = settings.first()
        if (settings.needsNoteTypeConfirmation || settings.catalogBeforeSwitch != null) return@withContext false
        val activeBackend = activeBackendOrError(settings).getOrElse { return@withContext false }
        val availableNoteTypes = noteTypes.ifEmpty { activeBackend.fetchNoteTypes() }
        val noteType = settings.findSelectedNoteType(availableNoteTypes) ?: return@withContext false
        // The popup knows only the expression. Other templates need the rendered card on Add.
        val firstField = noteType.fields.firstOrNull() ?: return@withContext false
        if (settings.fieldMappings[firstField] != "{expression}") return@withContext false
        val availableDecks = decks.ifEmpty { activeBackend.fetchDecks() }
        val deck = settings.findSelectedDeck(availableDecks) ?: return@withContext false
        activeBackend.isDuplicate(
            deck = deck,
            noteType = noteType,
            key = expression,
            duplicateScope = settings.duplicateScope,
            checkDuplicatesAcrossAllModels = settings.checkDuplicatesAcrossAllModels,
        )
    }

    private fun addRemoteAudio(url: String, audioSettings: AudioSettings, activeBackend: AnkiBackend, backendKind: AnkiBackendKind): String? =
        runCatching {
            val data = readAnkiAudioBytes(
                url = url,
                readLocalAudio = localAudioRepository::loadAudio,
                readRemoteAudio = audioSettings::readRemoteAudio,
            )?.takeIf { it.isNotEmpty() && validRecording(it) } ?: return null
            val media = ankiAudioMediaFile(url, data)
            addMediaBytes(data, media.preferredName, media.mimeType, activeBackend, backendKind)
        }.getOrNull()

    private fun addDictionaryMedia(media: DictionaryMedia, activeBackend: AnkiBackend, backendKind: AnkiBackendKind): String? =
        runCatching {
            val data = loadDictionaryMedia(media) ?: return null
            val filename = "hoshi_dict_${sha1Hex(data)}.${safeMediaExtension(media.path)}"
            addMediaBytes(data, filename, mimeTypeForPath(media.path), activeBackend, backendKind)
                ?.let(::ankiInlineMediaReference)
        }.onFailure { Log.w(TAG, "Failed to add dictionary media ${media.path}", it) }
            .getOrNull()

    private fun addHashedMediaFile(
        path: String,
        prefix: String,
        activeBackend: AnkiBackend,
        backendKind: AnkiBackendKind,
    ): String? = runCatching {
        val file = File(path).canonicalFile
        if (!file.isFile || listOf(context.filesDir, context.cacheDir).none {
                file.toPath().startsWith(it.canonicalFile.toPath())
            }) return@runCatching null
        val bytes = file.readBytes()
        val filename = "${prefix}_${sha1Hex(bytes)}.${safeMediaExtension(file.name)}"
        addMediaBytes(bytes, filename, mimeTypeForPath(path), activeBackend, backendKind)
    }.getOrNull()

    private fun addMediaBytes(
        bytes: ByteArray,
        preferredName: String,
        mimeType: String,
        activeBackend: AnkiBackend,
        backendKind: AnkiBackendKind,
    ): String? {
        return runCatching {
            if (backendKind == AnkiBackendKind.AnkiConnect) {
                return@runCatching activeBackend.addMediaFromBytes(bytes, preferredName, mimeType)
            }
            val dir = File(context.cacheDir, "anki-media").apply { mkdirs() }
            val file = File.createTempFile("media-", ".${safeMediaExtension(preferredName)}", dir)
            val cleanupLease = moe.antimony.hoshi.features.storage.StorageCleanupWork.hold(file)
            try {
                file.writeBytes(bytes)
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val readGrant = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                context.grantUriPermission("com.ichi2.anki", uri, readGrant)
                try {
                    activeBackend.addMediaFromUri(uri.toString(), preferredName, mimeType)
                } finally {
                    context.revokeUriPermission("com.ichi2.anki", uri, readGrant)
                }
            } finally {
                file.delete()
                cleanupLease.close()
            }
        }
            .onFailure { Log.w(TAG, "Failed to add Anki media $preferredName", it) }
            .getOrNull()
    }

    private fun activeBackendOrError(settings: AnkiSettings): Result<AnkiBackend> =
        when (settings.backendKind) {
            AnkiBackendKind.AnkiDroid -> Result.success(backend)
            AnkiBackendKind.AnkiConnect -> runCatching {
                val endpoint = AnkiConnectUrlValidator.requireValidEndpoint(settings.ankiConnectUrl).toString()
                ankiConnectBackendFactory(endpoint)
            }
        }
}

internal fun safeMediaExtension(path: String): String =
    path.substringAfterLast('.').takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "bin"

internal fun readAnkiAudioBytes(
    url: String,
    readLocalAudio: (LocalAudioFile) -> ByteArray?,
    readRemoteAudio: (String) -> ByteArray?,
): ByteArray? {
    val localFile = LocalAudioResolver.parseAudioUrl(url)
    return if (localFile != null) {
        readLocalAudio(localFile)
    } else {
        readRemoteAudio(url)
    }
}

internal data class AnkiAudioMediaFile(
    val preferredName: String,
    val mimeType: String,
)

internal fun ankiAudioMediaFile(url: String, data: ByteArray): AnkiAudioMediaFile {
    val extension = ankiAudioExtension(url)
    val preferredName = "hoshi_audio_${sha1Hex(data)}.$extension"
    return AnkiAudioMediaFile(
        preferredName = preferredName,
        mimeType = mimeTypeForPath(preferredName),
    )
}

private fun ankiAudioExtension(url: String): String {
    LocalAudioResolver.parseAudioUrl(url)?.file?.let { localFile ->
        LocalAudioResolver.audioExtension(localFile)
            .takeIf(::isSupportedAnkiAudioExtension)
            ?.let { return it }
    }
    return runCatching { URL(url).path }
        .getOrDefault(url.substringBefore('?'))
        .substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
        .takeIf(::isSupportedAnkiAudioExtension)
        ?: "mp3"
}

private fun isSupportedAnkiAudioExtension(extension: String): Boolean =
    extension in setOf("mp3", "opus", "ogg", "aac", "m4a", "wav")

private fun sha1Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-1").digest(data).joinToString("") { "%02x".format(it) }

private const val TAG = "AnkiRepository"

private fun logAnkiFetchFailure(message: String, error: Throwable) {
    runCatching { Log.w(TAG, message, error) }
}

internal fun selectDeckAfterFetch(
    decks: List<AnkiDeck>,
    current: AnkiSettings,
): AnkiDeck? {
    // Only a first setup may choose a destination automatically. A missing deck
    // stays unselected across refreshes, even if a later sync brings it back.
    if (current.needsDeckSelection) return null
    if (current.selectedDeckId != null || current.selectedDeckName != null) {
        return current.findSelectedDeck(decks)
    }
    return decks.firstOrNull { !it.name.equals("Default", ignoreCase = true) } ?: decks.firstOrNull()
}

internal fun selectNoteTypeAfterFetch(
    noteTypes: List<AnkiNoteType>,
    current: AnkiSettings,
): AnkiNoteType =
    current.findSelectedNoteType(noteTypes)
        ?: noteTypes.firstOrNull { it.isLapis() }
        ?: noteTypes.first()

sealed interface AnkiFetchResult {
    data object Superseded : AnkiFetchResult

    data class Success(
        val decks: List<AnkiDeck>,
        val noteTypes: List<AnkiNoteType>,
    ) : AnkiFetchResult

    data class Error(
        val message: UiText,
        val failure: AnkiFetchFailure? = null,
    ) : AnkiFetchResult
}

sealed interface AnkiConnectConnectionResult {
    data object Connected : AnkiConnectConnectionResult
    data class Error(val message: UiText) : AnkiConnectConnectionResult
}

fun mimeTypeForPath(path: String): String =
    when (path.substringAfterLast('.', missingDelimiterValue = "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "opus" -> "audio/ogg"
        "aac" -> "audio/aac"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "avif" -> "image/avif"
        "heic" -> "image/heic"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

internal fun ankiInlineMediaReference(addMediaResult: String): String {
    val imageSrc = Regex("""<img\s+[^>]*src=["']([^"']+)["'][^>]*>""")
        .find(addMediaResult)
        ?.groupValues
        ?.getOrNull(1)
    if (!imageSrc.isNullOrBlank()) return imageSrc
    val soundFile = Regex("""\[sound:([^\]]+)\]""")
        .find(addMediaResult)
        ?.groupValues
        ?.getOrNull(1)
    return soundFile ?: addMediaResult
}

internal fun normalizeAnkiDictionaryHtml(value: String): String {
    if (!value.contains("data-sc-img") || !value.contains("gloss-image")) return value
    return value + AnkiGaijiImageStyle
}

private const val AnkiGaijiImageStyle =
    """<style>.yomitan-glossary [data-sc-img][data-sc-class="gaiji"]{display:inline!important;white-space:nowrap!important;vertical-align:baseline!important}.yomitan-glossary [data-sc-img][data-sc-class="gaiji"] .gloss-image-link{display:inline-block!important;vertical-align:text-bottom!important;max-width:1.2em!important}.yomitan-glossary [data-sc-img][data-sc-class="gaiji"] .gloss-image-container{display:inline-block!important;width:1em!important;height:1em!important;max-width:1em!important;max-height:1em!important;vertical-align:text-bottom!important;font-size:1em!important}.yomitan-glossary [data-sc-img][data-sc-class="gaiji"] .gloss-image-sizer{display:none!important}.yomitan-glossary [data-sc-img][data-sc-class="gaiji"] .gloss-image{position:static!important;width:1em!important;height:1em!important;vertical-align:text-bottom!important}</style>"""
