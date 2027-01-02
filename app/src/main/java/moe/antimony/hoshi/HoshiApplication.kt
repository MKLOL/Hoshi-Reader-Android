package moe.antimony.hoshi

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.http.bookSyncConnectivity
import moe.antimony.hoshi.features.sync.http.recoverIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.ai.offline.OfflineLlmManager
import moe.antimony.hoshi.features.diagnostics.installCrashDiagnostics
import moe.antimony.hoshi.features.report.SupportEvent
import moe.antimony.hoshi.features.report.supportLog
import moe.antimony.hoshi.features.report.cleanupReportFiles
import moe.antimony.hoshi.features.update.AndroidUpdateDownloadManager
import moe.antimony.hoshi.features.update.UpdateApkCleanup
import moe.antimony.hoshi.features.update.UpdateConfig
import moe.antimony.hoshi.features.update.UpdateScheduler
import moe.antimony.hoshi.features.update.UpdateStartup
import moe.antimony.hoshi.features.update.UpdateStartupSnapshot
import moe.antimony.hoshi.features.video.VideoDownloadHost
import moe.antimony.hoshi.features.video.removeVideoDownloadChannel
import moe.antimony.hoshi.features.video.retryVideoSyncLater
import moe.antimony.hoshi.features.update.updateDownloadStore

class HoshiApplication : Application() {
    internal val hadPreviousAppUse by lazy { hasPriorAppUse(filesDir) }
    internal val appContainer by lazy { HoshiAppContainer(this) }
    private val appForeground = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val restoreIdentity by lazy {
        appContainer.appScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            appContainer.httpSyncSettingsRepository.recoverIdentity(appForeground, bookSyncConnectivity())
        }
    }
    internal val podcastRepository by lazy {
        moe.antimony.hoshi.features.podcasts.PodcastRepository(
            this, httpSyncSettingsRepository(), appForeground,
        )
    }
    override fun onCreate() {
        super.onCreate()
        supportLog.start(android.os.SystemClock::elapsedRealtimeNanos)
        // Persist both first-launch choices before any startup component creates app data.
        // A process killed at the first prompt must stay pending even after an update, and a
        // restored or transferred install re-offers what its backup could not carry.
        // Only this small preferences initialization gates startup; transfers stay async.
        runBlocking(Dispatchers.IO) { httpSyncSettingsRepository().initializeOnboarding(verifyBookmarkRecovery = true) }
        installCrashDiagnostics(this)
        // HTTP sync polls only while a screen is visible, and pulls at once when one appears.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            private var inForeground = false
            private val handler = Handler(Looper.getMainLooper())
            private val leave = Runnable {
                if (started == 0) {
                    supportLog.record(SupportEvent.BACKGROUND)
                    inForeground = false
                    appContainer.httpSyncBookmarkScheduler.setForeground(false)
                    appForeground.value = false
                }
            }

            override fun onActivityStarted(activity: Activity) {
                if (activity !is MainActivity) return
                started += 1
                handler.removeCallbacks(leave)
                appContainer.httpSyncBookmarkScheduler.setForeground(true)
                appForeground.value = true
                // Each return from the background (not a rotation or a quick lookup round trip).
                // Background-only starts (sync jobs, podcast playback) are not app use. The
                // reporter waits and works on IO, gates itself and never throws.
                if (!inForeground) {
                    supportLog.record(SupportEvent.FOREGROUND)
                    inForeground = true
                    appContainer.anonymousStatsReporter.onForeground()
                    restoreIdentity.start()
                    if (BuildConfig.VIDEO_PLAYER) {
                        appContainer.appScope.launch { retryVideoSyncLater { appContainer.videoProgress.sync() } }
                        appContainer.appScope.launch {
                            retryVideoSyncLater { VideoDownloadHost.resume(this@HoshiApplication, appContainer.videoDownloads) }
                        }
                    }
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (activity !is MainActivity) return
                started = (started - 1).coerceAtLeast(0)
                // A rotation stops and restarts the activity, and a quick switch (a lookup
                // from another app) comes straight back: neither is leaving the app.
                if (started == 0 && !activity.isChangingConfigurations) {
                    handler.removeCallbacks(leave)
                    handler.postDelayed(leave, BACKGROUND_SETTLE_MS)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // Reclaim disk from models an older build downloaded into internal storage before the
        // model dir moved to external app-specific storage (one-time, in the background).
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { cleanupReportFiles(cacheDir) }
            runCatching { OfflineLlmManager.cleanupLegacyInternalModels(this@HoshiApplication) }
            if (!BuildConfig.VIDEO_PLAYER) runCatching { removeVideoDownloadChannel() }
        }
        // The GitHub-release auto-updater is gated by UpdateConfig.AUTO_UPDATE_ENABLED.
        // When it is on, run upstream's startup snapshot + scheduler-sync. When it is off,
        // cancel() clears any periodic job a previous (enabled) build may have already
        // persisted, and the snapshot/cleanup are skipped (no APKs to clean if checks
        // never ran).
        if (UpdateConfig.AUTO_UPDATE_ENABLED) {
            prepareUpdateStartupState()
        } else {
            UpdateScheduler.cancel(this)
        }
    }

    private companion object {
        /** How long the app must stay out of sight before HTTP sync treats it as backgrounded. */
        const val BACKGROUND_SETTLE_MS = 1_500L
    }

    private fun prepareUpdateStartupState() {
        val store = updateDownloadStore()
        val downloadManager = AndroidUpdateDownloadManager(this, store)
        val cleanup = UpdateApkCleanup(context = this, downloadManager = downloadManager, store = store)
        val startup = UpdateStartup(
            store = store,
            currentVersionName = BuildConfig.VERSION_NAME,
            discardInstalledUpdate = downloadManager::discardInstalledUpdate,
            deleteCurrentVersionApks = cleanup::deleteCurrentVersionApks,
            refresh = { downloadManager.refresh() },
        )
        CoroutineScope(Dispatchers.IO).launch {
            try {
                UpdateStartupSnapshot.initialRecord.value = startup.snapshot()
                startup.reconcile()
                UpdateScheduler.syncNow(this@HoshiApplication)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("HoshiUpdate", "Startup update check failed", failure)
            }
        }
    }
}
