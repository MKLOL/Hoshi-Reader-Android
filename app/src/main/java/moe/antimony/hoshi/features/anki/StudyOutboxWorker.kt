package moe.antimony.hoshi.features.anki

import android.content.Context
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.HoshiApplication

/** Only wake on connectivity. The work request never contains a credential or any card data. */
class StudyOutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        scheduled.set(false)
        val repository = (applicationContext as? HoshiApplication)?.appContainer?.ankiRepository ?: return Result.retry()
        return try {
            if (repository.flushStudyCards()) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        // Coalesce offline batches. A save during an active drain leaves one
        // successor, without cancelling a PUT that may already be committed.
        private val scheduled = AtomicBoolean()

        fun schedule(context: Context) {
            if (!scheduled.compareAndSet(false, true)) return
            try {
                val request = OneTimeWorkRequestBuilder<StudyOutboxWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                    .build()
                val enqueued = WorkManager.getInstance(context)
                    .enqueueUniqueWork("seiun-study-outbox", ExistingWorkPolicy.APPEND_OR_REPLACE, request).result
                enqueued.addListener({
                    if (runCatching { enqueued.get() }.isFailure) scheduled.set(false)
                }, { it.run() })
            } catch (error: Exception) {
                scheduled.set(false)
                throw error
            }
        }
    }
}
