package moe.antimony.hoshi.features.podcasts

import java.io.File
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository

class PodcastDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val account = inputData.getString(PodcastKeys.INPUT_ACCOUNT) ?: return@withContext Result.failure()
        val id = inputData.getString(PodcastKeys.INPUT_EPISODE) ?: return@withContext Result.failure()
        if (!validPodcastId(account) || !validPodcastId(id)) return@withContext Result.failure()
        val settingsRepo = applicationContext.httpSyncSettingsRepository()
        val settings = settingsRepo.settings.first()
        if (account != podcastAccount(settings)) return@withContext failed("account_changed")
        // A transcript download fetches the original recording and its timed transcript instead of the lesson.
        val transcript = inputData.getString(PodcastKeys.INPUT_KIND) == PodcastKeys.KIND_TRANSCRIPT
        val files = PodcastFiles(applicationContext)
        val destination = if (transcript) files.original(account, id) else files.audio(account, id)
        val temporary = File(destination.path + ".part")
        val transcriptTarget = files.transcript(account, id)
        val transcriptPart = File(transcriptTarget.path + ".part")
        try {
            // Android 12+ refuses a foreground promotion from the background (a deferred or retried
            // start). The transfer is bounded and constrained, so it proceeds as ordinary work.
            try { setForeground(getForegroundInfo()) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            val api = PodcastApi.shared
            // Fetched first: it is small, and an unusable transcript should not cost the recording's download.
            val transcriptText = if (!transcript) null else api.transcript(settings, id).also {
                if (parsePodcastTranscript(it, id) == null) throw DownloadProblem("transcript_invalid")
            }
            api.download(settings, id, transcript, temporary) { percent ->
                setProgress(workDataOf(PodcastKeys.PROGRESS_PERCENT to percent))
            }
            if (account != podcastAccount(settingsRepo.settings.first())) return@withContext failed("account_changed")
            currentCoroutineContext().ensureActive()
            val hadTranscript = transcriptTarget.exists()
            if (transcriptText != null) {
                transcriptPart.writeText(transcriptText)
                if (!transcriptPart.renameTo(transcriptTarget)) throw DownloadProblem("save_failed")
            }
            if (!temporary.renameTo(destination)) {
                if (transcript && !hadTranscript) transcriptTarget.delete()
                throw DownloadProblem("save_failed")
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: PodcastHttpException) {
            if (error.status in listOf(401, 403) && account == podcastAccount(settingsRepo.settings.first())) {
                PodcastRepository.getInstance(applicationContext).invalidate()
            }
            if (error.status in listOf(429, 503) && runAttemptCount < 2) Result.retry() else failed("http:${error.status}")
        } catch (error: DownloadProblem) {
            if (error.code == "incomplete" && runAttemptCount < 2) Result.retry() else failed(error.code)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w("PodcastDownloadWorker", "Download attempt ${runAttemptCount + 1} failed (${error.javaClass.simpleName})")
            if (runAttemptCount < 2) Result.retry() else failed("exception:" + error.javaClass.simpleName)
        } finally {
            if (transcript) transcriptPart.delete()
            temporary.delete()
        }
    }

    /** The final outcome carries a code the episode row can name; never a path, URL or token. */
    private fun failed(code: String): Result = Result.failure(workDataOf(PodcastKeys.OUTPUT_REASON to code.take(80)))

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("podcast-downloads", applicationContext.getString(R.string.podcasts_downloads), NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, "podcast-downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(applicationContext.getString(R.string.podcasts_downloading))
            .setOngoing(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(id.hashCode(), notification)
    }
}
