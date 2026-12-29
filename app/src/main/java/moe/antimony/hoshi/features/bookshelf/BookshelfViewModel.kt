package moe.antimony.hoshi.features.bookshelf

import android.net.Uri
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.epub.BookUnavailableException
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.features.sync.StatisticsSyncMode
import moe.antimony.hoshi.features.sync.SyncDirection
import moe.antimony.hoshi.features.sync.SyncResult
import moe.antimony.hoshi.importing.importMessageResource
import moe.antimony.hoshi.ui.UiText

internal data class BookImportItem(
    val uri: Uri,
    val displayName: String? = null,
)

internal data class PendingBookImport(
    val importKey: String,
    val displayName: String? = null,
    val importOperation: suspend () -> String,
)

internal class BookshelfViewModel(
    private val repository: BookshelfRepository,
    coroutineScope: CoroutineScope? = null,
    private val importGate: PendingImportGate<String> = PendingImportGate(),
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val librarySettleMillis: Long = 1_000,
) : ViewModel() {
    private val ownedScope = if (coroutineScope == null) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    } else {
        null
    }
    private val workScope = coroutineScope ?: ownedScope!!
    private val _uiState = MutableStateFlow(BookshelfUiState())
    val uiState: StateFlow<BookshelfUiState> = _uiState
    private var openBookInFlight = false
    private var badgeRefresh: Job? = null
    /** One change or load at a time, so [followLibrary] never repeats what a shelf action loads itself. */
    private val loads = Mutex()
    private var shownVersion: Long? = null

    /**
     * Keeps the shelf equal to the library while it is on screen: automatic sync adds and removes
     * books without anyone touching it. Runs until cancelled. A pass often changes several books
     * within moments, hence the pause. When the library reads the same as shown, the state is left
     * alone, and an E-ink screen has nothing to redraw.
     */
    suspend fun followLibrary() {
        repository.libraryVersion.collect {
            delay(librarySettleMillis)
            _uiState.first { !it.isLoading }
            failed {
                loads.withLock {
                    if (repository.libraryVersion.value != shownVersion) loadShelf(_uiState.value.sortOption, onlyIfChanged = true)
                }
            }
        }
    }

    fun reloadBookEntries() {
        reloadBookEntries(_uiState.value.sortOption)
    }

    fun changeSort(sortOption: BookSortOption) = shelfAction {
        repository.changeSort(sortOption)
        _uiState.update { it.copy(sortOption = sortOption) }
    }

    fun openBook(entry: BookEntry) {
        if (openBookInFlight) {
            return
        }
        openBookInFlight = true
        workScope.launch {
            _uiState.update { it.copy(errorMessage = null) }
            try {
                val bookId = repository.openBook(entry)
                val contentType = kotlinx.coroutines.withContext(ioDispatcher) { bookContentType(entry.root) }
                _uiState.update {
                    it.copy(
                        openReaderRequest = OpenReaderRequest(
                            bookId = bookId,
                            contentType = contentType,
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.importErrorMessage(UiText.Resource(R.string.bookshelf_open_failed))) }
                // Its cover must not stay behind the message.
                if (error is BookUnavailableException) failed { reloadBookEntriesSync() }
            } finally {
                openBookInFlight = false
            }
        }
    }

    fun importBook(uri: Uri, displayName: String? = null) {
        importBook(uri.toString(), displayName) {
            repository.importBook(uri)
        }
    }

    fun importMokuroFolder(treeUri: Uri) {
        if (!importGate.tryStart(treeUri.toString())) {
            return
        }
        runLoading(
            errorPrefix = UiText.Resource(R.string.bookshelf_import_manga_failed),
            onComplete = { importGate.finish(treeUri.toString()) },
            blockingProgressMessage = UiText.Resource(R.string.bookshelf_importing_manga),
            block = {
                repository.importMokuroFolder(treeUri)
                reloadBookEntriesSync()
            },
        )
    }

    fun importBooks(imports: List<BookImportItem>) {
        val pendingImports = imports.map { import ->
            PendingBookImport(
                importKey = import.uri.toString(),
                displayName = import.displayName,
            ) {
                repository.importBook(import.uri)
            }
        }
        importBooks(pendingImports)
    }

    internal fun importBook(
        importKey: String,
        displayName: String? = null,
        importOperation: suspend () -> String,
    ): Boolean {
        if (!importGate.tryStart(importKey)) {
            return false
        }
        runLoading(
            errorPrefix = UiText.Resource(R.string.bookshelf_import_failed),
            onComplete = { importGate.finish(importKey) },
            blockingProgressMessage = displayName
                ?.takeIf { it.isNotBlank() }
                ?.let { UiText.Resource(R.string.bookshelf_importing_named_format, it) }
                ?: UiText.Resource(R.string.bookshelf_importing_epub),
            block = {
                importOperation()
                reloadBookEntriesSync()
            },
        )
        return true
    }

    internal fun importBooks(imports: List<PendingBookImport>) {
        if (imports.isEmpty()) {
            return
        }
        if (imports.size == 1) {
            val import = imports.single()
            importBook(import.importKey, import.displayName, import.importOperation)
            return
        }

        val importKey = imports.joinToString(separator = "\n") { it.importKey }
        if (!importGate.tryStart(importKey)) {
            return
        }

        workScope.launch {
            importBooksBatch(imports, importKey)
        }
    }

    fun importBookFolderItems(importsProvider: suspend () -> List<BookImportItem>) {
        importBookFolder {
            importsProvider().map { import ->
                PendingBookImport(
                    importKey = import.uri.toString(),
                    displayName = import.displayName,
                ) {
                    repository.importBook(import.uri)
                }
            }
        }
    }

    internal fun importBookFolder(importsProvider: suspend () -> List<PendingBookImport>) {
        workScope.launch {
            var loadingHandedOff = false
            _uiState.update {
                it.copy(
                    isLoading = true,
                    blockingProgressMessage = UiText.Resource(R.string.bookshelf_scanning_folder),
                    statusMessage = null,
                    errorMessage = null,
                )
            }
            try {
                val imports = importsProvider()
                if (imports.isEmpty()) {
                    _uiState.update {
                        it.copy(errorMessage = UiText.Resource(R.string.bookshelf_no_epub_files_found))
                    }
                    return@launch
                }
                if (imports.size == 1) {
                    val import = imports.single()
                    loadingHandedOff = importBook(
                        import.importKey,
                        import.displayName,
                        import.importOperation,
                    )
                    return@launch
                }
                val importKey = imports.joinToString(separator = "\n") { it.importKey }
                if (!importGate.tryStart(importKey)) {
                    return@launch
                }
                importBooksBatch(imports, importKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        errorMessage = error.importErrorMessage(
                            UiText.Resource(R.string.bookshelf_import_failed),
                        ),
                    )
                }
            } finally {
                if (!loadingHandedOff) {
                    _uiState.update { it.copy(isLoading = false, blockingProgressMessage = null) }
                }
            }
        }
    }

    private suspend fun importBooksBatch(imports: List<PendingBookImport>, importKey: String) {
        val failed = mutableListOf<String>()
        _uiState.update {
            it.copy(
                isLoading = true,
                blockingProgressMessage = UiText.Resource(R.string.bookshelf_importing_progress_format, 1, imports.size),
                errorMessage = null,
            )
        }
        try {
            imports.forEachIndexed { index, import ->
                _uiState.update {
                    it.copy(
                        blockingProgressMessage = UiText.Resource(
                            R.string.bookshelf_importing_progress_format,
                            index + 1,
                            imports.size,
                        ),
                    )
                }
                try {
                    import.importOperation()
                } catch (_: Throwable) {
                    failed += import.failureDisplayName()
                }
            }
            reloadBookEntriesSync()
            if (failed.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        errorMessage = UiText.Resource(
                            R.string.bookshelf_import_failed_list_format,
                            failed.joinToString(separator = "\n"),
                        ),
                    )
                }
            }
        } catch (error: Throwable) {
            _uiState.update {
                it.copy(
                    errorMessage = error.importErrorMessage(
                        UiText.Resource(R.string.bookshelf_import_failed),
                    ),
                )
            }
        } finally {
            _uiState.update { it.copy(isLoading = false, blockingProgressMessage = null) }
            importGate.finish(importKey)
        }
    }

    fun deleteBook(entry: BookEntry) = shelfAction { repository.deleteBook(entry) }

    /** Capture the entries when the dialog opens. A reimport can keep the same ID while it is open. */
    fun selectedBooksForDeletion(): List<BookEntry> {
        val state = _uiState.value
        return state.bookEntries.filter { it.metadata.id in state.selectedBookIds }
    }

    fun deleteSelectedBooks(selectedEntries: List<BookEntry>) {
        if (selectedEntries.isEmpty()) return
        shelfAction {
            repository.deleteBooks(selectedEntries)
            clearSelection()
        }
    }

    fun moveBook(entry: BookEntry, shelfName: String?) = shelfAction {
        repository.moveBooks(setOf(entry.metadata.id), shelfName)
    }

    fun moveSelectedBooks(shelfName: String?) {
        val selectedIds = _uiState.value.selectedBookIds
        if (selectedIds.isEmpty()) return
        shelfAction {
            repository.moveBooks(selectedIds, shelfName)
            clearSelection()
        }
    }

    fun createShelf(name: String) = shelfAction { repository.createShelf(name) }

    fun deleteShelf(name: String) = shelfAction { repository.deleteShelf(name) }

    fun moveShelf(fromIndex: Int, toIndex: Int) = shelfAction { repository.moveShelf(fromIndex, toIndex) }

    fun markRead(entry: BookEntry) = shelfAction { repository.markRead(entry) }

    fun renameBook(entry: BookEntry, title: String) = shelfAction {
        repository.renameBook(entry, title.trim().takeIf { it.isNotEmpty() })
    }

    /**
     * Runs one change to the library, then shows the library as it is now. These write files, which
     * fails when the storage is full; that must be said, not close the app.
     */
    private fun shelfAction(reload: Boolean = true, change: suspend () -> Unit) {
        workScope.launch {
            _uiState.update { it.copy(errorMessage = null) }
            val problem = loads.withLock {
                val changeProblem = failure(change)
                val reloadProblem = if (reload) failure { loadShelf(_uiState.value.sortOption) } else null
                changeProblem ?: reloadProblem
            } ?: return@launch
            val message = (problem as? BookUnavailableException)?.importMessageResource ?: R.string.bookshelf_change_failed
            _uiState.update { it.copy(errorMessage = UiText.Resource(message)) }
        }
    }

    private suspend fun failed(action: suspend () -> Unit): Boolean = failure(action) != null

    private suspend fun failure(action: suspend () -> Unit): Exception? = try {
        action()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        error
    }

    fun setRemoteActivity(activity: Map<String, Double>) {
        _uiState.update {
            if (it.remoteActivity == activity) it else it.copy(remoteActivity = activity, sections = bookshelfSections(
                it.bookEntries, it.shelves, it.bookProgressById, it.showReading, it.sortOption, activity,
            ))
        }
    }

    fun changeShowReading(showReading: Boolean) = shelfAction(reload = false) {
        repository.changeShowReading(showReading)
        _uiState.update {
            it.copy(
                showReading = showReading,
                sections = bookshelfSections(
                    entries = it.bookEntries,
                    shelves = it.shelves,
                    progressById = it.bookProgressById,
                    showReading = showReading,
                    sortOption = it.sortOption,
                    remoteActivity = it.remoteActivity,
                ),
            )
        }
    }

    fun startSelecting() {
        _uiState.update { it.copy(isSelecting = true, selectedBookIds = emptySet()) }
    }

    fun clearSelection() {
        _uiState.update { it.copy(isSelecting = false, selectedBookIds = emptySet()) }
    }

    fun toggleSelectedBook(entry: BookEntry) {
        _uiState.update { state ->
            val id = entry.metadata.id
            val selected = if (id in state.selectedBookIds) {
                state.selectedBookIds - id
            } else {
                state.selectedBookIds + id
            }
            state.copy(selectedBookIds = selected)
        }
    }

    fun setShelfExpanded(collapseKey: String, isExpanded: Boolean) {
        _uiState.update { state ->
            state.copy(shelfExpansionState = state.shelfExpansionState + (collapseKey to isExpanded))
        }
    }

    fun setSasayakiEnabled(enabled: Boolean) {
        _uiState.update { it.copy(sasayakiEnabled = enabled) }
    }

    fun rebuildLookupQuery() {
        workScope.launch(ioDispatcher) {
            runCatching { repository.rebuildLookupQuery() }
        }
    }

    fun syncBook(
        entry: BookEntry,
        direction: SyncDirection?,
        syncStats: Boolean,
        statsSyncMode: StatisticsSyncMode,
        syncAudioBook: Boolean,
    ) {
        runLoading(
            errorPrefix = UiText.Resource(R.string.bookshelf_sync_failed),
            blockingProgressMessage = UiText.Resource(R.string.bookshelf_syncing),
            block = {
                val result = repository.syncBook(
                    entry = entry,
                    direction = direction,
                    syncStats = syncStats,
                    statsSyncMode = statsSyncMode,
                    syncAudioBook = syncAudioBook,
                )
                reloadBookEntriesSync()
                _uiState.update { it.copy(statusMessage = result.bookshelfMessage()) }
            },
        )
    }

    fun consumeOpenReaderEvent() {
        _uiState.update { it.copy(openReaderRequest = null) }
    }

    fun consumeStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun consumeErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    private fun reloadBookEntries(sortOption: BookSortOption) {
        workScope.launch {
            // Loading repairs old records, which writes. The shelf keeps what it showed; with nothing
            // shown yet, an empty screen would look as if the library were gone.
            if (failed { reloadBookEntriesSync(sortOption) } && !_uiState.value.hasLoadedBooks) {
                _uiState.update { it.copy(errorMessage = UiText.Resource(R.string.bookshelf_load_failed)) }
            }
        }
    }

    private suspend fun reloadBookEntriesSync(sortOption: BookSortOption = _uiState.value.sortOption) =
        loads.withLock { loadShelf(sortOption) }

    /** Call with [loads] held. Dialogs and messages on screen are not this function's to close. */
    private suspend fun loadShelf(sortOption: BookSortOption, onlyIfChanged: Boolean = false) {
        val version = repository.libraryVersion.value
        val firstResult = loadBookEntries(sortOption)
        val result = if (firstResult.settings.sortOption != sortOption) {
            loadBookEntries(firstResult.settings.sortOption)
        } else {
            firstResult
        }
        shownVersion = version
        if (onlyIfChanged && result.isShownBy(_uiState.value)) return
        _uiState.update {
            val bookIds = result.entries.mapTo(mutableSetOf()) { entry -> entry.metadata.id }
            val validSelectedIds = it.selectedBookIds.intersect(bookIds)
            it.copy(
                bookEntries = result.entries,
                bookProgressById = result.progressById,
                coverSourcesById = result.coverSourcesById,
                // Keep badges for books still here until the refresh below settles them.
                pretranslatedBookIds = it.pretranslatedBookIds.intersect(bookIds),
                shelves = result.shelves,
                sections = bookshelfSections(
                    entries = result.entries,
                    shelves = result.shelves,
                    progressById = result.progressById,
                    showReading = result.settings.showReading,
                    sortOption = result.settings.sortOption,
                    remoteActivity = it.remoteActivity,
                ),
                sortOption = result.settings.sortOption,
                showReading = result.settings.showReading,
                selectedBookIds = validSelectedIds,
                hasLoadedBooks = true,
            )
        }
        refreshTranslationBadges(result.entries)
    }

    private suspend fun loadBookEntries(sortOption: BookSortOption): BookshelfLoadResult =
        repository.loadBooks(sortOption)

    /** Translation sidecars can be tens of megabytes each, so the shelf appears first. */
    private fun refreshTranslationBadges(entries: List<BookEntry>) {
        badgeRefresh?.cancel()
        badgeRefresh = workScope.launch {
            val ids = try {
                repository.loadPretranslatedBookIds(entries)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            _uiState.update { if (it.bookEntries === entries) it.copy(pretranslatedBookIds = ids) else it }
        }
    }

    private fun runLoading(
        errorPrefix: UiText,
        onComplete: () -> Unit = {},
        blockingProgressMessage: UiText? = null,
        block: suspend () -> Unit,
    ) {
        workScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    blockingProgressMessage = blockingProgressMessage,
                    statusMessage = null,
                    errorMessage = null,
                )
            }
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        errorMessage = error.importErrorMessage(errorPrefix),
                    )
                }
            } finally {
                _uiState.update { it.copy(isLoading = false, blockingProgressMessage = null) }
                onComplete()
            }
        }
    }

    override fun onCleared() {
        ownedScope?.cancel()
    }
}

private fun BookshelfLoadResult.isShownBy(state: BookshelfUiState): Boolean =
    state.hasLoadedBooks && entries == state.bookEntries && progressById == state.bookProgressById &&
        coverSourcesById == state.coverSourcesById && shelves == state.shelves &&
        settings.sortOption == state.sortOption && settings.showReading == state.showReading

private fun Throwable.importErrorMessage(fallback: UiText): UiText =
    importMessageResource?.let { UiText.Resource(it) } ?: localizedMessage?.let(UiText::Literal) ?: fallback

private fun PendingBookImport.failureDisplayName(): String =
    displayName?.takeIf { it.isNotBlank() }
        ?: importKey.substringAfterLast('/').takeIf { it.isNotBlank() }
        ?: "Manga"

private fun SyncResult.bookshelfMessage(): UiText? =
    when (this) {
        is SyncResult.Exported -> UiText.Resource(R.string.bookshelf_synced_to_ttu_format, title, characterCount)
        is SyncResult.Imported -> UiText.Resource(R.string.bookshelf_synced_from_ttu_format, title, characterCount)
        is SyncResult.Synced -> UiText.Resource(R.string.bookshelf_already_synced_format, title)
        SyncResult.Skipped -> null
    }
