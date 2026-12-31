package moe.antimony.hoshi.features.dictionary

import androidx.lifecycle.ViewModel
import de.manhhao.hoshi.LookupResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.dictionary.LookupEngine
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.AudioSettingsRepository
import moe.antimony.hoshi.features.anki.AnkiPopupSettings
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.UiText

internal interface DictionarySearchRepository {
    val queryRevisions: StateFlow<Long>
    val dictionarySettings: Flow<DictionarySettings>
    val audioSettings: Flow<AudioSettings>
    suspend fun ensureLookupQueryReady()
    fun lookup(query: String, maxResults: Int, scanLength: Int): List<LookupResult>
    fun dictionaryStyles(): Map<String, String>
}

internal class AndroidDictionarySearchRepository(
    private val dictionaryRepository: DictionaryRepository,
    dictionarySettingsRepository: DictionarySettingsRepository,
    audioSettingsRepository: AudioSettingsRepository,
) : DictionarySearchRepository {
    override val queryRevisions = LookupEngine.queryRevisions
    override val dictionarySettings: Flow<DictionarySettings> = dictionarySettingsRepository.settings
    override val audioSettings: Flow<AudioSettings> = audioSettingsRepository.settings

    override suspend fun ensureLookupQueryReady() {
        dictionaryRepository.ensureLookupQueryReady()
    }

    override fun lookup(query: String, maxResults: Int, scanLength: Int): List<LookupResult> =
        dictionaryRepository.lookup(query, maxResults, scanLength)

    override fun dictionaryStyles(): Map<String, String> =
        dictionaryRepository.dictionaryStyles()
}

internal class DictionarySearchViewModel(
    private val repository: DictionarySearchRepository,
    coroutineScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val ownedScope = if (coroutineScope == null) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    } else {
        null
    }
    private val scope = coroutineScope ?: ownedScope!!
    private val _uiState = MutableStateFlow(DictionarySearchUiState())
    private var popupLookup: Job? = null
    private var searchJob: Job? = null

    // A refresh belongs to the submitted word, even while another word is being typed.
    private data class Search(
        val query: String, val assets: LookupPopupAssets?, val darkMode: Boolean,
        val eInkMode: Boolean, val ankiSettings: AnkiPopupSettings, val fontFaceCss: String,
        val popupScale: Double,
    )
    private var submitted: Search? = null

    val uiState: StateFlow<DictionarySearchUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            withContext(ioDispatcher) {
                runCatching { repository.ensureLookupQueryReady() }
            }
        }
        scope.launch {
            repository.dictionarySettings.collect { settings ->
                val old = _uiState.value.dictionarySettings
                _uiState.update { it.copy(dictionarySettings = settings) }
                if (settings.maxResults != old.maxResults || settings.scanLength != old.scanLength) {
                    submitted?.let(::search)
                }
            }
        }
        scope.launch {
            var revision = repository.queryRevisions.value
            repository.queryRevisions.collect { current ->
                if (current != revision) {
                    revision = current
                    submitted?.let(::search)
                }
            }
        }
        scope.launch {
            repository.audioSettings.collect { settings ->
                _uiState.update { it.copy(audioSettings = settings) }
            }
        }
    }

    fun updateQuery(query: String) {
        _uiState.update { it.copy(query = query) }
    }

    fun runLookup(
        assets: LookupPopupAssets? = null,
        darkMode: Boolean = false,
        eInkMode: Boolean = false,
        ankiSettings: AnkiPopupSettings = AnkiPopupSettings(),
        fontFaceCss: String = "",
        popupScale: Double = 1.0,
    ) {
        val request = Search(_uiState.value.query.trim(), assets, darkMode, eInkMode, ankiSettings, fontFaceCss, popupScale)
        submitted = request.takeIf { it.query.isNotEmpty() }
        search(request)
    }

    private fun search(request: Search) {
        val (query, assets, darkMode, eInkMode, ankiSettings, fontFaceCss, popupScale) = request
        val dictionarySettings = _uiState.value.dictionarySettings.normalized()
        val audioSettings = _uiState.value.audioSettings
        popupLookup?.cancel()
        searchJob?.cancel()
        searchJob = scope.launch {
            _uiState.update { it.copy(isSearching = true, errorMessage = null) }
            runCatching {
                withContext(ioDispatcher) {
                    if (query.isEmpty()) {
                        DictionarySearchRenderState("", "", emptyList(), false, emptyMap())
                    } else {
                        repository.ensureLookupQueryReady()
                        val styles = repository.dictionaryStyles()
                        DictionarySearchContent.runLookup(
                            query = query,
                            lookup = { repository.lookup(it, dictionarySettings.maxResults, dictionarySettings.scanLength) },
                            assets = assets,
                            dictionaryStyles = styles,
                            dictionarySettings = dictionarySettings,
                            darkMode = darkMode,
                            eInkMode = eInkMode,
                            audioSettings = audioSettings,
                            ankiSettings = ankiSettings,
                            fontFaceCss = fontFaceCss,
                            popupScale = popupScale,
                        )
                    }
                }
            }.onSuccess { state ->
                _uiState.update {
                    it.copy(
                        lastQuery = state.lastQuery,
                        html = state.html,
                        results = state.results,
                        hasSearched = true,
                        isSearching = false,
                        errorMessage = null,
                        dictionaryStyles = state.dictionaryStyles,
                        popups = emptyList(),
                        resultClearSelectionSignal = 0,
                        backCount = 0,
                        forwardCount = 0,
                        backSignal = 0,
                        forwardSignal = 0,
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _uiState.update {
                    it.copy(
                        lastQuery = query.trim(),
                        html = "",
                        results = emptyList(),
                        hasSearched = true,
                        isSearching = false,
                        errorMessage = error.localizedMessage?.let(UiText::Literal)
                            ?: UiText.Resource(R.string.dictionary_lookup_failed),
                        dictionaryStyles = emptyMap(),
                        popups = emptyList(),
                        resultClearSelectionSignal = 0,
                        backCount = 0,
                        forwardCount = 0,
                        backSignal = 0,
                        forwardSignal = 0,
                    )
                }
            }
        }
    }

    fun lookupRedirect(query: String): List<LookupResult> {
        val settings = _uiState.value.dictionarySettings.normalized()
        return repository.lookup(query, settings.maxResults, settings.scanLength)
    }

    fun recordLookupRedirected(count: Int) {
        if (count <= 0) return
        _uiState.update {
            it.copy(
                backCount = it.backCount + 1,
                forwardCount = 0,
            )
        }
    }

    fun navigateBack() {
        _uiState.update {
            if (it.backCount <= 0) {
                it
            } else {
                it.copy(
                    backSignal = it.backSignal + 1,
                    backCount = it.backCount - 1,
                    forwardCount = it.forwardCount + 1,
                )
            }
        }
    }

    fun navigateForward() {
        _uiState.update {
            if (it.forwardCount <= 0) {
                it
            } else {
                it.copy(
                    forwardSignal = it.forwardSignal + 1,
                    forwardCount = it.forwardCount - 1,
                    backCount = it.backCount + 1,
                )
            }
        }
    }

    fun openRootPopup(
        selection: ReaderSelectionData,
        options: LookupPopupOptions,
        onHighlight: (Int?) -> Unit,
    ) {
        popupLookup?.cancel()
        popupLookup = scope.launch {
            val lookup = withContext(ioDispatcher) { createPopup(selection, options) }
            _uiState.update { it.copy(popups = listOfNotNull(lookup?.first)) }
            onHighlight(lookup?.second)
        }
    }

    fun createPopup(
        selection: ReaderSelectionData,
        options: LookupPopupOptions,
    ): Pair<LookupPopupItem, Int>? =
        createLookupPopupItem(
            selection = selection,
            options = options,
            dictionaryStyles = _uiState.value.dictionaryStyles,
            lookup = repository::lookup,
        )

    fun setPopups(popups: List<LookupPopupItem>) {
        _uiState.update { it.copy(popups = popups) }
    }

    fun closePopups() {
        popupLookup?.cancel()
        _uiState.update { it.copy(popups = emptyList()) }
    }

    fun dismissRootPopup() {
        popupLookup?.cancel()
        _uiState.update {
            it.copy(
                popups = emptyList(),
                resultClearSelectionSignal = it.resultClearSelectionSignal + 1,
            )
        }
    }

    /** A new result WebView starts at the searched word, without the old one's history or cards. */
    fun resultViewReplaced() {
        popupLookup?.cancel()
        _uiState.update { it.copy(popups = emptyList(), backCount = 0, forwardCount = 0) }
    }

    /**
     * The page starts at the searched word again after a tab switch, a rotation or a change of
     * theme. Without this, Back would go through steps that the page no longer knows.
     */
    fun resultPageLoaded() {
        _uiState.update { it.copy(backCount = 0, forwardCount = 0) }
    }

    override fun onCleared() {
        ownedScope?.cancel()
        super.onCleared()
    }
}
