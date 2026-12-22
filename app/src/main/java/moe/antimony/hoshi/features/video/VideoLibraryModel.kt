package moe.antimony.hoshi.features.video

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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

internal data class VideoLibraryState(
    val movies: List<VideoMovie> = emptyList(),
    val ready: Boolean = false,
    val cloud: List<CloudVideo>? = null,
    val prompt: VideoSelection<VideoDocument>? = null,
    val openId: String? = null,
    @param:StringRes val operation: Int? = null,
    val progress: Float? = null,
    @param:StringRes val message: Int? = null,
)

@StringRes
internal fun videoProblemText(error: Exception): Int = when (error) {
    is VideoException -> when (error.problem) {
        VideoProblem.VIDEO -> R.string.video_bad_movie
        VideoProblem.SOURCE -> R.string.video_bad_source
        VideoProblem.TRANSLATION -> R.string.video_bad_translation
        VideoProblem.STORAGE -> R.string.video_bad_storage
        VideoProblem.DUPLICATE -> R.string.video_duplicate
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
    private var job: Job? = null
    private val progress: (Float) -> Unit = { n -> mutable.update { it.copy(progress = n) } }

    init {
        viewModelScope.launch { positions.revision.collect { refresh() } }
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
        mutable.update { it.copy(operation = operation, progress = null, message = null, prompt = null, openId = null) }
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
        val selection = withContext(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            val docs = uris.distinct().map { uri ->
                if (uri.scheme != "content") throw VideoException(VideoProblem.VIDEO)
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: uri.lastPathSegment.orEmpty()
                VideoDocument(uri, name)
            }
            videoSelection(docs, VideoDocument::name)
        }
        if (selection.ambiguous) mutable.update { it.copy(prompt = selection) }
        else add(selection)
    }

    fun separate(movie: Uri, source: Uri?, translation: Uri?) = run(R.string.video_importing) {
        if (translation != null && source == null) throw VideoException(VideoProblem.SOURCE)
        val video = repository.add(movie, source, translation)
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies, openId = video.id) }
    }

    fun choose(selection: VideoSelection<VideoDocument>, translated: VideoDocument) = run(R.string.video_importing) {
        add(if (selection.translation == translated) selection
            else selection.copy(source = selection.translation, translation = selection.source))
    }

    private suspend fun add(selection: VideoSelection<VideoDocument>) {
        val movie = repository.add(selection.movie.uri, selection.source?.uri, selection.translation?.uri)
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies, openId = movie.id) }
    }

    fun attach(id: String, uri: Uri, translated: Boolean) = run(R.string.video_importing) {
        repository.attach(id, if (translated) null else uri, if (translated) uri else null)
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies) }
    }

    fun remove(id: String) = run(R.string.video_removing) { repository.remove(id) }
    fun browse() = run(R.string.video_listing, cloud = true) {
        val entries = repository.availableDownloads(sync.list())
        mutable.update { it.copy(cloud = entries) }
    }

    fun download(item: CloudVideo) = run(R.string.video_downloading, cloud = true) {
        mutable.update { it.copy(cloud = null) }
        repository.checkDownload(item.id)
        val movie = sync.download(item, repository, progress)
        val movies = positions.movies()
        mutable.update { it.copy(movies = movies, openId = movie.id) }
    }

    fun upload(movie: VideoMovie) = run(R.string.video_uploading, cloud = true) {
        sync.upload(movie, progress)
        retryVideoSyncLater { positions.sync(movie.id) }
        mutable.update { it.copy(message = R.string.video_uploaded) }
    }

    fun cancel() { job?.cancel() }
    fun dismiss() { mutable.update { it.copy(prompt = null, cloud = null, message = null) } }
    fun consumed() { mutable.update { it.copy(openId = null) } }

    suspend fun resume(movie: VideoMovie) = positions.resume(movie, container.appScope)

    fun save(id: String, checkpoint: VideoCheckpoint) {
        // A route's ViewModel is cleared on back. The application owns the last local
        // save and subsequent upload, including when the UI is no longer collecting.
        container.appScope.launch {
            try {
                positions.save(id, checkpoint)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                mutable.update { it.copy(message = videoProblemText(error)) }
            }
        }
    }
}
