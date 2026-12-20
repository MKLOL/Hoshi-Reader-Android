package moe.antimony.hoshi.features.video

import android.media.MediaMetadataRetriever
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// A previous orientation's native frame request may still be finishing. Avoid competing
// with playback for several additional decoders, even during rapid resize or rotation.
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(1)

/** Sample keyframes privately, without moving the playback position or retaining a full-size bitmap. */
internal suspend fun detectVideoZoom(file: File, viewportRatio: Float): Float = withContext(thumbnailDispatcher) {
    if (!viewportRatio.isFinite() || viewportRatio <= 0f) return@withContext 1f
    try {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.absolutePath)
            val durationMs = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it in 1L..(Long.MAX_VALUE / 1000L) } ?: return@withContext 1f
            val bars = VideoBarDetection()
            for (percent in listOf(15, 50, 85, 30, 70, 40)) {
                currentCoroutineContext().ensureActive()
                val bitmap = reader.getScaledFrameAtTime(
                    durationMs * 10L * percent, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480,
                ) ?: continue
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
            bars.zoom(viewportRatio)
        } finally {
            reader.release()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // A file may play in Media3 even when the system thumbnail decoder cannot read it.
        1f
    }
}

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

    /** Largest centered enlargement of an aspect-fit frame that preserves all detected content. */
    fun zoom(viewportRatio: Float): Float {
        if (incompatible || litFrames < 3 || !viewportRatio.isFinite() || viewportRatio <= 0f) return 1f
        if (right - left + 1 < width * 0.4f || bottom - top + 1 < height * 0.4f) return 1f
        // Keep a pixel at each edge for thumbnail rounding. Only trim padding present on both sides.
        fun visible(start: Int, end: Int, size: Int): Float {
            val padding = minOf(start, size - end - 1) - 1
            return if (padding < size * 0.01f) 1f else 1f - 2f * padding / size
        }
        val frameRatio = width.toFloat() / height
        val horizontal = maxOf(1f, viewportRatio / frameRatio) / visible(left, right, width)
        val vertical = maxOf(1f, frameRatio / viewportRatio) / visible(top, bottom, height)
        return minOf(horizontal, vertical, 1.5f)
    }
}
