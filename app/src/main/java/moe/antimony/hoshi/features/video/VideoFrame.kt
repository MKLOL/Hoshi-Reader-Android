package moe.antimony.hoshi.features.video

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.*
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.R
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Copy only the decoder surface. Never capture the rest of the window or a different seek. */
internal suspend fun VideoPlayback.captureFrame(): Bitmap? = withContext(Dispatchers.Main.immediate) {
    val revision = miningRevision
    val view = surface ?: return@withContext null
    repeat(17) {
        if (view !== surface || miningRevision != revision || failed) return@withContext null
        val rect = view.holder.surfaceFrame
        if (!playing && !waiting && software?.settling != true && view.holder.surface.isValid && rect.width() > 0 && rect.height() > 0) {
            val aspect = options.picture.frameAspect.takeIf { it in .1f..10f } ?: (rect.width().toFloat() / rect.height())
            val w = minOf(1920f, rect.width().toFloat(), 1920f * aspect).roundToInt().coerceAtLeast(1)
            val target = Bitmap.createBitmap(w, (w / aspect).roundToInt().coerceIn(1, 1920), Bitmap.Config.ARGB_8888)
            val result = suspendCancellableCoroutine { continuation ->
                try {
                    PixelCopy.request(view, target, { code -> continuation.resume(code) }, Handler(Looper.getMainLooper()))
                } catch (_: IllegalArgumentException) {
                    continuation.resume(PixelCopy.ERROR_SOURCE_INVALID)
                }
            }
            if (result == PixelCopy.SUCCESS && !playing && !waiting && software?.settling != true &&
                view === surface && miningRevision == revision) {
                val crop = options.picture.crop(aspect)
                val width = (target.width * crop.width).roundToInt().coerceIn(1, target.width)
                val height = (target.height * crop.height).roundToInt().coerceIn(1, target.height)
                val image = Bitmap.createBitmap(target, (target.width - width) / 2, (target.height - height) / 2, width, height)
                if (image !== target) target.recycle()
                return@withContext image
            }
            target.recycle()
        }
        delay(70)
    }
    null
}

internal fun frameSelection(a: Offset, b: Offset, width: Int, height: Int): Rect? {
    if (width <= 0 || height <= 0) return null
    val left = minOf(a.x, b.x).coerceIn(0f, width.toFloat())
    val top = minOf(a.y, b.y).coerceIn(0f, height.toFloat())
    val right = maxOf(a.x, b.x).coerceIn(0f, width.toFloat())
    val bottom = maxOf(a.y, b.y).coerceIn(0f, height.toFloat())
    if (right - left < 4 || bottom - top < 4) return null
    return Rect(left / width, top / height, right / width, bottom / height)
}

/** ML Kit rejects a picture under 32 pixels on a side, which one short line easily is. */
private const val MIN_RECOGNIZED_SIDE = 32

/** The pixels of [region], grown around its middle to what ML Kit accepts, within the picture. */
internal fun recognizedPixels(region: Rect, width: Int, height: Int): IntRect {
    fun side(start: Float, end: Float, size: Int): Pair<Int, Int> {
        val first = (start * size).toInt().coerceIn(0, size - 1)
        val length = ((end - start) * size).roundToInt().coerceIn(1, size - first)
        val wanted = maxOf(length, minOf(MIN_RECOGNIZED_SIDE, size))
        val from = (first - (wanted - length) / 2).coerceIn(0, size - wanted)
        return from to from + wanted
    }
    val (left, right) = side(region.left, region.right, width)
    val (top, bottom) = side(region.top, region.bottom, height)
    return IntRect(left, top, right, bottom)
}

internal suspend fun recognizeFrame(bitmap: Bitmap, region: Rect?): String? = withContext(Dispatchers.Default) {
    try {
        val crop = if (region == null) bitmap else {
            val pixels = recognizedPixels(region, bitmap.width, bitmap.height)
            Bitmap.createBitmap(bitmap, pixels.left, pixels.top, pixels.width, pixels.height)
        }
        val client = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        suspendCancellableCoroutine { continuation ->
            try {
                client.process(InputImage.fromBitmap(crop, 0)).addOnCompleteListener {
                    client.close()
                    if (crop !== bitmap) crop.recycle()
                    continuation.resume(if (it.isSuccessful) it.result.text else null)
                }
            } catch (_: Exception) {
                client.close()
                continuation.resume(null)
            }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}

@Composable
internal fun VideoFrameReader(session: VideoPlayback, study: VideoStudy, close: () -> Unit) {
    val context = LocalContext.current
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var crop by remember { mutableStateOf<Rect?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    LaunchedEffect(generation) {
        failed = false
        frame = session.captureFrame()
        failed = frame == null
    }
    LaunchedEffect(frame, crop) {
        val image = frame ?: return@LaunchedEffect
        result = null
        study.record(VideoStudyEvent.frameSelection, source = if (crop == null) "whole" else "region")
        result = recognizeFrame(image, crop)
        failed = result == null
    }
    VideoStudyPanel(R.string.video_read_frame, close) {
        val image = frame
        if (image != null) {
            Text(stringResource(R.string.video_frame_drag), Modifier.padding(horizontal = 12.dp))
            Box(Modifier.fillMaxWidth().weight(1.5f), contentAlignment = Alignment.Center) {
                var preview by remember { mutableStateOf<Rect?>(null) }
                Image(image.asImageBitmap(), null, Modifier.aspectRatio(image.width.toFloat() / image.height)
                    .pointerInput(image) {
                        var from = Offset.Zero
                        detectDragGestures(
                            onDragStart = { from = it },
                            onDragEnd = { preview?.let { crop = it }; preview = null },
                            onDragCancel = { preview = null },
                        ) { change, _ ->
                            change.consume()
                            preview = frameSelection(from, change.position, size.width, size.height)
                        }
                    }.drawWithContent {
                        drawContent()
                        (preview ?: crop)?.let {
                            drawRect(Color.Yellow, Offset(it.left * size.width, it.top * size.height),
                                androidx.compose.ui.geometry.Size(it.width * size.width, it.height * size.height),
                                style = Stroke(width = 2.dp.toPx()))
                        }
                    })
            }
        }
        val text = result
        if (failed) TextButton({ generation++ }) { Text(stringResource(R.string.video_frame_retry)) }
        else if (text == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
            SelectionContainer { Text(text.ifBlank { stringResource(R.string.video_no_results) }) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton({ crop = null }, enabled = crop != null) { Text(stringResource(R.string.video_reset)) }
            TextButton({
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", text))
            }, enabled = !text.isNullOrBlank()) { Text(stringResource(R.string.action_copy)) }
            TextButton({
                try {
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, text), null))
                } catch (_: android.content.ActivityNotFoundException) { failed = true }
            }, enabled = !text.isNullOrBlank()) { Text(stringResource(R.string.action_share)) }
        }
    }
}

private suspend fun reportIntent(context: Context, details: String, frame: Bitmap?): Intent = withContext(Dispatchers.IO) {
    val email = "ristachedragos@gmail.com"
    val subject = context.getString(R.string.video_report_subject, BuildConfig.VERSION_NAME)
    val draft = Intent(Intent.ACTION_SEND).setType(if (frame == null) "text/plain" else "image/jpeg")
        .putExtra(Intent.EXTRA_EMAIL, arrayOf(email)).putExtra(Intent.EXTRA_SUBJECT, subject)
        .putExtra(Intent.EXTRA_TEXT, details)
    if (frame != null) {
        val directory = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        directory.listFiles()?.filter { it.name.startsWith("video-report-") && it.lastModified() < System.currentTimeMillis() - 86400000 }
            ?.forEach { it.delete() }
        val file = File.createTempFile("video-report-", ".jpg", directory)
        file.outputStream().use { check(frame.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        draft.putExtra(Intent.EXTRA_STREAM, uri)
        draft.clipData = ClipData.newUri(context.contentResolver, "", uri)
        draft.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    draft
}

@Composable
internal fun VideoProblemReport(session: VideoPlayback, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var details by remember { mutableStateOf("") }
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun runTask(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { action() } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    val screenshot = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && uri.scheme == "content") runTask {
            frame = withContext(Dispatchers.IO) {
                // Decode just the selected picture, show a preview and discard file metadata.
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                    val size = info.size
                    require(size.width.toLong() * size.height <= 64_000_000L)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val scale = 1920f / maxOf(size.width, size.height)
                    if (scale < 1f) decoder.setTargetSize((size.width * scale).roundToInt().coerceAtLeast(1),
                        (size.height * scale).roundToInt().coerceAtLeast(1))
                }
            }
        }
    }
    VideoStudyPanel(R.string.video_report, close) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text(stringResource(R.string.video_report_hint))
            OutlinedTextField(details, { details = it }, Modifier.fillMaxWidth(), minLines = 3,
                label = { Text(stringResource(R.string.video_report_details)) })
            val image = frame
            if (image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 200.dp))
            TextButton({
                if (image == null) runTask { frame = checkNotNull(session.captureFrame()) } else frame = null
            }, enabled = !busy) { Text(stringResource(if (image == null) R.string.video_attach else R.string.video_detach)) }
            if (image == null) TextButton({
                try { screenshot.launch("image/*") } catch (_: android.content.ActivityNotFoundException) { failed = true }
            }, enabled = !busy) { Text(stringResource(R.string.video_pick_screenshot)) }
            if (failed) Text(stringResource(R.string.video_report_failed), color = MaterialTheme.colorScheme.error)
            Button(onClick = { runTask {
                context.startActivity(Intent.createChooser(reportIntent(context, details, image), null))
            } }, enabled = !busy && details.isNotBlank()) { Text(stringResource(R.string.video_draft)) }
        }
    }
}
