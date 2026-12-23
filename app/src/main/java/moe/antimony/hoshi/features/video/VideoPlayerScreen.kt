package moe.antimony.hoshi.features.video

import android.view.KeyEvent
import android.view.SurfaceView
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.mangareader.MangaFurigana

@Composable
internal fun VideoPlayerScreen(movieId: String, exit: () -> Unit, model: VideoLibraryModel = viewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    val movie = state.movies.find { it.id == movieId }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        if (movie != null) key(movieId) {
            MaterialTheme(colorScheme = darkColorScheme()) { MoviePlayer(movie, state, model, exit) }
        }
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
    val activity = LocalActivity.current
    val window = activity?.window
    val options = remember { VideoPreferences(context.applicationContext, movie.id) }
    val session = rememberVideoPlayback(movie, options, model.continuation, model::save)
    var panel by remember { mutableStateOf<VideoPanel?>(null) }
    var frozen by remember { mutableStateOf<VideoCaptionFrame?>(null) }
    val lookup = frozen != null
    var prepared by remember { mutableStateOf(movie.source == null) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var translatedFile by rememberSaveable { mutableStateOf(false) }
    var cues by remember { mutableStateOf(emptyList<VideoCue>()) }
    var subtitleError by remember { mutableStateOf<Int?>(null) }
    var controls by remember { mutableStateOf(true) }
    var lastTouch by remember { mutableIntStateOf(0) }
    var captionEpoch by remember { mutableIntStateOf(0) }
    fun clearSelection() {
        if (frozen == null) return
        frozen = null
        captionEpoch++
    }
    fun discardLookup() {
        if (frozen != null) session.cancelPanelResume()
        clearSelection()
    }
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

    val scope = rememberCoroutineScope()
    if (prepared) LifecycleStartEffect(session, window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldBehavior = bars?.systemBarsBehavior
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        val start = scope.launch { session.start(context, model.resume(movie)) }
        onStopOrDispose {
            model.continuation.leave(session, rebuilding = activity?.isChangingConfigurations == true)
            start.cancel()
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
        prepared = true
    }
    LaunchedEffect(session) {
        // Only the end needs this, so leave the file alone while playback starts.
        snapshotFlow { session.duration > 0L && session.position > session.duration / 2 }.first { it }
        session.contentEndsAt(withContext(Dispatchers.IO) { videoContentEnd(movie.file) })
    }
    // Read ahead, so the next lines and the ones the step buttons reach show furigana at once.
    LaunchedEffect(cues, options.furigana) {
        val track = cues
        if (options.furigana) snapshotFlow { VideoSubtitles.nearby(track, session.position - session.delayMs) }.collectLatest { near ->
            withContext(Dispatchers.Default) {
                for (index in near) {
                    ensureActive()
                    captionSentence(listOf(track[index]), MangaFurigana::annotations)
                }
            }
        }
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
    // Picture and timing adjustments remain live. Study sheets own a temporary pause.
    val shouldPause = panel == VideoPanel.Transcript || lookup || picking ||
        state.operation != null || state.message != null || subtitleError != null
    val blocked = shouldPause || panel != null
    LaunchedEffect(shouldPause) { session.panel(shouldPause) }
    LaunchedEffect(blocked) { if (!blocked) options.save() }
    LaunchedEffect(lastTouch) { delay(670); feedback = null }

    // A seek or shortcut during the resume check would be applied to a placeholder
    // position and immediately replaced. Keep Back available before the engine starts.
    if (session.player == null && session.software == null && !session.failed) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            IconButton(onClick = exit) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back))
            }
        }
        return
    }

    fun jump(amount: Int) {
        session.seek(session.position + amount * 1000L)
        lastTouch++
        feedback = amount
    }
    fun step(forward: Boolean) {
        discardLookup()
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
            KeyEvent.KEYCODE_B -> if (!event.hasNoModifiers()) false else {
                val index = VideoSubtitles.previousIndex(cues, session.position - session.delayMs)
                cues.getOrNull(index)?.let {
                    session.seek(it.startMs + session.delayMs)
                    if (!session.playing) session.toggle()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> { jump(-options.seek); true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { jump(options.seek); true }
            KeyEvent.KEYCODE_DPAD_UP -> { step(false); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { step(true); true }
            else -> false
        }
    }.focusable()) {
        val compact = maxHeight < 430.dp
        LaunchedEffect(compact) { controls = !compact }
        val buttonTop = if (controls) 56.dp else 10.dp
        val bottom = if (!controls) 0.dp else if (compact) 80.dp else 102.dp
        var headerHeight by remember { mutableIntStateOf(0) }
        VideoSurface(session, Modifier.fillMaxSize().padding(top = if (controls) 48.dp else 0.dp, bottom = bottom))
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
                    onTap = { session.toggle(); lastTouch++ },
                    onDoubleTap = { point -> jump(if (point.x < size.width / 2f) -options.seek else options.seek) },
                )
            })
            if (options.picture.showNotice && !blocked) {
                // Keep notice actions clear of the expand button and camera cutout.
                val besideButtons = maxWidth >= 560.dp
                VideoCropNotice(options.picture, Modifier.align(if (besideButtons) Alignment.TopStart else Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = if (besideButtons) buttonTop else buttonTop + 54.dp,
                        start = 12.dp, end = if (besideButtons) 68.dp else 12.dp)) {
                    panel = VideoPanel.Options
                }
            }
            if (session.waiting) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            if (session.brokeOff && !blocked) Text(stringResource(R.string.video_broke_off), color = Color.White, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(28.dp).widthIn(max = 380.dp)
                    .background(Color.Black.copy(alpha = 0.8f), MaterialTheme.shapes.medium).padding(14.dp))
            feedback?.let { amount ->
                Text(stringResource(R.string.video_delta, amount), color = Color.White,
                    modifier = Modifier.align(if (amount > 0) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(28.dp).background(Color.Black.copy(alpha = 0.7f), MaterialTheme.shapes.medium).padding(14.dp))
            }
            val indices by remember(cues) {
                derivedStateOf { VideoSubtitles.activeIndices(cues, session.position - session.delayMs, options.keep) }
            }
            val caption = frozen ?: remember(cues, indices) { captionFor(cues, indices) }
            if (caption != null) key(captionEpoch) {
                // Preserve room for the visible caption and a full-size touch target
                // even with a large user inset on a short landscape display.
                val cutout = WindowInsets.displayCutout.asPaddingValues()
                val available = (maxHeight - cutout.calculateTopPadding() - cutout.calculateBottomPadding() - bottom)
                    .coerceAtLeast(0.dp)
                val top = minOf(128.dp, (available - 80.dp).coerceAtLeast(0.dp))
                val inset = minOf(options.inset.dp, maxHeight * 0.25f, (available - top - 80.dp).coerceAtLeast(0.dp))
                VideoCaption(caption, { active ->
                    if (active) session.panel(true)
                    frozen = if (active) caption else null
                }, Modifier.windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = top, bottom = bottom + inset)
                    .heightIn(max = maxHeight * 0.6f),
                    onLookupResize = ::discardLookup,
                    headerBottomPx = if (controls) headerHeight else 0,
                    fontSize = options.size, showFurigana = options.furigana, boxOpacity = options.opacity, title = movie.title)
            }
            if (frozen == null) IconButton(
                onClick = { discardLookup(); controls = !controls },
                modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = buttonTop, end = 10.dp).size(48.dp)
                    .background(Color.Black.copy(alpha = 0.65f), CircleShape),
            ) {
                Icon(if (controls) Icons.Rounded.Fullscreen else Icons.Rounded.KeyboardArrowDown,
                    stringResource(if (controls) R.string.video_expand else R.string.video_controls), tint = Color.White)
            }
            if (controls) {
                VideoControls(session, movie.title, cues.isNotEmpty(), compact, exit,
                    { discardLookup(); panel = VideoPanel.Options }, { clearSelection(); panel = VideoPanel.Transcript },
                    ::step, ::discardLookup, { choose(false) }, onHeaderHeight = { headerHeight = it })
            } else if (session.duration > 0) {
                LinearProgressIndicator(progress = { (session.position.toFloat() / session.duration.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp),
                    color = Color.White, trackColor = Color.White.copy(alpha = 0.25f))
            }
        }
    }
    when (panel) {
        VideoPanel.Options -> VideoOptions(session, movie, cues, ::choose) {
            session.save(true)
            panel = null
        }
        VideoPanel.Transcript -> VideoTranscript(cues, session.position - session.delayMs, session.delayMs, options.keep,
            { panel = null }) {
                session.cancelPanelResume()
                session.seek(it.startMs + session.delayMs + 20)
                panel = null
            }
        null -> Unit
    }
    subtitleError?.let {
        AlertDialog(onDismissRequest = { subtitleError = null }, text = { Text(stringResource(it)) },
            confirmButton = { TextButton(onClick = { subtitleError = null }) { Text(stringResource(R.string.action_ok)) } })
    }
}

/** The picture of whichever player is running, cropped and zoomed as chosen. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoSurface(session: VideoPlayback, modifier: Modifier) {
    var surface by remember(session.software) { mutableStateOf<SurfaceView?>(null) }
    VideoPictureFrame(session, surface, modifier) {
        val software = session.software
        if (software != null) key(software) {
            AndroidView(
                factory = { ctx ->
                    VLCVideoLayout(ctx).apply {
                        software.bind(this)
                        surface = findViewById<SurfaceView>(org.videolan.R.id.surface_video)
                    }
                },
                modifier = Modifier.fillMaxSize(),
                update = { it.keepScreenOn = session.playing },
            )
        } else AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    surface = videoSurfaceView as? SurfaceView
                    useController = false
                    isFocusable = false
                    setEnableComposeSurfaceSyncWorkaround(true)
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.player = null },
            update = { view ->
                view.player = session.player
                view.keepScreenOn = session.playing
            },
        )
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
    discardLookup: () -> Unit,
    add: () -> Unit,
    onHeaderHeight: (Int) -> Unit,
) {
    val shade = Color.Black.copy(alpha = 0.86f)
    val safe = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.displayCutout)
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Row(Modifier.onSizeChanged { onHeaderHeight(it.height) }.then(safe)
            .background(Brush.verticalGradient(listOf(shade, Color.Transparent))).padding(horizontal = 6.dp),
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
                    onValueChange = { discardLookup(); preview = it.toLong() },
                    onValueChangeFinished = { preview?.let(session::seek); preview = null },
                    enabled = session.duration > 0, modifier = Modifier.weight(1f).height(if (compact) 32.dp else 44.dp)
                        .semantics { contentDescription = posLabel },
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.38f)))
                Text(videoTime(session.duration), style = MaterialTheme.typography.labelMedium)
            }
            Row(Modifier.widthIn(max = 560.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                if (hasSubtitles) {
                    val delayLabel = stringResource(R.string.video_delay)
                    TextButton(onClick = settings, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.widthIn(min = 52.dp).semantics { contentDescription = delayLabel }) {
                        Text(stringResource(R.string.video_delay_value, session.delayMs / 1000f),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
                if (hasSubtitles) IconButton(modifier = Modifier.weight(1f), onClick = { step(false) }) {
                    Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.video_previous))
                }
                IconButton(modifier = Modifier.weight(1f), onClick = { discardLookup(); session.seek(session.position - 10000L) }) {
                    Icon(Icons.Rounded.Replay10, stringResource(R.string.video_back))
                }
                IconButton(modifier = Modifier.weight(1f), onClick = { discardLookup(); session.toggle() }) {
                    if (session.playing) Icon(Icons.Rounded.Pause, stringResource(R.string.video_pause), Modifier.size(36.dp))
                    else Icon(Icons.Rounded.PlayArrow, stringResource(R.string.video_play), Modifier.size(36.dp))
                }
                IconButton(modifier = Modifier.weight(1f), onClick = { discardLookup(); session.seek(session.position + 10000L) }) {
                    Icon(Icons.Rounded.Forward10, stringResource(R.string.video_forward))
                }
                if (hasSubtitles) IconButton(modifier = Modifier.weight(1f), onClick = { step(true) }) {
                    Icon(Icons.Rounded.SkipNext, stringResource(R.string.video_next))
                }
                VideoSpeedMenu(session)
            }
        }
    }
}

@Composable
private fun VideoSpeedMenu(session: VideoPlayback) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.video_speed)
    @Composable fun rateText(value: Float) = stringResource(R.string.video_rate, value.toString().removeSuffix(".0"))
    Box {
        TextButton(onClick = { open = true }, contentPadding = PaddingValues(0.dp),
            modifier = Modifier.widthIn(min = 48.dp).semantics { contentDescription = label }) {
            Text(rateText(session.options.speed), maxLines = 1)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (rate in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)) {
                DropdownMenuItem(text = { Text(rateText(rate)) }, onClick = {
                    session.options.speed = rate
                    session.speed(rate)
                    session.options.save()
                    open = false
                })
            }
        }
    }
}
