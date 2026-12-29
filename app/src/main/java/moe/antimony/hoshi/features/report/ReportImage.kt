package moe.antimony.hoshi.features.report

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val MAX_SIDE = 2560

private fun reportSize(width: Int, height: Int): Pair<Int, Int> {
    require(width in 1..16_384 && height in 1..16_384 && width.toLong() * height <= 64_000_000)
    val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(width, height))
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

/** Copy only the activity surface. The capture button lives in a separate popup window. */
internal suspend fun captureAppWindow(window: Window): Bitmap? {
    val view = window.decorView
    if (!view.isAttachedToWindow || !view.hasWindowFocus() ||
        window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) return null
    val (width, height) = reportSize(view.width, view.height)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return suspendCancellableCoroutine { continuation ->
        PixelCopy.request(window, bitmap, { result ->
            if (result == PixelCopy.SUCCESS && continuation.isActive) {
                continuation.resume(bitmap)
            } else {
                bitmap.recycle()
                continuation.resume(null)
            }
        }, Handler(Looper.getMainLooper()))
    }
}

internal suspend fun selectedScreenshot(resolver: ContentResolver, uri: Uri): ByteArray = withContext(Dispatchers.IO) {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    prepareScreenshot(ImageDecoder.createSource(resolver, uri))
}

internal suspend fun prepareScreenshot(source: ImageDecoder.Source): ByteArray = withContext(Dispatchers.IO) {
    // ImageDecoder applies the source orientation. Downsample before allocating the bitmap.
    val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = reportSize(info.size.width, info.size.height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        decoder.setTargetSize(width, height)
    }
    encodeScreenshot(decoded)
}

/** Takes ownership. The preview, support request and email all use these exact JPEG bytes. */
internal suspend fun encodeScreenshot(source: Bitmap): ByteArray = withContext(Dispatchers.Default) {
    val flattened = try {
        require(source.width in 1..MAX_SIDE && source.height in 1..MAX_SIDE)
        Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888).also {
            val canvas = Canvas(it)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(source, 0f, 0f, null)
        }
    } finally {
        source.recycle()
    }
    try {
        val bytes = ByteArrayOutputStream()
        for (quality in listOf(88, 72, 55)) {
            ensureActive()
            bytes.reset()
            check(flattened.compress(Bitmap.CompressFormat.JPEG, quality, bytes))
            if (bytes.size() in 1..MAX_SCREENSHOT_BYTES) return@withContext bytes.toByteArray()
        }
        throw IllegalArgumentException()
    } finally {
        flattened.recycle()
    }
}
