package moe.antimony.hoshi.features.anki

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.CardDestination
import moe.antimony.hoshi.ui.UiText

data class AnkiUiState(
    val settings: AnkiSettings = AnkiSettings(),
    val decks: List<AnkiDeck> = emptyList(),
    val noteTypes: List<AnkiNoteType> = emptyList(),
    val isFetching: Boolean = false,
    val isConnectingAnkiConnect: Boolean = false,
    val isAnkiConnectReachable: Boolean = false,
    val ankiConnectMessage: UiText? = null,
    val errorMessage: UiText? = null,
    val errorAction: AnkiErrorAction? = null,
    val cardDestination: CardDestination = CardDestination(),
) {
    val studyEnabled: Boolean get() = cardDestination.activeAccount != null

    val availableDecks: List<AnkiDeck>
        get() = decks.ifEmpty { settings.availableDecks }

    val availableNoteTypes: List<AnkiNoteType>
        get() = noteTypes.ifEmpty { settings.availableNoteTypes }

    val selectedNoteType: AnkiNoteType?
        get() = settings.findSelectedNoteType(availableNoteTypes)

    val isConfigured: Boolean
        get() = settings.selectedDeckId != null && settings.selectedNoteTypeId != null &&
            settings.catalogBeforeSwitch == null && !settings.needsNoteTypeConfirmation &&
            selectedNoteType?.let(settings::missingFirstField) != true

    val popupSettings: AnkiPopupSettings
        get() = AnkiPopupSettings(
            useBookSync = studyEnabled,
            isConfigured = !cardDestination.needsChoice && (studyEnabled || isConfigured),
            useAnkiConnect = !studyEnabled && settings.backendKind == AnkiBackendKind.AnkiConnect,
            needsAudio = studyEnabled || settings.fieldMappings.referencesAnkiHandlebar("{audio}"),
            needsSasayakiAudio = studyEnabled || settings.fieldMappings.referencesAnkiHandlebar("{sasayaki-audio}"),
            allowDupes = !studyEnabled && settings.allowDupes,
            compactGlossaries = settings.compactGlossaries,
        )
}

enum class AnkiErrorAction {
    OpenPermissionSettings,
}

class AnkiViewModel(
    private val repository: AnkiRepository,
) : ViewModel() {
    private val _uiState = MutableStateFlow(AnkiUiState())
    val uiState: StateFlow<AnkiUiState> = _uiState.asStateFlow()
    private var attemptedRestoreFetch = false
    private var attemptedAnkiConnectPing = false

    init {
        viewModelScope.launch {
            repository.settings.combine(repository.cardDestination, ::Pair).collectLatest { (settings, destination) ->
                val state = _uiState.value
                if (!state.settings.sameProviderAs(settings)) {
                    attemptedRestoreFetch = false
                    attemptedAnkiConnectPing = false
                    _uiState.value = AnkiUiState(settings = settings, cardDestination = destination)
                } else {
                    _uiState.value = state.copy(settings = settings, cardDestination = destination)
                }
                if (destination.useBookSync || destination.needsChoice) return@collectLatest
                if (
                    !attemptedRestoreFetch &&
                    settings.catalogBeforeSwitch == null &&
                    (settings.backendKind == AnkiBackendKind.AnkiDroid || settings.ankiConnectUrl.isNotBlank()) &&
                    settings.selectedDeckId != null &&
                    settings.selectedNoteTypeId != null &&
                    (settings.availableDecks.isEmpty() || settings.availableNoteTypes.isEmpty())
                ) {
                    attemptedRestoreFetch = true
                    fetchConfiguration()
                }
                if (
                    !attemptedAnkiConnectPing &&
                    settings.backendKind == AnkiBackendKind.AnkiConnect &&
                    settings.ankiConnectUrl.isNotBlank()
                ) {
                    attemptedAnkiConnectPing = true
                    pingAnkiConnect()
                }
            }
        }
    }

    internal val pendingStudyCards get() = repository.pendingStudyCards

    fun retryStudyCards(account: String) {
        viewModelScope.launch {
            try {
                repository.flushStudyCards(retryForAccount = account)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An unconfirmed retry remains visible in the pending count.
            }
        }
    }

    fun setCardDestination(account: String, useBookSync: Boolean) {
        viewModelScope.launch { repository.setCardDestination(account, useBookSync) }
    }

    fun fetchConfiguration() {
        viewModelScope.launch {
            val provider = _uiState.value.settings
            _uiState.value = _uiState.value.copy(isFetching = true, errorMessage = null, errorAction = null)
            val result = repository.fetchConfiguration()
            if (!provider.sameProviderAs(_uiState.value.settings)) return@launch
            when (result) {
                AnkiFetchResult.Superseded -> _uiState.value = _uiState.value.copy(isFetching = false)
                is AnkiFetchResult.Success -> _uiState.value = _uiState.value.copy(
                    decks = result.decks,
                    noteTypes = result.noteTypes,
                    isFetching = false,
                    isAnkiConnectReachable = _uiState.value.settings.backendKind == AnkiBackendKind.AnkiConnect ||
                        _uiState.value.isAnkiConnectReachable,
                    errorAction = null,
                )
                is AnkiFetchResult.Error -> _uiState.value = _uiState.value.copy(
                    isFetching = false,
                    errorMessage = result.message,
                    errorAction = if (result.failure == AnkiFetchFailure.PermissionDenied) {
                        AnkiErrorAction.OpenPermissionSettings
                    } else {
                        null
                    },
                )
            }
        }
    }

    fun isAnkiDroidAvailable(): Boolean = repository.isAnkiDroidAvailable()

    fun showFetchApiUnavailable() {
        _uiState.value = _uiState.value.copy(
            isFetching = false,
            errorMessage = UiText.Resource(AnkiFetchFailure.ApiUnavailable.userMessageRes),
            errorAction = null,
        )
    }

    fun showFetchPermissionDenied() {
        _uiState.value = _uiState.value.copy(
            isFetching = false,
            errorMessage = UiText.Resource(AnkiFetchFailure.PermissionDenied.userMessageRes),
            errorAction = AnkiErrorAction.OpenPermissionSettings,
        )
    }

    fun selectDeck(deck: AnkiDeck) {
        viewModelScope.launch {
            repository.updateSettings { it.selectDeck(deck) }
        }
    }

    fun selectNoteType(noteType: AnkiNoteType) {
        viewModelScope.launch {
            repository.updateSettings { it.selectNoteType(noteType) }
        }
    }

    fun fillEmptyFields() {
        viewModelScope.launch {
            repository.updateSettings { it.fillEmptyFields() }
        }
    }

    fun updateFieldMapping(field: String, value: String) {
        viewModelScope.launch {
            repository.updateSettings { it.editField(field, value) }
        }
    }

    fun updateTags(tags: String) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(tags = tags) }
        }
    }

    fun updateAllowDupes(value: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(allowDupes = value) }
        }
    }

    fun updateBackendKind(value: AnkiBackendKind) {
        viewModelScope.launch {
            repository.updateSettings { it.withProvider(value) }
        }
    }

    fun updateAnkiConnectUrl(value: String) {
        if (value.isNotBlank() && runCatching { AnkiConnectUrlValidator.requireValidEndpoint(value) }.isFailure) {
            _uiState.value = _uiState.value.copy(
                ankiConnectMessage = UiText.Resource(R.string.anki_connect_invalid_url),
                isAnkiConnectReachable = false,
            )
            return
        }
        viewModelScope.launch {
            repository.updateSettings { it.withProvider(AnkiBackendKind.AnkiConnect, value) }
            _uiState.value = _uiState.value.copy(isAnkiConnectReachable = false, ankiConnectMessage = null)
        }
    }

    fun pingAnkiConnect() {
        viewModelScope.launch {
            val provider = _uiState.value.settings
            _uiState.value = _uiState.value.copy(
                isConnectingAnkiConnect = true,
                ankiConnectMessage = null,
            )
            val result = repository.pingAnkiConnect()
            if (!provider.sameProviderAs(_uiState.value.settings)) return@launch
            when (result) {
                AnkiConnectConnectionResult.Connected -> _uiState.value = _uiState.value.copy(
                    isConnectingAnkiConnect = false,
                    isAnkiConnectReachable = true,
                    ankiConnectMessage = UiText.Resource(R.string.anki_connect_connected),
                )
                is AnkiConnectConnectionResult.Error -> _uiState.value = _uiState.value.copy(
                    isConnectingAnkiConnect = false,
                    isAnkiConnectReachable = false,
                    ankiConnectMessage = result.message,
                )
            }
        }
    }

    fun updateCheckDuplicatesAcrossAllModels(value: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(checkDuplicatesAcrossAllModels = value) }
        }
    }

    fun updateDuplicateScope(value: AnkiDuplicateScope) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(duplicateScope = value) }
        }
    }

    fun updateAnkiConnectForceSync(value: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(ankiConnectForceSync = value) }
        }
    }

    fun updateAnkiDroidForceSync(value: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(ankiDroidForceSync = value) }
        }
    }

    fun updateCompactGlossaries(value: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(compactGlossaries = value) }
        }
    }

    fun mineEntryAsync(rawPayload: String, context: AnkiMiningContext, onResult: (Boolean) -> Unit) {
        prepareMining(rawPayload)(context, onResult)
    }

    /** Pin the destination at the tap, before a Sasayaki clip export can suspend. */
    internal fun prepareMining(rawPayload: String): (AnkiMiningContext, (Boolean) -> Unit) -> Unit {
        val expectedAccount = _uiState.value.cardDestination.activeAccount
        return { context, onResult -> submitEntry(rawPayload, context, expectedAccount, onResult) }
    }

    private fun submitEntry(
        rawPayload: String, context: AnkiMiningContext, expectedAccount: String?, onResult: (Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            context.videoMining?.attempted()
            // Closing the screen must not drop a note the user already asked for.
            val attempt = try {
                withContext(NonCancellable) {
                    runCatching {
                        repository.mineEntry(
                            rawPayload = rawPayload,
                            expectedAccount = expectedAccount,
                            context = context,
                            decks = _uiState.value.decks,
                            noteTypes = _uiState.value.noteTypes,
                        )
                    }
                }
            } finally {
                context.videoMining?.finished()
            }
            val mined = attempt.getOrDefault(false)
            if (!mined) context.videoMining?.failed()
            onResult(mined)
            if (!mined) repository.reportMiningFailure(attempt.exceptionOrNull())
        }
    }

    fun duplicateCheckAsync(expression: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val isDuplicate = runCatching {
                repository.isDuplicate(
                    expression = expression,
                    decks = _uiState.value.decks,
                    noteTypes = _uiState.value.noteTypes,
                )
            }.getOrDefault(false)
            onResult(isDuplicate)
        }
    }
}
