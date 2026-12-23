package moe.antimony.hoshi.features.video

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import moe.antimony.hoshi.features.sync.http.httpSyncCacheIdentity
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.R

internal data class VideoSelection<T>(val movie: T, val source: T?, val translation: T?, val ambiguous: Boolean)

// Keep the URI paired with its display name, even when both providers use the same basename.
internal fun <T> videoSelection(items: List<T>, name: (T) -> String): VideoSelection<T> {
    val movie = items.singleOrNull { VideoFormats.isVideo(name(it)) } ?: throw VideoException(VideoProblem.VIDEO)
    val subtitles = items.filter { VideoFormats.isSubtitle(name(it)) }
    if (subtitles.size > 2 || subtitles.size + 1 != items.size) throw VideoException(VideoProblem.SOURCE)
    val tagged = subtitles.filter { VideoFormats.isTranslation(name(it)) }
    if (tagged.size > 1 || tagged.isNotEmpty() && subtitles.size == 1) throw VideoException(VideoProblem.TRANSLATION)
    val srts = subtitles.filter { name(it).endsWith(".srt", true) }
    if (subtitles.size == 2 && srts.isEmpty()) throw VideoException(VideoProblem.TRANSLATION)
    val translated = tagged.firstOrNull() ?: if (subtitles.size == 2) srts.last() else null
    return VideoSelection(movie, subtitles.firstOrNull { it != translated }, translated, tagged.isEmpty() && srts.size == 2)
}

internal data class VideoDocument(val uri: Uri, val name: String)

internal class ContentPick(private val resolver: ContentResolver, private val uri: Uri) : VideoPick {
    override fun describe(signal: CancellationSignal): Pair<String, Long?>? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        var expected: Long? = null
        val name = resolver.query(uri, projection, null, null, null, signal)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val size = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (size >= 0 && !cursor.isNull(size)) expected = cursor.getLong(size).takeIf { it > 0 }
            val label = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (label >= 0) cursor.getString(label) else null
        } ?: uri.lastPathSegment.orEmpty()
        return name to expected
    }

    override fun open(signal: CancellationSignal) =
        resolver.openAssetFileDescriptor(uri, "r", signal)?.createInputStream()

    override fun movieId(signal: CancellationSignal): String? =
        resolver.openFileDescriptor(uri, "r", signal)?.use { file ->
            // A provider that streams the file hands out a pipe, whose size is not known.
            if (file.statSize <= 0L) return null
            FileInputStream(file.fileDescriptor).use { VideoFormats.movieId(it.channel) }
        }
}

internal data class VideoLibraryState(
    val movies: List<VideoMovie> = emptyList(),
    val ready: Boolean = false,
    val cloud: List<CloudVideo>? = null,
    val listing: Boolean = false,
    val historyFailed: Boolean = false,
    @param:StringRes val listError: Int? = null,
    val downloads: Map<String, VideoDownload> = emptyMap(),
    val prompt: VideoSelection<VideoDocument>? = null,
    val openId: String? = null,
    @param:StringRes val operation: Int? = null,
    val progress: Float? = null,
    @param:StringRes val message: Int? = null,
    /** Titles the message is about. */
    val messageAbout: String? = null,
)

/**
 * Publishes the rows first. Watch history takes a request for each started episode, and can fail
 * on its own. Until an episode's history is read again its show has no suggestion, but the last
 * position seen stays on its row.
 */
internal suspend fun loadVideoCatalogue(
    entries: List<CloudVideo>, shown: List<CloudVideo>?,
    history: suspend (List<CloudVideo>) -> List<CloudVideo>, publish: (List<CloudVideo>, failed: Boolean) -> Unit,
) {
    val previous = shown.orEmpty().associateBy { it.id }
    fun CloudVideo.withShownPosition() = previous[id].let { old ->
        copy(positionMs = old?.positionMs ?: 0L, durationMs = old?.durationMs ?: 0L,
            updatedAtMs = old?.updatedAtMs ?: 0L, historyKnown = false)
    }
    publish(entries.map { it.withShownPosition() }, false)
    var latest = entries.map { it.copy(historyKnown = false) }
    retryVideoSyncLater { latest = history(entries) }
    publish(latest.map { if (!it.historyKnown && it.updatedAtMs == 0L) it.withShownPosition() else it },
        latest.any { !it.historyKnown })
}

/** Full storage fails every checkpoint. Say so once each time the player starts, not every five seconds. */
internal class VideoSaveReporter(
    private val write: suspend (String, VideoCheckpoint) -> Unit, private val report: (Exception) -> Unit,
) {
    private val reported = AtomicBoolean()
    fun begin() = reported.set(false)
    suspend fun save(id: String, checkpoint: VideoCheckpoint) {
        try {
            write(id, checkpoint)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!reported.getAndSet(true)) report(error)
        }
    }
}

@StringRes
internal fun videoProblemText(error: Exception): Int = when (error) {
    is VideoException -> when (error.problem) {
        VideoProblem.VIDEO -> R.string.video_bad_movie
        VideoProblem.SOURCE -> R.string.video_bad_source
        VideoProblem.TRANSLATION -> R.string.video_bad_translation
        VideoProblem.STORAGE -> R.string.video_bad_storage
        VideoProblem.DUPLICATE -> R.string.video_duplicate
        VideoProblem.UNMATCHED -> R.string.video_bad_name
        VideoProblem.LANGUAGE -> R.string.video_bad_language
        VideoProblem.KEPT -> R.string.video_subtitles_kept
    }
    is VideoSyncNotConfigured -> R.string.video_no_account
    else -> R.string.video_bad_storage
}

internal class VideoLibraryModel(application: Application) : AndroidViewModel(application) {
    private val container = (application as HoshiApplication).appContainer
    private val positions = container.videoProgress
    val repository = positions.repository
    private val sync by lazy { VideoBookSync(application) }
    private val mutable = MutableStateFlow(VideoLibraryState())
    val state = mutable.asStateFlow()
    val continuation = VideoContinuation()
    private var job: Job? = null
    private var listing: Job? = null
    private val queue = container.videoDownloads
    private val accounts = application.httpSyncSettingsRepository().settings.map {
        if (it.isConfigured) httpSyncCacheIdentity(it.baseUrl, it.bearerToken) else null
    }.distinctUntilChanged()
    private var account: String? = null
    private val saver = VideoSaveReporter(positions::save) { error ->
        mutable.update { it.copy(message = videoProblemText(error)) }
    }
    private val progress: (Float) -> Unit = { n -> mutable.update { it.copy(progress = n) } }

    init {
        viewModelScope.launch { positions.revision.collect { refresh() } }
        viewModelScope.launch {
            accounts.catch {
                mutable.update { it.copy(cloud = null, downloads = emptyMap(), listError = R.string.video_sync_failed) }
                emit(null)
            }.collectLatest { owner ->
                if (account != null && account != owner) {
                    listing?.cancel()
                    listing = null
                    mutable.update { it.copy(cloud = null, listing = false,
                        listError = if (owner == null) R.string.video_no_account else null, downloads = emptyMap()) }
                    refresh()
                }
                account = owner
                // Ends another library's downloads and shows the ones still waiting.
                retryVideoSyncLater { queue.reconnect() }
                if (owner == null) return@collectLatest
                var completed = 0
                queue.state.collect { (downloads, installed) ->
                    if (installed != completed) {
                        // Publish Play and the installed copy together. Never route into playback here.
                        try {
                            val movies = positions.movies()
                            mutable.update { it.copy(movies = movies, downloads = downloads, ready = true) }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            mutable.update { it.copy(downloads = downloads, listError = videoProblemText(error)) }
                        }
                    } else mutable.update { it.copy(downloads = downloads) }
                    completed = installed
                }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            try {
                val movies = positions.movies()
                mutable.update { it.copy(movies = movies, ready = true) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                mutable.update { it.copy(ready = true, message = videoProblemText(error)) }
            }
        }
    }

    private fun run(@StringRes operation: Int, cloud: Boolean = false, action: suspend () -> Unit) {
        if (job?.isCompleted == false) return
        mutable.update { it.copy(operation = operation, progress = null, message = null, messageAbout = null, prompt = null, openId = null) }
        job = viewModelScope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val message = if (cloud && error !is VideoException && error !is VideoSyncNotConfigured)
                    R.string.video_sync_failed else videoProblemText(error)
                mutable.update { it.copy(message = message) }
            } finally {
                mutable.update { it.copy(operation = null, progress = null) }
                refresh()
            }
        }
    }

    fun select(uris: List<Uri>) = run(R.string.video_importing) {
        val docs = withContext(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            uris.distinct().map { uri ->
                if (uri.scheme != "content") throw VideoException(VideoProblem.VIDEO)
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: uri.lastPathSegment.orEmpty()
                VideoDocument(uri, name)
            }
        }
        if (docs.isNotEmpty() && docs.all { VideoFormats.isSubtitle(it.name) }) {
            val result = repository.attachByName(docs.map { it.name to pick(it.uri) })
            val movies = positions.movies()
            val problem = result.failed.firstOrNull()?.second
            mutable.update { state ->
                if (problem == null) state.copy(movies = movies, openId = result.attached.singleOrNull()?.id)
                else state.copy(movies = movies, message = videoProblemText(problem),
                    messageAbout = result.failed.filter { it.second.problem == problem.problem }.joinToString("\n") { it.first.title })
            }
            return@run
        }
        val selection = withContext(Dispatchers.IO) { videoSelection(docs, VideoDocument::name) }
        if (selection.ambiguous) mutable.update { it.copy(prompt = selection) }
        else add(selection)
    }

    private fun pick(uri: Uri) = ContentPick(getApplication<Application>().contentResolver, uri)

    fun separate(movie: Uri, source: Uri?, translation: Uri?) = run(R.string.video_importing) {
        if (translation != null && source == null) throw VideoException(VideoProblem.SOURCE)
        val video = repository.add(pick(movie), source?.let(::pick), translation?.let(::pick))
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies, openId = video.id) }
    }

    fun choose(selection: VideoSelection<VideoDocument>, translated: VideoDocument) = run(R.string.video_importing) {
        add(if (selection.translation == translated) selection
            else selection.copy(source = selection.translation, translation = selection.source))
    }

    private suspend fun add(selection: VideoSelection<VideoDocument>) {
        val movie = repository.add(pick(selection.movie.uri), selection.source?.let { pick(it.uri) },
            selection.translation?.let { pick(it.uri) })
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies, openId = movie.id) }
    }

    fun attach(id: String, uri: Uri, translated: Boolean) = run(R.string.video_importing) {
        repository.attach(id, if (translated) null else pick(uri), if (translated) pick(uri) else null)
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies) }
    }

    fun remove(id: String) = run(R.string.video_removing) { repository.remove(id) }
    fun browse() {
        if (listing?.isActive == true) return
        mutable.update { it.copy(listing = true, listError = null, historyFailed = false) }
        listing = viewModelScope.launch {
            try {
                val owner = accounts.first() ?: throw VideoSyncNotConfigured()
                val entries = sync.list()
                if (owner != accounts.first() || entries.any { it.account != owner }) throw VideoSyncNotConfigured()
                val local = state.value.movies.associateBy { it.id }
                for (item in entries) {
                    val movie = local[item.id] ?: continue
                    // An old entry has only its title, which says less on this device than beside its neighbours.
                    val named = item.show != null || item.series != null
                    if (named && item.series != movie.series && account == owner) {
                        repository.organize(item.id, item.series)
                    }
                }
                val movies = positions.movies()
                if (owner != accounts.first()) throw VideoSyncNotConfigured()
                mutable.update { it.copy(movies = movies, ready = true) }
                loadVideoCatalogue(entries, state.value.cloud, { positions.catalogue(it) }) { rows, failed ->
                    mutable.update { it.copy(cloud = rows, historyFailed = failed) }
                }
                if (owner != accounts.first()) throw VideoSyncNotConfigured()
                mutable.update { it.copy(listing = false) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val message = if (error is VideoSyncNotConfigured) R.string.video_no_account else R.string.video_sync_failed
                mutable.update { it.copy(listError = message, listing = false) }
            }
        }
    }

    fun download(item: CloudVideo) {
        val owner = item.account ?: return
        if (owner != account) return
        change { queue.add(owner, item.id) }
    }

    fun cancelDownload(id: String) = change { queue.cancel(id) }

    /** Leaving the screen must not lose the request. */
    private fun change(request: suspend () -> Unit) {
        container.appScope.launch {
            try {
                request()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                mutable.update { it.copy(message = R.string.video_bad_storage) }
            }
        }
    }

    fun upload(movie: VideoMovie, series: VideoSeries?, decided: Boolean) = run(R.string.video_uploading, cloud = true) {
        require(series == null || series.isValid())
        sync.upload(movie.copy(series = series), decided, progress)
        if (decided) repository.organize(movie.id, series)
        retryVideoSyncLater { positions.sync(movie.id) }
        mutable.update { it.copy(message = R.string.video_uploaded) }
        browse()
    }

    fun cancel() { job?.cancel() }
    fun dismiss() { mutable.update { it.copy(prompt = null, message = null, messageAbout = null) } }
    fun consumed() { mutable.update { it.copy(openId = null) } }

    suspend fun resume(movie: VideoMovie): VideoResume {
        saver.begin()
        return positions.resume(movie, container.appScope)
    }

    fun save(id: String, checkpoint: VideoCheckpoint) {
        // A route's ViewModel is cleared on back. The application owns the last local
        // save and subsequent upload, including when the UI is no longer collecting.
        container.appScope.launch { saver.save(id, checkpoint) }
    }
}
