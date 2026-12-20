package moe.antimony.hoshi.features.video

import android.view.KeyEvent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.onClick
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import org.videolan.libvlc.util.VLCVideoLayout
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R

@Composable
internal fun VideoPlayerScreen(movieId: String, exit: () -> Unit, model: VideoLibraryModel = viewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    val movie = state.movies.find { it.id == movieId }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        if (movie != null) key(movieId) { MoviePlayer(movie, state, model, exit) }
        else if (state.ready) TextButton(onClick = exit) { Text(stringResource(R.string.video_missing)) }
        else CircularProgressIndicator()
    }
    VideoMessages(state, model)
}

private enum class VideoPanel { Options, Transcript }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun MoviePlayer(movie: VideoMovie, state: VideoLibraryState, model: VideoLibraryModel, exit: () -> Unit) {
    val context = LocalContext.current
    val window = LocalActivity.current?.window
    val options = remember { VideoPreferences(context.applicationContext, movie.id) }
    val session = remember { VideoPlayback(movie, options, model::save) }
    var panel by remember { mutableStateOf<VideoPanel?>(null) }
    var frozen by remember { mutableStateOf<VideoCue?>(null) }
    val lookup = frozen != null
    var prepared by remember { mutableStateOf(movie.source == null) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var translatedFile by rememberSaveable { mutableStateOf(false) }
    var cues by remember { mutableStateOf(emptyList<VideoCue>()) }
    var subtitleError by remember { mutableStateOf<Int?>(null) }
    var controls by remember { mutableStateOf(true) }
    var lastTouch by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picking = false
        if (uri != null) model.attach(movie.id, uri, translatedFile)
    }
    fun choose(translation: Boolean) {
        translatedFile = translation
        picking = true
        panel = null
        picker.launch(arrayOf("*/*"))
    }

    if (prepared) LifecycleStartEffect(session, window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldBehavior = bars?.systemBarsBehavior
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        session.start(context)
        onStopOrDispose {
            session.stop()
            if (oldBehavior != null) bars.systemBarsBehavior = oldBehavior
            bars?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    LaunchedEffect(movie.source, movie.translation) {
        val source = movie.source
        cues = emptyList()
        try {
            if (source != null) cues = withContext(Dispatchers.IO) { VideoSubtitles.read(source, movie.translation) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            subtitleError = videoProblemText(error)
            if (source != null && movie.translation != null) {
                try {
                    cues = withContext(Dispatchers.IO) { VideoSubtitles.read(source) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (sourceError: Exception) {
                    subtitleError = videoProblemText(sourceError)
                }
            }
        }
        session.setExternalTrack(cues.isNotEmpty())
        prepared = true
    }
    LaunchedEffect(session.player, session.software) {
        if (session.player == null && session.software == null) return@LaunchedEffect
        var savedAt = android.os.SystemClock.elapsedRealtime()
        while (true) {
            delay(if (session.playing) 48L else 300L)
            session.tick()
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - savedAt > 5000L) {
                session.save()
                savedAt = now
            }
        }
    }
    val blocked = panel != null || lookup || picking || state.operation != null || state.message != null || subtitleError != null
    LaunchedEffect(blocked) {
        session.panel(blocked)
        if (!blocked) options.save()
    }
    LaunchedEffect(session.playing, lastTouch, dragging, blocked) {
        if (blocked || dragging || !session.playing) {
            controls = true
        } else {
            delay(3000)
            controls = false
        }
    }
    LaunchedEffect(lastTouch) { delay(670); feedback = null }

    fun jump(amount: Int) {
        session.seek(session.position + amount * 1000L)
        lastTouch++
        feedback = amount
    }
    fun step(forward: Boolean) {
        adjacentPosition(cues, session.position, session.delayMs, forward)?.let(session::seek)
        lastTouch++
    }
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(blocked) { if (!blocked) focus.requestFocus() }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().focusRequester(focus).onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent { key ->
        val event = key.nativeKeyEvent
        if (blocked || !focused || event.action != KeyEvent.ACTION_DOWN) false else when (event.keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { session.toggle(); true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { jump(-options.seek); true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { jump(options.seek); true }
            KeyEvent.KEYCODE_DPAD_UP -> { step(false); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { step(true); true }
            else -> false
        }
    }.focusable()) {
        val ratio = maxWidth.value / maxHeight.value
        val canScan = session.player != null && !session.failed && !session.waiting
        LaunchedEffect(ratio, options.automatic, options.fill, options.zoom == 1f, canScan) {
            options.detected = 1f
            if (canScan && options.automatic && !options.fill && options.zoom == 1f) {
                delay(1500)
                options.detected = detectVideoZoom(movie.file, ratio)
            }
        }
        val software = session.software
        if (software != null) key(software) {
            AndroidView(
                factory = { ctx -> VLCVideoLayout(ctx).also(software::bind) },
                modifier = Modifier.fillMaxSize(),
                update = { layout ->
                    layout.keepScreenOn = session.playing
                    layout.scaleX = options.zoom
                    layout.scaleY = options.zoom
                    software.setFill(options.fill)
                },
            )
        } else AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    isFocusable = false
                    setEnableComposeSurfaceSyncWorkaround(true)
                }
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.player = null },
            update = { view ->
                view.player = session.player
                view.keepScreenOn = session.playing
                view.resizeMode = if (options.fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                view.scaleX = options.effectiveZoom
                view.scaleY = options.effectiveZoom
            },
        )
        if (session.failed) {
            Column(Modifier.align(Alignment.Center).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.video_unsupported), color = Color.White)
                TextButton(onClick = exit) { Text(stringResource(R.string.video_title), color = Color.White) }
            }
        } else {
            val action = stringResource(if (session.playing) R.string.video_pause else R.string.video_play)
            Box(Modifier.fillMaxSize().semantics {
                if (!blocked && !controls) onClick(label = action) { session.toggle(); true }
            }.pointerInput(blocked) {
                if (!blocked) detectTapGestures(
                    onTap = { session.toggle(); controls = true; lastTouch++ },
                    onDoubleTap = { point -> jump(if (point.x < size.width / 2f) -options.seek else options.seek) },
                )
            })
            if (session.waiting) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            feedback?.let { amount ->
                Text(stringResource(R.string.video_delta, amount), color = Color.White,
                    modifier = Modifier.align(if (amount > 0) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(28.dp).background(Color.Black.copy(alpha = 0.7f), MaterialTheme.shapes.medium).padding(14.dp))
            }
            val visible = controls && !lookup
            val compact = maxHeight < 430.dp
            if (visible) {
                VideoControls(session, movie.title, cues.isNotEmpty(), compact, exit,
                    { panel = VideoPanel.Options }, { panel = VideoPanel.Transcript }, ::step,
                    { lastTouch++; dragging = it }, { choose(false) })
            }
            val indices by remember(cues) {
                derivedStateOf { VideoSubtitles.activeIndices(cues, session.position - session.delayMs, options.keep) }
            }
            val caption = frozen ?: remember(cues, indices) { captionFor(cues, indices) }
            if (caption != null) {
                val bottom = if (visible) (if (compact) 84.dp else 110.dp) else 0.dp
                val inset = options.inset.dp.coerceAtMost(maxHeight * 0.25f)
                VideoCaption(caption, options.translate, { frozen = if (it) caption else null },
                    Modifier.windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(top = if (visible) 56.dp else 0.dp, bottom = bottom + inset)
                        .heightIn(max = maxHeight * 0.6f),
                    fontSize = options.size, showFurigana = options.furigana, boxOpacity = options.opacity, title = movie.title)
            }
        }
    }
    when (panel) {
        VideoPanel.Options -> VideoOptions(session, movie, ::choose) {
            session.save(true)
            panel = null
        }
        VideoPanel.Transcript -> VideoTranscript(cues, session.position - session.delayMs, options.translate,
            { panel = null }) { session.seek(it.startMs + session.delayMs); panel = null }
        null -> Unit
    }
    subtitleError?.let {
        AlertDialog(onDismissRequest = { subtitleError = null }, text = { Text(stringResource(it)) },
            confirmButton = { TextButton(onClick = { subtitleError = null }) { Text(stringResource(R.string.action_ok)) } })
    }
}

@Composable
private fun BoxScope.VideoControls(
    session: VideoPlayback,
    title: String,
    hasSubtitles: Boolean,
    compact: Boolean,
    exit: () -> Unit,
    settings: () -> Unit,
    transcript: () -> Unit,
    step: (Boolean) -> Unit,
    scrubbing: (Boolean) -> Unit,
    add: () -> Unit,
) {
    val shade = Color.Black.copy(alpha = 0.86f)
    val safe = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.displayCutout)
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Row(safe.background(Brush.verticalGradient(listOf(shade, Color.Transparent))).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = exit) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back)) }
            Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            if (hasSubtitles) IconButton(onClick = transcript) {
                Icon(Icons.AutoMirrored.Rounded.ListAlt, stringResource(R.string.video_transcript))
            } else IconButton(onClick = add) {
                Icon(Icons.Rounded.Subtitles, stringResource(R.string.video_add_source))
            }
            IconButton(onClick = settings) { Icon(Icons.Rounded.Tune, stringResource(R.string.video_options)) }
        }
        Column(safe.align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, shade)))
            .padding(horizontal = 14.dp).padding(bottom = if (compact) 0.dp else 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            var preview by remember { mutableStateOf<Long?>(null) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val posLabel = stringResource(R.string.video_position)
                Text(videoTime(preview ?: session.position), style = MaterialTheme.typography.labelMedium)
                Slider(value = (preview ?: session.position).toFloat(), valueRange = 0f..session.duration.coerceAtLeast(1).toFloat(),
                    onValueChange = { preview = it.toLong(); scrubbing(true) },
                    onValueChangeFinished = { preview?.let(session::seek); preview = null; scrubbing(false) },
                    enabled = session.duration > 0, modifier = Modifier.weight(1f).height(if (compact) 32.dp else 44.dp)
                        .semantics { contentDescription = posLabel },
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.38f)))
                Text(videoTime(session.duration), style = MaterialTheme.typography.labelMedium)
            }
            Row(Modifier.widthIn(max = 400.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                if (hasSubtitles) IconButton(onClick = { step(false) }) {
                    Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.video_previous))
                }
                IconButton(onClick = { session.seek(session.position - 10000L); scrubbing(false) }) {
                    Icon(Icons.Rounded.Replay10, stringResource(R.string.video_back))
                }
                IconButton(onClick = session::toggle) {
                    if (session.playing) Icon(Icons.Rounded.Pause, stringResource(R.string.video_pause), Modifier.size(36.dp))
                    else Icon(Icons.Rounded.PlayArrow, stringResource(R.string.video_play), Modifier.size(36.dp))
                }
                IconButton(onClick = { session.seek(session.position + 10000L); scrubbing(false) }) {
                    Icon(Icons.Rounded.Forward10, stringResource(R.string.video_forward))
                }
                if (hasSubtitles) IconButton(onClick = { step(true) }) {
                    Icon(Icons.Rounded.SkipNext, stringResource(R.string.video_next))
                }
            }
        }
    }
}
