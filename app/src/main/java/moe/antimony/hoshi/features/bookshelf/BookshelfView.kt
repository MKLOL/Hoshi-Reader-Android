package moe.antimony.hoshi.features.bookshelf

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material.icons.rounded.QueryStats
import androidx.compose.material.icons.rounded.ReportProblem
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Newspaper
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import moe.antimony.hoshi.features.sync.http.httpSyncCacheIdentity
import moe.antimony.hoshi.features.sync.http.HttpSyncStatusDialog
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.bookContentType
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.sync.SyncDirection
import moe.antimony.hoshi.features.sync.SyncMode
import moe.antimony.hoshi.features.sync.http.HttpSyncBookshelfButton
import moe.antimony.hoshi.features.sync.http.SyncStatus
import moe.antimony.hoshi.features.sync.SyncSettings
import moe.antimony.hoshi.importing.DirectoryImportContent
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.MultipleFileImportContent
import moe.antimony.hoshi.importing.SafImportDirectoryScanner
import moe.antimony.hoshi.importing.importDisplayName
import moe.antimony.hoshi.ui.HoshiBlockingProgressOverlay
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.hoshiOutlinedTextFieldColors
import moe.antimony.hoshi.ui.hoshiSingleLineTextFieldLineLimits
import moe.antimony.hoshi.ui.rememberSyncedTextFieldState
import moe.antimony.hoshi.ui.replaceTextAndSelectStart
import moe.antimony.hoshi.ui.theme.LocalHoshiDarkTheme
import moe.antimony.hoshi.ui.theme.LocalHoshiEInkMode
import java.io.File
import kotlin.math.max

data class SasayakiMatchRequest(
    val bookId: String,
    val bookEntry: BookEntry,
)

internal fun bookshelfFileImportMimeTypes(): Array<String> =
    (ImportFileType.Epub.mimeTypes + ImportFileType.Mokuro.mimeTypes)
        .distinct()
        .toTypedArray()

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun BookshelfView(
    pendingImportUri: Uri? = null,
    onPendingImportConsumed: () -> Unit = {},
    onOpenReader: (bookId: String, contentType: ContentType) -> Unit,
    onOpenSasayakiMatch: (SasayakiMatchRequest) -> Unit,
    onOpenStudy: () -> Unit = {},
    onOpenStatistics: () -> Unit = {},
    refreshKey: Int = 0,
    layoutSpec: MainShellLayoutSpec,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContainer = LocalHoshiAppContainer.current
    val httpSyncStatus by appContainer.httpSyncManualSync.status.collectAsStateWithLifecycle()
    val syncSettings by appContainer.syncSettingsRepository.settings.collectAsState(initial = SyncSettings())
    val readerSettings by appContainer.readerSettingsRepository.settings.collectAsState(initial = ReaderSettings())
    val sasayakiSettings by appContainer.sasayakiSettingsRepository.settings.collectAsState(
        initial = moe.antimony.hoshi.features.sasayaki.SasayakiSettings(),
    )
    val booksViewModel: BookshelfViewModel = viewModel(
        factory = remember(context, appContainer) {
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    BookshelfViewModel(
                        appContainer.bookshelfRepository(context),
                    ) as T
            }
        },
    )
    val uiState by booksViewModel.uiState.collectAsState()
    val cloudStore = appContainer.httpSyncCloudBooks
    val httpSyncSettings by appContainer.httpSyncSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val recentsAccount = remember(httpSyncSettings?.baseUrl, httpSyncSettings?.bearerToken) {
        httpSyncSettings?.takeIf { it.isConfigured }?.let {
            httpSyncCacheIdentity(it.baseUrl, it.bearerToken)
        }
    }
    LaunchedEffect(recentsAccount) {
        booksViewModel.setRemoteActivity(emptyMap())
        recentsAccount?.let { appContainer.httpSyncBatchState.shelfRecents.observe(it).collect(booksViewModel::setRemoteActivity) }
    }
    val cloudRecords by cloudStore.books.collectAsStateWithLifecycle()
    val cloudDownloads by cloudStore.downloads.collectAsStateWithLifecycle()
    val installedSyncIds = remember(uiState.bookEntries) {
        uiState.bookEntries.mapNotNullTo(mutableSetOf()) { syncIdForMetadata(it.metadata) }
    }
    val syncRunning = httpSyncStatus is SyncStatus.Running
    val cloudBooks = remember(cloudRecords, cloudDownloads, installedSyncIds, syncRunning, uiState.sortOption, uiState.remoteActivity, httpSyncSettings) {
        // Without a server there is nothing to download them from; the v2 rollback engine
        // downloads every book itself and keeps no catalogue.
        if (httpSyncSettings?.isConfigured != true || httpSyncSettings?.useV3Sync != true) {
            emptyList()
        } else {
            cloudBookItems(cloudRecords, cloudDownloads, installedSyncIds, syncRunning, uiState.sortOption, uiState.remoteActivity, cloudStore::coverFile)
        }
    }
    val cloudScope = rememberCoroutineScope()
    // Manga tapped since the last sync ended, and whether one was tapped while a sync ran.
    var tappedCloudSyncIds by remember { mutableStateOf(emptySet<String>()) }
    var cloudTappedDuringSync by remember { mutableStateOf(false) }
    var cloudSyncProblem by remember { mutableStateOf<SyncStatus?>(null) }
    val epubFolderScanner = remember(context) { SafImportDirectoryScanner(context.contentResolver) }
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var contextMenuTarget by remember { mutableStateOf<BookContextMenuTarget?>(null) }
    var deleteCandidate by remember { mutableStateOf<BookEntry?>(null) }
    var markReadCandidate by remember { mutableStateOf<BookEntry?>(null) }
    var renameCandidate by remember { mutableStateOf<BookEntry?>(null) }
    val renameTextState = rememberTextFieldState()
    val renameScrollState = rememberScrollState()
    var bulkDeleteCandidates by remember { mutableStateOf<List<BookEntry>?>(null) }
    var showShelfManagement by remember { mutableStateOf(false) }

    val importer = rememberLauncherForActivityResult(MultipleFileImportContent()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val imports = uris.map { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            BookImportItem(
                uri = uri,
                displayName = context.contentResolver.importDisplayName(uri),
            )
        }
        booksViewModel.importBooks(imports)
    }

    val epubFolderImporter = rememberLauncherForActivityResult(DirectoryImportContent()) { treeUri: Uri? ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        booksViewModel.importBookFolderItems {
            withContext(Dispatchers.IO) {
                epubFolderScanner.scan(treeUri, ImportFileType.Epub).map { file ->
                    BookImportItem(
                        uri = file.key,
                        displayName = file.displayName,
                    )
                }
            }
        }
    }

    val mangaFolderImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        booksViewModel.importMokuroFolder(treeUri)
    }

    fun launchBookImporter() {
        importer.launch(bookshelfFileImportMimeTypes())
    }

    fun launchEpubFolderImporter() {
        epubFolderImporter.launch(Unit)
    }

    fun launchMangaFolderImporter() {
        mangaFolderImporter.launch(null)
    }

    LaunchedEffect(refreshKey) {
        booksViewModel.reloadBookEntries()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(booksViewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { booksViewModel.followLibrary() }
    }

    LaunchedEffect(httpSyncStatus) {
        val status = httpSyncStatus
        if (status is SyncStatus.Done || status is SyncStatus.Failed) {
            // A partial sync may still have imported books or updated reading positions.
            booksViewModel.reloadBookEntries()
        }
        if (status is SyncStatus.Running || tappedCloudSyncIds.isEmpty()) return@LaunchedEffect
        // The sync carrying the shelf's taps ended: say why when a tapped manga did not arrive.
        val tapped = tappedCloudSyncIds
        val failedDownload = status is SyncStatus.Done && cloudStore.books.value.any {
            it.syncId in tapped && it.downloadError != null
        }
        if (status is SyncStatus.Failed || failedDownload) cloudSyncProblem = status
        // A sync that failed outright (the server refused it) downloads nothing later either.
        if (status is SyncStatus.Failed) tapped.forEach { cloudStore.cancelRequest(it) }
        // A tap that landed after the sync's last pass was planned gets its own sync.
        val restart = status is SyncStatus.Done && cloudTappedDuringSync && cloudStore.hasUnplannedRequests()
        cloudTappedDuringSync = false
        if (restart) {
            appContainer.httpSyncManualSync.start()
        } else {
            tappedCloudSyncIds = emptySet()
        }
    }

    LaunchedEffect(cloudStore) {
        cloudStore.reload()
        // A download the app was closed during (Stop withdraws taps, so a saved one was
        // interrupted) picks up where it stopped, like Android resuming the transfer job.
        val settings = appContainer.httpSyncSettingsRepository.settings.first()
        val manualSync = appContainer.httpSyncManualSync
        if (cloudStore.claimInterruptedDownloads() && settings.isConfigured && settings.useV3Sync &&
            manualSync.status.value is SyncStatus.Idle && cloudStore.hasRequestedDownloads()
        ) {
            tappedCloudSyncIds = cloudStore.books.value.filter { it.downloadRequestedAt != null }.mapTo(mutableSetOf()) { it.syncId }
            manualSync.start()
            if (manualSync.status.value is SyncStatus.Failed) tappedCloudSyncIds = emptySet()
        }
    }

    // A downloaded manga leaves the catalogue the moment it is installed, while its sync may
    // still be running: show the book right away instead of when the sync ends.
    val cloudSyncIds = remember(cloudRecords) { cloudRecords.mapTo(mutableSetOf()) { it.syncId } }
    var previousCloudSyncIds by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(cloudSyncIds) {
        val previous = previousCloudSyncIds
        previousCloudSyncIds = cloudSyncIds
        if (previous != null && !cloudSyncIds.containsAll(previous)) booksViewModel.reloadBookEntries()
    }

    LaunchedEffect(Unit) {
        booksViewModel.rebuildLookupQuery()
    }

    LaunchedEffect(sasayakiSettings.enabled) {
        booksViewModel.setSasayakiEnabled(sasayakiSettings.enabled)
    }

    LaunchedEffect(pendingImportUri) {
        val uri = pendingImportUri ?: return@LaunchedEffect
        onPendingImportConsumed()
        booksViewModel.importBook(uri)
    }

    LaunchedEffect(uiState.openReaderRequest) {
        val request = uiState.openReaderRequest ?: return@LaunchedEffect
        onOpenReader(request.bookId, request.contentType)
        booksViewModel.consumeOpenReaderEvent()
    }

    BooksTab(
        modifier = modifier,
        layoutSpec = layoutSpec,
        bookEntries = uiState.bookEntries,
        sections = uiState.sections,
        bookProgressById = uiState.bookProgressById,
        coverSourcesById = uiState.coverSourcesById,
        pretranslatedBookIds = uiState.pretranslatedBookIds,
        sortOption = uiState.sortOption,
        hasLoadedBooks = uiState.hasLoadedBooks,
        isLoading = uiState.isLoading,
        blockingProgressMessage = uiState.blockingProgressMessage,
        shelves = uiState.shelves,
        isSelecting = uiState.isSelecting,
        selectedBookIds = uiState.selectedBookIds,
        shelfExpansionState = uiState.shelfExpansionState,
        sortMenuExpanded = sortMenuExpanded,
        onSortMenuExpandedChange = { sortMenuExpanded = it },
        onSortChange = {
            sortMenuExpanded = false
            booksViewModel.changeSort(it)
        },
        onStartSelecting = booksViewModel::startSelecting,
        onClearSelection = booksViewModel::clearSelection,
        onToggleSelectedBook = booksViewModel::toggleSelectedBook,
        onShelfExpandedChange = booksViewModel::setShelfExpanded,
        onMoveSelectedBooks = booksViewModel::moveSelectedBooks,
        onDeleteSelectedBooks = {
            bulkDeleteCandidates = booksViewModel.selectedBooksForDeletion().takeIf { it.isNotEmpty() }
        },
        onManageShelves = { showShelfManagement = true },
        onImport = ::launchBookImporter,
        onImportEpubFolder = ::launchEpubFolderImporter,
        onImportMangaFolder = ::launchMangaFolderImporter,
        onOpenStudy = onOpenStudy,
        onOpenStatistics = onOpenStatistics,
        onOpenBook = booksViewModel::openBook,
        contextMenuTarget = contextMenuTarget,
        onContextMenuTargetChange = { contextMenuTarget = it },
        onDeleteCandidate = { deleteCandidate = it },
        onMarkReadCandidate = { markReadCandidate = it },
        onRenameCandidate = {
            renameCandidate = it
            renameTextState.replaceTextAndSelectStart(it.displayTitle)
        },
        onMoveBook = booksViewModel::moveBook,
        sasayakiEnabled = uiState.sasayakiEnabled,
        onMatchSasayaki = { entry ->
            onOpenSasayakiMatch(SasayakiMatchRequest(entry.metadata.id, entry))
        },
        syncSettings = syncSettings,
        onSyncBook = { entry, direction ->
            booksViewModel.syncBook(
                entry = entry,
                direction = direction,
                syncStats = readerSettings.statisticsSyncEnabled,
                statsSyncMode = readerSettings.statisticsSyncMode,
                syncAudioBook = sasayakiSettings.enabled && sasayakiSettings.syncEnabled,
            )
        },
        cloudBooks = cloudBooks,
        onDownloadCloudBook = { item ->
            cloudScope.launch {
                // The download runs inside a full sync, which also brings the book's bookmark,
                // chats and statistics. A sync already running takes the tap in another pass.
                if (!cloudStore.requestDownload(item.syncId)) return@launch
                tappedCloudSyncIds = tappedCloudSyncIds + item.syncId
                val manualSync = appContainer.httpSyncManualSync
                if (manualSync.status.value is SyncStatus.Running) {
                    cloudTappedDuringSync = true
                    return@launch
                }
                manualSync.start()
                // Offline, start() fails at once, and the same failure twice is no status change.
                // Nothing will download the book, so it is not left waiting either.
                val failed = manualSync.status.value as? SyncStatus.Failed
                if (failed != null) {
                    cloudStore.cancelRequest(item.syncId)
                    cloudSyncProblem = failed
                    tappedCloudSyncIds = emptySet()
                }
            }
        },
    )

    cloudSyncProblem?.let { status ->
        HttpSyncStatusDialog(
            status = status,
            onDismiss = { cloudSyncProblem = null },
            onStop = { cloudSyncProblem = null },
        )
    }

    uiState.statusMessage?.let { message ->
        AlertDialog(
            onDismissRequest = booksViewModel::consumeStatusMessage,
            text = { Text(message.asString()) },
            confirmButton = {
                TextButton(onClick = booksViewModel::consumeStatusMessage) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }

    uiState.errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = booksViewModel::consumeErrorMessage,
            title = { Text(stringResource(R.string.dialog_error_title)) },
            text = { Text(message.asString()) },
            confirmButton = {
                TextButton(onClick = booksViewModel::consumeErrorMessage) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }

    deleteCandidate?.let { candidate ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text(stringResource(R.string.bookshelf_delete_book_title_format, candidate.displayTitle)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        booksViewModel.deleteBook(candidate)
                        deleteCandidate = null
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    markReadCandidate?.let { candidate ->
        AlertDialog(
            onDismissRequest = { markReadCandidate = null },
            title = { Text(stringResource(R.string.bookshelf_mark_read_title_format, candidate.displayTitle)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        booksViewModel.markRead(candidate)
                        markReadCandidate = null
                    },
                ) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { markReadCandidate = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    renameCandidate?.let { candidate ->
        LaunchedEffect(candidate.metadata.id) {
            renameScrollState.scrollTo(0)
        }

        AlertDialog(
            onDismissRequest = { renameCandidate = null },
            title = { Text(stringResource(R.string.action_rename)) },
            text = {
                OutlinedTextField(
                    state = renameTextState,
                    label = { Text(stringResource(R.string.bookshelf_title_label)) },
                    lineLimits = hoshiSingleLineTextFieldLineLimits(),
                    scrollState = renameScrollState,
                    colors = hoshiOutlinedTextFieldColors(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        booksViewModel.renameBook(candidate, renameTextState.text.toString())
                        renameCandidate = null
                    },
                ) {
                    Text(stringResource(R.string.action_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameCandidate = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    bulkDeleteCandidates?.let { candidates ->
        AlertDialog(
            onDismissRequest = { bulkDeleteCandidates = null },
            title = {
                Text(
                    pluralStringResource(
                        R.plurals.bookshelf_bulk_delete_title,
                        candidates.size,
                        candidates.size,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        booksViewModel.deleteSelectedBooks(candidates)
                        bulkDeleteCandidates = null
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { bulkDeleteCandidates = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showShelfManagement) {
        ShelfManagementDialog(
            shelves = uiState.shelves,
            showReading = uiState.showReading,
            onShowReadingChange = booksViewModel::changeShowReading,
            onCreateShelf = booksViewModel::createShelf,
            onDeleteShelf = booksViewModel::deleteShelf,
            onMoveShelf = booksViewModel::moveShelf,
            onDismiss = { showShelfManagement = false },
        )
    }
}

@Composable
internal fun HoshiMainShell(
    selectedTab: MainTab,
    onSelectedTabChange: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
    hideNavigation: Boolean = false,
    content: @Composable (Modifier, MainShellLayoutSpec) -> Unit,
) {
    val navigationTab = if (selectedTab in extraTabs()) MainTab.Extra else selectedTab
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val layoutSpec = MainShellLayoutSpec.forWidthDp(maxWidth.value.toInt())
        val compact = layoutSpec.navigationLayout == MainShellNavigationLayout.BottomBar
        val showBottomBar = compact && !hideNavigation
        // Keep the content at a single composition location across rotation and
        // fullscreen changes. Moving it between scaffolds would reload a live WebView.
        NavigationSuiteScaffold(
            modifier = Modifier.fillMaxSize(),
            layoutType = if (compact || hideNavigation) NavigationSuiteType.None else NavigationSuiteType.NavigationRail,
            navigationSuiteItems = {
                visibleMainTabs().forEach { tab ->
                    item(
                        selected = tab == navigationTab,
                        onClick = { onSelectedTabChange(tab) },
                        icon = { MainTabGlyph(tab, Modifier.size(24.dp)) },
                        label = { Text(stringResource(tab.labelRes)) },
                    )
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground,
                contentWindowInsets = WindowInsets(0.dp, 0.dp, 0.dp, 0.dp),
                bottomBar = {
                    if (showBottomBar) {
                        HoshiCompactBottomNavigation(
                            selectedTab = navigationTab,
                            onSelectedTabChange = onSelectedTabChange,
                            layoutSpec = layoutSpec,
                        )
                    }
                },
            ) { innerPadding ->
                Box(Modifier.fillMaxSize()) {
                    content(Modifier.fillMaxSize().padding(innerPadding), layoutSpec)
                    if (showBottomBar) {
                        HorizontalDivider(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = innerPadding.calculateBottomPadding()),
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
            }
        }
    }
}

internal const val CompactNavigationBarTag = "compact-navigation-bar"

@Composable
private fun HoshiCompactBottomNavigation(
    selectedTab: MainTab,
    onSelectedTabChange: (MainTab) -> Unit,
    layoutSpec: MainShellLayoutSpec,
) {
    val containerColor = MaterialTheme.colorScheme.background
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(CompactNavigationBarTag),
        color = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column {
            Spacer(Modifier.height(4.dp))
            NavigationBar(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(layoutSpec.compactNavigationHeightDp.dp),
                containerColor = containerColor,
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 0.dp,
                windowInsets = WindowInsets(0.dp, 0.dp, 0.dp, 0.dp),
            ) {
                visibleMainTabs().forEach { tab ->
                    NavigationBarItem(
                        selected = tab == selectedTab,
                        onClick = { onSelectedTabChange(tab) },
                        icon = { MainTabGlyph(tab, Modifier.size(24.dp)) },
                        label = {
                            Text(
                                text = stringResource(tab.labelRes),
                                maxLines = 1,
                                style = MaterialTheme.typography.labelMedium,
                                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
                                    minFontSize = 8.sp, maxFontSize = 12.sp,
                                ),
                            )
                        },
                    )
                }
            }
            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding(),
            )
        }
    }
}

@Composable
internal fun MainShellTextStyle.toTextStyle(): TextStyle =
    when (this) {
        MainShellTextStyle.BodyLarge -> MaterialTheme.typography.bodyLarge
        MainShellTextStyle.TitleMedium -> MaterialTheme.typography.titleMedium
        MainShellTextStyle.TitleLarge -> MaterialTheme.typography.titleLarge
    }

internal fun MainShellFontWeight.toFontWeight(): FontWeight =
    when (this) {
        MainShellFontWeight.Normal -> FontWeight.Normal
        MainShellFontWeight.Medium -> FontWeight.Medium
        MainShellFontWeight.SemiBold -> FontWeight.SemiBold
    }

internal data class BookContextMenuTarget(
    val sectionKey: String,
    val bookId: String,
)

internal fun bookContextMenuTarget(
    section: BookshelfSectionModel,
    entry: BookEntry,
): BookContextMenuTarget =
    BookContextMenuTarget(
        sectionKey = section.layoutKey,
        bookId = entry.metadata.id,
    )

internal fun isBookContextMenuExpanded(
    activeTarget: BookContextMenuTarget?,
    section: BookshelfSectionModel,
    entry: BookEntry,
): Boolean =
    activeTarget == bookContextMenuTarget(section, entry)

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun BooksTab(
    layoutSpec: MainShellLayoutSpec,
    bookEntries: List<BookEntry>,
    sections: List<BookshelfSectionModel>,
    bookProgressById: Map<String, Double>,
    coverSourcesById: Map<String, BookCoverSource>,
    pretranslatedBookIds: Set<String>,
    sortOption: BookSortOption,
    hasLoadedBooks: Boolean,
    isLoading: Boolean,
    blockingProgressMessage: UiText?,
    shelves: List<BookShelf>,
    isSelecting: Boolean,
    selectedBookIds: Set<String>,
    shelfExpansionState: Map<String, Boolean>,
    sortMenuExpanded: Boolean,
    onSortMenuExpandedChange: (Boolean) -> Unit,
    onSortChange: (BookSortOption) -> Unit,
    onStartSelecting: () -> Unit,
    onClearSelection: () -> Unit,
    onToggleSelectedBook: (BookEntry) -> Unit,
    onShelfExpandedChange: (String, Boolean) -> Unit,
    onMoveSelectedBooks: (String?) -> Unit,
    onDeleteSelectedBooks: () -> Unit,
    onManageShelves: () -> Unit,
    onImport: () -> Unit,
    onImportEpubFolder: () -> Unit,
    onImportMangaFolder: () -> Unit,
    onOpenStudy: () -> Unit,
    onOpenStatistics: () -> Unit,
    onOpenBook: (BookEntry) -> Unit,
    contextMenuTarget: BookContextMenuTarget?,
    onContextMenuTargetChange: (BookContextMenuTarget?) -> Unit,
    onDeleteCandidate: (BookEntry) -> Unit,
    onMarkReadCandidate: (BookEntry) -> Unit,
    onRenameCandidate: (BookEntry) -> Unit,
    onMoveBook: (BookEntry, String?) -> Unit,
    sasayakiEnabled: Boolean,
    onMatchSasayaki: (BookEntry) -> Unit,
    syncSettings: SyncSettings,
    onSyncBook: (BookEntry, SyncDirection?) -> Unit,
    cloudBooks: List<CloudBookItem>,
    onDownloadCloudBook: (CloudBookItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val fileTaskBlocked = blockingProgressMessage != null
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        contentWindowInsets = WindowInsets(0.dp, 0.dp, 0.dp, 0.dp),
        topBar = {
            BooksTopAppBar(
                layoutSpec = layoutSpec,
                sortMenuExpanded = sortMenuExpanded,
                sortOption = sortOption,
                onSortMenuExpandedChange = onSortMenuExpandedChange,
                onSortChange = onSortChange,
                shelves = shelves,
                isSelecting = isSelecting,
                selectedCount = selectedBookIds.size,
                enabled = !fileTaskBlocked,
                onStartSelecting = onStartSelecting,
                onClearSelection = onClearSelection,
                onMoveSelectedBooks = onMoveSelectedBooks,
                onDeleteSelectedBooks = onDeleteSelectedBooks,
                onManageShelves = onManageShelves,
                onImport = onImport,
                onImportEpubFolder = onImportEpubFolder,
                onImportMangaFolder = onImportMangaFolder,
                onOpenStudy = onOpenStudy,
                onOpenStatistics = onOpenStatistics,
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            val contentWidthDp = layoutSpec.constrainedContentWidthDp(maxWidth.value.toInt())
            val bookContentAlignment = if (layoutSpec.navigationLayout == MainShellNavigationLayout.NavigationRail) {
                Alignment.TopStart
            } else {
                Alignment.TopCenter
            }
            val contentModifier = Modifier
                .align(bookContentAlignment)
                .widthIn(max = layoutSpec.contentMaxWidthDp.dp)
                .fillMaxWidth()

            when {
                isLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                !hasLoadedBooks -> Box(Modifier.fillMaxSize())
                hasLoadedBooks && bookEntries.isEmpty() && cloudBooks.isEmpty() -> EmptyBooksView(
                    enabled = !fileTaskBlocked,
                    onImport = onImport,
                    onImportMangaFolder = onImportMangaFolder,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .widthIn(max = layoutSpec.contentMaxWidthDp.dp)
                        .fillMaxWidth()
                        .padding(horizontal = layoutSpec.pageHorizontalPaddingDp.dp),
                )
                else -> CompositionLocalProvider(LocalOverscrollFactory provides null) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(layoutSpec.bookGridColumns(contentWidthDp)),
                        modifier = contentModifier.fillMaxHeight(),
                        contentPadding = PaddingValues(
                            start = layoutSpec.pageHorizontalPaddingDp.dp,
                            end = layoutSpec.pageHorizontalPaddingDp.dp,
                            top = layoutSpec.bookGridTopPaddingDp.dp,
                            bottom = layoutSpec.bookGridBottomPaddingDp.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(layoutSpec.bookGridSpacingDp.dp),
                        verticalArrangement = Arrangement.spacedBy(layoutSpec.bookGridVerticalSpacingDp.dp),
                    ) {
                        sections.filter { it.books.isNotEmpty() }.forEach { section ->
                            val collapseKey = section.collapseKey
                            val isExpanded = if (!section.isCollapsible) {
                                true
                            } else {
                                collapseKey?.let { key -> shelfExpansionState[key] ?: section.isReading } ?: true
                            }
                            item(
                                key = "header:${section.layoutKey}",
                                contentType = "sectionHeader",
                                span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) },
                            ) {
                                BookshelfSectionHeader(
                                    title = section.titleRes?.let { stringResource(it) } ?: section.title,
                                    count = section.books.size,
                                    layoutSpec = layoutSpec,
                                    isCollapsible = section.isCollapsible,
                                    isExpanded = isExpanded,
                                    onToggle = {
                                        collapseKey?.let { key ->
                                            onShelfExpandedChange(key, !isExpanded)
                                        }
                                    },
                                )
                            }
                            if (isExpanded) {
                                items(
                                    items = section.books,
                                    key = { "${section.layoutKey}:${it.metadata.id}" },
                                    contentType = { "book" },
                                ) { entry ->
                                    Box {
                                        BookGridCell(
                                            entry = entry,
                                            progress = bookProgressById[entry.metadata.id] ?: 0.0,
                                            coverSource = coverSourcesById[entry.metadata.id],
                                            hasPretranslations = entry.metadata.id in pretranslatedBookIds,
                                            layoutSpec = layoutSpec,
                                            isSelecting = isSelecting,
                                            isSelected = entry.metadata.id in selectedBookIds,
                                            enabled = !fileTaskBlocked,
                                            onOpen = { onOpenBook(entry) },
                                            onToggleSelected = { onToggleSelectedBook(entry) },
                                            onLongPress = {
                                                if (!isSelecting) {
                                                    onContextMenuTargetChange(bookContextMenuTarget(section, entry))
                                                }
                                            },
                                        )
                                        BookContextMenu(
                                            entry = entry,
                                            shelves = shelves,
                                            currentShelfName = section.shelfName,
                                            hideMove = section.isReading,
                                            expanded = isBookContextMenuExpanded(contextMenuTarget, section, entry),
                                            sasayakiEnabled = sasayakiEnabled,
                                            onDismiss = { onContextMenuTargetChange(null) },
                                            onMoveBook = onMoveBook,
                                            onMatchSasayaki = onMatchSasayaki,
                                            onMarkReadCandidate = onMarkReadCandidate,
                                            onRenameCandidate = onRenameCandidate,
                                            onDeleteCandidate = onDeleteCandidate,
                                            syncSettings = syncSettings,
                                            onSyncBook = onSyncBook,
                                        )
                                    }
                                }
                            } else {
                                item(
                                    key = "preview:${section.layoutKey}",
                                    contentType = "collapsedPreview",
                                    span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !fileTaskBlocked) {
                                                collapseKey?.let { key ->
                                                    onShelfExpandedChange(key, true)
                                                }
                                            },
                                        horizontalArrangement = Arrangement.spacedBy(CollapsedShelfCoverSpacingDp.dp),
                                    ) {
                                        val collapsedCoverWidthDp =
                                            layoutSpec.collapsedShelfPreviewCoverWidthDp(contentWidthDp)
                                        section.books.take(layoutSpec.collapsedShelfPreviewColumns(contentWidthDp)).forEach { entry ->
                                            BookCoverCard(
                                                coverSource = coverSourcesById[entry.metadata.id],
                                                hasPretranslations = entry.metadata.id in pretranslatedBookIds,
                                                modifier = Modifier.width(collapsedCoverWidthDp.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (cloudBooks.isNotEmpty()) {
                            // Manga on the sync server only, kept apart from the library like a shelf.
                            // Open when it is all there is to show.
                            val isCloudExpanded = shelfExpansionState[CLOUD_SECTION_KEY] ?: bookEntries.isEmpty()
                            item(
                                key = "header:$CLOUD_SECTION_KEY",
                                contentType = "sectionHeader",
                                span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) },
                            ) {
                                BookshelfSectionHeader(
                                    title = stringResource(R.string.bookshelf_section_cloud),
                                    count = cloudBooks.size,
                                    layoutSpec = layoutSpec,
                                    isCollapsible = true,
                                    isExpanded = isCloudExpanded,
                                    onToggle = { onShelfExpandedChange(CLOUD_SECTION_KEY, !isCloudExpanded) },
                                )
                            }
                            if (isCloudExpanded) {
                                items(
                                    items = cloudBooks,
                                    key = { "$CLOUD_SECTION_KEY:${it.syncId}" },
                                    contentType = { "cloudBook" },
                                ) { item ->
                                    CloudBookGridCell(
                                        item = item,
                                        layoutSpec = layoutSpec,
                                        enabled = !fileTaskBlocked && !isSelecting,
                                        onDownload = { onDownloadCloudBook(item) },
                                    )
                                }
                            } else {
                                item(
                                    key = "preview:$CLOUD_SECTION_KEY",
                                    contentType = "collapsedPreview",
                                    span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !fileTaskBlocked) {
                                                onShelfExpandedChange(CLOUD_SECTION_KEY, true)
                                            },
                                        horizontalArrangement = Arrangement.spacedBy(CollapsedShelfCoverSpacingDp.dp),
                                    ) {
                                        val collapsedCoverWidthDp =
                                            layoutSpec.collapsedShelfPreviewCoverWidthDp(contentWidthDp)
                                        cloudBooks.take(layoutSpec.collapsedShelfPreviewColumns(contentWidthDp)).forEach { item ->
                                            CloudBookCover(item, Modifier.width(collapsedCoverWidthDp.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            blockingProgressMessage?.let { message ->
                HoshiBlockingProgressOverlay(
                    message = message.asString(),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun BooksTopAppBar(
    layoutSpec: MainShellLayoutSpec,
    sortMenuExpanded: Boolean,
    sortOption: BookSortOption,
    onSortMenuExpandedChange: (Boolean) -> Unit,
    onSortChange: (BookSortOption) -> Unit,
    shelves: List<BookShelf>,
    isSelecting: Boolean,
    selectedCount: Int,
    enabled: Boolean,
    onStartSelecting: () -> Unit,
    onClearSelection: () -> Unit,
    onMoveSelectedBooks: (String?) -> Unit,
    onDeleteSelectedBooks: () -> Unit,
    onManageShelves: () -> Unit,
    onImport: () -> Unit,
    onImportEpubFolder: () -> Unit,
    onImportMangaFolder: () -> Unit,
    onOpenStudy: () -> Unit,
    onOpenStatistics: () -> Unit,
) {
    var moveMenuExpanded by remember { mutableStateOf(false) }
    var importMenuExpanded by remember { mutableStateOf(false) }
    CenterAlignedTopAppBar(
        title = {
            Text(
                text = if (isSelecting) {
                    stringResource(R.string.bookshelf_selected_count_format, selectedCount)
                } else {
                    stringResource(R.string.main_tab_books)
                },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        },
        navigationIcon = {
            if (isSelecting) {
                TextButton(onClick = onClearSelection, enabled = enabled) {
                    Text(stringResource(R.string.action_done), fontWeight = FontWeight.SemiBold)
                }
            } else {
                Row {
                    Box {
                        IconButton(
                            onClick = { onSortMenuExpandedChange(true) },
                            enabled = enabled,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Sort,
                                contentDescription = stringResource(R.string.bookshelf_sort_books),
                            )
                        }
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { onSortMenuExpandedChange(false) },
                        ) {
                            SortMenuHeader(text = stringResource(R.string.bookshelf_sorting_by))
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.bookshelf_sort_recent)) },
                                trailingIcon = selectedSortIcon(BookSortOption.Recent, sortOption),
                                onClick = { onSortChange(BookSortOption.Recent) },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.bookshelf_sort_title)) },
                                trailingIcon = selectedSortIcon(BookSortOption.Title, sortOption),
                                onClick = { onSortChange(BookSortOption.Title) },
                            )
                        }
                    }
                    IconButton(onClick = onStartSelecting, enabled = enabled) {
                        Icon(
                            imageVector = Icons.Rounded.Done,
                            contentDescription = stringResource(R.string.bookshelf_select_books),
                        )
                    }
                }
            }
        },
        actions = {
            if (isSelecting) {
                Box {
                    IconButton(
                        onClick = { moveMenuExpanded = true },
                        enabled = enabled && selectedCount > 0,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FolderOpen,
                            contentDescription = stringResource(R.string.bookshelf_move_selected_books),
                        )
                    }
                    DropdownMenu(
                        expanded = moveMenuExpanded,
                        onDismissRequest = { moveMenuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.bookshelf_no_shelf)) },
                            onClick = {
                                moveMenuExpanded = false
                                onMoveSelectedBooks(null)
                            },
                        )
                        shelves.forEach { shelf ->
                            DropdownMenuItem(
                                text = { Text(shelf.name) },
                                onClick = {
                                    moveMenuExpanded = false
                                    onMoveSelectedBooks(shelf.name)
                                },
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onDeleteSelectedBooks,
                    enabled = enabled && selectedCount > 0,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Delete,
                        contentDescription = stringResource(R.string.bookshelf_delete_selected_books),
                    )
                }
            } else {
                IconButton(onClick = onOpenStudy, enabled = enabled) {
                    Icon(Icons.Rounded.Style, contentDescription = stringResource(R.string.study_decks))
                }
                IconButton(onClick = onOpenStatistics, enabled = enabled) {
                    Icon(
                        imageVector = Icons.Rounded.QueryStats,
                        contentDescription = stringResource(R.string.bookshelf_statistics),
                    )
                }
                HttpSyncBookshelfButton(enabled = enabled)
                IconButton(onClick = onManageShelves, enabled = enabled) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = stringResource(R.string.bookshelf_manage_shelves),
                    )
                }
                Box {
                    IconButton(onClick = { importMenuExpanded = true }, enabled = enabled) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = stringResource(R.string.bookshelf_import_books),
                        )
                    }
                    DropdownMenu(
                        expanded = importMenuExpanded,
                        onDismissRequest = { importMenuExpanded = false },
                    ) {
                        SortMenuHeader(text = stringResource(R.string.action_import))
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.bookshelf_import_epub_or_manga_files)) },
                            onClick = {
                                importMenuExpanded = false
                                onImport()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.bookshelf_import_epub_folder)) },
                            onClick = {
                                importMenuExpanded = false
                                onImportEpubFolder()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.bookshelf_import_manga_folder)) },
                            onClick = {
                                importMenuExpanded = false
                                onImportMangaFolder()
                            },
                        )
                    }
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            scrolledContainerColor = MaterialTheme.colorScheme.background,
        ),
    )
}

private fun selectedSortIcon(
    option: BookSortOption,
    selectedOption: BookSortOption,
): (@Composable () -> Unit)? =
    if (option == selectedOption) {
        {
            Icon(
                imageVector = Icons.Rounded.Done,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    } else {
        null
    }

@Composable
private fun SortMenuHeader(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun BookshelfSectionHeader(
    title: String,
    count: Int,
    layoutSpec: MainShellLayoutSpec,
    isCollapsible: Boolean = false,
    isExpanded: Boolean = true,
    onToggle: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = isCollapsible, onClick = onToggle)
            .padding(vertical = layoutSpec.shelfHeaderVerticalPaddingDp.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = layoutSpec.shelfTitleTextStyle.toTextStyle(),
            fontWeight = layoutSpec.shelfTitleFontWeight.toFontWeight(),
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = count.toString(),
            style = layoutSpec.shelfCountTextStyle.toTextStyle(),
            color = Color(0xFF8C8C92),
        )
        if (isCollapsible) {
            Spacer(Modifier.width(8.dp))
            ChevronRightGlyph(
                MaterialTheme.colorScheme.onBackground,
                Modifier
                    .size(20.dp)
                    .rotate(if (isExpanded) 90f else 0f),
            )
        }
    }
}

@Composable
internal fun BookGridCell(
    entry: BookEntry,
    progress: Double,
    coverSource: BookCoverSource?,
    hasPretranslations: Boolean,
    layoutSpec: MainShellLayoutSpec,
    isSelecting: Boolean,
    isSelected: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onToggleSelected: () -> Unit,
    onLongPress: () -> Unit,
) {
    Column(
        modifier = Modifier.combinedClickable(
            enabled = enabled,
            onClick = {
                if (isSelecting) {
                    onToggleSelected()
                } else {
                    onOpen()
                }
            },
            onLongClick = onLongPress,
        ),
    ) {
        Box {
            BookCoverCard(coverSource = coverSource, hasPretranslations = hasPretranslations)
            if (isSelecting) {
                Icon(
                    imageVector = if (isSelected) {
                        Icons.Rounded.CheckCircle
                    } else {
                        Icons.Rounded.RadioButtonUnchecked
                    },
                    contentDescription = if (isSelected) {
                        stringResource(R.string.bookshelf_selected)
                    } else {
                        stringResource(R.string.bookshelf_not_selected)
                    },
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(MaterialTheme.colorScheme.background, RoundedCornerShape(100))
                        .size(28.dp),
                )
            } else if (isBookCompleted(progress)) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = stringResource(R.string.bookshelf_read),
                    tint = Color(0xFF8C8C92),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .background(MaterialTheme.colorScheme.background, RoundedCornerShape(100))
                        .size(28.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        ReadingProgressPill(
            progress = progress,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.displayTitle,
            style = layoutSpec.bookTitleTextStyle.toTextStyle(),
            fontWeight = layoutSpec.bookTitleFontWeight.toFontWeight(),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun BookCoverCard(
    coverSource: BookCoverSource?,
    hasPretranslations: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val cachedBitmap = remember(coverSource?.cacheKey) {
        BookCoverBitmapCache.get(coverSource)
    }
    val bitmap by produceState<Bitmap?>(initialValue = cachedBitmap, key1 = coverSource) {
        if (cachedBitmap == null) {
            value = BookCoverBitmapCache.load(coverSource)
        }
    }
    val outerShape = RoundedCornerShape(7.dp)
    val innerShape = RoundedCornerShape(6.dp)
    val coverPlaceholderColor = Color.Gray.copy(alpha = 0.3f)
    val coverContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
    val coverBorderColor = if (LocalHoshiDarkTheme.current) {
        Color.White.copy(alpha = 0.18f)
    } else {
        Color.Black.copy(alpha = 0.06f)
    }
    Box(
        modifier = Modifier
            .then(modifier)
            .fillMaxWidth()
            .aspectRatio(BookCoverAspectRatio)
            .clip(outerShape)
            .background(coverContainerColor)
            .border(BorderStroke(1.dp, coverBorderColor), outerShape)
            .padding(3.dp),
        contentAlignment = Alignment.Center,
    ) {
        val coverModifier = Modifier
            .fillMaxSize()
            .clip(innerShape)
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = coverModifier.background(coverPlaceholderColor),
            )
        } else {
            Box(
                modifier = coverModifier.background(coverPlaceholderColor),
            )
        }
        if (hasPretranslations) {
            Icon(
                imageVector = Icons.Rounded.Translate,
                contentDescription = stringResource(R.string.bookshelf_pretranslated),
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.align(Alignment.TopStart)
                    .padding(4.dp)
                    .background(MaterialTheme.colorScheme.tertiaryContainer, RoundedCornerShape(5.dp))
                    .padding(4.dp)
                    .size(16.dp),
            )
        }
    }
}

private object BookCoverBitmapCache {
    private const val MaxCoverDimensionPx = 768
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun get(coverSource: BookCoverSource?): Bitmap? {
        coverSource ?: return null
        return synchronized(cache) {
            cache.get(coverSource.cacheKey)
        }
    }

    suspend fun load(coverSource: BookCoverSource?): Bitmap? = withContext(Dispatchers.IO) {
        coverSource ?: return@withContext null
        synchronized(cache) {
            cache.get(coverSource.cacheKey)?.let { return@withContext it }
        }
        val bitmap = decodeSampledCoverBitmap(File(coverSource.path), MaxCoverDimensionPx) ?: return@withContext null
        bitmap.prepareToDraw()
        synchronized(cache) {
            cache.put(coverSource.cacheKey, bitmap)
        }
        bitmap
    }
}

private const val BookCoverAspectRatio = 0.709f

internal fun coverDecodeSampleSize(width: Int, height: Int, maxDimensionPx: Int): Int {
    if (width <= 0 || height <= 0 || maxDimensionPx <= 0) return 1
    var sampleSize = 1
    while (max(width / (sampleSize * 2), height / (sampleSize * 2)) >= maxDimensionPx) {
        sampleSize *= 2
    }
    return sampleSize
}

internal data class CoverThumbnailSize(
    val width: Int,
    val height: Int,
)

internal fun coverThumbnailSize(width: Int, height: Int, maxDimensionPx: Int): CoverThumbnailSize {
    if (width <= 0 || height <= 0 || maxDimensionPx <= 0) {
        return CoverThumbnailSize(width = width, height = height)
    }
    val longest = max(width, height)
    if (longest <= maxDimensionPx) {
        return CoverThumbnailSize(width = width, height = height)
    }
    val scale = maxDimensionPx.toDouble() / longest.toDouble()
    return CoverThumbnailSize(
        width = max(1, (width * scale).toInt()),
        height = max(1, (height * scale).toInt()),
    )
}

private fun decodeSampledCoverBitmap(file: File, maxDimensionPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val options = BitmapFactory.Options().apply {
        inSampleSize = coverDecodeSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx)
    }
    val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
    val targetSize = coverThumbnailSize(decoded.width, decoded.height, maxDimensionPx)
    if (targetSize.width == decoded.width && targetSize.height == decoded.height) {
        return decoded
    }
    val scaled = Bitmap.createScaledBitmap(decoded, targetSize.width, targetSize.height, true)
    if (scaled !== decoded) {
        decoded.recycle()
    }
    return scaled
}

@Composable
private fun ReadingProgressPill(progress: Double, modifier: Modifier = Modifier) {
    val clamped = progress.coerceIn(0.0, 1.0).toFloat()
    val eInkMode = LocalHoshiEInkMode.current
    val colorScheme = MaterialTheme.colorScheme
    val progressTrackColor = if (eInkMode) colorScheme.surface else Color(0xFFD7D7DB)
    val progressFillColor = if (eInkMode) colorScheme.onSurface else Color(0xFFAFAFB4)
    val progressBorderColor = if (eInkMode) colorScheme.outline else Color.Transparent
    val progressTextColor = if (eInkMode) colorScheme.onBackground else Color(0xFF76767C)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .height(5.dp)
                .weight(1f)
                .clip(RoundedCornerShape(100))
                .background(progressTrackColor)
                .border(BorderStroke(1.dp, progressBorderColor), RoundedCornerShape(100)),
        ) {
            if (clamped > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(clamped)
                        .height(5.dp)
                        .clip(RoundedCornerShape(100))
                        .background(progressFillColor),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = bookshelfProgressText(progress),
            style = MaterialTheme.typography.labelLarge,
            color = progressTextColor,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
internal fun BookContextMenu(
    entry: BookEntry,
    shelves: List<BookShelf>,
    currentShelfName: String?,
    hideMove: Boolean,
    expanded: Boolean,
    sasayakiEnabled: Boolean,
    onDismiss: () -> Unit,
    onMoveBook: (BookEntry, String?) -> Unit,
    onMatchSasayaki: (BookEntry) -> Unit,
    onMarkReadCandidate: (BookEntry) -> Unit,
    onRenameCandidate: (BookEntry) -> Unit,
    onDeleteCandidate: (BookEntry) -> Unit,
    syncSettings: SyncSettings,
    onSyncBook: (BookEntry, SyncDirection?) -> Unit,
) {
    var showBookInfo by remember(entry.root) { mutableStateOf(false) }
    if (showBookInfo) {
        BookUpdateDialog(entry, onDismiss = { showBookInfo = false })
    }
    var moveMenuExpanded by remember { mutableStateOf(false) }
    var syncMenuExpanded by remember { mutableStateOf(false) }
    // Manga books reuse Bookmark/BookInfo with page-index semantics and have no EPUB spine,
    // so ッツ sync would push/pull garbage progress and "Match Sasayaki" would run the EPUB
    // parser on a non-EPUB directory — hide both for mokuro books.
    val isManga = remember(entry.root) { bookContentType(entry.root) == ContentType.Mokuro }
    LaunchedEffect(expanded, hideMove) {
        if (!expanded || hideMove) {
            moveMenuExpanded = false
        }
        if (!expanded) {
            syncMenuExpanded = false
        }
    }
    DropdownMenu(
        expanded = expanded && !moveMenuExpanded && !syncMenuExpanded,
        onDismissRequest = onDismiss,
    ) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.book_update_info)) },
            onClick = {
                showBookInfo = true
                onDismiss()
            },
        )
        HorizontalDivider()
        if (syncSettings.enabled && !isManga) {
            if (syncSettings.mode == SyncMode.Manual) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.bookshelf_sync)) },
                    trailingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                        )
                    },
                    onClick = { syncMenuExpanded = true },
                )
            } else {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.bookshelf_sync)) },
                    onClick = {
                        onSyncBook(entry, null)
                        onDismiss()
                    },
                )
            }
            HorizontalDivider()
        }
        if (!hideMove) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.bookshelf_move)) },
                trailingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                    )
                },
                onClick = { moveMenuExpanded = true },
            )
            HorizontalDivider()
        }
        if (sasayakiEnabled && !isManga) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.bookshelf_match_sasayaki)) },
                onClick = {
                    onMatchSasayaki(entry)
                    onDismiss()
                },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.action_rename)) },
            onClick = {
                onRenameCandidate(entry)
                onDismiss()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.bookshelf_mark_read)) },
            onClick = {
                onMarkReadCandidate(entry)
                onDismiss()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.action_delete)) },
            onClick = {
                onDeleteCandidate(entry)
                onDismiss()
            },
        )
    }
    MoveDestinationMenu(
        entry = entry,
        shelves = shelves,
        currentShelfName = currentShelfName,
        expanded = expanded && moveMenuExpanded,
        onDismiss = onDismiss,
        onMoveBook = onMoveBook,
    )
    SyncDirectionMenu(
        entry = entry,
        expanded = expanded && syncMenuExpanded,
        onDismiss = onDismiss,
        onSyncBook = onSyncBook,
    )
}

@Composable
private fun SyncDirectionMenu(
    entry: BookEntry,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onSyncBook: (BookEntry, SyncDirection?) -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        SortMenuHeader(text = stringResource(R.string.bookshelf_sync))
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.action_import)) },
            onClick = {
                onSyncBook(entry, SyncDirection.ImportFromTtu)
                onDismiss()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.action_export)) },
            onClick = {
                onSyncBook(entry, SyncDirection.ExportToTtu)
                onDismiss()
            },
        )
    }
}

@Composable
private fun MoveDestinationMenu(
    entry: BookEntry,
    shelves: List<BookShelf>,
    currentShelfName: String?,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onMoveBook: (BookEntry, String?) -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        SortMenuHeader(text = stringResource(R.string.bookshelf_move))
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.bookshelf_no_shelf)) },
            enabled = currentShelfName != null,
            onClick = {
                onMoveBook(entry, null)
                onDismiss()
            },
        )
        shelves.forEach { shelf ->
            DropdownMenuItem(
                text = { Text(shelf.name) },
                enabled = shelf.name != currentShelfName,
                onClick = {
                    onMoveBook(entry, shelf.name)
                    onDismiss()
                },
            )
        }
    }
}

@Composable
private fun ShelfManagementDialog(
    shelves: List<BookShelf>,
    showReading: Boolean,
    onShowReadingChange: (Boolean) -> Unit,
    onCreateShelf: (String) -> Unit,
    onDeleteShelf: (String) -> Unit,
    onMoveShelf: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var newShelfName by remember { mutableStateOf("") }
    val newShelfNameScrollState = rememberScrollState()
    val newShelfNameState = rememberSyncedTextFieldState(
        value = newShelfName,
        onValueChange = { newShelfName = it },
        scrollState = newShelfNameScrollState,
    )
    val trimmedName = newShelfName.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bookshelf_manage_shelves)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.bookshelf_reading_shelf), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.bookshelf_reading_shelf_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = showReading,
                        onCheckedChange = onShowReadingChange,
                    )
                }
                HorizontalDivider()
                Text(stringResource(R.string.bookshelf_shelves), style = MaterialTheme.typography.titleMedium)
                if (shelves.isEmpty()) {
                    Text(
                        stringResource(R.string.bookshelf_no_shelves),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    shelves.forEachIndexed { index, shelf ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = shelf.name,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            IconButton(
                                onClick = { onMoveShelf(index, index - 1) },
                                enabled = index > 0,
                            ) {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = stringResource(R.string.bookshelf_move_shelf_up))
                            }
                            IconButton(
                                onClick = { onMoveShelf(index, index + 1) },
                                enabled = index < shelves.lastIndex,
                            ) {
                                Icon(Icons.Rounded.ArrowDownward, contentDescription = stringResource(R.string.bookshelf_move_shelf_down))
                            }
                            IconButton(onClick = { onDeleteShelf(shelf.name) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.bookshelf_delete_shelf))
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        state = newShelfNameState,
                        label = { Text(stringResource(R.string.bookshelf_shelf_name)) },
                        lineLimits = hoshiSingleLineTextFieldLineLimits(),
                        scrollState = newShelfNameScrollState,
                        colors = hoshiOutlinedTextFieldColors(),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            onCreateShelf(trimmedName)
                            newShelfName = ""
                        },
                        enabled = trimmedName.isNotEmpty(),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.bookshelf_add_shelf))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_done))
            }
        },
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun SettingsTab(
    onDestination: (SettingsDestination) -> Unit,
    layoutSpec: MainShellLayoutSpec,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        contentWindowInsets = WindowInsets(0.dp, 0.dp, 0.dp, 0.dp),
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.main_tab_settings),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = layoutSpec.contentMaxWidthDp.dp)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = layoutSpec.pageHorizontalPaddingDp.dp,
                    end = layoutSpec.pageHorizontalPaddingDp.dp,
                    top = 16.dp,
                    bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                settingsGroups().forEach { group ->
                    item {
                        SettingsGroupCard(rows = group, onDestination = onDestination)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    rows: List<SettingsRowModel>,
    onDestination: (SettingsDestination) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            rows.forEachIndexed { index, row ->
                SettingsRow(row = row, onClick = { onDestination(row.destination) })
                if (index != rows.lastIndex) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsRow(row: SettingsRowModel, onClick: () -> Unit) {
    val tint = if (row.destination == SettingsDestination.ReportIssue) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            SettingsGlyph(row.destination, tint, Modifier.size(24.dp))
        },
        headlineContent = {
            Text(
                text = stringResource(row.labelRes),
                style = MaterialTheme.typography.bodyLarge,
                color = tint,
            )
        },
        trailingContent = {
            ChevronRightGlyph(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        },
    )
}

@Composable
private fun EmptyBooksView(
    onImport: () -> Unit,
    onImportMangaFolder: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.bookshelf_empty_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.bookshelf_empty_message),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(onClick = onImport, enabled = enabled) {
                Text(stringResource(R.string.bookshelf_import_files))
            }
            Button(onClick = onImportMangaFolder, enabled = enabled) {
                Text(stringResource(R.string.bookshelf_import_manga_folder))
            }
        }
    }
}

@Composable
internal fun MainTabGlyph(tab: MainTab, modifier: Modifier = Modifier) {
    val icon = when (tab) {
        MainTab.Books -> Icons.AutoMirrored.Rounded.MenuBook
        MainTab.News -> Icons.Rounded.Newspaper
        MainTab.Podcasts -> Icons.Rounded.Podcasts
        MainTab.Video -> Icons.Rounded.VideoLibrary
        MainTab.Web -> Icons.Rounded.Public
        MainTab.Dictionary -> Icons.Rounded.Translate
        MainTab.Extra -> Icons.Rounded.GridView
        MainTab.Settings -> Icons.Rounded.Settings
    }
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = LocalContentColor.current,
        modifier = modifier,
    )
}

@Composable
private fun SettingsGlyph(destination: SettingsDestination, color: Color, modifier: Modifier = Modifier) {
    val icon = when (destination) {
        SettingsDestination.Dictionaries -> Icons.AutoMirrored.Rounded.MenuBook
        SettingsDestination.Anki -> Icons.Rounded.Inventory2
        SettingsDestination.ChatGpt -> Icons.Rounded.SmartToy
        SettingsDestination.Manga -> Icons.Rounded.Photo
        SettingsDestination.Epub -> Icons.AutoMirrored.Rounded.MenuBook
        SettingsDestination.AppAndReading -> Icons.Rounded.Palette
        SettingsDestination.PopupCards -> Icons.Rounded.Tune
        SettingsDestination.Statistics -> Icons.Rounded.QueryStats
        SettingsDestination.Advanced -> Icons.Rounded.Settings
        SettingsDestination.ReportIssue -> Icons.Rounded.ReportProblem
        SettingsDestination.Diagnostics -> Icons.Rounded.BugReport
        SettingsDestination.About -> Icons.Rounded.Info
    }
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = color,
        modifier = modifier,
    )
}

@Composable
private fun ChevronRightGlyph(color: Color, modifier: Modifier = Modifier) {
    Icon(
        imageVector = Icons.Rounded.ChevronRight,
        contentDescription = null,
        tint = color,
        modifier = modifier,
    )
}
