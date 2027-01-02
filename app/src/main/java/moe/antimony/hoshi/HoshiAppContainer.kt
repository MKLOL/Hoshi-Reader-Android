package moe.antimony.hoshi

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.sync.http.MangaPackChanges
import moe.antimony.hoshi.features.sync.http.MangaUpdateNotices
import moe.antimony.hoshi.dictionary.DictionaryLookupQueryService
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.DeviceIdentity
import moe.antimony.hoshi.features.ai.AiChatSettingsRepository
import moe.antimony.hoshi.features.ai.aiChatSettingsRepository
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsCollector
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsInstall
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsReporter
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsSettingsRepository
import moe.antimony.hoshi.features.anonymousstats.OkHttpAnonymousStatsTransport
import moe.antimony.hoshi.features.anonymousstats.anonymousStatsSettingsRepository
import moe.antimony.hoshi.features.anonymousstats.isTestAutomationRun
import moe.antimony.hoshi.features.anonymousstats.readAnonymousStatsDevice
import moe.antimony.hoshi.features.audio.AudioSettingsRepository
import moe.antimony.hoshi.features.audio.LocalAudioRepository
import moe.antimony.hoshi.features.audio.audioSettingsRepository
import moe.antimony.hoshi.features.anki.AndroidAnkiContentApi
import moe.antimony.hoshi.features.anki.AnkiDroidBackendAdapter
import moe.antimony.hoshi.features.anki.AnkiRepository
import moe.antimony.hoshi.features.anki.AnkiSettingsRepository
import moe.antimony.hoshi.features.anki.ankiSettingsRepository
import moe.antimony.hoshi.features.backup.HoshiBackupRepository
import moe.antimony.hoshi.features.ai.offline.OfflineTranslationSettingsRepository
import moe.antimony.hoshi.features.ai.offline.offlineTranslationSettingsRepository
import moe.antimony.hoshi.features.news.NewsFeedStore
import moe.antimony.hoshi.features.news.NewsHttp
import moe.antimony.hoshi.features.news.NewsRepository
import moe.antimony.hoshi.features.news.NewsSettingsRepository
import moe.antimony.hoshi.features.news.WebViewNewsExtractor
import moe.antimony.hoshi.features.news.newsSettingsRepository
import moe.antimony.hoshi.features.bookshelf.AndroidBookshelfRepository
import moe.antimony.hoshi.features.bookshelf.BookshelfRepository
import moe.antimony.hoshi.features.bookshelf.BookshelfSettingsRepository
import moe.antimony.hoshi.features.bookshelf.bookshelfSettingsRepository
import moe.antimony.hoshi.features.dictionary.AndroidDictionaryViewModelRepository
import moe.antimony.hoshi.features.dictionary.AndroidDictionarySearchRepository
import moe.antimony.hoshi.features.dictionary.DictionarySettingsRepository
import moe.antimony.hoshi.features.dictionary.DictionarySearchRepository
import moe.antimony.hoshi.features.dictionary.DictionaryViewModelRepository
import moe.antimony.hoshi.features.dictionary.dictionarySettingsRepository
import moe.antimony.hoshi.features.dictionary.loadJapaneseBoundaryAsset
import moe.antimony.hoshi.features.reader.ReaderFontManager
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.ReadingStatisticsOverviewCache
import moe.antimony.hoshi.features.reader.STATISTICS_DAY_RESET_HOUR_RANGE
import moe.antimony.hoshi.features.reader.STATISTICS_STREAK_MINIMUM_MINUTES_RANGE
import moe.antimony.hoshi.features.reader.ReaderSettingsRepository
import moe.antimony.hoshi.features.reader.readerSettingsRepository
import moe.antimony.hoshi.features.sasayaki.SasayakiSettingsRepository
import moe.antimony.hoshi.features.sasayaki.sasayakiSettingsRepository
import moe.antimony.hoshi.features.storage.StorageCleanupRepository
import moe.antimony.hoshi.features.sync.DeviceCodeDriveAuthorizer
import moe.antimony.hoshi.features.sync.DriveAuthorizer
import moe.antimony.hoshi.features.sync.GoogleDriveClient
import moe.antimony.hoshi.features.sync.SyncManager
import moe.antimony.hoshi.features.sync.SyncSettingsRepository
import moe.antimony.hoshi.features.sync.syncSettingsRepository
import moe.antimony.hoshi.features.sync.http.HttpSyncStatisticsPushScheduler
import moe.antimony.hoshi.features.sync.http.HttpSyncStatisticsFlushWorker
import moe.antimony.hoshi.features.sync.http.StatisticsPreferences
import moe.antimony.hoshi.features.sync.http.mergingGoalHistories
import moe.antimony.hoshi.features.sync.http.StatisticsPreferencesStore
import moe.antimony.hoshi.features.sync.http.HttpSyncAutoPush
import moe.antimony.hoshi.features.sync.http.HttpSyncBatchState
import moe.antimony.hoshi.features.sync.http.HttpSyncBookmarkScheduler
import moe.antimony.hoshi.features.sync.http.HttpSyncEngineDispatcher
import moe.antimony.hoshi.features.sync.http.HttpSyncFastSync
import moe.antimony.hoshi.features.sync.http.HttpSyncFullCycleRunner
import moe.antimony.hoshi.features.sync.http.HttpSyncPusher
import moe.antimony.hoshi.features.sync.http.HttpSyncReconciler
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.http.followedBy
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.v3.V3SyncEngine
import moe.antimony.hoshi.features.video.VideoBookSync
import moe.antimony.hoshi.features.video.VideoDownloadHost
import moe.antimony.hoshi.features.video.VideoDownloads
import moe.antimony.hoshi.features.video.VideoGrammarRepository
import moe.antimony.hoshi.features.video.VideoProgressSync
import moe.antimony.hoshi.features.video.VideoRepository
import moe.antimony.hoshi.features.video.VideoSavedStudy
import moe.antimony.hoshi.features.video.retryVideoSyncLater
import moe.antimony.hoshi.features.video.videoTransfer
import moe.antimony.hoshi.features.video.createVideoUploads
import moe.antimony.hoshi.features.update.AndroidUpdateDownloadManager
import moe.antimony.hoshi.features.update.GitHubReleaseUpdateRepository
import moe.antimony.hoshi.features.update.UpdateCheckService
import moe.antimony.hoshi.features.update.UpdateDownloadStore
import moe.antimony.hoshi.features.update.UpdateSettingsRepository
import moe.antimony.hoshi.features.update.updateDownloadStore
import moe.antimony.hoshi.features.update.updateSettingsRepository
import moe.antimony.hoshi.mokuro.MokuroBookParser
import moe.antimony.hoshi.navigation.ReaderRouteStateHolder
import java.nio.charset.StandardCharsets
import java.util.UUID
import moe.antimony.hoshi.ui.resolve

internal class HoshiAppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // Shared by imports, readers, auto-push, and both HTTP reconcilers so directory swaps and
    // sidecar writes for one book cannot interleave.
    val httpSyncBookLocks: moe.antimony.hoshi.features.sync.http.HttpSyncBookLocks =
        moe.antimony.hoshi.features.sync.http.HttpSyncBookLocks()
    private val installationId: String = httpSyncInstallationId(appContext)
    /** This device, as reading statistics record it: the sync installation id plus the device's name. */
    val deviceIdentity: DeviceIdentity = DeviceIdentity(id = installationId, name = deviceDisplayName(appContext))
    /** The local, per-day usage log the readers write and the Statistics screen reads. */
    val usageLog: moe.antimony.hoshi.features.usage.UsageLog = moe.antimony.hoshi.features.usage.UsageLog.forDirectory(
        java.io.File(appContext.filesDir, moe.antimony.hoshi.features.usage.UsageLog.DIRECTORY_NAME),
    )
    val readingStatisticsOverviewCache by lazy { ReadingStatisticsOverviewCache() }
    val bookRepository: BookRepository = BookRepository(
        filesDir = appContext.filesDir,
        bookLocks = httpSyncBookLocks,
        deviceIdentity = deviceIdentity,
        positionDirectory = appContext.noBackupFilesDir.resolve("reading_positions"),
    )
    val dictionaryRepository: DictionaryRepository = DictionaryRepository(
        appContext.filesDir,
        lookupQueryService = DictionaryLookupQueryService {
            loadJapaneseBoundaryAsset(appContext.assets::open)
        },
    )
    // Shared between the bookshelf's metadata-sidecar write and the manga reader's load
    // path so opening a book parses mokuro.json once instead of twice. See MokuroBookParser.
    val mokuroParser: MokuroBookParser = MokuroBookParser()
    val readerSettingsRepository: ReaderSettingsRepository = appContext.readerSettingsRepository(syncDeviceId = installationId)
    val dictionarySettingsRepository: DictionarySettingsRepository = appContext.dictionarySettingsRepository()
    val audioSettingsRepository: AudioSettingsRepository = appContext.audioSettingsRepository()
    val ankiSettingsRepository: AnkiSettingsRepository = appContext.ankiSettingsRepository()
    val sasayakiSettingsRepository: SasayakiSettingsRepository = appContext.sasayakiSettingsRepository(syncDeviceId = installationId)
    val syncSettingsRepository: SyncSettingsRepository = appContext.syncSettingsRepository()
    val bookshelfSettingsRepository: BookshelfSettingsRepository = appContext.bookshelfSettingsRepository()
    val updateSettingsRepository: UpdateSettingsRepository = appContext.updateSettingsRepository()
    val updateDownloadStore: UpdateDownloadStore = appContext.updateDownloadStore()
    val readerFontManager: ReaderFontManager = ReaderFontManager(appContext.filesDir)
    val localAudioRepository: LocalAudioRepository = LocalAudioRepository(appContext.filesDir)
    val backupRepository: HoshiBackupRepository = HoshiBackupRepository(
        appContext.filesDir,
        dictionariesRestored = dictionaryRepository::rebuildLookupQuery,
        stopSync = ::stopSyncForRestore,
    )
    private fun stopSyncForRestore() {
        httpSyncManualSync.cancel()
        // A pass the app started by itself is not the manual sync's to stop.
        httpSyncFullCycleRunner.cancelActive()
    }
    val storageCleanupRepository: StorageCleanupRepository = StorageCleanupRepository(appContext.filesDir, appContext.cacheDir)
    val deviceCodeDriveAuthorizer: DeviceCodeDriveAuthorizer = DeviceCodeDriveAuthorizer(appContext)
    val driveAuthorizer: DriveAuthorizer = deviceCodeDriveAuthorizer
    val googleDriveClient: GoogleDriveClient = GoogleDriveClient(appContext, driveAuthorizer)
    val syncManager: SyncManager = SyncManager(
        bookRepository = bookRepository,
        drive = googleDriveClient,
    )
    val httpSyncSettingsRepository: HttpSyncSettingsRepository = appContext.httpSyncSettingsRepository()
    val videoProgress = VideoProgressSync(
        VideoRepository(appContext), client = { httpSyncSettingsRepository.currentTransport() },
    )
    val videoSavedStudy by lazy { VideoSavedStudy(appContext.noBackupFilesDir.resolve("saved-subtitles"), appScope) }
    val videoGrammar by lazy {
        VideoGrammarRepository(appContext.noBackupFilesDir.resolve("video-lessons"), httpSyncSettingsRepository::currentTransport)
    }
    val videoUploads by lazy { createVideoUploads(appContext, appScope, videoProgress) }
    val videoDownloads: VideoDownloads by lazy {
        VideoDownloads(
            filesDir = appContext.filesDir,
            file = VideoDownloadHost.list(appContext),
            account = { httpSyncSettingsRepository.currentTransport()?.cacheIdentity },
            transfer = videoTransfer(VideoBookSync(appContext), videoProgress, appScope, videoGrammar),
            start = { VideoDownloadHost.start(appContext) },
        )
    }

    /** First-launch default dictionaries: leaving or recreating setup does not cut the download off. */
    val defaultDictionaryDownload: moe.antimony.hoshi.features.dictionary.DefaultDictionaryDownload =
        moe.antimony.hoshi.features.dictionary.DefaultDictionaryDownload(
            appScope,
            install = { onProgress ->
                dictionaryRepository.importDefaultDictionaries(
                    lowRamImport = dictionarySettingsRepository.settings.first().lowRamDictionaryImport,
                    onProgress = onProgress,
                )
            },
            onInstalled = { httpSyncSettingsRepository.update { it.copy(hasCompletedDictionaryOnboarding = true) } },
            onRunning = { moe.antimony.hoshi.features.dictionary.DefaultDictionaryDownloadService.start(appContext) },
        )
    /** Lazy: only the main shell needs podcasts; the text-lookup entry point must not start its polling. */
    val podcastRepository: moe.antimony.hoshi.features.podcasts.PodcastRepository by lazy {
        moe.antimony.hoshi.features.podcasts.PodcastRepository.getInstance(appContext)
    }
    val aiChatSettingsRepository: AiChatSettingsRepository = appContext.aiChatSettingsRepository()
    /** Translation requests keep running after their popup closes, even outside the reader. */
    val aiChatRequests: moe.antimony.hoshi.features.ai.AiChatRequests =
        moe.antimony.hoshi.features.ai.AiChatRequests(
            appScope,
            onRunning = { moe.antimony.hoshi.features.ai.AiChatRequestService.start(appContext) },
        )
    // Wallclock of the most recent successful manual Sync now. The reader hooks read it
    // to clear their circuit breaker on the next page turn after a successful manual sync.
    val httpSyncManualSyncSuccessAt: kotlinx.coroutines.flow.MutableStateFlow<Long> =
        kotlinx.coroutines.flow.MutableStateFlow(0L)
    val httpSyncPusher: HttpSyncPusher = HttpSyncPusher(
        transportFactory = httpSyncSettingsRepository::transportFor,
        bookRepository = bookRepository,
        bookLocks = httpSyncBookLocks,
    )
    private val mangaNotices = MangaUpdateNotices(appContext.noBackupFilesDir)
    private fun mangaPackInstalled(account: String?, changes: MangaPackChanges) {
        mangaNotices.record(account, changes)
        if (account == null || changes.translations.isEmpty()) return
        // The optional lessons never hold a book lock or delay a sync.
        appScope.launch(Dispatchers.IO) {
            changes.translations.keys.forEach { id -> videoGrammar.manga(account, id).collect {} }
        }
    }
    val httpSyncReconciler: HttpSyncReconciler = HttpSyncReconciler(
        onMangaPack = ::mangaPackInstalled,
        transportFactory = httpSyncSettingsRepository::transportFor,
        bookRepository = bookRepository,
        aiSettingsRepository = aiChatSettingsRepository,
        bookLocks = httpSyncBookLocks,
    )
    /** The streak goal and day reset, which HTTP sync keeps the same on every device. */
    private val statisticsPreferencesStore = object : StatisticsPreferencesStore {
        override val defaults: StatisticsPreferences = ReaderSettings().toStatisticsPreferences()

        override fun normalize(preferences: StatisticsPreferences) = preferences.copy(
            streakMinimumMinutes = preferences.streakMinimumMinutes.coerceIn(STATISTICS_STREAK_MINIMUM_MINUTES_RANGE),
            dayResetHour = preferences.dayResetHour.coerceIn(STATISTICS_DAY_RESET_HOUR_RANGE),
            // Kept even when this device's time zone database lacks it (it then counts the
            // default's days), so it never republishes a different zone.
            timeZone = preferences.timeZone?.takeIf { it.isNotBlank() },
        )

        override suspend fun load(): StatisticsPreferences = readerSettingsRepository.settings.first().toStatisticsPreferences()

        override suspend fun save(preferences: StatisticsPreferences) {
            readerSettingsRepository.update { settings ->
                val current = settings.toStatisticsPreferences()
                val latest = if (current.updatedAt > preferences.updatedAt) current else preferences
                val resolved = latest.mergingGoalHistories(listOf(current.goalHistory, preferences.goalHistory))
                settings.copy(
                    statisticsStreakMinimumMinutes = resolved.streakMinimumMinutes,
                    statisticsDayResetHour = resolved.dayResetHour,
                    statisticsSettingsUpdatedAt = resolved.updatedAt,
                    statisticsTimeZone = resolved.timeZone,
                    statisticsGoalHistory = resolved.goalHistory,
                )
            }
        }

        private fun ReaderSettings.toStatisticsPreferences() = StatisticsPreferences(
            statisticsStreakMinimumMinutes, statisticsDayResetHour, statisticsSettingsUpdatedAt, statisticsTimeZone, statisticsGoalHistory,
        )
    }
    /** Manga on the sync server that are listed on the shelf but downloaded only when tapped. */
    val httpSyncCloudBooks: moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks =
        moe.antimony.hoshi.features.sync.http.HttpSyncCloudBooks(bookRepository.booksDirectory)
    val httpSyncBatchState: HttpSyncBatchState = HttpSyncBatchState(
        bookRepository = bookRepository,
        bookLocks = httpSyncBookLocks,
        installationId = installationId,
        statisticsPreferences = statisticsPreferencesStore,
        usageLog = usageLog,
        cloudBooks = httpSyncCloudBooks,
        cloudCatalogueActive = { httpSyncSettingsRepository.settings.first().useV3Sync },
        readerSettings = moe.antimony.hoshi.features.reader.CompositeReaderSettingsSyncStore(
            readerSettingsRepository, sasayakiSettingsRepository,
        ),
        onLibraryListed = { account, listing, entries, manual ->
            if (entries.isNotEmpty()) appScope.launch(Dispatchers.IO) {
                videoGrammar.backfillManga(account, listing, entries, manual)
            }
        },
        accountIsCurrent = { transport ->
            val current = httpSyncSettingsRepository.settings.first()
            current.isConfigured && transport.cacheIdentity ==
                moe.antimony.hoshi.features.sync.http.httpSyncCacheIdentity(current.baseUrl, current.bearerToken)
        },
    )
    val httpSyncFullCycleRunner: HttpSyncFullCycleRunner = HttpSyncFullCycleRunner(appScope)
    val httpSyncFastSync: HttpSyncFastSync = HttpSyncFastSync(
        transportFactory = httpSyncSettingsRepository::transportFor,
        state = httpSyncBatchState,
        fullCycleRunner = httpSyncFullCycleRunner,
    )
    // v3 engine ships side-by-side with v2 (HttpSyncReconciler). The "Sync now" UI
    // dispatches between them based on the HttpSyncSettings.useV3Sync flag (default v3).
    // Both write the same on-disk + remote state, so flipping mid-life is safe. See
    // HttpSyncEngineDispatcher for the call-site branch.
    val v3SyncEngine: V3SyncEngine = V3SyncEngine(
        onMangaPack = ::mangaPackInstalled,
        transportFactory = httpSyncSettingsRepository::transportFor,
        bookRepository = bookRepository,
        aiSettingsRepository = aiChatSettingsRepository,
        bookLocks = httpSyncBookLocks,
        cloudBooks = httpSyncCloudBooks,
        beforeCloudBooksShown = { roots -> httpSyncBatchState.applyKnownBookmarks(roots) },
    )
    /** Manga listed since then (by the manual or the five-second sync) are announced by the next manual sync. */
    @Volatile private var cloudBooksAnnouncedUntil: java.time.Instant = java.time.Instant.now()
    val httpSyncManualSync = moe.antimony.hoshi.features.sync.http.HttpSyncManualSync(
        appScope,
        schedule = { moe.antimony.hoshi.features.sync.http.HttpSyncBackgroundSync.schedule(appContext) },
        unschedule = { moe.antimony.hoshi.features.sync.http.HttpSyncBackgroundSync.unschedule(appContext) },
        onCancelled = { httpSyncFullCycleRunner.cancelActive() },
        // A stopped download stays stopped: its manga goes back to waiting for a tap.
        onStopped = { appScope.launch { httpSyncCloudBooks.withdrawRequests() } },
    ) { onProgress ->
        val settings = httpSyncSettingsRepository.settings.first()
        require(settings.isConfigured) { appContext.getString(R.string.http_sync_not_configured) }
        // Only the v3 engine keeps the cloud catalogue; a tapped manga needs its full reconcile.
        suspend fun pass() = httpSyncFastSync.syncNow(
            settings,
            onProgress,
            forceFullSync = settings.useV3Sync && httpSyncCloudBooks.hasRequestedDownloads(),
        ) { reconcileSettings, transport, report ->
            HttpSyncEngineDispatcher.syncOnce(
                reconciler = httpSyncReconciler,
                v3Engine = v3SyncEngine,
                settings = reconcileSettings,
                transport = transport,
                onProgress = report,
            )
        }
        var result = pass()
        // A manga tapped after this pass was planned is downloaded by another pass right away.
        var passes = 1
        while (settings.useV3Sync && passes < MAX_CLOUD_DOWNLOAD_PASSES && httpSyncCloudBooks.hasUnplannedRequests()) {
            passes += 1
            try {
                result = result.followedBy(pass())
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // What the earlier pass did still happened; the failed one says why.
                result = result.copy(errors = result.errors + (error.message ?: error.javaClass.simpleName))
                break
            }
        }
        if (BuildConfig.VIDEO_PLAYER) try {
            videoProgress.sync(expectedAccount = httpSyncSettingsRepository.transportFor(settings).cacheIdentity)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result = result.copy(errors = result.errors + appContext.getString(R.string.video_positions_sync_failed))
        }
        val announceFrom = cloudBooksAnnouncedUntil
        cloudBooksAnnouncedUntil = java.time.Instant.now()
        result = result.copy(newCloudBooks = httpSyncCloudBooks.countDiscoveredSince(announceFrom))
        result.newLastSyncedAt?.let { cursor ->
            httpSyncSettingsRepository.recordSyncCursor(settings, cursor)
        }
        if (!result.hasErrors) {
            httpSyncManualSyncSuccessAt.value = System.currentTimeMillis()
        }
        withContext(Dispatchers.IO) {
            mangaNotices.collect(settings, result).copy(
                reportAccount = moe.antimony.hoshi.features.sync.http.httpSyncCacheIdentity(settings.baseUrl, settings.bearerToken),
            )
        }
    }
    val httpSyncBookmarkScheduler: HttpSyncBookmarkScheduler = HttpSyncBookmarkScheduler(
        transportFactory = httpSyncSettingsRepository::transportFor,
        state = httpSyncBatchState,
        currentSettings = { httpSyncSettingsRepository.settings.first() },
        syncBooksNow = { settings, transport, report ->
            HttpSyncEngineDispatcher.syncOnce(
                reconciler = httpSyncReconciler,
                v3Engine = v3SyncEngine,
                settings = settings,
                transport = transport,
                onProgress = report,
            )
        },
        fullCycleRunner = httpSyncFullCycleRunner,
        scope = appScope,
        // HoshiApplication reports when a screen is visible; until then the poll waits.
        initiallyForeground = false,
        scheduleBackgroundFlush = { HttpSyncStatisticsFlushWorker.enqueue(appContext) },
        onListing = { account, listing ->
            if (BuildConfig.VIDEO_PLAYER) appScope.launch { retryVideoSyncLater { videoProgress.poll(account, listing) } }
        },
    )
    // Fire-and-forget metadata writes plus a map refresh for new/replaced/deleted books.
    val httpSyncAutoPush: HttpSyncAutoPush = HttpSyncAutoPush(
        bookRepository = bookRepository,
        pusher = httpSyncPusher,
        reconciler = httpSyncReconciler,
        currentSettings = { httpSyncSettingsRepository.settings.first() },
        scope = appScope,
        onBooksChanged = httpSyncBookmarkScheduler::refreshNow,
        queueBookmark = httpSyncBookmarkScheduler::onBookmarkChanged,
        breakerResetSignal = { httpSyncManualSyncSuccessAt.value },
    )

    init {
        // AI chat settings edits sync immediately (debounced inside the hook; no-op when
        // sync is off). Mirrors iOS AiChatSettingsStore → HttpSyncManager.onAiSettingsChanged.
        aiChatSettingsRepository.onSyncRelevantEdit = { httpSyncAutoPush.onAiSettingsChanged() }
        readerSettingsRepository.onSyncRelevantEdit = httpSyncBookmarkScheduler::onReaderSettingsChanged
        sasayakiSettingsRepository.onSyncRelevantEdit = httpSyncBookmarkScheduler::onReaderSettingsChanged
        // Prime the remote ETag/body cache before reading and retry durable bookmarks
        // left by a process death. With no changes this is one small HTTP request.
        httpSyncBookmarkScheduler.start()
    }
    val ankiRepository: AnkiRepository = AnkiRepository(
        context = appContext,
        backend = AnkiDroidBackendAdapter(AndroidAnkiContentApi(appContext)),
        settingsRepository = ankiSettingsRepository,
        bookSync = httpSyncSettingsRepository,
        onQueuedBatchDelivery = { videoSavedStudy.queuedBatchDelivered() },
        showMessage = { Toast.makeText(appContext, it.resolve(appContext.resources), Toast.LENGTH_LONG).show() },
    )
    init {
        appScope.launch(Dispatchers.IO) {
            try {
                ankiRepository.recoverStudyCards()
            } catch (_: java.io.IOException) {
                // Keep local cards in place for the next launch or a manual retry.
            }
        }
    }

    val updateDownloadManager: AndroidUpdateDownloadManager = AndroidUpdateDownloadManager(
        context = appContext,
        store = updateDownloadStore,
    )
    val updateCheckService: UpdateCheckService = UpdateCheckService(
        currentVersionName = BuildConfig.VERSION_NAME,
        releaseRepository = GitHubReleaseUpdateRepository(),
        downloadController = updateDownloadManager,
        updateStore = updateDownloadStore,
    )

    /** Debounced statistics pushes from both readers; see HttpSyncStatisticsSync for the merge. */
    val httpSyncStatisticsPushScheduler: HttpSyncStatisticsPushScheduler =
        HttpSyncStatisticsPushScheduler(
            scope = appScope,
            currentSettings = { httpSyncSettingsRepository.settings.first() },
            // The statistics lane sends every book's unsent days and takes other devices' too:
            // while reading on its batching cadence, at once when the reader is left.
            push = { _, _, _, _ -> httpSyncBookmarkScheduler.syncStatisticsNow(flush = false) },
            flushPush = { _, _, _, _ -> httpSyncBookmarkScheduler.syncStatisticsNow(flush = true) },
            onFlush = {
                appScope.launch {
                    if (httpSyncSettingsRepository.settings.first().isConfigured) HttpSyncStatisticsFlushWorker.enqueue(appContext)
                }
            },
        )

    val readerSaveRecovery = moe.antimony.hoshi.navigation.ReaderSaveRecovery()

    fun readerRouteStateHolder(): ReaderRouteStateHolder =
        ReaderRouteStateHolder(
            repository = bookRepository,
            saveRecovery = readerSaveRecovery,
            newsFeed = newsFeedStore,
            onBookmarkPersisted = { root, title, syncId ->
                httpSyncBookmarkScheduler.onBookmarkChanged(root, title, syncId)
            },
            onStatisticsPersisted = { root, title, syncId, flush ->
                if (flush) {
                    httpSyncStatisticsPushScheduler.flushNow(root, title.orEmpty(), syncId)
                } else {
                    httpSyncStatisticsPushScheduler.onStatisticsChanged(root, title.orEmpty(), syncId)
                }
            },
        )

    val anonymousStatsSettingsRepository: AnonymousStatsSettingsRepository =
        appContext.anonymousStatsSettingsRepository()
    /** The opt-in usage report: counts and device facts only, to a fixed endpoint (not the sync server). */
    val anonymousStatsReporter: AnonymousStatsReporter by lazy {
        val collector = AnonymousStatsCollector(
            bookRepository = bookRepository,
            cloudBooks = httpSyncCloudBooks,
            dictionaryCount = { DictionaryType.entries.sumOf { dictionaryRepository.loadDictionaries(it).size } },
            httpSyncSettings = httpSyncSettingsRepository.settings,
            driveSyncSettings = syncSettingsRepository.settings,
            readerSettings = readerSettingsRepository.settings,
            device = { readAnonymousStatsDevice(appContext) },
        )
        AnonymousStatsReporter(
            settingsRepository = anonymousStatsSettingsRepository,
            install = AnonymousStatsInstall.inNoBackupDirectory { appContext.noBackupFilesDir },
            collect = collector::collect,
            transport = OkHttpAnonymousStatsTransport(),
            isAutomatedRun = { isTestAutomationRun(appContext) },
            scope = appScope,
        )
    }

    val offlineTranslationSettingsRepository: OfflineTranslationSettingsRepository =
        appContext.offlineTranslationSettingsRepository()
    val newsSettingsRepository: NewsSettingsRepository = appContext.newsSettingsRepository()
    val newsFeedStore: NewsFeedStore = NewsFeedStore(appContext.filesDir)
    val newsRepository: NewsRepository by lazy {
        NewsRepository(
            filesDir = appContext.filesDir,
            store = newsFeedStore,
            settings = newsSettingsRepository,
            extractor = WebViewNewsExtractor(appContext),
            http = NewsHttp(),
            bookshelf = bookshelfRepository(appContext),
        )
    }

    fun bookshelfRepository(context: Context): BookshelfRepository =
        AndroidBookshelfRepository(
            context = context,
            bookRepository = bookRepository,
            dictionaryRepository = dictionaryRepository,
            settingsRepository = bookshelfSettingsRepository,
            syncManager = syncManager,
            mokuroParser = mokuroParser,
            httpSyncAutoPush = httpSyncAutoPush,
        )

    fun dictionaryViewModelRepository(contentResolver: ContentResolver): DictionaryViewModelRepository =
        AndroidDictionaryViewModelRepository(
            contentResolver = contentResolver,
            dictionaryRepository = dictionaryRepository,
            settingsRepository = dictionarySettingsRepository,
            ankiSettingsRepository = ankiSettingsRepository,
        )

    fun dictionarySearchRepository(): DictionarySearchRepository =
        AndroidDictionarySearchRepository(
            dictionaryRepository = dictionaryRepository,
            dictionarySettingsRepository = dictionarySettingsRepository,
            audioSettingsRepository = audioSettingsRepository,
        )
}

internal val LocalHoshiAppContainer = staticCompositionLocalOf<HoshiAppContainer> {
    error("HoshiAppContainer is not provided.")
}

/** The user-visible device name ("Dragos's Pixel"), falling back to the model when none is set. */
private fun deviceDisplayName(context: Context): String =
    runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }
        .getOrNull()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: Build.MODEL.orEmpty().ifBlank { "Android" }

/** Passes one manual sync runs at most, so taps during a download cannot keep it going forever. */
private const val MAX_CLOUD_DOWNLOAD_PASSES = 4

private fun httpSyncInstallationId(context: Context): String {
    val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
    if (!androidId.isNullOrBlank()) {
        return UUID.nameUUIDFromBytes(
            "hoshi:$androidId".toByteArray(StandardCharsets.UTF_8),
        ).toString()
    }
    val file = context.noBackupFilesDir.resolve("http_sync_installation_id")
    val existing = runCatching { UUID.fromString(file.readText().trim()).toString() }.getOrNull()
    if (existing != null) return existing
    return UUID.randomUUID().toString().also { created ->
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(created)
        }
    }
}
