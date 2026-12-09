package moe.antimony.hoshi.navigation

import android.util.Log
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.ReaderWebView
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.features.settings.collectAsLoadedSettings
import moe.antimony.hoshi.features.sync.SyncDirection
import moe.antimony.hoshi.features.sync.SyncResult
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.features.sync.http.HttpSyncActiveBooks

@Composable
internal fun ReaderRouteDestination(
    bookId: String,
    stateHolder: ReaderRouteStateHolder,
    readerSettings: ReaderSettings,
    onReaderSettingsChange: (ReaderSettings) -> Unit,
    onReaderKeyEventHandlerChange: (((KeyEvent) -> Boolean)?) -> Unit,
    onBookmarkSaved: () -> Unit,
    onClose: () -> Unit,
    onOpenSentenceMode: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val appContainer = LocalHoshiAppContainer.current
    val bookmarkCheck = rememberReaderBookmarkCheck(bookId, appContainer.httpSyncBookmarkScheduler, onClose)
    val syncSettings = appContainer.syncSettingsRepository.settings.collectAsLoadedSettings()
    val sasayakiSettings = appContainer.sasayakiSettingsRepository.settings.collectAsLoadedSettings()
    val autoSyncState = ReaderRouteAutoSyncState(
        syncSettings = syncSettings,
        sasayakiSettings = sasayakiSettings,
    )
    val bookmarkScope = rememberCoroutineScope()
    val activeBookLease = remember(bookId) { HttpSyncActiveBooks.Lease() }
    var reloadKey by remember(bookId) { mutableIntStateOf(0) }
    // The reader is keyed by the load that produced its state, not by the reload request: keying
    // by the request composes a throwaway reader from the retired state until Loading arrives.
    var loadedKey by remember(bookId) { mutableIntStateOf(0) }
    val sessionReloadBarrier = remember(bookId) { ReaderSessionReloadBarrier() }
    val autoSyncExportController = remember(bookId, appContainer) {
        ReaderAutoSyncExportController(appContainer.appScope)
    }
    val foregroundImport = remember(bookId, autoSyncExportController) {
        ReaderForegroundImport(bookmarkScope, autoSyncExportController)
    }
    val systemDarkTheme = isSystemInDarkTheme()
    val readerLoadingBackground = Modifier.background(
        Color(readerSettings.backgroundColor(systemDarkTheme)),
    )
    DisposableEffect(bookId, activeBookLease) {
        onDispose {
            // Keep replacement blocked through the final debounced bookmark write.
            appContainer.appScope.launch {
                delay(ACTIVE_READER_CLOSE_GRACE_MS)
                activeBookLease.release()
                appContainer.httpSyncBookmarkScheduler.refreshAfterReaderClosed()
            }
        }
    }
    // Watched for the whole route: refreshBeforeOpen() waits a bounded time for the network, so
    // a remote bookmark can land while the book is still loading. See RemoteBookmarkUpdateGate.
    val remoteUpdateGate = remember(bookId) { RemoteBookmarkUpdateGate() }
    fun reloadReader() {
        // Retire the tracker before any asynchronous import can update its base. Disposal
        // then cannot write the old running day over newly imported statistics.
        foregroundImport.cancel()
        autoSyncExportController.holdExports()
        sessionReloadBarrier.retire()
        remoteUpdateGate.close()
        reloadKey += 1
    }
    LaunchedEffect(bookId) {
        appContainer.httpSyncBatchState.remoteBookmarkUpdates.collect { changedId ->
            if (remoteUpdateGate.shouldReload(changedId)) reloadReader()
        }
    }
    // The entry of the reader a reload retires; its queued export is for this entry.
    var lastLoadedEntry by remember(bookId) { mutableStateOf<BookEntry?>(null) }
    /** The automatic ッツ import; true when it changed this book's position or statistics here. */
    suspend fun importOnOpen(entry: BookEntry, syncState: ReaderRouteAutoSyncState): Boolean {
        var statisticsImported = false
        val result = appContainer.syncManager.syncBook(
            entry = entry,
            direction = null,
            syncStats = readerSettings.statisticsSyncEnabled,
            statsSyncMode = readerSettings.statisticsSyncMode,
            syncAudioBook = syncState.shouldSyncAudioBook,
            importOnly = true,
            onStatisticsImported = { statisticsImported = true },
        )
        return result is SyncResult.Imported || statisticsImported
    }
    val routeState by produceState<ReaderRouteLoadState>(
        ReaderRouteLoadState.Loading,
        bookId,
        stateHolder,
        reloadKey,
    ) {
        val requestedKey = reloadKey
        remoteUpdateGate.close()
        value = ReaderRouteLoadState.Loading
        sessionReloadBarrier.awaitWrites()
        autoSyncExportController.pauseExportsForImport()
        val loaded = stateHolder.load(
            bookId = bookId,
            beforeBookmarkRead = remoteUpdateGate::open,
            beforeBookmarkLoad = { entry ->
                val syncId = syncIdForMetadata(entry.metadata)
                remoteUpdateGate.expect(syncId)
                activeBookLease.acquire(syncId)
                appContainer.bookRepository.awaitPendingStatisticsSaves(entry.root)
                if (requestedKey == 0) bookmarkCheck.awaitBookmark()
                val initialAutoSyncState = ReaderRouteAutoSyncState(
                    syncSettings = syncSettings ?: appContainer.syncSettingsRepository.settings.first(),
                    sasayakiSettings = sasayakiSettings ?: appContainer.sasayakiSettingsRepository.settings.first(),
                )
                if (initialAutoSyncState.shouldSyncOnOpen) {
                    runCatching { importOnOpen(entry, initialAutoSyncState) }
                        .onFailure { if (it is CancellationException) throw it }
                }
            },
        )
        (loaded as? ReaderRouteLoadState.Ready)?.let { lastLoadedEntry = it.entry }
        loadedKey = requestedKey
        value = loaded
        autoSyncExportController.resumeExports(autoSyncState.isReaderAutoSyncEnabled)
    }
    // Leaving during a reload's spinner cancels the load before it resumes exports. The export
    // the retired reader queued still goes out, after the import that reload never finished.
    val releaseAbandonedReload by rememberUpdatedState<() -> Unit> {
        // Only a loaded reader queues an export, so a held one always has its entry.
        val entry = lastLoadedEntry ?: return@rememberUpdatedState
        val syncState = autoSyncState
        autoSyncExportController.releaseAbandonedReload(syncState.isReaderAutoSyncEnabled) {
            sessionReloadBarrier.awaitWrites()
            appContainer.bookRepository.awaitPendingStatisticsSaves(entry.root)
            importOnOpen(entry, syncState)
        }
    }
    DisposableEffect(bookId, autoSyncExportController) {
        onDispose { releaseAbandonedReload() }
    }

    val ready = routeState as? ReaderRouteLoadState.Ready
    val checking by rememberCheckingReaderBookmark(
        bookId, ready?.positionSession, ready?.bookRoot, remoteUpdateGate,
        awaitBookmark = { bookmarkCheck.awaitBookmark() }, reload = ::reloadReader,
    )
    val sessionKey = loadedKey
    fun navigationBlocked() = checking || sessionKey != reloadKey

    suspend fun exportBook(entry: BookEntry) {
        runCatching {
            appContainer.syncManager.syncBook(
                entry = entry,
                direction = SyncDirection.ExportToTtu,
                syncStats = readerSettings.statisticsSyncEnabled,
                statsSyncMode = readerSettings.statisticsSyncMode,
                syncAudioBook = autoSyncState.shouldSyncAudioBook,
            )
        }.onSuccess { result ->
            Log.d(ReaderAutoSyncLogTag, "Reader auto export finished: ${result::class.java.simpleName}")
        }.onFailure { error ->
            Log.w(ReaderAutoSyncLogTag, "Reader auto export failed.", error)
        }
    }

    fun scheduleExport(entry: BookEntry) {
        autoSyncExportController.scheduleExport(autoSyncState.isReaderAutoSyncEnabled) {
            exportBook(entry)
        }
    }

    fun flushExport() {
        autoSyncExportController.flushExport(autoSyncState.isReaderAutoSyncEnabled)
    }

    fun importOnForeground() {
        if (!autoSyncState.isReaderAutoSyncEnabled) return
        val entry = (routeState as? ReaderRouteLoadState.Ready)?.entry ?: return
        val syncState = autoSyncState
        // The reader stays shown; only an import that changed the book reloads it.
        foregroundImport.start(
            import = {
                appContainer.bookRepository.awaitPendingStatisticsSaves(entry.root)
                importOnOpen(entry, syncState)
            },
            exportsEnabled = { syncState.isReaderAutoSyncEnabled },
            reload = ::reloadReader,
        )
    }

    when (val state = routeState) {
        ReaderRouteLoadState.Loading -> Box(
            modifier = modifier
                .fillMaxSize()
                .then(readerLoadingBackground),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        is ReaderRouteLoadState.Error -> Box(
            modifier = modifier
                .fillMaxSize()
                .then(readerLoadingBackground),
            contentAlignment = Alignment.Center,
        ) {
            Text(state.message)
        }
        is ReaderRouteLoadState.Ready -> {
            fun prepareBookmarkSave(chapterIndex: Int, progress: Double, onlyChanged: Boolean = false): ((List<moe.antimony.hoshi.epub.ReadingStatistics>?) -> Unit)? {
                if (navigationBlocked()) return null
                val occurredAt = appContainer.bookRepository.currentAppleReferenceDateSeconds()
                val event = state.positionSession?.navigate(moe.antimony.hoshi.epub.Bookmark(
                    chapterIndex, progress, state.book.characterCountAt(chapterIndex, progress), occurredAt,
                ))
                if (onlyChanged && event == null && state.positionSession != null) return null
                return { statistics ->
                    val save = autoSyncExportController.launchSave {
                        stateHolder.saveBookmark(
                            state = state,
                            chapterIndex = chapterIndex,
                            progress = progress,
                            statistics = statistics,
                            onBookmarkSaved = onBookmarkSaved,
                            occurredAt = occurredAt,
                            event = event,
                            captureAlreadyDone = true,
                        )
                    }
                    if (statistics != null) {
                        appContainer.bookRepository.trackStatisticsSave(state.bookRoot, save)
                    }
                    scheduleExport(state.entry)
                }
            }
            key(loadedKey) {
                Box(modifier = modifier.fillMaxSize()) {
                    ReaderWebView(
                        book = state.book,
                        bookRoot = state.bookRoot,
                        savedNewsUrl = state.savedNewsUrl,
                        initialChapterIndex = state.bookmark?.chapterIndex ?: 0,
                        initialProgress = state.bookmark?.progress ?: 0.0,
                        readerSettings = readerSettings,
                        onReaderSettingsChange = onReaderSettingsChange,
                        onReaderKeyEventHandlerChange = onReaderKeyEventHandlerChange,
                        navigationAllowed = { !navigationBlocked() },
                        onSaveBookmark = { chapterIndex, progress, statistics ->
                            prepareBookmarkSave(chapterIndex, progress)?.invoke(statistics)
                        },
                        onPrepareBookmarkSave = { chapterIndex, progress ->
                            prepareBookmarkSave(chapterIndex, progress, onlyChanged = true)?.let { prepared ->
                                val persist: () -> Unit = { prepared(null) }
                                persist
                            }
                        },
                        onSaveStatistics = { statistics ->
                            val save = autoSyncExportController.launchSave {
                                stateHolder.saveStatistics(state = state, statistics = statistics)
                            }
                            appContainer.bookRepository.trackStatisticsSave(state.bookRoot, save)
                            scheduleExport(state.entry)
                        },
                        onFlushAutoSyncExport = ::flushExport,
                        onForegroundAutoSyncImport = ::importOnForeground,
                        onPrepareSessionReloadChange = { sessionReloadBarrier.attach(it, autoSyncExportController::awaitSaves) },
                        onAudiobookPlayingQueryChange = remoteUpdateGate::setAudiobookPlaying,
                        onClose = onClose,
                        onOpenSentenceMode = onOpenSentenceMode,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (navigationBlocked()) {
                        // Cover the WebView while the resumed chapter is being verified. A turn here
                        // could otherwise author a fresh position from yesterday's page.
                        Box(Modifier.fillMaxSize().pointerInput(Unit) {
                            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                        })
                    }
                }
            }
        }
    }
}

private const val ACTIVE_READER_CLOSE_GRACE_MS = 1_000L

private const val ReaderAutoSyncLogTag = "HoshiReaderSync"
