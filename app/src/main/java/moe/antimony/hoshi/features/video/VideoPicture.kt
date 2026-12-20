package moe.antimony.hoshi.features.video

import android.content.Context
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
    var request by mutableStateOf<Long?>(null)
    var status by mutableIntStateOf(0)
    var showNotice by mutableStateOf(false)
    private var detected by mutableStateOf(VideoCrop(
        fraction("cropWidth", 0.4f, 1f),
        fraction("cropHeight", 0.4f, 1f),
    ))

    fun select(value: String, crop: VideoCrop = VideoCrop()) {
        request = null
        status = 0
        showNotice = false
        mode = value
        detected = crop
        save()
    }

    fun crop(frame: Float) = when (mode) {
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
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VideoPictureOptions(session: VideoPlayback) {
    val p = session.options.picture
    val ready = !session.failed && !session.waiting && (session.player != null || session.software != null)
    Text(stringResource(R.string.video_picture), style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(ENCODED to R.string.video_original, FOUR to R.string.video_ratio_four, WIDE to R.string.video_ratio_wide)
            .forEach { (key, label) ->
                FilterChip(selected = (p.mode ?: ENCODED) == key, onClick = { p.select(key) }, enabled = ready,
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

@Composable
private fun PictureScan(session: VideoPlayback, p: VideoPicturePreferences) {
    val ready = !session.failed && !session.waiting && (session.player != null || session.software != null)
    val request = p.request
    val auto = request == null && p.automatic && p.mode == null
    LaunchedEffect(session, ready, request, auto) {
        if (!ready || (!auto && request == null)) return@LaunchedEffect
        if (auto) delay(1500)
        val result = scanVideoPicture(session.movie.file, request)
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
internal fun VideoPictureFrame(session: VideoPlayback, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val p = session.options.picture
    PictureScan(session, p)
    val engine = session.player
    var frame by remember(session, engine) { mutableFloatStateOf(0f) }
    DisposableEffect(engine) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    frame = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }
        }
        engine?.addListener(listener)
        engine?.let { listener.onVideoSizeChanged(it.videoSize) }
        onDispose { engine?.removeListener(listener) }
    }
    LaunchedEffect(session, session.software) {
        if (session.software != null) frame = videoPictureAspect(session.movie.file) ?: 0f
    }
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val ratio = frame.takeIf { it in 0.1f..10f } ?: (maxWidth.value / maxHeight.value).takeIf { it.isFinite() && it > 0f } ?: 1f
        val size = p.crop(ratio).layout(ratio, maxWidth.value, maxHeight.value, p.zoom)
        Box(Modifier.size(size.width.dp, size.height.dp).clipToBounds(), contentAlignment = Alignment.Center) {
            Box(Modifier.requiredSize(size.canvasWidth.dp, size.canvasHeight.dp), contentAlignment = Alignment.Center) {
                content()
            }
        }
    }
}
