package moe.antimony.hoshi.features.video

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.MainActivity
import moe.antimony.hoshi.R

/**
 * Has Android run [VideoDownloads]. From Android 14 that is a user-initiated transfer job. The tap
 * grants it, so it may also start in the background once there is a network. It is exempt from job
 * quotas and from the six hours a day a foreground service gets. Earlier versions use a foreground
 * worker.
 */
internal object VideoDownloadHost {
    private const val JOB_ID = 0x5644
    private const val WORK = "video-downloads"
    const val CHANNEL = "video-downloads"
    private const val OLD_VIDEO = "video:"
    private const val OLD_ACCOUNT = "video-account:"
    const val NOTIFICATION_ID = 0x5645
    @Volatile @VisibleForTesting var prepared = false

    fun list(context: Context) = File(context.noBackupFilesDir, "video-downloads.json")

    /**
     * Any network that offers internet access. The ready-made network types also demand that Android
     * has verified it, which never happens on a home network without internet or where the check is
     * blocked. A server on it can still be reached. If not, the download fails and tries again.
     */
    private fun network() = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()

    fun start(context: Context) {
        if (startJob(context)) return
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<VideoDownloadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkRequest(network(), NetworkType.CONNECTED).build())
                .build())
    }

    /** Android refuses this while the app is not visible. */
    fun startJob(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, VideoDownloadJob::class.java))
            .setUserInitiated(true).setRequiredNetwork(network()).setPersisted(true).build()
        return try {
            context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
        } catch (_: RuntimeException) {
            false
        }
    }

    /**
     * Android restores the job after a restart, but not once it has been tried again: the pause is
     * stored with it, and a user-initiated job may not have one. In the background the download then
     * continues as ordinary work, under the same limits Android sets for that, such as Data Saver.
     */
    fun continueAfterRestart(context: Context) {
        // WorkManager restores its own work.
        if (!BuildConfig.VIDEO_PLAYER || Build.VERSION.SDK_INT < 34) return
        if (context.getSystemService(JobScheduler::class.java).getPendingJob(JOB_ID) != null) return
        if (VideoDownloads.isWaiting(list(context))) start(context)
    }

    /** Version 1.2.5 queued one piece of work per episode. A running one adds itself in the worker below. */
    private suspend fun adoptOldWork(old: List<WorkInfo>, downloads: VideoDownloads, cancel: (UUID) -> Unit) {
        for (work in old) {
            if (work.state != WorkInfo.State.ENQUEUED) continue
            fun tag(prefix: String) = work.tags.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
            downloads.add(tag(OLD_ACCOUNT) ?: continue, tag(OLD_VIDEO) ?: continue)
            cancel(work.id)
        }
    }

    suspend fun adoptOldWork(worker: VideoDownloadWorker, downloads: VideoDownloads): Boolean {
        downloads.add(worker.inputData.getString(OLD_ACCOUNT) ?: return false, worker.inputData.getString(OLD_VIDEO) ?: return false)
        return true
    }

    /** Called whenever the app is shown. */
    suspend fun resume(context: Context, downloads: VideoDownloads) = resume(context.cacheDir, downloads,
        old = { WorkManager.getInstance(context).getWorkInfosByTagFlow(VideoDownloadWorker::class.java.name).first() },
        cancel = { WorkManager.getInstance(context).cancelWorkById(it) })

    suspend fun resume(cache: File, downloads: VideoDownloads, old: suspend () -> List<WorkInfo>, cancel: (UUID) -> Unit) {
        if (!prepared) {
            // 1.2.5 kept partial downloads in the cache. The update ended the process that owned them.
            retryVideoSyncLater { withContext(Dispatchers.IO) { VideoTransferCache.sweep(cache) } }
            retryVideoSyncLater {
                adoptOldWork(old(), downloads, cancel)
                prepared = true
            }
        }
        downloads.reconnect()
    }

    fun notification(context: Context): Notification {
        val label = context.getString(R.string.video_downloading)
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(label).setSilent(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
    }
}

/** Android's notification settings would otherwise still list video downloads in the edition without video. */
internal fun Context.removeVideoDownloadChannel() =
    getSystemService(NotificationManager::class.java).deleteNotificationChannel(VideoDownloadHost.CHANNEL)

/** Only the edition with the video player declares it as enabled. */
class VideoDownloadRestart : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) VideoDownloadHost.continueAfterRestart(context)
    }
}

@RequiresApi(34)
class VideoDownloadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var transfer: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        // Started before a switch to the edition without video. Switching back continues the list.
        if (!BuildConfig.VIDEO_PLAYER) return false
        try {
            setNotification(params, VideoDownloadHost.NOTIFICATION_ID, VideoDownloadHost.notification(this),
                JOB_END_NOTIFICATION_POLICY_REMOVE)
        } catch (_: Exception) {
            return false // The list stays on disk. Opening the app starts it again.
        }
        transfer = scope.launch {
            var again = true
            try {
                again = (application as HoshiApplication).appContainer.videoDownloads.run()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // For example an unreadable list. Android's next attempt reads it again.
            } finally {
                if (isActive) jobFinished(params, again)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        transfer?.cancel()
        return params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Hosts the downloads before Android 14, and work that 1.2.5 left behind on any version. */
class VideoDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!BuildConfig.VIDEO_PLAYER) return Result.failure()
        val downloads = (applicationContext as HoshiApplication).appContainer.videoDownloads
        if (VideoDownloadHost.adoptOldWork(this, downloads) || VideoDownloadHost.startJob(applicationContext)) return Result.success()
        return coroutineScope {
            val promotion = launch { promote() }
            try {
                if (downloads.run()) Result.retry() else Result.success()
            } finally {
                promotion.cancel()
            }
        }
    }

    /**
     * Android 12 and later refuse a foreground service while the app is in the background, and
     * WorkManager then stops obeying the job's time limit. Ask only when it will be granted.
     * Until then the work runs in ordinary turns of a few minutes and continues from its parts.
     */
    private suspend fun promote() {
        while (Build.VERSION.SDK_INT >= 31 && !inForeground()) delay(5_000)
        try {
            setForeground(getForegroundInfo())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IllegalStateException) {
            // The app left in the same moment.
        }
    }

    private fun inForeground() = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
        .importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = VideoDownloadHost.notification(applicationContext)
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(VideoDownloadHost.NOTIFICATION_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(VideoDownloadHost.NOTIFICATION_ID, notification)
    }
}
