package moe.antimony.hoshi.features.video

import android.net.Uri
import android.os.CancellationSignal
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlinx.serialization.Serializable

/** A verified Book Sync download whose decoded cues matched a retained local file exactly. */
@Serializable
internal data class VideoSubtitlePin(
    val account: String, val local: String, val japanese: String, val translated: String,
)

internal data class VideoMovie(
    val id: String,
    val title: String,
    val file: File,
    val source: File? = null,
    val translation: File? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val delayMs: Long = 0,
    val series: VideoSeries? = videoSeries(title),
    val playable: Boolean = true,
    /** Someone said that it belongs to no show. Without that, a missing [series] only means that nothing is known. */
    val standalone: Boolean = false,
    /** An external movie stores only a bookmark and its subtitle sidecars locally. */
    val externalUri: String? = null,
    val watchedAtMs: Long = 0,
    val subtitlePin: VideoSubtitlePin? = null,
    val installedAtMs: Long = 0,
) {
    val isWatched get() = positionMs > 0 && videoResumePosition(positionMs, durationMs) == 0L
}

internal fun VideoMovie.playbackUri(): Uri = externalUri?.let(Uri::parse) ?: Uri.fromFile(file)

/** Imports a video opened from another app once, even if the request is still shown afterwards. */
internal class IncomingVideo<T : Any> {
    private var taken: T? = null

    fun isWaiting(request: T?) = request != null && request != taken

    fun take(request: T?, busy: Boolean): T? {
        if (request == null) taken = null // The same file may be opened again later.
        if (busy || !isWaiting(request)) return null
        taken = request
        return request
    }
}

/** A picked file. Either call can block while a cloud provider fetches it. */
internal interface VideoPick {
    /** Display name and, when the provider knows it, the size in bytes. */
    fun describe(signal: CancellationSignal): Pair<String, Long?>?
    fun open(signal: CancellationSignal): InputStream?

    /** [VideoFormats.movieId] read in place, or null when the provider cannot jump inside the file. */
    fun movieId(signal: CancellationSignal): String? = null
}

@Serializable
internal data class VideoReading(val offset: Int, val surface: String, val reading: String)

@Serializable
internal data class VideoCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translation: String? = null,
    val readings: List<VideoReading> = emptyList(),
)

internal enum class VideoProblem { VIDEO, SOURCE, TRANSLATION, STORAGE, DUPLICATE, UNMATCHED, AMBIGUOUS, LANGUAGE, KEPT }

internal class VideoException(val problem: VideoProblem, cause: Throwable? = null) : Exception(cause)

internal object VideoFormats {
    // The last two rows are the other types iOS accepts as a movie. A copy uploaded there must show up here.
    private val containers = setOf(
        "mkv", "webm", "flv", "wmv", "ogv", "avi", "ts", "m2ts", "mp4", "mov", "m4v", "3gp", "3g2", "mpg", "mpeg",
        "mts", "vob", "mpe", "m15", "m75", "m2v", "mpg4", "qt", "dv", "dif", "3gpp", "3gp2", "sdv",
        "divx", "f4v", "mxf", "ogm", "rm", "rmvb", "vfw", "wm",
    )
    private val subtitles = setOf("srt", "ass", "ssa", "vtt")

    fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase() in containers
    fun isSubtitle(name: String) = name.substringAfterLast('.', "").lowercase() in subtitles
    fun isTranslation(name: String) = VideoNames.isTranslation(name)

    // iOS ContentHash.movie v1 samples up to three distinct 1 MiB ranges. This is a
    // library identifier only. Transfers additionally verify a complete file digest.
    fun movieId(file: File): String = FileInputStream(file).use { movieId(it.channel) }

    fun movieId(channel: FileChannel): String {
        val size = channel.size()
        if (size <= 0L) throw VideoException(VideoProblem.VIDEO)
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("hoshi-video-v1:$size:".toByteArray())
        val buffer = ByteBuffer.allocate(minOf(size, 1_048_576L).toInt())
        val last = size - buffer.capacity()
        for (offset in listOf(0L, last / 2, last).distinct()) {
            hash.update("$offset:".toByteArray())
            buffer.clear()
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, offset + buffer.position()) < 0) throw EOFException()
            }
            hash.update(buffer.array())
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
}
