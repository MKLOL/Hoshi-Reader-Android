package moe.antimony.hoshi.features.video

import android.content.Context
import android.view.SurfaceView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import kotlinx.coroutines.delay
import kotlin.math.abs
import moe.antimony.hoshi.R
import kotlin.math.roundToInt

private const val ENCODED = "encoded"
private const val FOUR = "4:3"
private const val WIDE = "16:9"
private const val DETECTED = "detected"

internal class VideoPicturePreferences(context: Context, private val id: String) {
    private val prefs = context.getSharedPreferences("video-viewer", Context.MODE_PRIVATE)
    private fun fraction(key: String, min: Float, max: Float): Float =
        prefs.getFloat("$key.$id", 1f).takeIf { it.isFinite() }?.coerceIn(min, max) ?: 1f

    var automatic by mutableStateOf(prefs.getBoolean("auto", true))
    var zoom by mutableFloatStateOf(fraction("zoom", 1f, 1.5f))
    var mode by mutableStateOf(prefs.getString("crop.$id", null))
        private set
    var frameAspect by mutableFloatStateOf(0f)
    var request by mutableStateOf<Long?>(null)
    var status by mutableIntStateOf(0)
    var showNotice by mutableStateOf(false)
    private var detected by mutableStateOf(VideoCrop(
        fraction("cropWidth", 0.4f, 1f),
        fraction("cropHeight", 0.4f, 1f),
    ))
    // The picture shape the detected crop belongs to. Not recorded up to 1.2.6.
    private var detectedOn = prefs.getFloat("cropFrame.$id", 0f)

    fun select(value: String, crop: VideoCrop = VideoCrop()) {
        request = null
        status = 0
        showNotice = false
        mode = value
        detected = crop
        detectedOn = if (value == DETECTED) frameAspect else 0f
        save()
    }

    /**
     * Up to 1.2.6 the software player searched a surface with the shape of the screen, or of the file
     * without its pixel ratio, and took the letterbox around the picture for encoded bars. Such a crop
     * cuts off real picture, so detect it again. [read] is the shape used then, if the file told it.
     */
    fun checkDetected(picture: Float, read: Float?) {
        if (mode != DETECTED) return
        val measured = detectedOn.takeIf { it > 0f } ?: read ?: 0f
        if (abs(measured - picture) <= picture * 0.02f) return
        mode = null
        detected = VideoCrop()
        detectedOn = 0f
        save()
    }

    fun selected(key: String): Boolean {
        if (mode != DETECTED) return key == (mode ?: ENCODED)
        return frameAspect > 0f && detected == crop(frameAspect, key)
    }

    fun crop(frame: Float, preset: String? = mode) = when (preset) {
        FOUR -> VideoCrop.aspect(frame, 4f / 3)
        WIDE -> VideoCrop.aspect(frame, 16f / 9)
        DETECTED -> detected
        else -> VideoCrop()
    }

    fun save() {
        prefs.edit {
            putBoolean("auto", automatic)
            putFloat("zoom.$id", zoom)
            putString("crop.$id", mode)
            putFloat("cropWidth.$id", detected.width)
            putFloat("cropHeight.$id", detected.height)
            putFloat("cropFrame.$id", detectedOn)
        }
    }
}

/** Until the shape of the picture is known, the player's own letterbox cannot be told from encoded bars. */
private fun VideoPlayback.isPictureReady() = !failed && !waiting && options.picture.frameAspect > 0f &&
    (player != null || software != null && pictureAspect > 0f)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VideoPictureOptions(session: VideoPlayback) {
    val p = session.options.picture
    val ready = session.isPictureReady()
    Text(stringResource(R.string.video_picture), style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(ENCODED to R.string.video_original, FOUR to R.string.video_ratio_four, WIDE to R.string.video_ratio_wide)
            .forEach { (key, label) ->
                FilterChip(selected = p.selected(key), onClick = { p.select(key) }, enabled = ready,
                    label = { Text(stringResource(label)) })
            }
    }
    OutlinedButton(onClick = { p.status = 0; p.request = session.position }, enabled = ready && p.request == null) {
        Text(stringResource(if (p.request == null) R.string.video_detect_now else R.string.video_scanning))
    }
    if (p.status != 0) Text(stringResource(p.status), style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(p.automatic, role = Role.Switch) {
        p.automatic = it
        p.save()
    }, verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.video_first_scan), Modifier.weight(1f).padding(end = 12.dp))
        Switch(p.automatic, null)
    }
    val label = stringResource(R.string.video_zoom)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(stringResource(R.string.video_zoom_value, (p.zoom * 100).roundToInt()), color = MaterialTheme.colorScheme.primary)
    }
    Slider(p.zoom, { p.zoom = it }, valueRange = 1f..1.5f, steps = 49,
        onValueChangeFinished = p::save, modifier = Modifier.semantics { contentDescription = label })
    TextButton(onClick = { p.zoom = 1f; p.select(ENCODED) }) { Text(stringResource(R.string.video_reset_picture)) }
    Text(stringResource(R.string.video_crop_info), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Do not seek the playing decoder or count the same paused frame as several scenes. */
private suspend fun scanPlayback(session: VideoPlayback, surface: SurfaceView, manual: Boolean): VideoCrop? {
    val bars = VideoBarDetection()
    if (manual) {
        bars.sample(surface)
        return bars.crop(manual = true)
    }
    var previous: Long? = null
    repeat(6) {
        delay(2000)
        val last = previous
        val position = session.position
        if (!session.playing || (last != null && abs(position - last) < 1000L)) return@repeat
        if (bars.sample(surface)) previous = position
        if (bars.complete) return bars.crop(manual = false)
    }
    return bars.crop(manual = false)
}

@Composable
private fun PictureScan(session: VideoPlayback, surface: SurfaceView?, p: VideoPicturePreferences) {
    val ready = session.isPictureReady()
    val request = p.request
    val auto = request == null && p.automatic && p.mode == null
    val software = session.software
    LaunchedEffect(session, session.player, software, surface, ready, request, auto) {
        if (!ready || (!auto && request == null)) return@LaunchedEffect
        // VLC is already decoding a format the platform could not play. Reusing its
        // output avoids asking the same system codec to open the file six more times.
        val uhd = session.player?.videoSize?.let { it.width.toLong() * it.height > 1920L * 1088 } == true
        val result = when {
            !auto -> surface?.let { scanPlayback(session, it, manual = true) }
                ?: scanVideoPicture(session.movie.file, request)
            session.movie.externalUri != null -> surface?.let { scanPlayback(session, it, manual = false) }
            surface != null && (software != null || uhd) -> scanPlayback(session, surface, manual = false)
            else -> {
                delay(1500)
                scanVideoPicture(session.movie.file, null)
                    ?: surface?.let { scanPlayback(session, it, manual = false) }
            }
        }
        // A manual action always wins, even if a decoder finished after the tap.
        if (p.request != request || (auto && (!p.automatic || p.mode != null))) return@LaunchedEffect
        when {
            result == null -> if (!auto) p.status = R.string.video_unreadable_frame
            result == VideoCrop() -> {
                if (auto) p.select(ENCODED)
                p.status = R.string.video_no_bars
            }
            else -> {
                p.select(DETECTED, result)
                p.showNotice = auto
                p.status = R.string.video_bars_cropped
            }
        }
        p.request = null
    }
}

@Composable
internal fun VideoCropNotice(picture: VideoPicturePreferences, modifier: Modifier, adjust: () -> Unit) {
    LaunchedEffect(picture) {
        delay(7000)
        picture.showNotice = false
    }
    Surface(modifier, shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
        Row(Modifier.widthIn(max = 380.dp).padding(start = 16.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.video_bars_cropped), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { picture.select(ENCODED) }) { Text(stringResource(R.string.video_undo)) }
            TextButton(onClick = { picture.showNotice = false; adjust() }) { Text(stringResource(R.string.video_adjust)) }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoPictureFrame(session: VideoPlayback, surface: SurfaceView?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val p = session.options.picture
    PictureScan(session, surface, p)
    val engine = session.player
    DisposableEffect(engine) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    p.frameAspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }
        }
        engine?.addListener(listener)
        engine?.let { listener.onVideoSizeChanged(it.videoSize) }
        onDispose { engine?.removeListener(listener) }
    }
    LaunchedEffect(session, session.software, session.pictureAspect) {
        if (session.software == null) return@LaunchedEffect
        val read = if (session.movie.externalUri == null) videoPictureAspect(session.movie.file) else null
        val shown = session.pictureAspect
        if (shown > 0f) p.checkDetected(shown, read)
        p.frameAspect = if (shown > 0f) shown else read ?: 0f
    }
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val known = p.frameAspect.takeIf { it in 0.1f..10f }
        val ratio = known ?: (maxWidth.value / maxHeight.value).takeIf { it.isFinite() && it > 0f } ?: 1f
        val crop = if (known == null) VideoCrop() else p.crop(known)
        val size = crop.layout(ratio, maxWidth.value, maxHeight.value, p.zoom)
        Box(Modifier.size(size.width.dp, size.height.dp).clipToBounds(), contentAlignment = Alignment.Center) {
            Box(Modifier.requiredSize(size.canvasWidth.dp, size.canvasHeight.dp), contentAlignment = Alignment.Center) {
                content()
            }
        }
    }
}
