package moe.antimony.hoshi.features.mangareader

import moe.antimony.hoshi.ui.theme.PlatformReaderUi
import moe.antimony.hoshi.ui.theme.AdaptiveUi
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Base64
import android.view.KeyEvent
import android.view.ViewTreeObserver
import android.view.Window
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.areNavigationBarsVisible
import androidx.compose.foundation.layout.areStatusBarsVisible
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Screenshot
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.graphics.createBitmap
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.video.VideoGrammarLinks
import moe.antimony.hoshi.features.video.rememberMangaGrammar
import moe.antimony.hoshi.features.usage.ReaderUsageSession
import moe.antimony.hoshi.features.usage.UsageContentType
import moe.antimony.hoshi.features.usage.UsageLookupSource
import moe.antimony.hoshi.features.usage.logLookup
import moe.antimony.hoshi.R
import moe.antimony.hoshi.navigation.ReaderSaveRecovery
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.MangaForecast
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.ai.InterruptedTranslation
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.ai.AiChatRequest
import moe.antimony.hoshi.features.ai.followInPopup
import moe.antimony.hoshi.ui.theme.LocalHoshiEInkMode
import moe.antimony.hoshi.features.ai.NetworkReachability
import moe.antimony.hoshi.features.ai.PretranslationStore
import moe.antimony.hoshi.features.ai.AiChatHistoryStore
import moe.antimony.hoshi.features.ai.AiChatImage
import moe.antimony.hoshi.features.ai.AiChatHistoryView
import moe.antimony.hoshi.features.ai.AiChatLog
import moe.antimony.hoshi.features.ai.AiChatPopupView
import moe.antimony.hoshi.features.ai.AiChatSettings
import moe.antimony.hoshi.features.ai.AiChatUiState
import moe.antimony.hoshi.features.ai.ChatModelCatalog
import moe.antimony.hoshi.features.ai.CloudChat
import moe.antimony.hoshi.features.ai.aiChatSettingsRepository
import moe.antimony.hoshi.features.ai.offline.OfflineLlmManager
import moe.antimony.hoshi.features.ai.offline.OfflineTranslationSettings
import moe.antimony.hoshi.features.ai.offline.offlineTranslationSettingsRepository
import moe.antimony.hoshi.features.ai.buildAiChatDictionaryLookup
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.anki.bubbleCrop
import moe.antimony.hoshi.features.anki.bubblePicture
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.LookupPopupAndroidStack
import moe.antimony.hoshi.features.dictionary.MangaPopupPage
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.reader.ReaderNavigationDirection
import moe.antimony.hoshi.features.reader.ReaderSelectionCommand
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.findHoshiActivity
import moe.antimony.hoshi.features.reader.readerHardwareKeyActionForKeyEvent
import moe.antimony.hoshi.features.reader.ReaderHardwareKeyAction
import moe.antimony.hoshi.features.reader.usesDarkInterface
import moe.antimony.hoshi.features.reader.ReaderStatisticsTracker
import moe.antimony.hoshi.features.reader.observeMangaStatistics
import moe.antimony.hoshi.features.statistics.legacyStatisticsZone
import moe.antimony.hoshi.features.statistics.statisticsClock
import moe.antimony.hoshi.features.statistics.streakDate
import moe.antimony.hoshi.features.sync.http.rememberHttpSyncReaderHooks
import moe.antimony.hoshi.mokuro.MangaTextStatistic
import moe.antimony.hoshi.mokuro.MokuroBook
import moe.antimony.hoshi.mokuro.ocrCharacterCount
import moe.antimony.hoshi.mokuro.ocrCharactersTurnedPast
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZonedDateTime
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val BOOKMARK_SAVE_DEBOUNCE_MS = 400L
private const val MANGA_SCREENSHOT_TRANSLATION_LABEL = "Screenshot translation"
private const val MANGA_SCREENSHOT_IMAGE_MIME_TYPE = "image/png"
private const val MANGA_SCREENSHOT_OUTPUT_MAX_EDGE_PX = 2048
private const val MANGA_SCREENSHOT_OUTPUT_MAX_AREA_PX = 4_000_000

/**
 * The mokuro manga reader once the book is loaded: a page WebView, RTL page navigation,
 * dictionary-lookup popups, reader chrome and debounced bookmark persistence.
 *
 * Position persistence reuses the EPUB [moe.antimony.hoshi.epub.Bookmark] schema unchanged
 * — `chapterIndex` carries the 0-based page index (see [mangaBookmark]). Saves are debounced
 * so flicking through pages does not hammer disk; [onBookmarkSaved] fires after each write.
 */
@Composable
internal fun MangaReaderScreen(
    book: MokuroBook,
    bookRoot: File,
    initialPageIndex: Int,
    repository: BookRepository,
    readerSettings: ReaderSettings,
    onReaderSettingsChange: (ReaderSettings) -> Unit,
    dictionarySettings: DictionarySettings,
    onReaderKeyEventHandlerChange: (((KeyEvent) -> Boolean)?) -> Unit,
    onBookmarkSaved: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    positionSession: moe.antimony.hoshi.epub.ReadingPositionSession? = null,
    onOpenSettings: () -> Unit = {},
    navigationAllowed: () -> Boolean = { true },
    localBookId: String = bookRoot.name,
    bookSyncId: String? = null,
) = PlatformReaderUi {
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val backgroundColor = Color(readerSettings.backgroundColor(systemDark))
    val backgroundCssColor = remember(backgroundColor) { backgroundColor.toCssHex() }
    val pageCount = book.pages.size
    val context = LocalContext.current
    val translationContext = context.applicationContext
    val translationSettingsLoading = stringResource(R.string.ai_translation_settings_loading)
    val missingTranslationKey = stringResource(R.string.ai_translation_configuration_missing)
    val missingCloudKey = stringResource(R.string.ai_cloud_translation_key_missing)
    val view = LocalView.current
    val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle

    var textPreviewSource by remember(book) { mutableStateOf<MangaTextPreviewSource?>(null) }
    var pageIndex by remember(book) {
        mutableIntStateOf(initialPageIndex.coerceIn(0, book.pages.lastIndex.coerceAtLeast(0)))
    }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var popupPage by remember(book) { mutableStateOf<MangaPopupPage?>(null) }
    textPreviewSource?.let { source ->
        MangaTextPreviewDialog(initialSource = source,
            settings = readerSettings, onApply = { draft ->
                onReaderSettingsChange(readerSettings.copy(mangaEnlargeSmallText = draft.mangaEnlargeSmallText,
                    mangaSmallTextAmount = draft.mangaSmallTextAmount, mangaSmallTextThreshold = draft.mangaSmallTextThreshold))
                textPreviewSource = null
            }, onClose = { textPreviewSource = null })
    }
    val statisticsPageCounterState = remember(book) { mutableIntStateOf(0) }
    var statisticsPageCounter by statisticsPageCounterState
    var hasRevealedBubble by remember(book) { mutableStateOf(false) }
    var lastDictionaryPage by remember(book) { mutableStateOf<Int?>(null) }
    val lookupPopups = remember(book) { MutableStateFlow<List<LookupPopupItem>>(emptyList()) }
    val lookupScope = rememberCoroutineScope()
    // A page turn in flight: the snapshot of the page being left, which slides off while the
    // WebView (already reloading to the new page) slides in. Null except during the slide.
    var pageTransition by remember(book) { mutableStateOf<MangaPageTransition?>(null) }
    // The transition the slide is actually driving. It trails `pageTransition` by the one
    // frame in which the LaunchedEffect below snaps the slide back to its start: until they
    // match, the offset modifiers force progress to 0 so the snapshot covers the reloading
    // WebView from the very first frame, instead of briefly flashing it at full size.
    var animatingTransition by remember(book) { mutableStateOf<MangaPageTransition?>(null) }
    // The incoming page must finish its first draw before the slide starts; otherwise the
    // artwork can visibly resize while the page script settles its aspect-correct frame.
    var readyTransition by remember(book) { mutableStateOf<MangaPageTransition?>(null) }
    // Drives the slide 0f (just started) -> 1f (settled); read in the offset modifiers below.
    val transitionProgress = remember { Animatable(0f) }

    // ChatGPT speech-bubble feature. Deliberately self-contained — its own settings repo and
    // per-manga history store (see features/ai) — so it never touches shared/upstream files.
    val aiSettingsRepository = remember { context.applicationContext.aiChatSettingsRepository() }
    val aiSettings by aiSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    // Offline on-device translation is a separate, sync-free settings store (see features/ai/offline).
    val offlineTranslationRepository =
        remember { context.applicationContext.offlineTranslationSettingsRepository() }
    val offlineTranslationSettings by offlineTranslationRepository.settings
        .collectAsStateWithLifecycle(initialValue = null)
    val aiHistoryStore = remember { AiChatHistoryStore() }
    // The ChatGPT popup state (null = no popup), the in-flight request, this manga's chat
    // history, and whether the history / settings overlays are open.
    var aiChatState by remember(book) { mutableStateOf<AiChatUiState?>(null) }
    val grammar = rememberMangaGrammar(bookSyncId, (aiChatState as? AiChatUiState.Loaded)?.pretranslated == true)
    // Requests outlive the popup (see AiChatRequests); this is the one the popup shows.
    val aiRequests = LocalHoshiAppContainer.current.aiChatRequests
    val aiRequestList by aiRequests.requests.collectAsStateWithLifecycle()
    var aiChatRequestId by remember(book) { mutableStateOf<Long?>(null) }
    // Only a screenshot capture, before anything is sent: closing the popup cancels it.
    var aiRequestJob by remember(book) { mutableStateOf<Job?>(null) }
    var aiRetryAction by remember(book) { mutableStateOf<(() -> Unit)?>(null) }
    /// Re-asks the live model for the bubble on screen, bypassing the pre-translation cache.
    var aiAskLiveAction by remember(book) { mutableStateOf<(() -> Unit)?>(null) }
    /// True when the reply on screen came from the cache, so the popup can offer the live model.
    var aiShowingPretranslation by remember(book) { mutableStateOf(false) }
    var aiHistory by remember(book) { mutableStateOf(AiChatLog()) }
    var showAiHistory by remember(book) { mutableStateOf(false) }
    var showStatistics by remember(book) { mutableStateOf(false) }
    val currentShowStatistics = rememberUpdatedState(showStatistics)
    var showGoToPageDialog by remember(book) { mutableStateOf(false) }
    var focusMode by remember(book) { mutableStateOf(false) }
    var screenshotCropMode by remember(book) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    // A scope that outlives the reader route, used only to flush a pending bookmark save on
    // exit — rememberCoroutineScope is cancelled on dispose, which would drop the save.
    val persistenceScope = LocalHoshiAppContainer.current.appScope
    val saveRecovery = LocalHoshiAppContainer.current.readerSaveRecovery
    val statisticsDevice = LocalHoshiAppContainer.current.deviceIdentity
    val usageLog = LocalHoshiAppContainer.current.usageLog
    val readingCache = LocalHoshiAppContainer.current.readingStatisticsOverviewCache
    // Evaluate on first use off the main thread. Ordinary page turns pay no OCR scan cost.
    val pageCharacters = remember(book) { lazy { book.pages.map { it.ocrCharacterCount() } } }
    var bookmarkSaveJob by remember(book) { mutableStateOf<Job?>(null) }
    // The page index awaiting the debounced bookmark write, or null when nothing is pending.
    val pendingBookmarkPage = remember(book) { mutableStateOf<moe.antimony.hoshi.epub.Bookmark?>(null) }
    val currentOnBookmarkSaved = rememberUpdatedState(onBookmarkSaved)
    // FORK ADDITION: v2 KV HTTP sync auto-push hooks. See features/sync/http/HttpSyncReaderHooks.kt
    // for the every-5 / on-leave / on-chat counter logic — kept out of this file so upstream
    // merges don't have to reason about it.
    val httpSyncHooks = rememberHttpSyncReaderHooks(bookRoot, book.title, persistenceScope)
    val mangaImageResolver = remember(book, bookRoot) { MangaWebResourceBridge(bookRoot, book) }
    val imageLoader = remember(book, bookRoot) { MangaImageLoaderBackend(bookRoot, book) }
    val pageRenderCache = remember(book, imageLoader) { MangaPageRenderCache(imageLoader = imageLoader) }
    DisposableEffect(imageLoader) {
        onDispose { imageLoader.close() }
    }

    var persistedStatistics by remember(bookRoot) { mutableStateOf<List<ReadingStatistics>?>(null) }
    var persistedTextStatistics by remember(bookRoot) { mutableStateOf<List<MangaTextStatistic>?>(null) }
    // The book's metadata id, the key the Statistics screens use; loaded with the statistics
    // so the usage session below exists before the tracker can start its first span.
    var usageBookId by remember(bookRoot) { mutableStateOf<String?>(null) }
    // Parse the offline translation blob off the main thread. `serveOfflinePretranslation` is
    // called synchronously from the bubble-tap handler, and a multi-MB blob parsed there would
    // freeze the reader on the first tap of a book.
    LaunchedEffect(bookRoot) {
        withContext(Dispatchers.IO) { PretranslationStore.preload(bookRoot) }
    }

    LaunchedEffect(bookRoot) {
        persistedStatistics = null
        persistedTextStatistics = null
    }
    LaunchedEffect(bookRoot, repository) {
        // Start from the previous instance's final save when this reader replaced it within
        // that write (see BookRepository.trackStatisticsSave).
        repository.awaitPendingStatisticsSaves(bookRoot)
        usageBookId = repository.loadMetadata(bookRoot)?.id ?: bookRoot.name
        persistedStatistics = repository.loadStatistics(bookRoot)
        persistedTextStatistics = repository.loadMangaTextStatistics(bookRoot)
    }
    // This opening's usage log (see ReaderUsageSession): reading spans, page turns, lookups,
    // bubble and screenshot translations, all tied to one session id.
    val usageSession = remember(bookRoot, usageBookId) {
        usageBookId?.let { id -> ReaderUsageSession(usageLog, id, book.title, UsageContentType.Manga) }
    }
    val currentUsageSession = rememberUpdatedState(usageSession)
    val currentResetHour = rememberUpdatedState(readerSettings.statisticsDayResetHour)
    val currentLegacyZone = rememberUpdatedState(legacyStatisticsZone(readerSettings.statisticsTimeZone))
    val statisticsTracker = remember(bookRoot, book.title, persistedStatistics) {
        persistedStatistics?.let { statistics ->
            ReaderStatisticsTracker(
                title = book.title,
                initialStatistics = statistics,
                enabled = true,
                device = statisticsDevice,
                onTrackingChanged = { reading -> currentUsageSession.value?.readingChanged(reading, pageIndex + 1) },
                resetHour = { currentResetHour.value },
                legacyZone = { currentLegacyZone.value },
                trackMangaPageDurations = true,
            )
        }
    }
    var statisticsState by remember(statisticsTracker) { mutableStateOf(statisticsTracker?.state) }
    var resumeStatisticsTrackingOnStart by remember(statisticsTracker) { mutableStateOf(false) }
    // OCR characters read, kept next to the page counter above (see MangaTextReadCounter).
    val textReadCounter = remember(bookRoot, persistedTextStatistics) {
        persistedTextStatistics?.let { MangaTextReadCounter(initialStatistics = it, device = statisticsDevice) }
    }
    // The OCR characters' "Today" is the same reading day as the page counter's.
    fun currentTextReadState(): MangaTextReadState? = textReadCounter?.state?.let { state ->
        statisticsTracker?.let { tracker -> state.copy(todayCharacters = tracker.readingDayCharacters(textReadCounter.charactersByDate())) }
            ?: state
    }
    var textReadState by remember(textReadCounter) { mutableStateOf(currentTextReadState()) }

    fun syncStatisticsState() {
        statisticsState = statisticsTracker?.state
        textReadState = currentTextReadState()
    }
    val currentSyncStatisticsState = rememberUpdatedState { syncStatisticsState() }

    fun textStatisticsForSave(): List<MangaTextStatistic>? = textReadCounter?.statisticsForPersistenceOrNull()

    fun statisticsForSave(counter: Int, syncState: Boolean = true): List<ReadingStatistics>? {
        statisticsTracker?.update(counter)
        if (syncState) {
            syncStatisticsState()
        }
        return statisticsTracker?.statisticsForPersistenceOrNull()
    }

    suspend fun persistMangaStatistics(statistics: List<ReadingStatistics>?, text: List<MangaTextStatistic>?) {
        if (statistics != null) {
            saveRecovery.save(bookRoot, localBookId, ReaderSaveRecovery.Kind.Statistics) {
                repository.saveStatistics(bookRoot, statistics)
            }
        }
        if (text != null) {
            saveRecovery.save(bookRoot, localBookId, ReaderSaveRecovery.Kind.MangaText) {
                repository.saveMangaTextStatistics(bookRoot, text)
            }
        }
    }

    fun toggleStatisticsTracking() {
        val tracker = statisticsTracker ?: return
        val currentPosition = statisticsPageCounter
        if (tracker.state.isTracking) {
            tracker.stop(currentPosition)
            syncStatisticsState()
            val statistics = tracker.statisticsForPersistenceOrNull()
            val textStatistics = textStatisticsForSave()
            if (statistics != null || textStatistics != null) {
                repository.trackStatisticsSave(
                    bookRoot,
                    persistenceScope.launch {
                        persistMangaStatistics(statistics, textStatistics)
                        httpSyncHooks.onStatisticsPersisted()
                    },
                )
            }
        } else {
            tracker.start(currentPosition)
            syncStatisticsState()
        }
    }

    val currentStatisticsForDispose = rememberUpdatedState<(Boolean) -> List<ReadingStatistics>?> { syncState ->
        statisticsForSave(counter = statisticsPageCounterState.intValue, syncState = syncState)
    }
    val currentTextStatisticsForDispose = rememberUpdatedState<() -> List<MangaTextStatistic>?> {
        textStatisticsForSave()
    }

    fun scheduleBookmarkSave(index: Int, action: String) {
        val captured = mangaBookmark(index, repository.currentAppleReferenceDateSeconds())
        val event = positionSession?.navigate(captured, action)
        if (event != null) {
            // Every action is persisted on the app scope. The statistics debounce and a
            // reader reload cannot cancel it or manufacture a later timestamp for it.
            persistenceScope.launch {
                val saved = saveRecovery.save(bookRoot, localBookId, ReaderSaveRecovery.Kind.Position) {
                    repository.recordReadingPosition(bookRoot, event)
                }
                if (saved) {
                    httpSyncHooks.onPageTurnPersisted()
                    currentOnBookmarkSaved.value()
                }
            }
        }
        pendingBookmarkPage.value = if (positionSession == null) captured else null
        bookmarkSaveJob?.cancel()
        bookmarkSaveJob = scope.launch {
            delay(BOOKMARK_SAVE_DEBOUNCE_MS)
            val saved = positionSession != null || saveRecovery.save(bookRoot, localBookId, ReaderSaveRecovery.Kind.Position) {
                repository.saveBookmark(bookRoot, captured)
            }
            persistMangaStatistics(statisticsForSave(statisticsPageCounter), textStatisticsForSave())
            pendingBookmarkPage.value = null
            if (saved) currentOnBookmarkSaved.value()
            if (saved && positionSession == null) httpSyncHooks.onPageTurnPersisted()
            httpSyncHooks.onStatisticsPersisted()
        }
    }

    fun clearSelectionAndPopups() {
        popupPage?.bridge?.discardPendingTap()
        lookupScope.coroutineContext.cancelChildren()
        webView?.clearMangaSelection()
        lookupPopups.value = emptyList()
    }

    fun goToPage(index: Int, countAsRead: Boolean = true) {
        if (!navigationAllowed()) return
        val clamped = index.coerceIn(0, book.pages.lastIndex.coerceAtLeast(0))
        if (clamped == pageIndex) return
        val direction = if (clamped > pageIndex) {
            ReaderNavigationDirection.Forward
        } else {
            ReaderNavigationDirection.Backward
        }
        clearSelectionAndPopups()
        // Snapshot the outgoing page so it can slide off over the incoming page. Skipped on
        // e-ink or when the user has disabled page-turn animation, and when the WebView is
        // not laid out yet — either way `pageTransition` stays null and the page simply swaps.
        val snapshot = webView
            ?.takeIf { view ->
                shouldCaptureMangaPageTurnSnapshot(
                    settings = readerSettings,
                    width = view.width,
                    height = view.height,
                    destination = clamped,
                    readyPage = view.readyMangaPageIndex(),
                )
            }
            ?.let(::captureWebViewBitmap)
        val transition = snapshot?.let { MangaPageTransition(it.asImageBitmap(), direction) }
        pageTransition = transition
        readyTransition = null
        val previousPageIndex = pageIndex
        val previousStatisticsCounter = statisticsPageCounter
        if (mangaPageChangeCountsAsRead(isTracking = statisticsTracker?.state?.isTracking == true, countAsRead = countAsRead)) {
            statisticsPageCounter = mangaStatisticsCounterAfterPageChange(
                currentCounter = previousStatisticsCounter,
                fromPageIndex = previousPageIndex,
                toPageIndex = clamped,
            )
            textReadCounter?.add(book.ocrCharactersTurnedPast(previousPageIndex, clamped))
        }
        pageIndex = clamped
        // "Go to page" and bookmark jumps move without turning pages; tag them so they are
        // not counted as page turns.
        usageSession?.pageTurned(fromPage = previousPageIndex + 1, toPage = clamped + 1, jump = !countAsRead)
        statisticsTracker?.onMangaPageChanged(
            currentCounter = statisticsPageCounter,
            completedPage = countAsRead && clamped == previousPageIndex + 1,
        )
        syncStatisticsState()
        scheduleBookmarkSave(clamped, if (countAsRead) "pageTurn" else "jump")
    }

    fun navigate(direction: ReaderNavigationDirection): Boolean {
        if (textPreviewSource != null) return false
        val target = MangaPageNavigation.targetIndex(pageIndex, pageCount, direction) ?: return false
        goToPage(target)
        return true
    }

    /** The popup stops showing its request, which carries on in the background. */
    fun detachAiRequest() {
        aiChatRequestId?.let(aiRequests::hide)
        aiChatRequestId = null
    }

    fun showAiRequest(id: Long) {
        if (aiChatRequestId != id) detachAiRequest()
        aiChatRequestId = id
    }

    fun dismissAiChat() {
        aiRequestJob?.cancel()
        detachAiRequest()
        aiRetryAction = null
        aiChatState = null
    }

    /**
     * Serves this bubble's pre-computed translation, if the desktop tool produced one.
     *
     * Returns `false` when there is nothing cached, so the caller continues to the normal request
     * path (and ends up showing a real error).
     *
     * The result is deliberately NOT persisted: a cache hit is not an exchange the user had, and
     * writing it would push a synthetic entry into `ai_chat_log.json` and out to every other
     * device via the chat sync keys. That is why this never touches [aiHistoryStore].
     */
    fun serveOfflinePretranslation(bubbleText: String, blockId: String?): Boolean {
        val cached = PretranslationStore.lookup(bookRoot, blockId, bubbleText) ?: return false
        aiRequestJob?.cancel()
        detachAiRequest()
        aiShowingPretranslation = true
        aiChatState = AiChatUiState.Loaded(
            AiChatEntry(
                bubbleText = bubbleText,
                prompt = aiSettings?.promptText.orEmpty(),
                model = cached.model,
                response = cached.markdownResponse,
                timestampSeconds = repository.currentAppleReferenceDateSeconds(),
                debugInfo = "offline pre-translation",
            ),
            // Not the on-device LLM: this was produced ahead of time by the desktop tool, and
            // labelling it "On-device translation" would misattribute it. The entry's `model`
            // field carries which model actually wrote it.
            onDevice = false,
            pretranslated = true,
        )
        return true
    }

    /**
     * Sends a tapped speech bubble to ChatGPT and shows the popup. The request belongs to
     * [aiRequests], not to the popup: closing the popup leaves it running, and its reply is
     * appended to this manga's history either way.
     */
    fun askAi(bubbleText: String, blockId: String? = null, forceLive: Boolean = false) {
        aiRetryAction = { askAi(bubbleText, blockId, forceLive) }
        // Lets the popup offer "Ask ChatGPT" on a cached reply.
        aiAskLiveAction = { askAi(bubbleText, blockId, forceLive = true) }

        // A pre-translated bubble is served immediately, online or not — same tutor format,
        // already paid for, instant. A live request happens only when the user asks for one.
        if (!forceLive && serveOfflinePretranslation(bubbleText, blockId)) return

        val target = mangaTranslationTarget(aiSettings, offlineTranslationSettings)
        if (target == null) {
            // DataStore's first emission is async; a tap in that brief window would otherwise
            // do nothing at all. Tell the user to retry instead of leaving a dead button.
            detachAiRequest()
            aiChatState = AiChatUiState.Failed(
                bubbleText,
                translationSettingsLoading,
            )
            return
        }
        val settings = target.settings
        val useOnDevice = target.onDevice

        if (!useOnDevice && !settings.isConfigured) {
            detachAiRequest()
            aiChatState = AiChatUiState.Failed(
                bubbleText,
                missingTranslationKey,
                missingApiKey = true,
            )
            return
        }
        aiShowingPretranslation = false
        aiChatState = AiChatUiState.Loading(bubbleText, onDevice = useOnDevice)
        val appContext = context.applicationContext
        val lookupSettings = dictionarySettings
        val hooks = httpSyncHooks
        val requestId = aiRequests.start(
            bookRoot = bookRoot,
            // The same bubble asked of the same model joins the request already under way.
            key = "${if (useOnDevice) "on-device" else settings.model}\n$bubbleText",
            bubbleText = bubbleText,
            onDevice = useOnDevice,
            failureMessage = { error ->
                (error as? InterruptedTranslation)?.display(translationContext)
                    ?: error.message ?: translationContext.getString(R.string.ai_translation_failed)
            },
            // FORK ADDITION: push this one chat entry to the v2 KV sync server.
            onSaved = hooks::onChatEntryPersisted,
        ) {
            // Read when it runs, so a Retry from the history uses a key or model fixed since.
            val settings = aiSettingsRepository.settings.first()
            // A history retry can outlive this screen and a change to on-device mode.
            check(useOnDevice || !offlineTranslationRepository.settings.first().useOnDeviceTranslation) {
                translationSettingsLoading
            }
            coroutineScope {
                val dictionaryLookup = async(Dispatchers.IO) {
                    buildAiChatDictionaryLookup(bubbleText, lookupSettings)
                }
                // Both engines satisfy the same popup: produce a reply string (+ an optional
                // debug line for the on-device path). The offline manager runs the LLM on its
                // own background dispatcher; the OpenAI path hits the network as before.
                val response: String
                val modelLabel: String
                val debugInfo: String?
                if (useOnDevice) {
                    val value = OfflineLlmManager.translate(
                        appContext = appContext,
                        instruction = settings.promptText,
                        japaneseText = bubbleText,
                    )
                    response = value.text
                    modelLabel = value.modelId
                    debugInfo = value.debugLine()
                } else {
                    response = CloudChat.complete(
                        provider = ChatModelCatalog.providerForModelId(settings.model),
                        apiKey = settings.apiKey,
                        model = settings.model,
                        prompt = settings.promptText,
                        bubbleText = bubbleText,
                    )
                    modelLabel = settings.model
                    debugInfo = null
                }
                AiChatEntry(
                    bubbleText = bubbleText,
                    prompt = settings.promptText,
                    model = modelLabel,
                    response = response,
                    timestampSeconds = repository.currentAppleReferenceDateSeconds(),
                    dictionaryLookup = dictionaryLookup.await(),
                    debugInfo = debugInfo,
                )
            }
        }
        showAiRequest(requestId)
    }

    /** Sends a captured screenshot to ChatGPT; like [askAi], the request outlives the popup. */
    fun startScreenshotRequest(imageBase64: String, prompt: String) {
        aiChatState = AiChatUiState.Loading(MANGA_SCREENSHOT_TRANSLATION_LABEL)
        val hooks = httpSyncHooks
        val requestId = aiRequests.start(
            bookRoot = bookRoot,
            key = null,
            bubbleText = MANGA_SCREENSHOT_TRANSLATION_LABEL,
            onDevice = false,
            failureMessage = { error ->
                (error as? InterruptedTranslation)?.display(translationContext)
                    ?: error.message ?: translationContext.getString(R.string.ai_translation_failed)
            },
            onSaved = hooks::onChatEntryPersisted,
        ) {
            // Read when it runs, so a Retry from the history uses a key or model fixed since.
            val settings = aiSettingsRepository.settings.first()
            val response = CloudChat.completeImage(
                provider = ChatModelCatalog.providerForModelId(settings.model),
                apiKey = settings.apiKey,
                model = settings.model,
                prompt = prompt,
                imageBase64 = imageBase64,
                imageMimeType = MANGA_SCREENSHOT_IMAGE_MIME_TYPE,
            )
            AiChatEntry(
                bubbleText = MANGA_SCREENSHOT_TRANSLATION_LABEL,
                prompt = prompt,
                model = settings.model,
                response = response,
                timestampSeconds = repository.currentAppleReferenceDateSeconds(),
                screenshotImage = AiChatImage(
                    mimeType = MANGA_SCREENSHOT_IMAGE_MIME_TYPE,
                    base64Data = imageBase64,
                ),
            )
        }
        showAiRequest(requestId)
    }

    fun retryScreenshotTranslation(imageBase64: String, prompt: String) {
        val retrySettings = aiSettings
        if (retrySettings == null) {
            detachAiRequest()
            aiChatState = AiChatUiState.Failed(
                MANGA_SCREENSHOT_TRANSLATION_LABEL,
                "ChatGPT is still loading — tap again in a moment.",
            )
            return
        }
        if (!retrySettings.isConfigured) {
            detachAiRequest()
            aiChatState = AiChatUiState.Failed(
                MANGA_SCREENSHOT_TRANSLATION_LABEL,
                missingCloudKey,
                missingApiKey = true,
            )
            return
        }
        aiRetryAction = { retryScreenshotTranslation(imageBase64, prompt) }
        aiRequestJob?.cancel()
        startScreenshotRequest(imageBase64, prompt)
    }

    fun translateScreenshotCrop(rect: MangaScreenshotCropRect) {
        aiRetryAction = { translateScreenshotCrop(rect) }
        detachAiRequest()
        val settings = aiSettings
        if (settings == null) {
            aiChatState = AiChatUiState.Failed(
                MANGA_SCREENSHOT_TRANSLATION_LABEL,
                "ChatGPT is still loading — tap again in a moment.",
            )
            return
        }
        if (!settings.isConfigured) {
            aiChatState = AiChatUiState.Failed(
                MANGA_SCREENSHOT_TRANSLATION_LABEL,
                missingCloudKey,
                missingApiKey = true,
            )
            return
        }
        val currentWebView = webView
        if (currentWebView == null) {
            aiChatState = AiChatUiState.Failed(
                MANGA_SCREENSHOT_TRANSLATION_LABEL,
                "The manga page is not ready yet.",
            )
            return
        }
        if (book.pages.isEmpty()) {
            aiChatState = AiChatUiState.Failed(
                MANGA_SCREENSHOT_TRANSLATION_LABEL,
                "The manga page is not ready yet.",
            )
            return
        }
        aiRequestJob?.cancel()
        val prompt = settings.imagePromptText.trim().ifBlank { AiChatSettings.DEFAULT_IMAGE_PROMPT }
        aiChatState = AiChatUiState.Loading(MANGA_SCREENSHOT_TRANSLATION_LABEL)
        aiRequestJob = scope.launch {
            val imageCrop = currentWebView.evaluateMangaImageCropRect(rect)
            if (!isActive) return@launch
            val imageFile = imageCrop
                ?.let { crop -> book.pages.firstOrNull { it.index == crop.pageIndex } }
                ?.let { page -> mangaImageResolver.resolveDeclaredImageFile(page.imagePath) }
            val imageBase64 = withContext(Dispatchers.Default) {
                if (imageCrop == null || imageFile == null) {
                    null
                } else {
                    cropMangaImageFilePng(
                        imageFile = imageFile,
                        crop = imageCrop,
                        maxOutputWidth = rect.width,
                        maxOutputHeight = rect.height,
                    )
                }?.let { bytes ->
                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                }
            }
            if (!isActive) return@launch
            if (imageBase64 == null) {
                aiChatState = AiChatUiState.Failed(
                    MANGA_SCREENSHOT_TRANSLATION_LABEL,
                    "Could not capture the selected area.",
                )
                return@launch
            }
            // Captured: from here on the request outlives the popup.
            aiRetryAction = { retryScreenshotTranslation(imageBase64, prompt) }
            startScreenshotRequest(imageBase64, prompt)
        }
    }

    val dictionaryRepository = LocalHoshiAppContainer.current.dictionaryRepository
    val audioSettings by LocalHoshiAppContainer.current.audioSettingsRepository.settings
        .collectAsStateWithLifecycle(initialValue = AudioSettings())
    val coverPath by produceState<String?>(null, bookRoot, repository) {
        value = repository.loadMetadata(bookRoot)?.let { repository.coverFile(BookEntry(bookRoot, it)) }?.absolutePath
    }
    val lookupOptions = mangaLookupPopupOptions(readerSettings, dictionarySettings, audioSettings, systemDark, book.title, coverPath)
        .copy(studySource = androidx.compose.ui.res.stringResource(moe.antimony.hoshi.R.string.dictionary_study_source))

    fun lookupPopupFor(selection: ReaderSelectionData): Pair<LookupPopupItem, Int>? =
        createLookupPopupItem(selection = selection, options = lookupOptions, lookup = dictionaryRepository::lookup)

    val handleTextSelected: (ReaderSelectionData, WebView) -> Unit = { selection, sourceWebView ->
        lookupScope.coroutineContext.cancelChildren()
        lookupScope.launch(Dispatchers.Main.immediate) {
            val resolved = popupPage?.bridge?.resolved(selection)
            val popup = if (resolved != null) resolved.popup else withContext(Dispatchers.IO) {
                lookupPopupFor(selection)?.first
            }
            if (!isActive || sourceWebView !== webView) return@launch
            if (popup != null) {
                val block = selection.mangaBlockId
                val item = if (block == null) popup else {
                    val context = popup.state.ankiContext.copy(mangaBubble = {
                        bubbleCrop(book, block)?.let { crop ->
                            mangaImageResolver.resolveDeclaredImageFile(crop.path)?.let { bubblePicture(it, crop) }
                        }
                    })
                    popup.copy(state = popup.state.copy(ankiContext = context))
                }
                lookupPopups.value = listOf(item)
                lastDictionaryPage = pageIndex
            } else {
                lookupPopups.value = emptyList()
                val sequence = selection.mangaSelectionSequence
                sourceWebView.evaluateJavascript(
                    "if (window.hoshiMangaLoadSequence === ${selection.mangaLoadSequence} && " +
                        "window.hoshiSelection?.selection?.mangaSelectionSequence === $sequence) { " +
                        "window.hoshiMangaDictionary?.discardSelection(); " + ReaderSelectionCommand.ClearSelection.source + " }",
                    null,
                )
            }
            usageSession?.logLookup(selection, popup, UsageLookupSource.Page, page = pageIndex + 1)
        }
    }

    // Volume-key / page-key navigation, wired through the host the same way the EPUB reader
    // does (see ReaderHardwareKeyNavigation): a Forward action turns the page forward.
    val currentKeyHandler = rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        if (screenshotCropMode) {
            true
        } else {
            val action = readerHardwareKeyActionForKeyEvent(
                keyCode = event.keyCode,
                action = event.action,
                repeatCount = event.repeatCount,
                settings = readerSettings,
                sasayakiEnabled = false,
                hasSasayakiAudio = false,
            )
            when (action) {
                is ReaderHardwareKeyAction.ReaderNavigation -> navigate(action.direction)
                else -> false
            }
        }
    }
    DisposableEffect(onReaderKeyEventHandlerChange) {
        onReaderKeyEventHandlerChange { event -> currentKeyHandler.value(event) }
        onDispose { onReaderKeyEventHandlerChange(null) }
    }
    val currentUsagePage = rememberUpdatedState(pageIndex + 1)
    DisposableEffect(usageSession) {
        usageSession?.opened(page = pageIndex + 1)
        onDispose { usageSession?.closed(page = currentUsagePage.value) }
    }
    LaunchedEffect(statisticsTracker) {
        // Statistics are always on: every opened manga starts a tracking session.
        // A slow statistics load can finish after ON_STOP; wait for visibility in that case.
        if (lifecycle == null || lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            statisticsTracker?.start(statisticsPageCounterState.intValue)
        } else {
            resumeStatisticsTrackingOnStart = true
        }
        syncStatisticsState()
    }
    // The initial emission catches imports made while the sheet was closed. Normal
    // page-turn saves need no reader-side disk reload while the user is reading.
    if (showStatistics && statisticsTracker != null && textReadCounter != null) {
        LaunchedEffect(repository, bookRoot, statisticsTracker, textReadCounter) {
            repository.observeMangaStatistics(bookRoot).collect { (reading, text) ->
                statisticsTracker.mergeHistory(reading)
                textReadCounter.mergeHistory(text)
                currentSyncStatisticsState.value()
            }
        }
    }
    LaunchedEffect(statisticsTracker, statisticsState?.isTracking) {
        val tracker = statisticsTracker ?: return@LaunchedEffect
        if (tracker.state.isTracking) {
            while (tracker.state.isTracking) {
                delay(1_000)
                tracker.update(statisticsPageCounterState.intValue)
                // Keep accounting ticks (including day rollover) without invalidating the
                // stationary manga/lookup views while their statistics are not visible.
                if (currentShowStatistics.value) currentSyncStatisticsState.value()
            }
        }
    }
    DisposableEffect(lifecycle, statisticsTracker, textReadCounter, bookRoot) {
        val tracker = statisticsTracker
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (tracker != null) {
                        val paused = tracker.pause(statisticsPageCounterState.intValue)
                        if (paused) {
                            resumeStatisticsTrackingOnStart = true
                            syncStatisticsState()
                        }
                        val statistics = tracker.statisticsForPersistenceOrNull()
                        val textStatistics = textStatisticsForSave()
                        if (statistics != null || textStatistics != null) {
                            repository.trackStatisticsSave(
                                bookRoot,
                                persistenceScope.launch {
                                    persistMangaStatistics(statistics, textStatistics)
                                    httpSyncHooks.onStatisticsPersisted()
                                },
                            )
                        }
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (resumeStatisticsTrackingOnStart && tracker != null) {
                        resumeStatisticsTrackingOnStart = false
                        tracker.start(statisticsPageCounterState.intValue)
                        syncStatisticsState()
                    }
                }
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
        }
    }

    // Flush a still-pending debounced bookmark save when the reader is left, so closing it
    // within the debounce window doesn't lose the last page turn. rememberCoroutineScope is
    // cancelled on dispose, so the flush runs on the app-lifetime persistence scope.
    DisposableEffect(book, bookRoot) {
        onDispose {
            bookmarkSaveJob?.cancel()
            lookupScope.coroutineContext.cancelChildren()
            val unsaved = pendingBookmarkPage.value
            val statistics = currentStatisticsForDispose.value(false)
            val textStatistics = currentTextStatisticsForDispose.value()
            if (unsaved != null) {
                pendingBookmarkPage.value = null
                repository.trackStatisticsSave(
                    bookRoot,
                    persistenceScope.launch {
                        saveRecovery.save(bookRoot, localBookId, ReaderSaveRecovery.Kind.Position) {
                            repository.saveBookmark(bookRoot, unsaved)
                        }
                        persistMangaStatistics(statistics, textStatistics)
                        // onLeave queues this just-saved final position before flushing the map.
                        httpSyncHooks.onLeave()
                    },
                )
            } else if (statistics != null || textStatistics != null) {
                repository.trackStatisticsSave(
                    bookRoot,
                    persistenceScope.launch {
                        persistMangaStatistics(statistics, textStatistics)
                        // After the writes, like the branch above: onLeave schedules the
                        // statistics push that reads these files.
                        httpSyncHooks.onLeave()
                    },
                )
            } else {
                // No pending debounced save, but we may still have unpushed turns from
                // earlier saves that fired before the threshold was reached.
                httpSyncHooks.onLeave()
            }
        }
    }
    LaunchedEffect(book, bookRoot) {
        // Load this manga's ChatGPT history so the ⋯ menu can show it, and again whenever a
        // reply is appended to it, including one that arrived after its popup was closed.
        aiRequests.historyRevisions
            .map { revisions -> revisions[bookRoot.path] }
            .distinctUntilChanged()
            .collectLatest { aiHistory = aiHistoryStore.load(bookRoot) }
    }
    // The popup follows the request it shows, and takes its reply or error when it ends.
    LaunchedEffect(aiChatRequestId) {
        val id = aiChatRequestId ?: return@LaunchedEffect
        aiRequests.followInPopup(id, isShown = { aiChatRequestId == id }) { state, ended ->
            if (ended) aiChatRequestId = null
            if (state != null) {
                aiChatState = state
            } else if (aiChatState is AiChatUiState.Loading) {
                aiChatState = null
            }
        }
    }
    // Leaving the reader with the popup open sends its request to the background too.
    DisposableEffect(book) {
        onDispose { aiChatRequestId?.let(aiRequests::hide) }
    }
    // This manga's requests running or failed out of sight, and replies in its history not seen yet.
    val backgroundAiRequests = aiRequestList.filter { request ->
        val status = request.status
        request.belongsTo(bookRoot) && !request.visible &&
            (status !is AiChatRequest.Status.Done || status.saved)
    }
    val historyAiRequests = aiRequestList.filter {
        it.belongsTo(bookRoot) && it.status !is AiChatRequest.Status.Done
    }
    // Replies that arrived out of sight are in the history: opening it shows them.
    val hasUnseenAiReplies = backgroundAiRequests.any { it.status is AiChatRequest.Status.Done }
    LaunchedEffect(showAiHistory, hasUnseenAiReplies) {
        if (showAiHistory && hasUnseenAiReplies) aiRequests.markHistorySeen(bookRoot)
    }
    // Drive the page-turn slide: snap to the start, adopt the transition (which lets the
    // offset modifiers start reading the live progress), animate to settled, then drop the
    // snapshot. Re-keys on `pageTransition`, so a fast second turn restarts the slide cleanly.
    LaunchedEffect(pageTransition, readyTransition) {
        val transition = pageTransition ?: return@LaunchedEffect
        if (transition !== readyTransition) return@LaunchedEffect
        transitionProgress.snapTo(0f)
        animatingTransition = transition
        transitionProgress.animateTo(1f, tween(durationMillis = MANGA_PAGE_TURN_DURATION_MS))
        pageTransition = null
        animatingTransition = null
        readyTransition = null
    }

    BackHandler {
        // The lookup cards, the ChatGPT popup and history, and the sheets own their back handling.
        when {
            screenshotCropMode -> screenshotCropMode = false
            showStatistics -> showStatistics = false
            focusMode -> focusMode = false
            else -> onClose()
        }
    }

    val chromeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val controlInsets = Insets.of(
        chromeInsets.getLeft(density, layoutDirection), chromeInsets.getTop(density),
        chromeInsets.getRight(density, layoutDirection), chromeInsets.getBottom(density),
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor),
    ) {
        val canTakeScreenshot = webView != null &&
            pageTransition == null &&
            animatingTransition == null

        BoxWithConstraints(Modifier.fillMaxSize()) {
            val activeTransition = pageTransition
            val animating = animatingTransition
            val containerWidthPx = constraints.maxWidth
            // The WebView's viewport size in CSS pixels — Dp values are 1:1 with CSS px for a
            // WebView at default scale. Passed into the page so `.frame` is sized from a
            // known-good size instead of a possibly-stale `window.innerWidth` during a
            // page-turn reload. System bars overlay the artwork without changing its fit.
            val viewportCssWidth = maxWidth.value.roundToInt()
            val viewportCssHeight = maxHeight.value.roundToInt()
            val translateLabel = stringResource(R.string.manga_translate_bubble)
            val copyLabel = stringResource(R.string.manga_copy_bubble)
            val renderConfig = remember(
                translateLabel, copyLabel,
                backgroundCssColor,
                dictionarySettings.scanNonJapaneseText,
                dictionarySettings.scanLength,
                readerSettings.eInkMode,
                viewportCssWidth,
                viewportCssHeight,
                readerSettings.mangaSingleTapLookup,
                readerSettings.mangaUseNotoSansJp,
                readerSettings.mangaShowCopyButton,
                readerSettings.mangaEnlargeSmallText,
                readerSettings.mangaSmallTextAmount,
                readerSettings.mangaSmallTextThreshold,
                readerSettings.mangaShowFurigana,
            ) {
                MangaPageRenderConfig(
                    translateLabel = translateLabel, copyLabel = copyLabel,
                    backgroundCssColor = backgroundCssColor,
                    scanNonJapaneseText = dictionarySettings.scanNonJapaneseText,
                    scanLength = dictionarySettings.normalized().scanLength,
                    eInkMode = readerSettings.eInkMode,
                    viewportCssWidth = viewportCssWidth,
                    viewportCssHeight = viewportCssHeight,
                    singleTapLookup = readerSettings.mangaSingleTapLookup,
                    useNotoSansJpFont = readerSettings.mangaUseNotoSansJp,
                    showCopyButton = readerSettings.mangaShowCopyButton,
                    enlargeSmallText = readerSettings.mangaEnlargeSmallText,
                    smallTextAmount = readerSettings.mangaSmallTextAmount,
                    smallTextThreshold = readerSettings.mangaSmallTextThreshold,
                    showFurigana = readerSettings.mangaShowFurigana,
                )
            }
            LaunchedEffect(book, pageIndex, renderConfig) {
                pageRenderCache.preloadAdjacentPages(
                    book = book,
                    pageIndexes = mangaAdjacentPreloadIndexes(pageIndex, pageCount),
                    config = renderConfig,
                )
            }
            // Slide direction for a right-to-left manga, modelled as a filmstrip with page 1 at
            // the right: a forward turn slides the outgoing page off to the *right* and pulls the
            // incoming page in from the left; a backward turn does the reverse. The incoming page
            // slides in from the opposite edge, so the two stay edge to edge with no gap.
            // `transitionProgress` is read inside the offset lambdas so each animation frame only
            // re-lays-out, never recomposes.
            val leavingSign =
                if (activeTransition?.direction == ReaderNavigationDirection.Backward) -1 else 1

            MangaReaderWebView(
                book = book,
                bookRoot = bookRoot,
                pageIndex = pageIndex,
                renderConfig = renderConfig,
                pageRenderCache = pageRenderCache,
                onNavigate = { direction -> navigate(direction) },
                onTextSelected = handleTextSelected,
                onBackgroundTap = { focusMode = false },
                onSelectionCleared = {
                    lookupScope.coroutineContext.cancelChildren()
                    lookupPopups.value = emptyList()
                },
                onAskAi = { bubbleText, blockId ->
                    usageSession?.bubbleTranslated(bubbleText, page = pageIndex + 1)
                    askAi(bubbleText, blockId)
                },
                onBubbleRevealed = { bubbleText, blockId ->
                    hasRevealedBubble = true
                    usageSession?.bubbleRevealed(bubbleText, page = pageIndex + 1, blockId = blockId)
                },
                onBubbleCopied = { bubbleText -> usageSession?.bubbleCopied(bubbleText, page = pageIndex + 1) },
                onPageReady = { readyPageIndex ->
                    if (pageTransition != null && readyPageIndex == pageIndex) {
                        readyTransition = pageTransition
                    }
                },
                onWebViewReady = { webView = it },
                onPopupPageChanged = { source, page -> if (source === webView) popupPage = page },
                onRendererLost = { webView = null },
                onPageLoadStarted = {
                    hasRevealedBubble = false
                    lookupScope.coroutineContext.cancelChildren()
                    lookupPopups.value = emptyList()
                },
                actionInsets = controlInsets,
                modifier = Modifier
                    .fillMaxSize()
                    .then(Modifier.testTag("manga-reader-surface"))
                    .offset {
                        val transition = activeTransition ?: return@offset IntOffset.Zero
                        // Hold progress at 0 until the LaunchedEffect has adopted this transition,
                        // so the snapshot below covers the reloading WebView from the first frame.
                        val progress =
                            if (transition === animating) transitionProgress.value else 0f
                        val entering = -leavingSign * containerWidthPx * (1f - progress)
                        IntOffset(entering.roundToInt(), 0)
                    },
            )

            if (activeTransition != null) {
                // The outgoing page, drawn on top of the (incoming) WebView and slid off-screen.
                Image(
                    bitmap = activeTransition.snapshot,
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier
                        .fillMaxSize()
                        .offset {
                            val progress = if (activeTransition === animating) {
                                transitionProgress.value
                            } else {
                                0f
                            }
                            val leaving = leavingSign * containerWidthPx * progress
                            IntOffset(leaving.roundToInt(), 0)
                        },
                )
            }

            val dictionaryPage = popupPage
            LookupPopupAndroidStack(
                mangaPage = dictionaryPage,
                prewarmMangaRoot = book.pages.getOrNull(pageIndex)?.textBoxes?.isNotEmpty() == true &&
                    (hasRevealedBubble || readerSettings.mangaSingleTapLookup ||
                        prepareDictionaryOnPageOpen(pageIndex, initialPageIndex, lastDictionaryPage)),
                warmRootOptions = lookupOptions,
                onPopupBoundsChanged = { bounds -> dictionaryPage?.setGestureBounds(bounds) },
                livePopups = lookupPopups,
                onPopupsChange = { lookupPopups.value = it },
                lookupChildPopup = { selection ->
                    val side = lookupPopups.value.firstOrNull()?.state?.selection?.mangaPopupOnLeft
                    lookupPopupFor(selection.copy(mangaPopupOnLeft = side)).also { lookup ->
                        usageSession?.logLookup(selection, lookup?.first, UsageLookupSource.Popup, page = pageIndex + 1)
                    }
                },
                // Let the WebView handle stylus taps on the manga's action buttons.
                dismissOnOutsideStylusTouch = false,
                viewportInsets = controlInsets,
                onRootPopupDismissed = {
                    lookupScope.coroutineContext.cancelChildren()
                    // Clear the in-page selection highlight, then return false so the stack view
                    // still removes the dismissed popup from the list (the manga reader has no
                    // separate root-popup teardown to own the dismissal).
                    popupPage?.bridge?.discardPendingTap()
                    webView?.clearMangaSelection()
                    false
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        AdaptiveUi {
            if (!screenshotCropMode && !focusMode) {
                val bottomInsets = chromeInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                MangaReaderCloseButton(
                    darkInterface = readerSettings.usesDarkInterface(systemDark),
                    onClose = onClose,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .mangaTopControlInsets()
                        .padding(start = 4.dp)
                        .zIndex(1f),
                )
                // Screenshot translation is the most-used ChatGPT action, so once a key is
                // configured it gets its own button next to the ⋯ menu instead of being buried
                // in it. Without a key the feature is unusable, so it stays inside the menu.
                val startScreenshotCrop = {
                    if (canTakeScreenshot) {
                        clearSelectionAndPopups()
                        webView?.clearMangaRevealedBubbles()
                        screenshotCropMode = true
                    }
                }
                val aiConfigured = aiSettings?.isConfigured == true
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .mangaTopControlInsets()
                        .padding(end = 4.dp)
                        .zIndex(1f),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (backgroundAiRequests.isNotEmpty()) {
                        MangaReaderAiHistoryButton(
                            darkInterface = readerSettings.usesDarkInterface(systemDark),
                            requests = backgroundAiRequests,
                            onClick = { showAiHistory = true },
                        )
                    }
                    if (aiConfigured) {
                        MangaReaderScreenshotButton(
                            darkInterface = readerSettings.usesDarkInterface(systemDark),
                            enabled = canTakeScreenshot,
                            onClick = startScreenshotCrop,
                        )
                    }
                    MangaReaderOverflowMenu(
                        darkInterface = readerSettings.usesDarkInterface(systemDark),
                        showTakeScreenshot = !aiConfigured,
                        takeScreenshotEnabled = canTakeScreenshot,
                        onTakeScreenshot = startScreenshotCrop,
                        onShowAiHistory = { showAiHistory = true },
                        aiRequestRunning = backgroundAiRequests.any { it.status == AiChatRequest.Status.Running },
                        onShowStatistics = {
                            statisticsTracker?.update(statisticsPageCounterState.intValue)
                            syncStatisticsState()
                            showStatistics = true
                        },
                        onShowGoToPage = { showGoToPageDialog = true },
                        onOpenSettings = onOpenSettings,
                        onPreviewTextSize = {
                            clearSelectionAndPopups()
                            textPreviewSource = MangaTextPreviewSource(book, bookRoot, pageIndex, webView?.mangaViewportForReload())
                        },
                    )
                }

                MangaReaderPageTurnButton(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = stringResource(R.string.manga_reader_next_page),
                    darkInterface = readerSettings.usesDarkInterface(systemDark),
                    enabled = navigationAllowed() && pageIndex < pageCount - 1,
                    onClick = { navigate(ReaderNavigationDirection.Forward) },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .windowInsetsPadding(bottomInsets)
                        .padding(start = 8.dp, bottom = 4.dp)
                        .zIndex(1f),
                )
                MangaReaderPageIndicator(
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    darkInterface = readerSettings.usesDarkInterface(systemDark),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(bottomInsets.union(WindowInsets(bottom = 14.dp)))
                        .clip(RoundedCornerShape(999.dp))
                        .testTag("manga-page-indicator")
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.manga_preview_hide_controls)) {
                            focusMode = true
                        }
                        .zIndex(1f),
                )
                MangaReaderPageTurnButton(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.manga_reader_previous_page),
                    darkInterface = readerSettings.usesDarkInterface(systemDark),
                    enabled = navigationAllowed() && pageIndex > 0,
                    onClick = { navigate(ReaderNavigationDirection.Backward) },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(bottomInsets)
                        .padding(end = 8.dp, bottom = 4.dp)
                        .zIndex(1f),
                )
            }
        }

        if (screenshotCropMode) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(2f),
            ) {
                val screenshotContainerWidthPx =
                    webView?.width?.takeIf { it > 0 } ?: constraints.maxWidth
                val screenshotContainerHeightPx =
                    webView?.height?.takeIf { it > 0 } ?: constraints.maxHeight
                MangaScreenshotCropOverlay(
                    containerWidthPx = screenshotContainerWidthPx,
                    containerHeightPx = screenshotContainerHeightPx,
                    darkInterface = readerSettings.usesDarkInterface(systemDark),
                    onCancel = { screenshotCropMode = false },
                    onConfirm = { rect ->
                        screenshotCropMode = false
                        usageSession?.screenshotTranslated(page = pageIndex + 1)
                        translateScreenshotCrop(rect)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        AdaptiveUi {
            // ChatGPT overlays. The response popup sits above the page and the lookup popups;
            // the history screen is full-screen and sits above everything. ChatGPT settings now
            // live in the main Settings tab (Settings → ChatGPT), not in this reader.
            val activeAiChat = aiChatState
            if (activeAiChat != null) {
                BackHandler(onBack = ::dismissAiChat)
                AiChatPopupView(
                    cardStyle = readerSettings.translationCard,
                    state = activeAiChat,
                    lessons = { entry -> VideoGrammarLinks(grammar, entry.bubbleText, entry.response) },
                    onDismiss = { dismissAiChat() },
                    onRetry = { aiRetryAction?.invoke() },
                    onAskLive = if (aiShowingPretranslation) ({ aiAskLiveAction?.invoke() }) else null,
                    modifier = Modifier.zIndex(3f),
                )
            }
            if (showAiHistory) {
                AiChatHistoryView(
                    log = aiHistory,
                    requests = historyAiRequests,
                    onRetryRequest = aiRequests::retry,
                    onDismissRequest = aiRequests::dismiss,
                    lookupOptions = lookupOptions,
                    onClose = { showAiHistory = false },
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(4f),
                )
            }
            if (showStatistics) {
                val finished = pageIndex >= pageCount - 1
                val forecast by produceState<MangaForecast?>(null, book, usageBookId, bookSyncId, finished) {
                    if (finished) return@produceState
                    val currentId = usageBookId ?: return@produceState
                    val reset = currentResetHour.value
                    val zone = currentLegacyZone.value
                    val today = streakDate(statisticsClock(ZonedDateTime.now(), reset, zone), reset)
                    value = withContext(Dispatchers.IO) {
                        val history = try {
                            readingCache.load(repository, today.toString(), reset, zone)
                                .books.mangaPriorBooks(currentId, bookSyncId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // An unavailable library summary must not prevent use of this book.
                            emptyList()
                        }
                        MangaForecast(pageCharacters.value, history)
                    }
                }
                MangaStatisticsSheet(
                    state = statisticsState,
                    textState = textReadState,
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    forecast = forecast,
                    preparingForecast = !finished && forecast == null,
                    onToggleTracking = ::toggleStatisticsTracking,
                    onDismiss = { showStatistics = false },
                )
            }
            if (showGoToPageDialog) {
                MangaGoToPageDialog(
                    currentPage = pageIndex + 1,
                    pageCount = pageCount,
                    onDismiss = { showGoToPageDialog = false },
                    onConfirm = { page ->
                        showGoToPageDialog = false
                        goToPage(page - 1, countAsRead = false)
                    },
                )
            }
        }
    }
}

/**
 * Number-entry dialog for the "Go to page…" overflow item. 1-based to match the
 * `X / Y` page indicator at the bottom of the reader. Pre-fills with the current page so
 * the user can edit instead of retyping. Cancel/Backspace/empty-input is a no-op.
 */
@Composable
private fun MangaGoToPageDialog(
    currentPage: Int,
    pageCount: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var input by remember { mutableStateOf(currentPage.toString()) }
    val parsed = input.toIntOrNull()?.takeIf { it in 1..pageCount }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.manga_reader_go_to_page_title)) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { new -> input = new.filter { it.isDigit() }.take(6) },
                singleLine = true,
                label = { Text(stringResource(R.string.manga_reader_go_to_page_label_format, pageCount)) },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { parsed?.let(onConfirm) }),
                isError = input.isNotEmpty() && parsed == null,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { parsed?.let(onConfirm) },
                enabled = parsed != null,
            ) { Text(stringResource(R.string.manga_reader_go)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/**
 * Floating top-left close affordance. Kept as an independent node so the transparent top
 * chrome does not create a full-width input layer over the manga page.
 */
@Composable
private fun MangaReaderCloseButton(
    darkInterface: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (darkInterface) Color.White else Color.Black
    IconButton(
        onClick = onClose,
        modifier = modifier.background(mangaFloatingControlBackground(darkInterface), CircleShape),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = stringResource(R.string.manga_reader_close),
            tint = contentColor,
        )
    }
}

/**
 * Floating top-right ⋯ overflow menu for manga statistics and ChatGPT history. Its layout
 * bounds are just the menu anchor and popup, not a transparent full-width toolbar.
 *
 * "Take screenshot" only appears here when [showTakeScreenshot] is true — i.e. no ChatGPT key
 * is configured yet. Once a key exists the screenshot action is promoted to its own button
 * (see [MangaReaderScreenshotButton]). ChatGPT settings live in the main Settings tab.
 * Durable manga preferences are reached through the same Manga settings screen
 * as the main Settings tab.
 */
@Composable
private fun MangaReaderOverflowMenu(
    darkInterface: Boolean,
    showTakeScreenshot: Boolean,
    takeScreenshotEnabled: Boolean,
    onTakeScreenshot: () -> Unit,
    onShowAiHistory: () -> Unit,
    aiRequestRunning: Boolean,
    onShowStatistics: () -> Unit,
    onShowGoToPage: () -> Unit,
    onOpenSettings: () -> Unit,
    onPreviewTextSize: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (darkInterface) Color.White else Color.Black
    Box(modifier = modifier) {
        var menuExpanded by remember { mutableStateOf(false) }
        IconButton(
            onClick = { menuExpanded = true },
            modifier = Modifier.background(mangaFloatingControlBackground(darkInterface), CircleShape),
        ) {
            Icon(
                imageVector = Icons.Rounded.MoreVert,
                contentDescription = stringResource(R.string.manga_reader_more_options),
                tint = contentColor,
            )
        }
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.manga_preview_title)) },
                onClick = { menuExpanded = false; onPreviewTextSize() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.manga_reader_settings)) },
                onClick = {
                    menuExpanded = false
                    onOpenSettings()
                },
            )
            if (showTakeScreenshot) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.manga_reader_take_screenshot)) },
                    enabled = takeScreenshotEnabled,
                    onClick = {
                        menuExpanded = false
                        onTakeScreenshot()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.manga_reader_go_to_page_menu)) },
                onClick = {
                    menuExpanded = false
                    onShowGoToPage()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.reader_statistics)) },
                onClick = {
                    menuExpanded = false
                    onShowStatistics()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ai_chat_history_title)) },
                trailingIcon = if (aiRequestRunning) {
                    { CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) }
                } else {
                    null
                },
                onClick = {
                    menuExpanded = false
                    onShowAiHistory()
                },
            )
        }
    }
}

/**
 * Shown next to the ⋯ menu while this manga has translations out of sight: a spinner while one
 * still runs after its popup was closed, then a dot for a reply (or an error) waiting in the
 * history. Tapping it opens the history.
 */
@Composable
private fun MangaReaderAiHistoryButton(
    darkInterface: Boolean,
    requests: List<AiChatRequest>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (darkInterface) Color.White else Color.Black
    val running = requests.any { it.status == AiChatRequest.Status.Running }
    val failed = requests.any { it.status is AiChatRequest.Status.Failed }
    val description = stringResource(
        when {
            running -> R.string.ai_chat_history_in_progress
            failed -> R.string.ai_chat_history_failed_badge
            else -> R.string.ai_chat_history_new_reply
        },
    )
    // An endless spinner would keep refreshing an E-ink panel: a still hourglass says the same.
    val eInk = LocalHoshiEInkMode.current
    IconButton(
        onClick = onClick,
        modifier = modifier
            .background(mangaFloatingControlBackground(darkInterface), CircleShape)
            .semantics { contentDescription = description },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = when {
                    running && eInk -> Icons.Rounded.HourglassTop
                    // Both dots are black on E-ink: a failure gets its own glyph.
                    !running && failed && eInk -> Icons.Rounded.ErrorOutline
                    else -> Icons.Rounded.History
                },
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
            if (running) {
                if (!eInk) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        color = contentColor,
                        strokeWidth = 2.dp,
                    )
                }
            } else if (!(failed && eInk)) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(9.dp)
                        .background(
                            if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            CircleShape,
                        )
                        .border(1.dp, contentColor, CircleShape),
                )
            }
        }
    }
}

/**
 * Floating top-right screenshot-translation button, shown next to the ⋯ menu once a ChatGPT
 * API key is configured. Mirrors the other floating manga controls' circular background.
 */
@Composable
private fun MangaReaderScreenshotButton(
    darkInterface: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (darkInterface) Color.White else Color.Black
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.background(mangaFloatingControlBackground(darkInterface), CircleShape),
    ) {
        Icon(
            imageVector = Icons.Rounded.Screenshot,
            contentDescription = stringResource(R.string.manga_reader_take_screenshot),
            tint = contentColor.copy(alpha = if (enabled) 1f else 0.38f),
        )
    }
}

/**
 * Floating bottom page-turn button. Kept as an independent node so the transparent bottom
 * chrome does not create a full-width input layer over the manga page.
 *
 * Page turning lives on dedicated buttons (not taps on the page) so tapping a word for
 * dictionary lookup can never move the page. Manga reads right-to-left, so the left-hand
 * button advances to the next page and the right-hand button goes back, matching the swipe
 * direction. Buttons disable at the first / last page.
 */
@Composable
private fun MangaReaderPageTurnButton(
    imageVector: ImageVector,
    contentDescription: String,
    darkInterface: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (darkInterface) Color.White else Color.Black
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .size(56.dp)
            .background(mangaFloatingControlBackground(darkInterface), CircleShape),
    ) {
        Icon(
            imageVector = imageVector,
            contentDescription = contentDescription,
            tint = contentColor.copy(alpha = if (enabled) 1f else 0.38f),
        )
    }
}

@Composable
private fun MangaReaderPageIndicator(
    pageIndex: Int,
    pageCount: Int,
    darkInterface: Boolean,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (darkInterface) Color.White else Color.Black
    Text(
        text = "${(pageIndex + 1).coerceAtMost(pageCount)} / $pageCount",
        color = contentColor,
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = modifier
            .background(mangaFloatingControlBackground(darkInterface), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

private fun mangaFloatingControlBackground(darkInterface: Boolean): Color =
    if (darkInterface) {
        Color.Black.copy(alpha = 0.48f)
    } else {
        Color(0xFFF1F3F4).copy(alpha = 0.92f)
    }

internal data class MangaTranslationTarget(val settings: AiChatSettings, val onDevice: Boolean)

/** The cloud key may arrive before the on-device preference. Unknown is never permission to send. */
internal fun mangaTranslationTarget(
    settings: AiChatSettings?,
    offline: OfflineTranslationSettings?,
): MangaTranslationTarget? = if (settings == null || offline == null) null else {
    MangaTranslationTarget(settings, offline.useOnDeviceTranslation)
}

internal fun shouldAnimateMangaPageTurns(settings: ReaderSettings): Boolean =
    !settings.eInkMode && !settings.disablePageTurnAnimation

internal fun shouldCaptureMangaPageTurnSnapshot(
    settings: ReaderSettings,
    width: Int,
    height: Int,
    destination: Int? = null,
    readyPage: Int? = null,
): Boolean {
    if (destination != null && destination == readyPage) return false
    if (!shouldAnimateMangaPageTurns(settings)) return false
    if (width <= 0 || height <= 0) return false
    return width.toLong() * height.toLong() <= MANGA_PAGE_TURN_SNAPSHOT_MAX_PIXELS
}

private fun Color.toCssHex(): String {
    val r = (red * 255f).toInt().coerceIn(0, 255)
    val g = (green * 255f).toInt().coerceIn(0, 255)
    val b = (blue * 255f).toInt().coerceIn(0, 255)
    return "#%02x%02x%02x".format(r, g, b)
}

/** Duration of the manga page-turn slide. Long enough to read as a page turn, not a jump. */
private const val MANGA_PAGE_TURN_DURATION_MS = 800
private const val MANGA_PAGE_TURN_SNAPSHOT_MAX_PIXELS = 1_500_000L

/**
 * A manga page turn in flight: [snapshot] is the page being left — drawn on top of the
 * WebView (which is already reloading to the new page) and slid off-screen — and [direction]
 * is which way it goes. A forward turn slides it right, a backward turn slides it left.
 */
private data class MangaPageTransition(
    val snapshot: ImageBitmap,
    val direction: ReaderNavigationDirection,
)

/**
 * Snapshots [view]'s current pixels into a bitmap so the page it shows can keep being drawn
 * while the WebView reloads to the next page underneath the slide. Returns null when the
 * WebView is not laid out yet (nothing to capture) or the draw fails.
 */
internal fun captureWebViewBitmap(view: WebView): Bitmap? {
    val width = view.width
    val height = view.height
    if (width <= 0 || height <= 0) return null
    // The snapshot is only the frozen "previous page" during a page-turn slide on opaque
    // manga artwork — RGB_565 (2 bytes/px) halves the per-turn allocation vs the default
    // ARGB_8888 (4 bytes/px). Saves ~5 MB on a 1080×2400 viewport.
    return runCatching {
        val bitmap = createBitmap(width, height, Bitmap.Config.RGB_565)
        view.draw(Canvas(bitmap))
        bitmap
    }.getOrNull()
}

/**
 * Source-image crop in intrinsic manga image pixels. The crop overlay is drawn in host
 * WebView pixels, while pinch zoom and pan live in WebView's visual viewport, so the page
 * script converts the host rectangle into this source-image rectangle before we decode.
 */
internal data class MangaImageCropRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val pageIndex: Int = 0,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal suspend fun WebView.evaluateMangaImageCropRect(
    rect: MangaScreenshotCropRect,
): MangaImageCropRect? =
    withContext(Dispatchers.Main.immediate) {
        val hostWidth = width
        val hostHeight = height
        if (hostWidth <= 0 || hostHeight <= 0) return@withContext null
        val script = """
            (function() {
              if (!window.hoshiManga || !window.hoshiManga.imageCropFromHostRect) {
                return null;
              }
              return JSON.stringify(window.hoshiManga.imageCropFromHostRect(
                ${rect.left},
                ${rect.top},
                ${rect.right},
                ${rect.bottom},
                $hostWidth,
                $hostHeight
              ));
            })();
        """.trimIndent()
        val encoded = suspendCancellableCoroutine<String?> { continuation ->
            evaluateJavascript(script) { result ->
                if (continuation.isActive) {
                    continuation.resume(result)
                }
            }
        }
        parseMangaImageCropRectResult(encoded)
    }

internal fun parseMangaImageCropRectResult(encodedResult: String?): MangaImageCropRect? {
    val encoded = encodedResult ?: return null
    if (encoded == "null") return null
    val jsonText = runCatching { Json.decodeFromString<String>(encoded) }
        .getOrElse { encoded }
    if (jsonText == "null") return null
    val obj = runCatching { Json.parseToJsonElement(jsonText).jsonObject }.getOrNull()
        ?: return null
    val left = obj["left"]?.jsonPrimitive?.intOrNull ?: return null
    val top = obj["top"]?.jsonPrimitive?.intOrNull ?: return null
    val right = obj["right"]?.jsonPrimitive?.intOrNull ?: return null
    val bottom = obj["bottom"]?.jsonPrimitive?.intOrNull ?: return null
    val pageIndex = obj["pageIndex"]?.jsonPrimitive?.intOrNull ?: return null
    val crop = MangaImageCropRect(
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        pageIndex = pageIndex,
    )
    return crop.takeIf {
        it.width >= MANGA_SCREENSHOT_CROP_MIN_SIZE_PX &&
            it.height >= MANGA_SCREENSHOT_CROP_MIN_SIZE_PX
    }
}

@Suppress("DEPRECATION")
internal fun cropMangaImageFilePng(
    imageFile: File,
    crop: MangaImageCropRect,
    maxOutputWidth: Int = crop.width,
    maxOutputHeight: Int = crop.height,
): ByteArray? {
    if (!imageFile.isFile) return null
    val decoder = runCatching {
        BitmapRegionDecoder.newInstance(imageFile.absolutePath, false)
    }.getOrNull()
    if (decoder == null) {
        return cropFullDecodedMangaImageFilePng(
            imageFile = imageFile,
            crop = crop,
            maxOutputWidth = maxOutputWidth,
            maxOutputHeight = maxOutputHeight,
        )
    }
    var decodedBitmap: Bitmap? = null
    var outputBitmap: Bitmap? = null
    try {
        val region = Rect(
            crop.left.coerceIn(0, decoder.width),
            crop.top.coerceIn(0, decoder.height),
            crop.right.coerceIn(0, decoder.width),
            crop.bottom.coerceIn(0, decoder.height),
        )
        if (region.width() < MANGA_SCREENSHOT_CROP_MIN_SIZE_PX ||
            region.height() < MANGA_SCREENSHOT_CROP_MIN_SIZE_PX
        ) {
            return null
        }
        val bitmap = decoder.decodeRegion(region, BitmapFactory.Options()) ?: return null
        decodedBitmap = bitmap
        outputBitmap = bitmap.scaledMangaScreenshotCrop(maxOutputWidth, maxOutputHeight)
        val encodedBitmap = outputBitmap ?: bitmap
        return ByteArrayOutputStream().use { output ->
            if (!encodedBitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                null
            } else {
                output.toByteArray()
            }
        }
    } finally {
        if (outputBitmap !== decodedBitmap) {
            outputBitmap?.recycle()
        }
        decodedBitmap?.recycle()
        decoder.recycle()
    }
}

private fun cropFullDecodedMangaImageFilePng(
    imageFile: File,
    crop: MangaImageCropRect,
    maxOutputWidth: Int,
    maxOutputHeight: Int,
): ByteArray? {
    var sourceBitmap: Bitmap? = null
    var croppedBitmap: Bitmap? = null
    var outputBitmap: Bitmap? = null
    try {
        val source = BitmapFactory.decodeFile(imageFile.absolutePath) ?: return null
        sourceBitmap = source
        val region = Rect(
            crop.left.coerceIn(0, source.width),
            crop.top.coerceIn(0, source.height),
            crop.right.coerceIn(0, source.width),
            crop.bottom.coerceIn(0, source.height),
        )
        if (region.width() < MANGA_SCREENSHOT_CROP_MIN_SIZE_PX ||
            region.height() < MANGA_SCREENSHOT_CROP_MIN_SIZE_PX
        ) {
            return null
        }
        val cropped = Bitmap.createBitmap(source, region.left, region.top, region.width(), region.height())
        croppedBitmap = cropped
        outputBitmap = cropped.scaledMangaScreenshotCrop(maxOutputWidth, maxOutputHeight)
        val encodedBitmap = outputBitmap ?: cropped
        return ByteArrayOutputStream().use { output ->
            if (!encodedBitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                null
            } else {
                output.toByteArray()
            }
        }
    } finally {
        if (outputBitmap !== croppedBitmap) {
            outputBitmap?.recycle()
        }
        croppedBitmap?.recycle()
        sourceBitmap?.recycle()
    }
}

private fun Bitmap.scaledMangaScreenshotCrop(
    maxOutputWidth: Int,
    maxOutputHeight: Int,
): Bitmap? {
    if (width <= 0 || height <= 0) return null
    val widthLimit = maxOutputWidth.takeIf { it > 0 } ?: width
    val heightLimit = maxOutputHeight.takeIf { it > 0 } ?: height
    val area = width.toDouble() * height.toDouble()
    val scale = minOf(
        1.0,
        widthLimit.toDouble() / width.toDouble(),
        heightLimit.toDouble() / height.toDouble(),
        MANGA_SCREENSHOT_OUTPUT_MAX_EDGE_PX.toDouble() / maxOf(width, height).toDouble(),
        sqrt(MANGA_SCREENSHOT_OUTPUT_MAX_AREA_PX.toDouble() / area),
    )
    if (scale >= 0.999) return this
    val targetWidth = (width * scale).roundToInt().coerceAtLeast(MANGA_SCREENSHOT_CROP_MIN_SIZE_PX)
    val targetHeight = (height * scale).roundToInt().coerceAtLeast(MANGA_SCREENSHOT_CROP_MIN_SIZE_PX)
    if (targetWidth == width && targetHeight == height) return this
    return Bitmap.createScaledBitmap(this, targetWidth, targetHeight, true)
}

internal fun cropWebViewBitmapPng(bitmap: Bitmap, rect: MangaScreenshotCropRect): ByteArray? {
    var cropped: Bitmap? = null
    try {
        val crop = normalizedMangaScreenshotCropRect(
            startX = rect.left.toFloat(),
            startY = rect.top.toFloat(),
            endX = rect.right.toFloat(),
            endY = rect.bottom.toFloat(),
            containerWidth = bitmap.width,
            containerHeight = bitmap.height,
        ) ?: return null
        val croppedBitmap = runCatching {
            Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width, crop.height)
        }.getOrNull() ?: return null
        cropped = croppedBitmap
        return ByteArrayOutputStream().use { output ->
            if (!croppedBitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                null
            } else {
                output.toByteArray()
            }
        }
    } finally {
        if (cropped !== bitmap) {
            cropped?.recycle()
        }
        bitmap.recycle()
    }
}

/**
 * Puts the window into the manga reader's immersive system-bars mode for as long as the caller
 * is composed, restoring the previous behaviour on dispose. [MangaReaderRouteDestination]
 * composes it for the whole route, loading spinner included.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MangaReaderSystemBarsEffect(overrideWindow: Window? = null) {
    val window = overrideWindow ?: LocalContext.current.findHoshiActivity()?.window ?: return
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val scope = rememberCoroutineScope()
    val visibility = rememberUpdatedState(WindowInsets.areStatusBarsVisible to WindowInsets.areNavigationBarsVisible)
    DisposableEffect(window, lifecycle) {
        val decor = window.decorView
        val controller = WindowCompat.getInsetsController(window, decor)
        val previousSystemBarsBehavior = controller.systemBarsBehavior
        val bars = WindowInsetsCompat.Type.systemBars()
        fun hideReaderBars() {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
        }
        hideReaderBars()

        // Activity resume, window focus and insets control are separate events. A dialog or
        // a window transition can hand control back after the route's first hide request.
        // Reassert on that handoff, after other handlers for the same frame have run.
        val hideAfterHandoff = Runnable {
            if (decor.hasWindowFocus()) {
                val insets = ViewCompat.getRootWindowInsets(decor)
                if (insets == null || insets.isVisible(WindowInsetsCompat.Type.statusBars()) ||
                    insets.isVisible(WindowInsetsCompat.Type.navigationBars())
                ) {
                    hideReaderBars()
                }
            }
        }
        fun scheduleHide() {
            decor.removeCallbacks(hideAfterHandoff)
            decor.postOnAnimation(hideAfterHandoff)
        }
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) scheduleHide() else decor.removeCallbacks(hideAfterHandoff)
        }
        val insetsListener = WindowInsetsControllerCompat.OnControllableInsetsChangedListener { _, types ->
            if (types and bars != 0) scheduleHide()
        }
        decor.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        controller.addOnControllableInsetsChangedListener(insetsListener)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) scheduleHide()
        }
        lifecycle?.addObserver(observer)
        // A delayed visibility update can arrive after the window already has focus and
        // insets control. Transient swipe bars overlay the reader without changing these insets.
        val visibilityObserver = scope.launch {
            snapshotFlow { visibility.value }.collect { (statusVisible, navigationVisible) ->
                if (statusVisible || navigationVisible) scheduleHide()
            }
        }
        onDispose {
            visibilityObserver.cancel()
            lifecycle?.removeObserver(observer)
            decor.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            controller.removeOnControllableInsetsChangedListener(insetsListener)
            decor.removeCallbacks(hideAfterHandoff)
            controller.systemBarsBehavior = previousSystemBarsBehavior
            controller.show(bars)
        }
    }
}

// Prepare the opened page, then prepare an adjacent page on arrival if the reader just used
// the dictionary. On other pages the first bubble reveal requests the frame.
internal fun prepareDictionaryOnPageOpen(page: Int, initialPage: Int, lastLookupPage: Int?): Boolean =
    if (lastLookupPage == null) page == initialPage else kotlin.math.abs(page - lastLookupPage) <= 1

internal fun mangaLookupPopupOptions(
    readerSettings: ReaderSettings,
    dictionarySettings: DictionarySettings,
    audioSettings: AudioSettings,
    systemDark: Boolean,
    documentTitle: String,
    coverPath: String?,
): LookupPopupOptions = LookupPopupOptions(
    isVertical = false,
    width = readerSettings.popupWidth,
    height = readerSettings.popupHeight,
    popupScale = readerSettings.popupScale,
    cardStyle = readerSettings.dictionaryCard,
    isFullWidth = readerSettings.popupFullWidth,
    popupActionBar = readerSettings.popupActionBar,
    swipeToDismiss = readerSettings.popupSwipeToDismiss,
    swipeThreshold = readerSettings.popupSwipeThreshold,
    reducedMotionScrolling = readerSettings.popupReducedMotionScrolling,
    reducedMotionScrollPercent = readerSettings.popupReducedMotionScrollPercent,
    reducedMotionSwipeThreshold = readerSettings.popupReducedMotionSwipeThreshold,
    dictionarySettings = dictionarySettings,
    audioSettings = audioSettings,
    darkMode = readerSettings.usesDarkInterface(systemDark),
    eInkMode = readerSettings.eInkMode,
    documentTitle = documentTitle,
    coverPath = coverPath,
)
