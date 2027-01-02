package moe.antimony.hoshi.features.video

import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.core.graphics.createBitmap
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// A previous orientation's native frame request may still be finishing. Avoid competing
// with playback for several additional decoders, even during rapid resize or rotation.
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(1)

private suspend fun <T> readPicture(file: File, block: suspend (MediaMetadataRetriever) -> T?): T? =
    withContext(thumbnailDispatcher) {
        try {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(file.absolutePath)
                block(reader)
            } finally {
                reader.release()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The playback engine can support files the system thumbnail decoder cannot read.
            null
        }
    }

internal suspend fun videoPictureAspect(file: File): Float? = readPicture(file) { reader ->
    fun number(key: Int) = reader.extractMetadata(key)?.toIntOrNull() ?: 0
    val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
    val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
    if (width <= 0 || height <= 0) return@readPicture null
    if (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0) height.toFloat() / width
    else width.toFloat() / height
}

/** The shape on screen from libVLC's track. Its orientations from 4 on are turned by 90 degrees. */
internal fun shownAspect(width: Int, height: Int, pixelWidth: Int, pixelHeight: Int, orientation: Int): Float? {
    if (width <= 0 || height <= 0) return null
    val pixel = if (pixelWidth > 0 && pixelHeight > 0) pixelWidth.toFloat() / pixelHeight else 1f
    val aspect = width * pixel / height
    return if (orientation >= 4) 1f / aspect else aspect
}

/** A manual scan requests the nearest decoded frame. An automatic scan uses scattered keyframes. */
internal suspend fun scanVideoPicture(file: File, positionMs: Long?): VideoCrop? = readPicture(file) { reader ->
    val manual = positionMs != null
    val times = if (positionMs != null) {
        listOf(positionMs.coerceIn(0, Long.MAX_VALUE / 1000) * 1000)
    } else {
        val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.takeIf { it in 1L..(Long.MAX_VALUE / 1000L) } ?: return@readPicture null
        listOf(15, 50, 85, 30, 70, 40).map { duration * 10L * it }
    }
    val mode = if (manual) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
    val bars = VideoBarDetection()
    for (time in times) {
        currentCoroutineContext().ensureActive()
        val bitmap = reader.getScaledFrameAtTime(time, mode, 480, 480) ?: continue
        try {
            currentCoroutineContext().ensureActive()
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            bars.add(w, h, pixels)
            if (bars.complete) break
        } finally {
            bitmap.recycle()
        }
    }
    bars.crop(manual)
}

// Read only the decoder output, never the window, its letterboxing, or the study overlay.
// A fixed sampling grid keeps normalized bounds comparable across display resizes.
private const val SAMPLE_WIDTH = 480
private const val SAMPLE_HEIGHT = 270

internal suspend fun VideoBarDetection.sample(view: SurfaceView): Boolean {
    if (!view.isAttachedToWindow || !view.holder.surface.isValid) return false
    val pixels = suspendCancellableCoroutine<IntArray?> { continuation ->
        val bitmap = createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT)
        try {
            PixelCopy.request(view, bitmap, { result ->
                // PixelCopy owns the bitmap until this callback, even after a route change.
                try {
                    if (continuation.isActive) {
                        val data = if (result == PixelCopy.SUCCESS) {
                            IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT).also {
                                bitmap.getPixels(it, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT)
                            }
                        } else null
                        continuation.resume(data)
                    }
                } finally {
                    bitmap.recycle()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            // The surface can be detached between the validity check and the request.
            bitmap.recycle()
            continuation.resume(null)
        }
    } ?: return false
    withContext(Dispatchers.Default) { add(SAMPLE_WIDTH, SAMPLE_HEIGHT, pixels) }
    return true
}

/** Fractions of the original frame retained around the center. Independent of screen rotation. */
@kotlinx.serialization.Serializable
internal data class VideoCrop(val width: Float = 1f, val height: Float = 1f) {
    companion object {
        fun aspect(frame: Float, target: Float): VideoCrop = when {
            !frame.isFinite() || frame <= 0f || !target.isFinite() || target <= 0f -> VideoCrop()
            frame > target -> VideoCrop(width = target / frame)
            else -> VideoCrop(height = frame / target)
        }
    }

    /** Center the clipped picture in the viewport. Enlarge the underlying canvas without stretching it. */
    fun layout(frame: Float, viewWidth: Float, viewHeight: Float, zoom: Float): VideoPictureSize {
        val ratio = frame * width / height
        val w = minOf(viewWidth, viewHeight * ratio)
        val h = minOf(viewHeight, viewWidth / ratio)
        return VideoPictureSize(w, h, w * zoom / width, h * zoom / height)
    }
}

internal data class VideoPictureSize(val width: Float, val height: Float, val canvasWidth: Float, val canvasHeight: Float)

/** Union of lit pixels across scenes. One brighter scene can veto a crop suggested by darker ones. */
internal class VideoBarDetection {
    private var width = 0
    private var height = 0
    private var left = Int.MAX_VALUE
    private var right = -1
    private var top = Int.MAX_VALUE
    private var bottom = -1
    private var litFrames = 0
    private var incompatible = false

    val complete: Boolean get() = incompatible || litFrames >= 4 ||
        (left == 0 && right == width - 1 && top == 0 && bottom == height - 1)

    fun add(w: Int, h: Int, pixels: IntArray) {
        if (w <= 0 || h <= 0 || w.toLong() * h != pixels.size.toLong() ||
            (litFrames > 0 && (w != width || h != height))
        ) {
            incompatible = true
            return
        }
        var lit = false
        for (y in 0 until h) {
            for (x in 0 until w) {
                val color = pixels[y * w + x]
                val r = color ushr 16 and 255
                val g = color ushr 8 and 255
                val b = color and 255
                if ((77 * r + 150 * g + 29 * b) ushr 8 <= 24) continue
                lit = true
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
            }
        }
        if (lit) {
            width = w
            height = h
            litFrames++
        }
    }

    fun crop(manual: Boolean): VideoCrop? {
        if (incompatible || litFrames < 1) return null
        if (left == 0 && right == width - 1 && top == 0 && bottom == height - 1) return VideoCrop()
        if (!manual && litFrames < 3) return null
        if (right - left + 1 < width * 0.4f || bottom - top + 1 < height * 0.4f) return null
        // Matched edges give exact borders. Allow a pixel of rounding for asymmetric samples.
        fun visible(start: Int, end: Int, size: Int): Float {
            val trailing = size - end - 1
            val padding = if (start == trailing) start else minOf(start, trailing) - 1
            return if (padding < size * 0.01f) 1f else 1f - 2f * padding / size
        }
        return VideoCrop(visible(left, right, width), visible(top, bottom, height))
    }
}
