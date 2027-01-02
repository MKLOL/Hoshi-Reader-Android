package moe.antimony.hoshi.features.video

import android.view.KeyEvent
import android.view.SurfaceView
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.ui.theme.LocalPlatformDensity

@Composable
internal fun VideoPlayerScreen(movieId: String, exit: () -> Unit, model: VideoLibraryModel = viewModel(), onCards: () -> Unit = {}) {
    val state by model.state.collectAsStateWithLifecycle()
    val movie = state.movies.find { it.id == movieId }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        if (movie != null) key(movieId, movie.externalUri) {
            var verified by remember { mutableStateOf<Boolean?>(if (movie.externalUri == null) true else null) }
            var retry by rememberSaveable { mutableStateOf(false) }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    model.reconnect(movie.id, uri)
                    retry = true
                }
            }
            LaunchedEffect(state.operation, retry) {
                if (state.operation == null && (verified == null || retry)) {
                    verified = model.verifyExternal(movie)
                    retry = false
                }
            }
            MaterialTheme(colorScheme = darkColorScheme()) {
                when (verified) {
                    null -> CircularProgressIndicator()
                    false -> AlertDialog(onDismissRequest = exit,
                        text = { Text(stringResource(R.string.video_drive_unavailable)) },
                        confirmButton = { TextButton({ picker.launch(arrayOf("*/*")) }, enabled = state.operation == null) {
                            Text(stringResource(R.string.video_reconnect))
                        } },
                        dismissButton = { TextButton(exit) { Text(stringResource(R.string.action_back)) } })
                    true -> MoviePlayer(movie, state, model, exit, onCards,
                        reconnect = { verified = false })
                }
            }
        }
        else if (state.ready) TextButton(onClick = exit) { Text(stringResource(R.string.video_missing)) }
        else CircularProgressIndicator()
    }
    VideoMessages(state, model)
}

internal enum class VideoPanel { Options, Transcript, Recent, Saved, History, Frame, Statistics, Report }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun MoviePlayer(movie: VideoMovie, state: VideoLibraryState, model: VideoLibraryModel, exit: () -> Unit,
    onCards: () -> Unit, reconnect: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val window = activity?.window
    val options = remember { VideoPreferences(context.applicationContext, movie.id) }
    val session = rememberVideoPlayback(movie, options, model.continuation, model::save)
    val study = rememberVideoStudy(movie)
    var tracking by remember { mutableStateOf(false) }
    var translateBounds by remember { mutableStateOf(Rect.Zero) }
    var savedFromRecent by rememberSaveable { mutableStateOf(false) }
    var recentAnchored by remember { mutableStateOf(false) }
    var recent by remember { mutableStateOf<VideoRecent?>(null) }
    var panel by rememberSaveable { mutableStateOf<VideoPanel?>(null) }
    var frozen by remember { mutableStateOf<VideoCaptionFrame?>(null) }
    var delaySettings by rememberSaveable { mutableStateOf(false) }
    var subtitleTarget by remember { mutableStateOf<Long?>(null) }
    var completed by remember { mutableStateOf(false) }
    val lookup = frozen != null
    val grammar = rememberVideoGrammar(movie, state.owner, lookup || panel == VideoPanel.Recent || panel == VideoPanel.History)
    var prepared by remember { mutableStateOf(movie.source == null) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var translatedFile by rememberSaveable { mutableStateOf(false) }
    var cues by remember { mutableStateOf(emptyList<VideoCue>()) }
    LaunchedEffect(cues, session.delayMs) { subtitleTarget = null }
    var subtitleError by remember { mutableStateOf<Int?>(null) }
    var controls by remember { mutableStateOf(true) }
    var scrubbing by remember { mutableStateOf(false) }
    var introTouch by remember { mutableIntStateOf(0) }
    var lastTouch by remember { mutableIntStateOf(0) }
    var captionEpoch by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val card = remember { CardInProgress(scope) }
    var cardBounds by remember { mutableStateOf(emptyList<ReaderSelectionRect>()) }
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
    var playFeedback by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(session.playing, session.waiting, session.failed, tracking) {
        playFeedback = null
        if (!session.waiting && tracking && !session.failed) {
            playFeedback = session.playing
            delay(3000)
            playFeedback = null
        }
    }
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

    DisposableEffect(session, context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) session.audioOutputLost()
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    if (prepared) LifecycleStartEffect(session, window) {
        tracking = true
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldBehavior = bars?.systemBarsBehavior
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        val start = scope.launch(Dispatchers.Main.immediate) {
            val resume = model.resume(movie)
            ensureActive()
            session.start(context, resume)
        }
        onStopOrDispose {
            tracking = false
            study.suspendTracking()
            model.continuation.leave(session, rebuilding = activity?.isChangingConfigurations == true)
            start.cancel()
            session.stop()
            if (oldBehavior != null) bars.systemBarsBehavior = oldBehavior
            bars?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    LaunchedEffect(movie.source, movie.translation) {
        if (prepared && cues.isNotEmpty()) {
            study.record(VideoStudyEvent.trackChanged)
            study.resetCues()
        }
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
        if (movie.externalUri != null) return@LaunchedEffect
        // Only the end needs this, so leave the file alone while playback starts.
        snapshotFlow { session.duration > 0L && session.position > session.duration / 2 }.first { it }
        session.contentEndsAt(withContext(Dispatchers.IO) { videoContentEnd(movie.file) })
    }
    // Keep caption display, study panels and stepping on the same cue even if the
    // decoder settles on a neighbouring frame. Playback progress uses the real clock.
    fun subtitlePosition() = subtitleCursor(session.position, subtitleTarget, session.playing)

    // Read ahead, so the next lines and the ones the step buttons reach show furigana at once.
    LaunchedEffect(cues, options.furigana) {
        val track = cues
        if (options.furigana) snapshotFlow { VideoSubtitles.nearby(track, subtitlePosition() - session.delayMs) }.collectLatest { near ->
            withContext(Dispatchers.Default) {
                for (index in near) {
                    ensureActive()
                    captionSentence(listOf(track[index]), MangaFurigana::annotations)
                }
            }
        }
    }
    val intro = remember(cues) { VideoIntro.detect(cues) }
    var skippedIntro by remember(cues) { mutableStateOf<VideoIntro.Offer?>(null) }
    val offer by remember(cues, session) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (session.failed || session.waiting) null else
                intro?.offer(session.position, session.delayMs, session.duration, session.miningRevision, skippedIntro)
        }
    }
    // Keep this timer outside the layout and transport. Only input or a new offer restarts it.
    val introExpired by rememberIntroExpired(session.advancing, introTouch, offer?.target, session.miningRevision)
    val indices by remember(cues, session) {
        derivedStateOf { VideoSubtitles.activeIndices(cues, subtitlePosition() - session.delayMs, options.keep,
            limit = VideoSubtitles.DISPLAY_LIMIT) }
    }
    val visible by rememberUpdatedState(remember(cues, indices) { captionFor(cues, indices) })
    val measuring = tracking && panel != VideoPanel.Statistics
    LaunchedEffect(measuring) { if (!measuring) study.suspendTracking() }
    LaunchedEffect(session.player, session.software, measuring, session.playing, session.waiting) {
        if (session.player == null && session.software == null) return@LaunchedEffect
        withContext(Dispatchers.Main.immediate) {
            var savedAt = android.os.SystemClock.elapsedRealtime()
            while (true) {
                if (measuring && !session.failed) {
                    val advancing = session.player?.isPlaying ?: session.playing
                    val ended = session.completed
                    study.sample(session.position, session.duration, options.speed, advancing,
                        session.waiting || (session.playing && !advancing), visible?.lines.orEmpty(), session.delayMs)
                    if (ended && !completed) study.complete()
                    completed = ended
                    subtitleTarget?.let {
                        if (subtitleCursor(session.position, it, session.playing) != it) subtitleTarget = null
                    }
                }
                delay(if (session.playing) 48L else 300L)
                session.tick()
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - savedAt > 5000L) {
                    session.save()
                    savedAt = now
                }
            }
        }
    }
    // Picture and timing adjustments remain live. Study sheets own a temporary pause.
    val shouldPause = (panel != null && panel != VideoPanel.Options) || lookup || picking ||
        state.operation != null || state.message != null || subtitleError != null
    val blocked = shouldPause || panel != null
    fun pauseForStudy() {
        if (session.playing && panel != VideoPanel.Statistics)
            study.record(VideoStudyEvent.pauseRequest, source = "study")
        session.panel(true)
    }
    LaunchedEffect(shouldPause) {
        if (shouldPause) {
            pauseForStudy()
            if (panel == VideoPanel.Report) session.cancelPanelResume()
        } else session.panel(false)
    }
    LaunchedEffect(blocked) { if (!blocked) options.save() }
    LaunchedEffect(lastTouch) { delay(670); feedback = null }
    LaunchedEffect(panel) {
        panel?.let { study.record(when (it) {
            VideoPanel.Transcript -> VideoStudyEvent.subtitleList
            VideoPanel.History -> VideoStudyEvent.translationHistory
            else -> VideoStudyEvent.panel
        }, source = it.name) }
    }
    LaunchedEffect(session.failed) {
        if (session.failed) {
            study.record(VideoStudyEvent.playbackError)
            study.suspendTracking()
        }
    }
    ObserveVideoSettings(session, study)

    fun seek(ms: Long, source: String) {
        subtitleTarget = null
        study.record(VideoStudyEvent.seek, source = source, value = ms.coerceIn(0L,
            session.duration.takeIf { it > 0 } ?: Long.MAX_VALUE) / 1000.0)
        study.resetCues()
        session.seek(ms)
    }
    fun toggle(source: String) {
        study.record(if (session.playing) VideoStudyEvent.pauseRequest else VideoStudyEvent.playRequest, source = source)
        session.toggle()
        lastTouch++
        feedback = null
    }
    fun jump(amount: Int, source: String = "key") {
        seek(session.position + amount * 1000L, source)
        lastTouch++
        feedback = amount
    }
    fun openRecent(frame: VideoCaptionFrame? = visible, anchored: Boolean = false) {
        val page = VideoRecent.snapshot(cues, frame?.lines.orEmpty(), subtitlePosition(), session.delayMs) ?: return
        study.record(VideoStudyEvent.translationOpen, page.opened.last())
        recentAnchored = anchored
        recent = page
        pauseForStudy()
        clearSelection()
        panel = VideoPanel.Recent
    }
    fun replay(ms: Long, source: String, cue: VideoCue? = null) {
        study.record(VideoStudyEvent.translationReplay, cue, source)
        study.resetCues()
        val target = (ms + session.delayMs).coerceIn(0L, session.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        study.record(VideoStudyEvent.seek, cue, source, target / 1000.0)
        session.playFromPanel(target)
        subtitleTarget = target.takeIf { cue != null }
        panel = null
    }
    fun step(forward: Boolean) {
        discardLookup()
        adjacentPosition(cues, subtitlePosition(), session.delayMs, forward)?.let {
            study.record(VideoStudyEvent.subtitleJump, source = if (forward) "next" else "previous")
            seek(it, "subtitle")
            subtitleTarget = session.position
        }
        lastTouch++
    }
    // Keep launchers registered while DocumentsUI stops and restarts the decoder.
    when (panel) {
        VideoPanel.Options -> VideoOptions(session, movie, cues, ::choose, subtitlePosition(), focusDelay = delaySettings, open = {
            if (it == VideoPanel.Recent) openRecent() else panel = it
        }, cards = {
            session.panel(true)
            session.cancelPanelResume()
            session.save(true)
            panel = null
            onCards()
        }) {
            session.save(true)
            panel = null
        }
        VideoPanel.Transcript -> VideoTranscript(cues, subtitlePosition() - session.delayMs, session.delayMs, options.keep,
            { panel = null }) {
                study.record(VideoStudyEvent.subtitleJump, it, "transcript")
                seek(it.playbackStart(session.delayMs), "transcript")
                subtitleTarget = session.position
                panel = null
            }
        VideoPanel.Recent -> if (recent == null) {
            // The recent snapshot is transient. Restore the saved queue and its
            // running batch directly if the host was recreated above that snapshot.
            LaunchedEffect(Unit) {
                panel = if (savedFromRecent) VideoPanel.Saved else null
                savedFromRecent = false
            }
        } else recent?.let { snapshot ->
            VideoRecentPanel(snapshot, options.furigana, { panel = null }, { replay(it.startMs, "recent", it) }, study, grammar,
                translateButton = if (recentAnchored) translateBounds else null,
                playback = session, onSaved = { savedFromRecent = true })
            if (savedFromRecent) VideoSavedStudyView(state, { savedFromRecent = false }, session, cues) {
                savedFromRecent = false
                replay(it.startMs, "saved", it)
            }
        }
        VideoPanel.Saved -> VideoSavedStudyView(state, { panel = null }, session, cues) {
            replay(it.startMs, "saved", it)
        }
        VideoPanel.History -> VideoTranslationHistory(listOf(movie), { panel = null }, cues, grammar) { index ->
            cues.getOrNull(index)?.let {
                study.record(VideoStudyEvent.translationView, it, "history")
                study.record(VideoStudyEvent.subtitleJump, it, "history")
                seek(it.playbackStart(session.delayMs), "history")
                subtitleTarget = session.position
                panel = null
            }
        }
        VideoPanel.Frame -> VideoFrameReader(session, study) { panel = null }
        VideoPanel.Statistics -> VideoStatistics(movie.id) { panel = null }
        VideoPanel.Report -> VideoProblemReport(session) { panel = null }
        null -> Unit
    }
    subtitleError?.let {
        AlertDialog(onDismissRequest = { subtitleError = null }, text = { Text(stringResource(it)) },
            confirmButton = { TextButton(onClick = { subtitleError = null }) { Text(stringResource(R.string.action_ok)) } })
    }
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

    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(blocked) { if (!blocked) focus.requestFocus() }
    val density = LocalPlatformDensity.current ?: LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().consumeTouchesOutsideCard({ card.holdsLookup }) { touch ->
        val x = touch.x / density.density
        val y = touch.y / density.density
        cardBounds.any { x >= it.x && x <= it.x + it.width && y >= it.y && y <= it.y + it.height }
    }.pointerInput(study) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            study.record(VideoStudyEvent.input, source = "touch")
        }
    }.focusRequester(focus).onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent { key ->
        val event = key.nativeKeyEvent
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
            study.record(VideoStudyEvent.input, source = "keyboard")
        if (lookup && panel == null && event.action == KeyEvent.ACTION_DOWN && event.hasNoModifiers() &&
            (event.keyCode == KeyEvent.KEYCODE_X || event.keyCode == KeyEvent.KEYCODE_ESCAPE)) {
            if (!card.holdsLookup) if (event.keyCode == KeyEvent.KEYCODE_X) openRecent(frozen) else clearSelection()
            true
        } else if (blocked || scrubbing || !focused || event.action != KeyEvent.ACTION_DOWN) false else when (event.keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { toggle("key"); true }
            KeyEvent.KEYCODE_X -> if (event.hasNoModifiers()) { openRecent(); true } else false
            KeyEvent.KEYCODE_B -> if (!event.hasNoModifiers()) false else {
                val index = VideoSubtitles.previousIndex(cues, subtitlePosition() - session.delayMs)
                cues.getOrNull(index)?.let {
                    study.record(VideoStudyEvent.subtitleJump, it, "replay")
                    seek(it.playbackStart(session.delayMs), "replay")
                    subtitleTarget = session.position
                    if (!session.playing) toggle("replay")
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
                if (movie.externalUri != null) TextButton(onClick = reconnect) { Text(stringResource(R.string.video_reconnect)) }
                TextButton(onClick = exit) { Text(stringResource(R.string.video_title), color = Color.White) }
            }
        } else {
            val action = stringResource(if (session.playing) R.string.video_pause else R.string.video_play)
            Box(Modifier.fillMaxSize().semantics {
                if (!blocked && !controls) onClick(label = action) { toggle("accessibility"); true }
            }.pointerInput(blocked) {
                if (!blocked) detectTapGestures(
                    onTap = { toggle("tap") },
                    onDoubleTap = { point -> jump(if (point.x < size.width / 2f) -options.seek else options.seek, "doubleTap") },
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
            if (!blocked && !session.waiting) playFeedback?.let {
                Icon(if (it) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    stringResource(if (it) R.string.video_playing_now else R.string.video_paused_now),
                    Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(start = 12.dp, top = buttonTop).size(34.dp)
                        .background(Color.Black.copy(alpha = .55f), CircleShape).padding(6.dp), tint = Color.White)
            }
            val caption = frozen ?: visible
            val cutout = WindowInsets.displayCutout.asPaddingValues()
            val available = (maxHeight - cutout.calculateTopPadding() - cutout.calculateBottomPadding() - bottom)
                .coerceAtLeast(0.dp)
            val top = minOf(128.dp, (available - 80.dp).coerceAtLeast(0.dp))
            val inset = minOf(options.inset.dp, maxHeight * 0.25f, (available - top - 80.dp).coerceAtLeast(0.dp))
            if (caption != null) key(captionEpoch) {
                VideoCaption(caption, { active ->
                    if (active) pauseForStudy()
                    frozen = if (active) caption else null
                }, Modifier.windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = top, bottom = bottom + inset)
                    .heightIn(max = maxHeight * 0.6f),
                    onLookupResize = ::discardLookup,
                    playback = session, study = study, onRecent = { openRecent(it, anchored = true) },
                    onTranslateBounds = { translateBounds = it }, card = card, grammar = grammar,
                    onPopupBoundsChanged = { cardBounds = it },
                    headerBottomPx = if (controls) headerHeight else 0,
                    fontSize = options.size, showFurigana = options.furigana, boxOpacity = options.opacity, title = movie.title)
            }
            if (!blocked && !scrubbing && tracking && !introExpired) offer?.let { shown ->
                // Keep space for the marker even between cues so the button never moves under a tap.
                val marker = maxOf(76.dp, with(LocalDensity.current) { options.size.sp.toDp() } * 2f + 14.dp)
                val clearance = if (inset >= 76.dp) 16.dp else inset + marker + 12.dp
                if (available >= clearance + 104.dp) {
                    val end = if (available < clearance + buttonTop + 96.dp) 68.dp else 16.dp
                    FilledTonalButton(
                        onClick = {
                            if (!introExpired && shown == offer && session.beforeIntroEnd(shown.target)) {
                                seek(shown.target, "skipIntro")
                                skippedIntro = shown.copy(revision = session.miningRevision)
                            }
                        },
                        modifier = Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(end = end, bottom = bottom + clearance).testTag("video-skip-intro"),
                    ) {
                        Icon(Icons.Rounded.SkipNext, null)
                        Text(stringResource(R.string.video_skip_intro))
                    }
                }
            }
            if (frozen == null) IconButton(
                onClick = {
                    discardLookup()
                    controls = !controls
                    introTouch++ // Also covers keyboard and accessibility clicks.
                    study.record(VideoStudyEvent.gesture, source = if (controls) "controls" else "fullscreen")
                },
                modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = buttonTop, end = 10.dp).size(48.dp)
                    .background(Color.Black.copy(alpha = 0.65f), CircleShape),
            ) {
                Icon(if (controls) Icons.Rounded.Fullscreen else Icons.Rounded.KeyboardArrowDown,
                    stringResource(if (controls) R.string.video_expand else R.string.video_controls), tint = Color.White)
            }
            if (controls) {
                VideoControls(session, movie.title, cues.isNotEmpty(), compact, exit,
                    { discardLookup(); delaySettings = false; panel = VideoPanel.Options },
                    { discardLookup(); delaySettings = true; panel = VideoPanel.Options },
                    if (maxWidth >= 680.dp) ({ clearSelection(); panel = VideoPanel.History }) else null,
                    { clearSelection(); panel = VideoPanel.Transcript },
                    ::step, ::discardLookup, { choose(false) }, { toggle("controls") }, ::seek,
                    onScrubbing = { scrubbing = it },
                    onHeaderHeight = { headerHeight = it })
            } else if (session.duration > 0) {
                LinearProgressIndicator(progress = { (session.position.toFloat() / session.duration.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp).testTag("video-bottom-progress"),
                    color = Color.White, trackColor = Color.White.copy(alpha = 0.25f))
            }
        }
    }

}

/** The picture of whichever player is running, cropped and zoomed as chosen. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoSurface(session: VideoPlayback, modifier: Modifier) {
    var surface by remember(session.software) { mutableStateOf<SurfaceView?>(null) }
    DisposableEffect(session, surface, session.player, session.software) {
        session.surface = surface
        onDispose { session.surface = null }
    }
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
    timing: () -> Unit,
    history: (() -> Unit)?,
    transcript: () -> Unit,
    step: (Boolean) -> Unit,
    discardLookup: () -> Unit,
    add: () -> Unit,
    toggle: () -> Unit,
    seek: (Long, String) -> Unit,
    onScrubbing: (Boolean) -> Unit,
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
            if (hasSubtitles && history != null) IconButton(onClick = history) {
                Icon(Icons.Rounded.History, stringResource(R.string.video_translations_archive))
            }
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
                DisposableEffect(Unit) { onDispose { onScrubbing(false) } }
                val posLabel = stringResource(R.string.video_position)
                Text(videoTime(preview ?: session.position), style = MaterialTheme.typography.labelMedium)
                Slider(value = (preview ?: session.position).toFloat(), valueRange = 0f..session.duration.coerceAtLeast(1).toFloat(),
                    onValueChange = { discardLookup(); onScrubbing(true); preview = it.toLong() },
                    onValueChangeFinished = { preview?.let { seek(it, "slider") }; preview = null; onScrubbing(false) },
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
                    TextButton(onClick = timing, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.widthIn(min = 52.dp).semantics { contentDescription = delayLabel }) {
                        Text(stringResource(R.string.video_delay_value, session.delayMs / 1000f),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
                if (hasSubtitles) IconButton(modifier = Modifier.weight(1f), onClick = { step(false) }) {
                    Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.video_previous))
                }
                IconButton(modifier = Modifier.weight(1f), onClick = { discardLookup(); seek(session.position - 10000L, "back") }) {
                    Icon(Icons.Rounded.Replay10, stringResource(R.string.video_back))
                }
                IconButton(modifier = Modifier.weight(1f), onClick = { discardLookup(); toggle() }) {
                    if (session.playing) Icon(Icons.Rounded.Pause, stringResource(R.string.video_pause), Modifier.size(36.dp))
                    else Icon(Icons.Rounded.PlayArrow, stringResource(R.string.video_play), Modifier.size(36.dp))
                }
                IconButton(modifier = Modifier.weight(1f), onClick = { discardLookup(); seek(session.position + 10000L, "forward") }) {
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

@Composable
private fun ObserveVideoSettings(session: VideoPlayback, study: VideoStudy) {
    val p = session.options
    LaunchedEffect(session, study) {
        var before = emptyMap<VideoStudyEvent, Double>()
        snapshotFlow {
            mapOf(
                VideoStudyEvent.speed to p.speed.toDouble(),
                VideoStudyEvent.delay to session.delayMs / 1000.0,
                VideoStudyEvent.subtitleSize to p.size.toDouble(),
                VideoStudyEvent.subtitleInset to p.inset.toDouble(),
                VideoStudyEvent.subtitleOpacity to p.opacity.toDouble(),
                VideoStudyEvent.audioTrack to p.audioIndex.toDouble(),
                VideoStudyEvent.zoom to p.picture.zoom.toDouble(),
                VideoStudyEvent.furigana to if (p.furigana) 1.0 else 0.0,
                VideoStudyEvent.keepLast to if (p.keep) 1.0 else 0.0,
                VideoStudyEvent.crop to if (p.picture.mode == null) 0.0 else 1.0,
            )
        }.collectLatest { current ->
            if (before.isNotEmpty()) {
                delay(180) // A drag is one adjustment, not one event per pixel.
                for ((event, value) in current) if (before[event] != value) {
                    study.record(event, value = value)
                }
            }
            before = current
        }
    }
}

/** Pausing or touching the player reveals the offer again. Do not key this to the playback clock. */
@Composable
internal fun rememberIntroExpired(playing: Boolean, touch: Int, target: Long?, revision: Long): State<Boolean> {
    val expired = remember(playing, touch, target, revision) { mutableStateOf(false) }
    if (playing && target != null) LaunchedEffect(expired) {
        delay(VideoIntro.OFFER_MS)
        expired.value = true
    }
    return expired
}
