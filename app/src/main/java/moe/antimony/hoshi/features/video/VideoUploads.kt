package moe.antimony.hoshi.features.video

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.httpSyncCacheIdentity
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository

/** Null progress means queued. Failures stay visible until dismissed or explicitly retried. */
internal data class VideoUpload(val title: String, val progress: Float? = null, val error: Int? = null)
internal data class VideoUploadState(
    val owner: String? = null, val items: Map<String, VideoUpload> = emptyMap(), val completed: Long = 0,
)

internal fun createVideoUploads(context: Context, scope: CoroutineScope, positions: VideoProgressSync): VideoUploads {
    val settings = context.httpSyncSettingsRepository()
    val accounts = settings.settings.map { if (it.isConfigured) httpSyncCacheIdentity(it.baseUrl, it.bearerToken) else null }
    val sync = VideoBookSync(context)
    return VideoUploads(scope, accounts) { owner, movie, decided, report ->
        // Do not publish another file or changed sidecars under a confirmation left in the queue.
        val latest = positions.repository.movie(movie.id, owner)
        if (latest == null || latest.file != movie.file || latest.externalUri != movie.externalUri ||
            latest.source != movie.source || latest.translation != movie.translation)
            throw VideoException(VideoProblem.VIDEO)
        sync.upload(owner, movie, decided, report)
        currentCoroutineContext().ensureActive()
        if (settings.currentTransport()?.cacheIdentity != owner) throw VideoSyncNotConfigured()
        // Organize reads the latest index under the repository lock. Playback may have moved during upload.
        if (decided) positions.repository.organize(movie.id, movie.series)
        scope.launch { retryVideoSyncLater { positions.sync(movie.id, expectedAccount = owner) } }
    }
}

/**
 * Upload permission lasts for this explicit request, in this process and account only.
 * The application owns the jobs, so leaving Book Sync or opening a player cannot interrupt them.
 */
internal class VideoUploads(
    private val scope: CoroutineScope,
    accounts: Flow<String?>,
    private val send: suspend (String, VideoMovie, Boolean, (Float) -> Unit) -> Unit,
) {
    private val mutable = MutableStateFlow(VideoUploadState())
    val state = mutable.asStateFlow()
    private val serial = Mutex()
    private val jobs = mutableMapOf<String, Job>()

    init {
        scope.launch {
            accounts.catch { emit(null) }.distinctUntilChanged().collect { owner ->
                synchronized(this@VideoUploads) {
                    if (owner != mutable.value.owner) {
                        val obsolete = jobs.values.toList()
                        jobs.clear()
                        mutable.value = VideoUploadState(owner)
                        obsolete.forEach { it.cancel() }
                    }
                }
            }
        }
    }

    @Synchronized
    fun add(owner: String, movie: VideoMovie, decided: Boolean): Boolean {
        if (state.value.owner != owner) return false
        val id = movie.id
        if (id in jobs) return false
        val queued = VideoUpload(movie.title)
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            var error: Int? = null
            var completed = false
            try {
                serial.withLock {
                    currentCoroutineContext().ensureActive()
                    // Cancelling the active transfer releases the mutex immediately. An obsolete
                    // waiter can wake before its own cancellation reaches it on the main thread.
                    if (synchronized(this@VideoUploads) { jobs[id] !== job || state.value.owner != owner })
                        return@withLock
                    fun progress(value: Float): Unit = synchronized(this@VideoUploads) {
                        if (jobs[id] === job) {
                            val prior = state.value.items[id]?.progress ?: -1f
                            if (value > prior) publish(id, queued.copy(progress = value.coerceIn(0f, 1f)))
                        }
                    }
                    progress(0f)
                    send(owner, movie, decided, ::progress)
                    currentCoroutineContext().ensureActive()
                    completed = true
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (problem: Exception) {
                error = when {
                    problem is VideoUploadQuotaExceeded -> R.string.video_upload_quota
                    problem is HttpSyncException && problem.httpCode == 507 -> R.string.video_upload_storage_full
                    problem is VideoException || problem is VideoSyncNotConfigured -> videoProblemText(problem)
                    else -> R.string.video_sync_failed
                }
            } finally {
                synchronized(this@VideoUploads) {
                    if (jobs[id] === job) {
                        jobs.remove(id)
                        publish(id, error?.let { queued.copy(error = it) }, completed)
                    }
                }
            }
        }
        jobs[id] = job
        publish(id, queued)
        job.start()
        return true
    }

    @Synchronized
    fun cancel(owner: String, id: String) {
        if (owner != state.value.owner) return
        val active = jobs.remove(id)
        publish(id, null)
        active?.cancel()
    }

    private fun publish(id: String, item: VideoUpload?, completed: Boolean = false) {
        val old = mutable.value
        val items = if (item == null) old.items - id else old.items + (id to item)
        mutable.value = old.copy(items = items, completed = old.completed + if (completed) 1 else 0)
    }
}
