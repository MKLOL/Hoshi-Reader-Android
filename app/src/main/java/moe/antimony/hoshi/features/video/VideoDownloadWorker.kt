package moe.antimony.hoshi.features.video

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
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
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.R

internal data class VideoDownload(val progress: Float? = null, val error: Int? = null)

private const val VIDEO = "video:"
private const val ACCOUNT = "video-account:"
private const val PROGRESS = "fraction"
private const val CHANNEL = "video-downloads"
private val slots = Semaphore(2)

internal fun WorkManager.enqueueVideo(owner: String, id: String) {
    val request = OneTimeWorkRequestBuilder<VideoDownloadWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setInputData(workDataOf(ACCOUNT to owner, VIDEO to id))
        .addTag(ACCOUNT + owner).addTag(VIDEO + id).build()
    enqueueUniqueWork(videoDownloadKey(owner, id), ExistingWorkPolicy.KEEP, request)
}

/** Android's notification settings would otherwise still list video downloads in the edition without video. */
internal fun Context.removeVideoDownloadChannel() =
    getSystemService(NotificationManager::class.java).deleteNotificationChannel(CHANNEL)

internal fun videoDownloadKey(owner: String, id: String) = "$ACCOUNT$owner/$id"
internal fun WorkManager.videoTransfers(owner: String) = getWorkInfosByTagFlow(ACCOUNT + owner)

internal fun WorkInfo.videoTransfer(): Pair<String, VideoDownload>? {
    val video = tags.firstOrNull { it.startsWith(VIDEO) }?.removePrefix(VIDEO) ?: return null
    val transfer = when (state) {
        WorkInfo.State.RUNNING -> VideoDownload(progress.getFloat(PROGRESS, -1f).takeIf { it >= 0f })
        WorkInfo.State.BLOCKED, WorkInfo.State.ENQUEUED -> VideoDownload()
        WorkInfo.State.FAILED -> VideoDownload(error = if (outputData.getBoolean("storage", false))
            R.string.video_bad_storage else R.string.video_sync_failed)
        else -> return null
    }
    return video to transfer
}

/** Only two hashes survive process death in WorkManager. Revalidate the account and
 * read just this episode's index before requesting either subtitles or video parts. */
class VideoDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = slots.withPermit {
        // Queued before a switch to the edition without video. Switching back offers Retry.
        if (!BuildConfig.VIDEO_PLAYER) return@withPermit Result.failure()
        val owner = inputData.getString(ACCOUNT) ?: return@withPermit Result.failure()
        val video = inputData.getString(VIDEO) ?: return@withPermit Result.failure()
        val app = applicationContext as HoshiApplication
        val repository = app.appContainer.videoProgress.repository
        try {
            try {
                setForeground(getForegroundInfo())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IllegalStateException) {
                // Android may defer promotion when an offline request restarts in background.
            }
            setProgress(workDataOf(PROGRESS to 0f))
            val sync = VideoBookSync(app)
            val item = sync.fetch(video, owner)
            repository.checkDownload(video)
            var last = 0f
            sync.download(item, repository) { fraction ->
                if (fraction - last >= 0.005f && fraction < 1f) {
                    last = fraction
                    setProgressAsync(workDataOf(PROGRESS to fraction))
                }
            }
            Result.success()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (problem: VideoException) {
            // A previous attempt may have installed the verified copy just before process death.
            if (problem.problem == VideoProblem.DUPLICATE) Result.success()
            else Result.failure(workDataOf("storage" to (problem.problem == VideoProblem.STORAGE)))
        } catch (_: Exception) {
            Result.failure()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val label = applicationContext.getString(R.string.video_downloading)
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(label).setSilent(true).setOngoing(true).build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(id.hashCode(), notification)
    }
}
