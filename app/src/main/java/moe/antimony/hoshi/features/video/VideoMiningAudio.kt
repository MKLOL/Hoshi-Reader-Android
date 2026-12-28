package moe.antimony.hoshi.features.video

import android.content.Context
import android.net.Uri
import android.util.Pair
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.trackselection.MappingTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.FrameworkMuxer
import androidx.media3.transformer.Transformer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.features.storage.StorageCleanupWork

internal data class VideoMiningRange(val startMs: Long, val endMs: Long)

/** Convert subtitle time to source time, adding half a second at each edge for consonants. */
internal fun videoMiningRange(cue: VideoCue, delayMs: Long, durationMs: Long): VideoMiningRange? {
    if (cue.startMs < 0L || cue.endMs <= cue.startMs || cue.endMs - cue.startMs > 60_000L) return null
    val start = runCatching { Math.addExact(cue.startMs, delayMs) }.getOrNull() ?: return null
    val end = runCatching { Math.addExact(cue.endMs, delayMs) }.getOrNull() ?: return null
    val limit = durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
    if (end <= 0 || start >= limit || end > Long.MAX_VALUE / 1000L) return null
    return VideoMiningRange((start - 500L).coerceAtLeast(0L), (end + 500L).coerceAtMost(limit))
        .takeIf { it.endMs - it.startMs <= 60_000L && it.startMs < 36_000_000_000L }
}

/** ExoPlayer and the software player both expose file order. Never let an exporter silently
 * select its own preferred language or bitrate. If the source changed, decline the clip. */
@OptIn(UnstableApi::class)
private class MiningAudioSelector(
    private val selected: Int,
    private val expectedCount: Int,
    private val language: String?,
) : MappingTrackSelector() {
    override fun selectTracks(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray,
        mediaPeriodId: MediaSource.MediaPeriodId,
        timeline: Timeline,
    ): Pair<Array<RendererConfiguration?>, Array<ExoTrackSelection?>> {
        val configs = arrayOfNulls<RendererConfiguration>(mappedTrackInfo.rendererCount)
        val tracks = arrayOfNulls<ExoTrackSelection>(mappedTrackInfo.rendererCount)
        for (renderer in tracks.indices) {
            if (mappedTrackInfo.getRendererType(renderer) != C.TRACK_TYPE_AUDIO) continue
            val groups = mappedTrackInfo.getTrackGroups(renderer)
            if ((0 until groups.length).sumOf { groups[it].length } != expectedCount) continue
            var index = selected
            for (i in 0 until groups.length) {
                val group = groups[i]
                if (index in 0 until group.length) {
                    if (language != null && group.getFormat(index).language != language) break
                    configs[renderer] = RendererConfiguration.DEFAULT
                    tracks[renderer] = FixedTrackSelection(group, index)
                    break
                }
                index -= group.length
            }
        }
        return Pair(configs, tracks)
    }
}

/** Independent local audio-only export. Does not seek, replace or restart the playing item. */
@OptIn(UnstableApi::class)
internal suspend fun exportVideoAudio(
    context: Context, uri: Uri, range: VideoMiningRange, selected: Int, count: Int, language: String?,
    driveId: String? = null, requiredMs: Long = (range.endMs - range.startMs - 500).coerceAtLeast(1L),
): ByteArray? = runCatching {
    if (selected !in 0 until count || uri.scheme !in setOf("content", "file")) return null
    val app = context.applicationContext
    val output = File.createTempFile("sentence-", ".m4a", File(app.cacheDir, "anki-media").apply { mkdirs() })
    val lease = StorageCleanupWork.hold(output)
    val finished = CompletableDeferred<Boolean>()
    var exporter: Transformer? = null
    try {
        val input = MediaItem.Builder().setUri(uri).setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(range.startMs)
                .setEndPositionMs(range.endMs).build(),
        ).build()
        val item = EditedMediaItem.Builder(input).setRemoveVideo(true).build()
        withContext(Dispatchers.Main.immediate) {
            val loader = DefaultAssetLoaderFactory(
                app, DefaultDecoderFactory.Builder(app).build(), Clock.DEFAULT,
                driveId?.let { videoDriveSource(app, it) } ?: DefaultMediaSourceFactory(app),
                DataSourceBitmapLoader.Builder(app).build(),
                TrackSelector.Factory { MiningAudioSelector(selected, count, language) },
            )
            val transformer = Transformer.Builder(app)
                .setAssetLoaderFactory(loader)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setMuxerFactory(FrameworkMuxer.Factory())
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        finished.complete(
                            exportResult.audioMimeType == MimeTypes.AUDIO_AAC && exportResult.videoFrameCount == 0 &&
                                coversVideoSentence(exportResult.durationMs, range, requiredMs),
                        )
                    }

                    override fun onError(
                        composition: Composition, exportResult: ExportResult, exportException: ExportException,
                    ) {
                        finished.complete(false)
                    }
                }).build()
            exporter = transformer
            transformer.start(item, output.absolutePath)
        }
        if (withTimeoutOrNull(20_000L) { finished.await() } == true && output.length() in 1L..8_388_608L) {
            output.readBytes()
        } else null
    } finally {
        try {
            withContext(NonCancellable + Dispatchers.Main.immediate) { exporter?.cancel() }
        } finally {
            output.delete()
            lease.close()
        }
    }
}.getOrElse { if (it is CancellationException) throw it else null }

/** Missing the optional tail is fine. Allow only codec rounding at the end of the actual line. */
internal fun coversVideoSentence(durationMs: Long, range: VideoMiningRange, requiredMs: Long): Boolean =
    durationMs in maxOf(1L, requiredMs - minOf(90L, requiredMs / 10))..(range.endMs - range.startMs + 500L)
