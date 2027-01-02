package moe.antimony.hoshi.features.anki

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.FrameworkMuxer
import androidx.media3.transformer.Transformer
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.features.storage.StorageCleanupWork
import moe.antimony.hoshi.mokuro.MokuroBook
import moe.sui.booksync.STUDY_PICTURE_BYTES
import moe.sui.booksync.STUDY_SOUND_BYTES

/** Content pixels, unaffected by zoom, ruby, icon overlays or spread direction. */
internal data class BubbleCrop(
    val path: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val pageWidth: Int, val pageHeight: Int,
)

private val ocrBlock = Regex("""p(\d+)b(\d+)""")

internal fun bubbleCrop(book: MokuroBook, blockId: String): BubbleCrop? {
    val match = ocrBlock.matchEntire(blockId) ?: return null
    val pageIndex = match.groupValues[1].toIntOrNull() ?: return null
    val index = match.groupValues[2].toIntOrNull() ?: return null
    val page = book.pages.firstOrNull { it.index == pageIndex } ?: return null
    val box = page.textBoxes.singleOrNull { it.blockIndex == index } ?: return null
    if (box.width <= 0 || box.height <= 0 || page.imageWidth <= 0 || page.imageHeight <= 0) return null
    // Include the adjacent balloon outline and ruby without capturing the entire page.
    val margin = box.originalFontSize.coerceIn(12, 90).toLong()
    val left = (box.left - margin).coerceAtLeast(0L)
    val top = (box.top - margin).coerceAtLeast(0L)
    val right = (box.left + margin + box.width).coerceAtMost(page.imageWidth.toLong())
    val bottom = (box.top + margin + box.height).coerceAtMost(page.imageHeight.toLong())
    if (right <= left || bottom <= top) return null
    return BubbleCrop(page.imagePath, left.toInt(), top.toInt(), right.toInt(), bottom.toInt(), page.imageWidth, page.imageHeight)
}

@Suppress("DEPRECATION")
internal fun bubblePicture(file: File, crop: BubbleCrop): ByteArray? {
    val decoder = BitmapRegionDecoder.newInstance(file.path, false) ?: return null
    val pixels = try {
        val x = decoder.width.toDouble() / crop.pageWidth
        val y = decoder.height.toDouble() / crop.pageHeight
        val area = Rect((crop.left * x).toInt(), (crop.top * y).toInt(),
            (crop.right * x).roundToInt(), (crop.bottom * y).roundToInt())
        if (area.isEmpty) return null
        val options = BitmapFactory.Options()
        while (maxOf(area.width(), area.height()) / options.inSampleSize.coerceAtLeast(1) > 2560) {
            options.inSampleSize = 2 * options.inSampleSize.coerceAtLeast(1)
        }
        decoder.decodeRegion(area, options) ?: return null
    } finally {
        decoder.recycle()
    }
    return compressPicture(pixels)
}

internal fun studyFrame(bytes: ByteArray): ByteArray? {
    if (bytes.size !in 1..8_388_608) return null
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
    if (info.outWidth !in 1..8192 || info.outHeight !in 1..8192) return null
    val edge = maxOf(info.outWidth, info.outHeight)
    // VideoMiningSource already produces 1280px JPEGs.
    if (edge <= 1280 && info.outMimeType == "image/jpeg" && bytes.size <= STUDY_PICTURE_BYTES) return bytes
    val options = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((edge / 1280).coerceAtLeast(1)) }
    return compressPicture(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null)
}

private fun compressPicture(source: Bitmap): ByteArray? {
    try {
        for (edge in listOf(1280, 960, 640)) {
            val scale = edge.toDouble() / maxOf(source.width, source.height)
            val image = if (scale >= 1) source else Bitmap.createScaledBitmap(
                source, maxOf(1, (source.width * scale).roundToInt()), maxOf(1, (source.height * scale).roundToInt()), true,
            )
            try {
                val out = ByteArrayOutputStream()
                if (image.compress(Bitmap.CompressFormat.JPEG, 85, out) && out.size() in 1..STUDY_PICTURE_BYTES) {
                    return out.toByteArray()
                }
            } finally {
                if (image !== source) image.recycle()
            }
        }
        return null
    } finally {
        source.recycle()
    }
}

/** Normalize speech, whether it came from a video, a dictionary, an audiobook or local TTS.
 *  The original bytes never enter the wire record. The player remains completely untouched. */
@OptIn(UnstableApi::class)
internal suspend fun compactStudyAudio(context: Context, bytes: ByteArray): ByteArray? {
    if (bytes.size !in 1..8_388_608 || !hasAudioSample(bytes)) return null
    val dir = context.cacheDir.resolve("anki-media").apply { mkdirs() }
    val work = File.createTempFile("study-", ".audio", dir)
    val out = work.resolveSibling(work.name + ".m4a")
    val inputLease = StorageCleanupWork.hold(work)
    val outputLease = StorageCleanupWork.hold(out)
    var transformer: Transformer? = null
    val done = CompletableDeferred<Boolean>()
    return try {
        work.writeBytes(bytes)
        withContext(Dispatchers.Main.immediate) {
            val mix = ChannelMixingAudioProcessor()
            for (n in 1..8) mix.putChannelMixingMatrix(ChannelMixingMatrix(n, 1, FloatArray(n) { 1f / n }))
            val media = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(work))).setRemoveVideo(true)
                .setEffects(Effects(listOf(mix), emptyList())).build()
            val encoder = DefaultEncoderFactory.Builder(context)
                .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(64_000).build())
                .build()
            transformer = Transformer.Builder(context)
                .setEncoderFactory(encoder)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setMuxerFactory(FrameworkMuxer.Factory())
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        done.complete(exportResult.audioMimeType == MimeTypes.AUDIO_AAC &&
                            exportResult.channelCount == 1 && exportResult.videoFrameCount == 0 &&
                            exportResult.durationMs in 1..61_000)
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        done.complete(false)
                    }
                }).build().also { it.start(media, out.absolutePath) }
        }
        if (withTimeoutOrNull(20_000L) { done.await() } == true && out.length() in 1L..STUDY_SOUND_BYTES.toLong()) {
            out.readBytes().takeIf(::hasAudioSample)
        } else null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } finally {
        try {
            withContext(NonCancellable + Dispatchers.Main.immediate) { transformer?.cancel() }
        } finally {
            work.delete()
            out.delete()
            inputLease.close()
            outputLease.close()
        }
    }
}
