package moe.antimony.hoshi.navigation

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.mangareader.MangaReaderLoadState
import moe.antimony.hoshi.features.mangareader.MangaReaderLoader
import moe.antimony.hoshi.features.mangareader.MangaReaderScreen
import moe.antimony.hoshi.features.mangareader.MangaReaderSystemBarsEffect
import moe.antimony.hoshi.features.reader.ReaderSettings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import moe.antimony.hoshi.features.sync.http.HttpSyncActiveBooks

/**
 * Navigation entry point for the mokuro manga reader route (`AppRoute.MangaReaderRoute`).
 *
 * Loads the book directory + `mokuro.json` + saved bookmark off the main thread (mirroring
 * [ReaderRouteDestination]'s loading / error / ready states) and hands a ready
 * [moe.antimony.hoshi.mokuro.MokuroBook] to [MangaReaderScreen], which renders the page
 * WebView, RTL navigation, dictionary lookup and bookmark persistence.
 *
 * Settings are pushed above this route so Back returns to the same manga.
 */
@Composable
internal fun MangaReaderRouteDestination(
    bookId: String,
    readerSettings: ReaderSettings,
    onReaderSettingsChange: (ReaderSettings) -> Unit,
    onReaderKeyEventHandlerChange: (((KeyEvent) -> Boolean)?) -> Unit,
    onBookmarkSaved: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
) {
    val appContainer = LocalHoshiAppContainer.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activeBookLease = remember(bookId) { HttpSyncActiveBooks.Lease() }
    var bookmarkReloadKey by remember(bookId) { mutableIntStateOf(0) }
    val systemDark = isSystemInDarkTheme()
    val backgroundModifier = modifier
        .fillMaxSize()
        .background(Color(readerSettings.backgroundColor(systemDark)))

    val loader = remember(appContainer) {
        MangaReaderLoader(appContainer.bookRepository, appContainer.mokuroParser)
    }
    // Request immersive mode during loading so the first page can use the full viewport.
    MangaReaderSystemBarsEffect()
    // Remote bookmark updates are watched for the whole route, not just once the page is ready:
    // refreshBeforeOpen() only waits a bounded time for the network, so a remote bookmark can
    // land while the book is still loading. The gate opens just before the load reads the
    // bookmark file — anything written earlier is simply the page the load opens on, anything
    // later must reload the reader (as it always did while reading).
    val remoteUpdateGate = remember(bookId) { RemoteBookmarkUpdateGate() }
    LaunchedEffect(bookId) {
        appContainer.httpSyncBatchState.remoteBookmarkUpdates.collect { changedId ->
            if (remoteUpdateGate.shouldReload(changedId)) bookmarkReloadKey += 1
        }
    }
    DisposableEffect(bookId, activeBookLease) {
        onDispose {
            appContainer.appScope.launch {
                delay(ACTIVE_READER_CLOSE_GRACE_MS)
                activeBookLease.release()
                appContainer.httpSyncBookmarkScheduler.refreshAfterReaderClosed()
            }
        }
    }
    var foregroundGeneration by remember(bookId) { mutableIntStateOf(0) }
    val loadState = key(bookId, foregroundGeneration) {
        var checkedServer by remember { mutableStateOf(false) }
        val loaded by produceState<MangaReaderLoadState>(MangaReaderLoadState.Loading, loader, bookmarkReloadKey) {
            value = MangaReaderLoadState.Loading
            remoteUpdateGate.close()
            value = loader.load(
                bookId = bookId,
                beforeParse = { syncId ->
                    remoteUpdateGate.expect(syncId)
                    activeBookLease.acquire(syncId)
                    if (!checkedServer) {
                        appContainer.httpSyncBookmarkScheduler.refreshBeforeOpen(bookId)
                        checkedServer = true
                    }
                },
                beforeBookmarkRead = remoteUpdateGate::open,
            )
        }
        loaded
    }

    DisposableEffect(lifecycleOwner, bookId) {
        var stopped = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stopped = true
            if (event == Lifecycle.Event.ON_START && stopped) {
                stopped = false
                foregroundGeneration++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var dictionarySettings by remember { mutableStateOf(DictionarySettings()) }
    LaunchedEffect(appContainer) {
        appContainer.dictionarySettingsRepository.settings.collect { settings ->
            dictionarySettings = settings
        }
    }

    when (val state = loadState) {
        MangaReaderLoadState.Loading -> Box(
            modifier = backgroundModifier,
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        is MangaReaderLoadState.Error -> Box(
            modifier = backgroundModifier,
            contentAlignment = Alignment.Center,
        ) {
            Text(state.message)
        }
        is MangaReaderLoadState.Ready -> key(state.positionSession) {
            MangaReaderScreen(
                book = state.book,
                bookRoot = state.bookRoot,
                initialPageIndex = state.initialPageIndex,
                positionSession = state.positionSession,
                repository = appContainer.bookRepository,
                readerSettings = readerSettings,
                onReaderSettingsChange = onReaderSettingsChange,
                dictionarySettings = dictionarySettings,
                onReaderKeyEventHandlerChange = onReaderKeyEventHandlerChange,
                onBookmarkSaved = onBookmarkSaved,
                onClose = onClose,
                onOpenSettings = onOpenSettings,
                modifier = modifier.fillMaxSize(),
            )
        }
    }
}

private const val ACTIVE_READER_CLOSE_GRACE_MS = 1_000L
