package moe.antimony.hoshi.navigation

import android.net.Uri
import android.view.KeyEvent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.NavDisplay
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.ai.AiChatSettingsScreen
import moe.antimony.hoshi.features.anki.AnkiView
import moe.antimony.hoshi.features.anki.StudyScreen
import moe.antimony.hoshi.features.bookshelf.BookshelfView
import moe.antimony.hoshi.features.bookshelf.ExtraTab
import moe.antimony.hoshi.features.bookshelf.HoshiMainShell
import moe.antimony.hoshi.features.bookshelf.MainShellNavigationLayout
import moe.antimony.hoshi.features.bookshelf.MainTab
import moe.antimony.hoshi.features.bookshelf.SasayakiMatchRequest
import moe.antimony.hoshi.features.bookshelf.SettingsDestination
import moe.antimony.hoshi.features.bookshelf.SettingsTab
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.features.diagnostics.DiagnosticsView
import moe.antimony.hoshi.features.dictionary.DictionarySearchView
import moe.antimony.hoshi.features.podcasts.PodcastTranscriptScreen
import moe.antimony.hoshi.features.podcasts.PodcastsView
import moe.antimony.hoshi.features.web.WebBrowser
import moe.antimony.hoshi.features.video.VideoLibrary
import moe.antimony.hoshi.features.video.VideoPlayerScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.features.news.NewsFeedView
import moe.antimony.hoshi.features.dictionary.DictionaryView
import moe.antimony.hoshi.features.reader.ReaderAppearanceScreen
import moe.antimony.hoshi.features.reader.PopupCardsSettingsScreen
import moe.antimony.hoshi.features.reader.EpubReaderSettingsScreen
import moe.antimony.hoshi.features.reader.MangaReaderSettingsScreen
import moe.antimony.hoshi.features.reader.ReaderFontManager
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.applySasayakiSettingsEdit
import moe.antimony.hoshi.features.reader.sentence.SentenceReaderScreen
import moe.antimony.hoshi.features.report.BugReportDialog
import moe.antimony.hoshi.features.report.SupportEvent
import moe.antimony.hoshi.features.report.supportLog
import moe.antimony.hoshi.features.sasayaki.SasayakiMatchView
import moe.antimony.hoshi.features.sasayaki.SasayakiSettings
import moe.antimony.hoshi.features.sasayaki.SasayakiSettingsView
import moe.antimony.hoshi.features.statistics.BookStatisticsScreen
import moe.antimony.hoshi.features.statistics.StatisticsScreen
import moe.antimony.hoshi.features.settings.AdvancedSettingsView
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsView
import moe.antimony.hoshi.features.update.AboutScreen
import kotlinx.coroutines.launch

private val NoNavContentTransition: AnimatedContentTransitionScope<Scene<NavKey>>.() -> ContentTransform = {
    EnterTransition.None togetherWith ExitTransition.None
}

private val NoPredictiveNavContentTransition:
    AnimatedContentTransitionScope<Scene<NavKey>>.(Int) -> ContentTransform = { _ ->
        EnterTransition.None togetherWith ExitTransition.None
    }

@Composable
fun AppShell(
    pendingPodcasts: Boolean = false,
    onPendingPodcastsConsumed: () -> Unit = {},
    pendingVideoUri: Uri? = null,
    onPendingVideoConsumed: () -> Unit = {},
    pendingImportUri: Uri? = null,
    onPendingImportConsumed: () -> Unit = {},
    pendingNewsUrl: String? = null,
    onPendingNewsUrlConsumed: () -> Unit = {},
    readerSettings: ReaderSettings,
    onReaderSettingsChange: (ReaderSettings) -> Unit,
    onReaderKeyEventHandlerChange: (((KeyEvent) -> Boolean)?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var reporting by remember { mutableStateOf(false) }
    val appContainer = LocalHoshiAppContainer.current
    val dictionarySettingsRepository = appContainer.dictionarySettingsRepository
    val launchRouteStateHolder = rememberSaveable(saver = AppLaunchRouteStateHolder.Saver) { AppLaunchRouteStateHolder() }
    val pendingImportRouteCoordinator = remember { PendingImportRouteCoordinator() }
    val sasayakiMatchRequestStore = remember { SasayakiMatchRequestStore() }
    val initialRoute = AppRoute.BooksRoute
    val backStack = rememberNavBackStack(initialRoute)
    LaunchedEffect(backStack.lastOrNull()) {
        when (backStack.lastOrNull()) {
            is AppRoute.MangaReaderRoute -> supportLog.record(SupportEvent.MANGA_OPEN)
            is AppRoute.ReaderRoute, is AppRoute.SentenceReaderRoute -> supportLog.record(SupportEvent.BOOK_OPEN)
            is AppRoute.PodcastTranscriptRoute -> supportLog.record(SupportEvent.PODCAST_TRANSCRIPT)
            else -> Unit
        }
    }
    LaunchedEffect(backStack) {
        backStack.restoreExtraParent()
        if (!BuildConfig.VIDEO_PLAYER) backStack.dropVideoRoutes()
    }
    val podcastAccess by appContainer.podcastRepository.access.collectAsStateWithLifecycle()
    LaunchedEffect(pendingPodcasts, podcastAccess) {
        if (pendingPodcasts && podcastAccess) {
            backStack.selectTopLevelRoute(AppRoute.PodcastsRoute)
            onPendingPodcastsConsumed()
        }
    }
    val bookRepository = appContainer.bookRepository
    val readerRouteStateHolder = remember(appContainer) { appContainer.readerRouteStateHolder() }
    val readerFontManager = appContainer.readerFontManager
    val sasayakiSettingsRepository = appContainer.sasayakiSettingsRepository
    val scope = rememberCoroutineScope()
    val currentReaderSettings by rememberUpdatedState(readerSettings)
    val currentOnReaderSettingsChange by rememberUpdatedState(onReaderSettingsChange)
    val currentOnReaderKeyEventHandlerChange by rememberUpdatedState(onReaderKeyEventHandlerChange)
    // A navigation entry keeps the lambda it was created with. Read these through state, or a tab
    // that is already open never sees that its request was handled.
    val currentPendingImportUri by rememberUpdatedState(pendingImportUri)
    val currentPendingVideoUri by rememberUpdatedState(pendingVideoUri)
    val currentPendingNewsUrl by rememberUpdatedState(pendingNewsUrl)
    val readerBookmarkRefreshState = remember { ReaderBookmarkRefreshState() }
    var bookshelfRefreshKey by remember { mutableIntStateOf(0) }
    var sasayakiSettings by remember { mutableStateOf(SasayakiSettings()) }

    LaunchedEffect(sasayakiSettingsRepository) {
        sasayakiSettingsRepository.settings.collect { settings ->
            sasayakiSettings = settings
        }
    }

    fun updateSasayakiSettings(rendered: SasayakiSettings, settings: SasayakiSettings) {
        sasayakiSettings = applySasayakiSettingsEdit(sasayakiSettings, rendered, settings)
        scope.launch {
            sasayakiSettingsRepository.update { current -> applySasayakiSettingsEdit(current, rendered, settings) }
        }
    }

    LaunchedEffect(dictionarySettingsRepository) {
        dictionarySettingsRepository.settings.collect { settings ->
            launchRouteStateHolder.defaultRouteAfterSettingsLoad(
                settings = settings,
                hasPendingImport = currentPendingImportUri != null,
                backStack = backStack,
            )?.let(backStack::selectTopLevelRoute)
        }
    }

    fun popRoute() {
        backStack.popAppRoute()
    }

    fun closeReaderRoute() {
        if (readerBookmarkRefreshState.consumeDirty()) {
            bookshelfRefreshKey += 1
        }
        popRoute()
    }

    fun selectTopLevelRoute(route: AppRoute) {
        backStack.selectTopLevelRoute(route)
    }

    fun openSettingsDetail(section: SettingsDetailSection) {
        backStack.add(AppRoute.SettingsDetailRoute(section))
    }

    fun openReader(bookId: String, contentType: ContentType) {
        backStack.openBookRoute(bookId, contentType)
    }

    fun openSasayakiMatch(request: SasayakiMatchRequest) {
        sasayakiMatchRequestStore.put(request)
        backStack.openSasayakiMatchRoute(request.bookId)
    }

    LaunchedEffect(pendingVideoUri) {
        if (pendingVideoUri != null) backStack.selectTopLevelRoute(AppRoute.VideosRoute)
    }

    LaunchedEffect(pendingNewsUrl) {
        if (pendingNewsUrl != null) backStack.selectTopLevelRoute(AppRoute.NewsRoute)
    }

    LaunchedEffect(pendingImportUri) {
        pendingImportRouteCoordinator.routePendingImport(
            hasPendingImport = pendingImportUri != null,
            backStack = backStack,
        )
    }

    ReaderSaveNotice(appContainer.readerSaveRecovery) {
        bookshelfRefreshKey += 1
        appContainer.httpSyncBookmarkScheduler.refreshNow()
    }
    NavDisplay(
        backStack = backStack,
        modifier = modifier,
        onBack = ::popRoute,
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
        transitionSpec = NoNavContentTransition,
        popTransitionSpec = NoNavContentTransition,
        predictivePopTransitionSpec = NoPredictiveNavContentTransition,
        entryProvider = { key ->
            val route = key as AppRoute
            NavEntry(route) {
                when (route) {
                    AppRoute.BooksRoute -> TopLevelRouteContent(
                        selectedTab = MainTab.Books,
                        pendingImportUri = currentPendingImportUri,
                        onPendingImportConsumed = onPendingImportConsumed,
                        readerSettings = currentReaderSettings,
                        onReaderSettingsChange = currentOnReaderSettingsChange,
                        onOpenReader = ::openReader,
                        onOpenSasayakiMatch = ::openSasayakiMatch,
                        bookshelfRefreshKey = bookshelfRefreshKey,
                        onOpenStudy = { backStack.add(AppRoute.StudyRoute) },
                        onOpenStatistics = { backStack.openStatisticsRoute() },
                        onSelectedTabChange = { selectTopLevelRoute(it.toRoute()) },
                    )
                    AppRoute.ExtraRoute, AppRoute.NewsRoute, AppRoute.PodcastsRoute,
                    AppRoute.VideosRoute, AppRoute.WebRoute -> TopLevelRouteContent(
                        selectedTab = when (route) {
                            AppRoute.ExtraRoute -> MainTab.Extra
                            AppRoute.WebRoute -> MainTab.Web
                            AppRoute.VideosRoute -> MainTab.Video
                            AppRoute.PodcastsRoute -> MainTab.Podcasts
                            else -> MainTab.News
                        },
                        pendingVideoUri = currentPendingVideoUri,
                        onPendingVideoConsumed = onPendingVideoConsumed,
                        onOpenVideo = { backStack.add(AppRoute.VideoPlayerRoute(it)) },
                        onOpenArticle = { id ->
                            bookshelfRefreshKey++
                            backStack.add(AppRoute.ReaderRoute(id))
                        },
                        pendingImportUri = currentPendingImportUri,
                        onPendingImportConsumed = onPendingImportConsumed,
                        pendingNewsUrl = currentPendingNewsUrl,
                        onPendingNewsUrlConsumed = onPendingNewsUrlConsumed,
                        readerSettings = currentReaderSettings,
                        onReaderSettingsChange = currentOnReaderSettingsChange,
                        onOpenReader = ::openReader,
                        onOpenSasayakiMatch = ::openSasayakiMatch,
                        bookshelfRefreshKey = bookshelfRefreshKey,
                        onSelectedTabChange = { selectTopLevelRoute(it.toRoute()) },
                        onOpenPodcastTranscript = { backStack.openPodcastTranscriptRoute(it) },
                        onPodcastSetup = { openSettingsDetail(SettingsDetailSection.HttpSync) },
                    )
                    AppRoute.DictionaryRoute -> TopLevelRouteContent(
                        selectedTab = MainTab.Dictionary,
                        pendingImportUri = currentPendingImportUri,
                        onPendingImportConsumed = onPendingImportConsumed,
                        readerSettings = currentReaderSettings,
                        onReaderSettingsChange = currentOnReaderSettingsChange,
                        onOpenReader = ::openReader,
                        onOpenSasayakiMatch = ::openSasayakiMatch,
                        bookshelfRefreshKey = bookshelfRefreshKey,
                        onSelectedTabChange = { selectTopLevelRoute(it.toRoute()) },
                    )
                    AppRoute.SettingsRoute -> TopLevelRouteContent(
                        selectedTab = MainTab.Settings,
                        pendingImportUri = currentPendingImportUri,
                        onPendingImportConsumed = onPendingImportConsumed,
                        readerSettings = currentReaderSettings,
                        onReaderSettingsChange = currentOnReaderSettingsChange,
                        onOpenReader = ::openReader,
                        onOpenSasayakiMatch = ::openSasayakiMatch,
                        bookshelfRefreshKey = bookshelfRefreshKey,
                        onSelectedTabChange = { selectTopLevelRoute(it.toRoute()) },
                        onSettingsDestination = { destination ->
                            when (destination) {
                                SettingsDestination.Anki -> openSettingsDetail(destination.toSection())
                                SettingsDestination.Statistics -> backStack.openStatisticsRoute()
                                SettingsDestination.ReportIssue -> reporting = true
                                else -> openSettingsDetail(destination.toSection())
                            }
                        },
                    )
                    is AppRoute.SettingsDetailRoute -> {
                        // An open entry keeps the functions it was created with, but reads the state anew.
                        val rendered = sasayakiSettings
                        SettingsDetailDestination(
                            route = route,
                            onOpenCards = { openSettingsDetail(SettingsDetailSection.PopupCards) },
                            onOpenSharedSettings = { openSettingsDetail(SettingsDetailSection.AppAndReading) },
                            onOpenSasayaki = { openSettingsDetail(SettingsDetailSection.Sasayaki) },
                            readerSettings = currentReaderSettings,
                            onReaderSettingsChange = currentOnReaderSettingsChange,
                            sasayakiSettings = rendered,
                            onSasayakiSettingsChange = { updateSasayakiSettings(rendered, it) },
                            readerFontManager = readerFontManager,
                            onClose = ::popRoute,
                            onBooksRestored = {
                                bookshelfRefreshKey += 1
                                appContainer.bookRepository.notifyStatisticsChanged()
                            },
                            onSelectedTabChange = { selectTopLevelRoute(it.toRoute()) },
                        )
                    }
                    is AppRoute.ReaderRoute -> {
                        ReaderRouteDestination(
                            bookId = route.bookId,
                            stateHolder = readerRouteStateHolder,
                            readerSettings = currentReaderSettings,
                            onReaderSettingsChange = currentOnReaderSettingsChange,
                            onReaderKeyEventHandlerChange = currentOnReaderKeyEventHandlerChange,
                            onBookmarkSaved = readerBookmarkRefreshState::markDirty,
                            onClose = ::closeReaderRoute,
                            onOpenSentenceMode = { backStack.openSentenceReaderRoute(route.bookId) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    AppRoute.StudyRoute -> StudyScreen(
                        anki = appContainer.ankiRepository,
                        isCurrent = { backStack.lastOrNull() == AppRoute.StudyRoute },
                        repository = appContainer.httpSyncSettingsRepository,
                        onClose = ::popRoute,
                        onSetup = { openSettingsDetail(SettingsDetailSection.HttpSync) },
                    )
                    AppRoute.StatisticsRoute -> StatisticsScreen(
                        onOpenBook = { bookId -> backStack.openBookStatisticsRoute(bookId) },
                        onClose = ::popRoute,
                        modifier = Modifier.fillMaxSize(),
                    )
                    is AppRoute.StatisticsBookRoute -> BookStatisticsScreen(
                        bookId = route.bookId,
                        onClose = ::popRoute,
                        modifier = Modifier.fillMaxSize(),
                    )
                    is AppRoute.VideoPlayerRoute -> if (BuildConfig.VIDEO_PLAYER) VideoPlayerScreen(route.movieId, ::popRoute,
                        onCards = { backStack.add(AppRoute.SettingsDetailRoute(SettingsDetailSection.PopupCards, videoPreview = true)) })
                    is AppRoute.PodcastTranscriptRoute -> PodcastTranscriptScreen(
                        episodeId = route.episodeId,
                        readerSettings = currentReaderSettings,
                        onClose = ::popRoute,
                        modifier = Modifier.fillMaxSize(),
                    )
                    is AppRoute.SentenceReaderRoute -> {
                        SentenceReaderScreen(
                            bookId = route.bookId,
                            readerSettings = currentReaderSettings,
                            onReaderSettingsChange = currentOnReaderSettingsChange,
                            onBookmarkSaved = readerBookmarkRefreshState::markDirty,
                            onClose = ::popRoute,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    is AppRoute.MangaReaderRoute -> {
                        MangaReaderRouteDestination(
                            bookId = route.bookId,
                            readerSettings = currentReaderSettings,
                            onReaderSettingsChange = currentOnReaderSettingsChange,
                            onReaderKeyEventHandlerChange = currentOnReaderKeyEventHandlerChange,
                            onBookmarkSaved = readerBookmarkRefreshState::markDirty,
                            onClose = ::closeReaderRoute,
                            onOpenSettings = { openSettingsDetail(SettingsDetailSection.Manga) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    is AppRoute.SasayakiMatchRoute -> {
                        val request = sasayakiMatchRequestStore.get(route.bookId)
                        if (request != null) {
                            SasayakiMatchView(
                                bookEntry = request.bookEntry,
                                bookRepository = bookRepository,
                                onClose = ::popRoute,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            MissingRouteRedirect {
                                selectTopLevelRoute(AppRoute.BooksRoute)
                            }
                        }
                    }
                    AppRoute.MainRoute -> TopLevelRouteContent(
                        selectedTab = MainTab.Books,
                        pendingImportUri = currentPendingImportUri,
                        onPendingImportConsumed = onPendingImportConsumed,
                        readerSettings = currentReaderSettings,
                        onReaderSettingsChange = currentOnReaderSettingsChange,
                        onOpenReader = ::openReader,
                        onOpenSasayakiMatch = ::openSasayakiMatch,
                        bookshelfRefreshKey = bookshelfRefreshKey,
                        onSelectedTabChange = { selectTopLevelRoute(it.toRoute()) },
                    )
                }
            }
        },
    )
    if (reporting) BugReportDialog(
        close = { reporting = false },
        canCapture = { (backStack.lastOrNull() as? AppRoute)?.allowsReportCapture() == true },
    )
}

/** Advanced also hosts Book Sync and Google Drive credentials without pushing a new route. */
internal fun AppRoute.allowsReportCapture(): Boolean = this !is AppRoute.SettingsDetailRoute || when (section) {
    SettingsDetailSection.Advanced, SettingsDetailSection.HttpSync,
    SettingsDetailSection.ChatGpt, SettingsDetailSection.Diagnostics -> false
    else -> true
}

internal class ReaderBookmarkRefreshState {
    private var dirty = false

    fun markDirty() {
        dirty = true
    }

    fun consumeDirty(): Boolean {
        val wasDirty = dirty
        dirty = false
        return wasDirty
    }
}

@Composable
private fun MissingRouteRedirect(onRedirect: () -> Unit) {
    LaunchedEffect(Unit) {
        onRedirect()
    }
}

@Composable
private fun TopLevelRouteContent(
    selectedTab: MainTab,
    pendingImportUri: Uri?,
    onPendingImportConsumed: () -> Unit,
    readerSettings: ReaderSettings,
    onReaderSettingsChange: (ReaderSettings) -> Unit,
    onOpenReader: (bookId: String, contentType: ContentType) -> Unit,
    onOpenSasayakiMatch: (SasayakiMatchRequest) -> Unit,
    bookshelfRefreshKey: Int,
    onSelectedTabChange: (MainTab) -> Unit,
    onSettingsDestination: (SettingsDestination) -> Unit = {},
    onOpenStudy: () -> Unit = {},
    onOpenStatistics: () -> Unit = {},
    pendingNewsUrl: String? = null,
    onPendingNewsUrlConsumed: () -> Unit = {},
    onOpenPodcastTranscript: (String) -> Unit = {},
    onPodcastSetup: () -> Unit = {},
    pendingVideoUri: Uri? = null,
    onPendingVideoConsumed: () -> Unit = {},
    onOpenVideo: (String) -> Unit = {},
    onOpenArticle: (String) -> Unit = {},
) {
    val podcastRepository = LocalHoshiAppContainer.current.podcastRepository
    val podcastAccess by podcastRepository.access.collectAsStateWithLifecycle()
    val podcasts by podcastRepository.connection.collectAsStateWithLifecycle()
    LaunchedEffect(podcastAccess, selectedTab) {
        if (!podcastAccess && selectedTab == MainTab.Podcasts) onSelectedTabChange(MainTab.Extra)
    }
    var webFullScreen by rememberSaveable { mutableStateOf(false) }
    HoshiMainShell(
        selectedTab = selectedTab,
        hideNavigation = selectedTab == MainTab.Web && webFullScreen,
        onSelectedTabChange = onSelectedTabChange,
    ) { contentModifier, layoutSpec ->
        val backToExtra = { onSelectedTabChange(MainTab.Extra) }
        val extraModifier = contentModifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .then(if (layoutSpec.navigationLayout == MainShellNavigationLayout.NavigationRail) {
                Modifier.navigationBarsPadding()
            } else Modifier)
        when (selectedTab) {
            MainTab.Books -> BookshelfView(
                pendingImportUri = pendingImportUri,
                onPendingImportConsumed = onPendingImportConsumed,
                onOpenReader = onOpenReader,
                onOpenSasayakiMatch = onOpenSasayakiMatch,
                onOpenStudy = onOpenStudy,
                onOpenStatistics = onOpenStatistics,
                refreshKey = bookshelfRefreshKey,
                layoutSpec = layoutSpec,
                modifier = contentModifier,
            )
            MainTab.Extra -> ExtraTab(
                modifier = extraModifier,
                layoutSpec = layoutSpec,
                podcasts = podcasts,
                onSelectedTabChange = onSelectedTabChange,
                onPodcastSetup = onPodcastSetup,
                onPodcastRetry = podcastRepository::retry,
            )
            MainTab.News -> NewsFeedView(
                onNavigateUp = backToExtra,
                onOpenReader = onOpenArticle,
                layoutSpec = layoutSpec,
                pendingSharedUrl = pendingNewsUrl,
                onPendingSharedUrlConsumed = onPendingNewsUrlConsumed,
                modifier = extraModifier.statusBarsPadding(),
            )
            MainTab.Web -> WebBrowser(
                modifier = if (webFullScreen) contentModifier else extraModifier,
                fullScreen = webFullScreen,
                onFullScreenChange = { webFullScreen = it },
                onNavigateUp = backToExtra,
                onOpenReader = onOpenArticle,
            )
            MainTab.Video -> if (BuildConfig.VIDEO_PLAYER) {
                VideoLibrary(contentModifier, pendingVideoUri, onPendingVideoConsumed, onOpenVideo)
            }
            MainTab.Podcasts -> if (podcastAccess) PodcastsView(
                modifier = extraModifier,
                onNavigateUp = backToExtra,
                onOpenTranscript = onOpenPodcastTranscript,
            )
            MainTab.Dictionary -> DictionarySearchView(
                readerSettings = readerSettings,
                onNavigateUp = backToExtra,
                modifier = extraModifier,
            )
            MainTab.Settings -> SettingsTab(
                modifier = contentModifier,
                layoutSpec = layoutSpec,
                onDestination = onSettingsDestination,
            )
        }
    }
}

@Composable
private fun SettingsDetailDestination(
    route: AppRoute.SettingsDetailRoute,
    readerSettings: ReaderSettings,
    onReaderSettingsChange: (ReaderSettings) -> Unit,
    sasayakiSettings: SasayakiSettings,
    onSasayakiSettingsChange: (SasayakiSettings) -> Unit,
    readerFontManager: ReaderFontManager,
    onClose: () -> Unit,
    onBooksRestored: () -> Unit,
    onSelectedTabChange: (MainTab) -> Unit,
    onOpenCards: () -> Unit,
    onOpenSharedSettings: () -> Unit,
    onOpenSasayaki: () -> Unit,
) {
    when (route.section) {
        SettingsDetailSection.Dictionaries -> DictionaryView(
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.Anki -> AnkiView(
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.ChatGpt -> AiChatSettingsScreen(
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.Appearance,
        SettingsDetailSection.Behavior,
        SettingsDetailSection.AppAndReading -> ReaderAppearanceScreen(
            settings = readerSettings,
            onSettingsChange = onReaderSettingsChange,
            sasayakiSettings = sasayakiSettings,
            onSasayakiSettingsChange = onSasayakiSettingsChange,
            fontManager = readerFontManager,
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.PopupCards -> PopupCardsSettingsScreen(
            settings = readerSettings, onSettingsChange = onReaderSettingsChange, onClose = onClose,
            videoPreview = BuildConfig.VIDEO_PLAYER && route.videoPreview,
        )
        SettingsDetailSection.Manga -> MangaReaderSettingsScreen(
            settings = readerSettings,
            onSettingsChange = onReaderSettingsChange,
            onClose = onClose,
            onOpenSharedSettings = onOpenSharedSettings,
            onOpenCards = onOpenCards,
        )
        SettingsDetailSection.Epub -> EpubReaderSettingsScreen(
            settings = readerSettings,
            onSettingsChange = onReaderSettingsChange,
            sasayakiSettings = sasayakiSettings,
            onSasayakiSettingsChange = onSasayakiSettingsChange,
            fontManager = readerFontManager,
            onClose = onClose,
            onOpenSharedSettings = onOpenSharedSettings,
            onOpenCards = onOpenCards,
            onOpenSasayaki = onOpenSasayaki,
        )
        SettingsDetailSection.Sasayaki -> SasayakiSettingsView(
            onClose = onClose,
        )
        SettingsDetailSection.HttpSync -> HttpSyncSettingsView(
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.Advanced -> AdvancedSettingsView(
            onClose = onClose,
            onBooksRestored = onBooksRestored,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.Diagnostics -> DiagnosticsView(
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
        SettingsDetailSection.About -> AboutScreen(
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private fun MainTab.toRoute(): AppRoute = when (this) {
    MainTab.Books -> AppRoute.BooksRoute
    MainTab.Extra -> AppRoute.ExtraRoute
    MainTab.News -> AppRoute.NewsRoute
    MainTab.Podcasts -> AppRoute.PodcastsRoute
    MainTab.Video -> AppRoute.VideosRoute
    MainTab.Web -> AppRoute.WebRoute
    MainTab.Dictionary -> AppRoute.DictionaryRoute
    MainTab.Settings -> AppRoute.SettingsRoute
}

private fun SettingsDestination.toSection(): SettingsDetailSection = when (this) {
    SettingsDestination.Dictionaries -> SettingsDetailSection.Dictionaries
    SettingsDestination.Anki -> SettingsDetailSection.Anki
    SettingsDestination.ChatGpt -> SettingsDetailSection.ChatGpt
    SettingsDestination.Manga -> SettingsDetailSection.Manga
    SettingsDestination.Epub -> SettingsDetailSection.Epub
    SettingsDestination.AppAndReading -> SettingsDetailSection.AppAndReading
    SettingsDestination.PopupCards -> SettingsDetailSection.PopupCards
    SettingsDestination.Statistics -> error("Statistics is its own route (see openStatisticsRoute).")
    SettingsDestination.Advanced -> SettingsDetailSection.Advanced
    SettingsDestination.Diagnostics -> SettingsDetailSection.Diagnostics
    SettingsDestination.About -> SettingsDetailSection.About
    SettingsDestination.ReportIssue -> error("Report issue is handled outside Navigation3.")
}
