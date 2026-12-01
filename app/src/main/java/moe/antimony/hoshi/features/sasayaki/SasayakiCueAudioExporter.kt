package moe.antimony.hoshi.features.sasayaki

import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import moe.antimony.hoshi.epub.SasayakiMatch

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.FrameworkMuxer
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.UUID

@OptIn(UnstableApi::class)
internal class SasayakiCueAudioExporter(
    context: Context,
    private val outputRoot: File = File(context.applicationContext.cacheDir, "anki-media/sasayaki"),
    private val timeoutMs: Long = ExportTimeoutMs,
) {
    private val appContext = context.applicationContext

    suspend fun export(
        source: SasayakiPlaybackSource,
        cue: SasayakiMatch,
        range: SasayakiCueAudioRange,
    ): File? = runCatching {
        outputRoot.mkdirs()
        pruneConsumedOutputs()
        val output = outputRoot.resolve(outputFileName(cue))
        val transformerOutput = outputRoot.resolve("${output.name}.tmp.m4a")
        if (output.exists()) output.delete()
        if (transformerOutput.exists()) transformerOutput.delete()
        val done = CompletableDeferred<Boolean>()
        var transformer: Transformer? = null // accessed only on exportThread
        val exportThread = HandlerThread("HoshiSasayakiCueExport").also { it.start() }
        val handler = Handler(exportThread.looper)

        try {
            handler.post {
                runCatching {
                    val next = Transformer.Builder(appContext)
                        .setLooper(exportThread.looper)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setMuxerFactory(FrameworkMuxer.Factory())
                        .addListener(
                            object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    done.complete(true)
                                }

                                override fun onError(
                                    composition: Composition,
                                    exportResult: ExportResult,
                                    exportException: ExportException,
                                ) {
                                    done.complete(false)
                                }
                            },
                        )
                        .build()
                    transformer = next
                    next.start(editedMediaItem(source = source, range = range), transformerOutput.absolutePath)
                }.onFailure {
                    done.complete(false)
                }
            }

            if (withTimeoutOrNull(timeoutMs) { done.await() } != true) return@runCatching null
            if (!AacAdtsCueAudioRewriter.rewrite(input = transformerOutput, output = output)) {
                output.delete()
                transformerOutput.delete()
                return@runCatching null
            }
            output.takeIf { it.isFile && it.length() > 0L }
        } finally {
            withContext(NonCancellable) {
                val stopped = CompletableDeferred<Unit>()
                handler.post {
                    try { transformer?.cancel() } finally { stopped.complete(Unit) }
                }
                stopped.await()
                exportThread.quitSafely()
                transformerOutput.delete()
            }
        }
    }.getOrElse { if (it is CancellationException) throw it else null }

    private fun editedMediaItem(
        source: SasayakiPlaybackSource,
        range: SasayakiCueAudioRange,
    ): EditedMediaItem {
        val mediaItem = MediaItem.Builder()
            .setUri(source.uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(range.startPositionMs)
                    .setEndPositionMs(range.endPositionMs)
                    .build(),
            )
            .build()
        return EditedMediaItem.Builder(mediaItem)
            .setRemoveVideo(true)
            .build()
    }

    private val SasayakiPlaybackSource.uri: Uri
        get() = when (this) {
            is SasayakiPlaybackSource.ExternalUri -> uri
            is SasayakiPlaybackSource.PrivateFile -> Uri.fromFile(file)
        }

    private val SasayakiCueAudioRange.startPositionMs: Long
        get() = (startTime * 1000.0).toLong().coerceAtLeast(0L)

    private val SasayakiCueAudioRange.endPositionMs: Long
        get() = (endTime * 1000.0).toLong().coerceAtLeast(startPositionMs + 1L)

    /** Unique names no longer overwrite earlier clips; Anki copies each within seconds. */
    private fun pruneConsumedOutputs() {
        val cutoff = System.currentTimeMillis() - ConsumedOutputAgeMs
        outputRoot.listFiles { file -> file.name.startsWith("hoshi_sasayaki_") && file.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    private fun outputFileName(cue: SasayakiMatch): String =
        // Independent popup mining requests may encode the same cue concurrently. Keep
        // their files distinct until Anki has consumed and named them by content hash.
        "hoshi_sasayaki_${cue.id.hashCode().toLong().and(0xffffffffL)}_${UUID.randomUUID()}.aac"

    private companion object {
        const val ConsumedOutputAgeMs = 60L * 60L * 1_000L
        const val ExportTimeoutMs = 30_000L
    }
}
