package moe.antimony.hoshi.features.report

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.FrameworkMuxer
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Remove abandoned drafts and old email copies, preserving recent FileProvider grants. */
internal fun cleanupReportFiles(cache: File, now: Long = System.currentTimeMillis()) {
    fun expire(directory: String, prefix: String, extensions: Set<String>) {
        File(cache, directory).listFiles()?.forEach {
            if (it.name.startsWith(prefix) && it.extension in extensions && it.isFile &&
                it.lastModified() < now - 86_400_000L) it.delete()
        }
    }
    expire("report-videos", "clip-", setOf("mp4"))
    expire("diagnostics-exports", "video-report-", setOf("mp4", "jpg"))
}

internal class ReportVideoTooLarge : IOException()

/** Reserve room for AAC, the MP4 container and variable-bitrate encoders. Verify actual bytes too. */
internal fun reportVideoBitrate(durationMs: Long, audio: Boolean, limit: Long): Int {
    require(durationMs > 0 && limit in 1..ADMIN_VIDEO_LIMIT)
    val available = limit * 7200L / durationMs - if (audio) 128_000 else 0
    if (available < 200_000) throw ReportVideoTooLarge()
    return minOf(available, 3_000_000L).toInt()
}

private data class ClipInfo(val width: Int, val height: Int, val durationMs: Long, val audio: Boolean)

private fun readClip(resolver: ContentResolver, uri: Uri): ClipInfo {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val metadata = MediaMetadataRetriever()
    try {
        checkNotNull(resolver.openAssetFileDescriptor(uri, "r")).use {
            if (it.declaredLength < 0) metadata.setDataSource(it.fileDescriptor)
            else metadata.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
        }
        fun number(key: Int) = checkNotNull(metadata.extractMetadata(key)).toInt()
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        require(width in 1..16384 && height in 1..16384)
        val rotate = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        val duration = checkNotNull(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
        val audio = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        return if (rotate == 90 || rotate == 270) ClipInfo(height, width, duration, audio)
        else ClipInfo(width, height, duration, audio)
    } finally {
        metadata.release()
    }
}

/** Keep track orientation, but never copy location or other source metadata into the MP4. */
@OptIn(UnstableApi::class)
private class ReportMuxerFactory(
    private val delegate: Muxer.Factory = FrameworkMuxer.Factory(),
) : Muxer.Factory by delegate {
    override fun create(path: String): Muxer = object : Muxer by delegate.create(path) {
        override fun addMetadataEntry(metadataEntry: Metadata.Entry) = Unit
    }
}

/** The caller owns the returned file. Cancellation, including on return to the UI, leaves no partial clip. */
internal suspend fun prepareReportVideo(context: Context, uri: Uri, limit: Long): ReportVideo {
    val app = context.applicationContext
    var partial: File? = null
    try {
        val video = withContext(Dispatchers.IO) {
            val clip = readClip(app.contentResolver, uri)
            val bitrate = reportVideoBitrate(clip.durationMs, clip.audio, limit)
            ensureActive()
            val directory = File(app.cacheDir, "report-videos").apply { mkdirs() }
            cleanupReportFiles(app.cacheDir)
            val output = File.createTempFile("clip-", ".mp4", directory)
            partial = output
            exportClip(app, uri, clip, bitrate, output, limit)
            val bytes = output.length()
            if (bytes > limit) throw ReportVideoTooLarge()
            check(bytes > 0)
            ReportVideo(output, bytes, clip.durationMs)
        }
        partial = null
        return video
    } finally {
        partial?.delete()
    }
}

@OptIn(UnstableApi::class)
private suspend fun exportClip(app: Context, uri: Uri, clip: ClipInfo, bitrate: Int, output: File, limit: Long) {
    val scale = minOf(1.0, 1280.0 / maxOf(clip.width, clip.height), 720.0 / minOf(clip.width, clip.height))
    fun resize(side: Int) = (side * scale / 2).toInt().coerceAtLeast(1) * 2
    val presentation = Presentation.createForWidthAndHeight(
        resize(clip.width), resize(clip.height), Presentation.LAYOUT_SCALE_TO_FIT,
    )
    val input = MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.VIDEO_MP4).build()
    val item = EditedMediaItem.Builder(input).setEffects(Effects(emptyList(), listOf(presentation))).build()
    val sequence = if (clip.audio) EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item))
        else EditedMediaItemSequence.withVideoFrom(listOf(item))
    val composition = Composition.Builder(sequence)
        .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
    val encoders = DefaultEncoderFactory.Builder(app)
        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
        .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(128_000).build()).build()
    val finished = CompletableDeferred<ExportResult>()
    var exporter: Transformer? = null
    try {
        withContext(Dispatchers.Main.immediate) {
            val transformer = Transformer.Builder(app)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoders)
                .setMuxerFactory(ReportMuxerFactory())
                .setUsePlatformDiagnostics(false)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        finished.complete(exportResult)
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        finished.completeExceptionally(exportException)
                    }
                }).build()
            exporter = transformer
            transformer.start(composition, output.absolutePath)
        }
        val result = withTimeoutOrNull(300_000L) {
            while (!finished.isCompleted) {
                if (output.length() > limit) throw ReportVideoTooLarge()
                withTimeoutOrNull(500L) { finished.await() }
            }
            finished.await()
        } ?: throw IOException("Video export timed out")
        check(result.videoFrameCount > 0 && result.videoMimeType == MimeTypes.VIDEO_H264)
        check(!clip.audio || result.audioMimeType == MimeTypes.AUDIO_AAC)
    } finally {
        withContext(NonCancellable + Dispatchers.Main.immediate) { exporter?.cancel() }
    }
}
