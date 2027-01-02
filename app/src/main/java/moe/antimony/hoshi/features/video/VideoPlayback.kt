package moe.antimony.hoshi.features.video

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.SurfaceView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import moe.antimony.hoshi.features.report.SupportEvent
import moe.antimony.hoshi.features.report.supportLog
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.Locale
import kotlin.math.abs

internal fun videoTime(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s < 3600) String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}

// Live Japanese can be laid out together. Keep notes and lookups paired with their own cue.
internal data class VideoCaptionFrame(val lines: List<VideoCue>) {
    val translations = lines.filterNot { it.translation.isNullOrBlank() }
}

internal fun captionFor(cues: List<VideoCue>, index: List<Int>): VideoCaptionFrame? =
    if (index.isEmpty()) null else VideoCaptionFrame(index.map(cues::get))

internal fun videoResumePosition(position: Long, duration: Long): Long =
    if (duration > 0 && position >= duration - 1000L) 0L else position.coerceAtLeast(0L)

internal fun subtitleOffsetMs(text: String): Long? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
        ?.let { Math.round(it.coerceIn(-600.0, 600.0) * 1000.0) }

// A paused decoder can still report the preceding frame after a seek in either
// direction. Use the requested cue until playback moves past it or the user seeks.
internal fun subtitleCursor(position: Long, target: Long?, playing: Boolean): Long =
    target?.takeIf { position - it in -700L..700L && (!playing || position <= it) } ?: position

internal fun VideoCue.playbackStart(delay: Long): Long = (startMs + delay).coerceAtLeast(0)

internal fun adjacentPosition(cues: List<VideoCue>, position: Long, delay: Long, forward: Boolean): Long? {
    val time = position - delay
    val index = if (forward) VideoSubtitles.nextIndex(cues, time) else VideoSubtitles.previousIndex(cues, time)
    return cues.getOrNull(index)?.playbackStart(delay)
}

private fun Context.videoPreferences() = getSharedPreferences("video-viewer", Context.MODE_PRIVATE)

/** Saved study may show many movies, even while a different episode is playing. */
@Composable
internal fun savedVideoFurigana(movieId: String, player: VideoPlayback?): Boolean {
    if (player != null && player.movie.id == movieId) return player.options.furigana
    val context = LocalContext.current
    return remember(context, movieId) { context.videoPreferences().getBoolean("furigana.$movieId", true) }
}

internal class VideoPreferences(context: Context, private val id: String) {
    private val prefs = context.videoPreferences()
    var keep by mutableStateOf(prefs.getBoolean("keep", true))
    var furigana by mutableStateOf(prefs.getBoolean("furigana.$id", true))
    var size by mutableFloatStateOf(prefs.getFloat("size.$id", 28f))
    var opacity by mutableFloatStateOf(prefs.getFloat("opacity.$id", 0.58f))
    var inset by mutableFloatStateOf(prefs.getFloat("inset.$id", 4f))
    var seek by mutableIntStateOf(prefs.getInt("seek", 5))
    var speed by mutableFloatStateOf(prefs.getFloat("speed.$id", 1f))
    val picture = VideoPicturePreferences(context, id)
    var audioIndex by mutableIntStateOf(prefs.getInt("audio.$id", -1))
    var recentWidth by mutableFloatStateOf(prefs.getFloat("recentWidth", 0f))
        private set

    fun saveRecentWidth(fraction: Float) {
        recentWidth = fraction
        prefs.edit { putFloat("recentWidth", fraction) }
    }

    fun save() {
        picture.save()
        prefs.edit {
            putInt("audio.$id", audioIndex)
            putBoolean("keep", keep)
            putBoolean("furigana.$id", furigana)
            putFloat("size.$id", size)
            putFloat("opacity.$id", opacity)
            putFloat("inset.$id", inset)
            putInt("seek", seek)
            putFloat("speed.$id", speed)
        }
    }
}

/**
 * Keeps a playing video going while the screen is rebuilt for a new window size, fold or theme.
 * Lives as long as the activity's view models, so not across a restarted process.
 */
internal class VideoContinuation {
    private var movieId: String? = null

    fun leave(session: VideoPlayback, rebuilding: Boolean) {
        if (rebuilding && session.wantsToPlay) movieId = session.movie.id
    }

    fun take(id: String): Boolean = (movieId == id).also { movieId = null }
}

/**
 * A theme, font size or language change and a restarted process all rebuild the screen. They must
 * not start a paused video, so only opening one plays by itself, or [VideoContinuation].
 */
@Composable
internal fun rememberVideoPlayback(
    movie: VideoMovie, options: VideoPreferences, continuation: VideoContinuation,
    savePosition: (String, VideoCheckpoint) -> Unit,
): VideoPlayback {
    var opened by rememberSaveable { mutableStateOf(false) }
    val session = remember {
        val goesOn = continuation.take(movie.id)
        VideoPlayback(movie, options, autoplay = goesOn || !opened, savePosition)
    }
    LaunchedEffect(Unit) { opened = true }
    return session
}

/** This session is owned by one visible player route. The codec and surface never survive ON_STOP. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VideoPlayback(
    val movie: VideoMovie,
    val options: VideoPreferences,
    autoplay: Boolean = true,
    private val savePosition: (String, VideoCheckpoint) -> Unit,
) : Player.Listener {
    var software by mutableStateOf<VideoSoftwarePlayer?>(null)
        private set
    private var useSoftware = false
    private var ended = false
    private var blocked = false
    private var restoredAudio = false
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    /** What the player shows. The place to save is decided by [VideoCheckpoints]. */
    var position by mutableLongStateOf(videoResumePosition(movie.positionMs, movie.durationMs))
        private set
    var duration by mutableLongStateOf(movie.durationMs)
        private set
    var delayMs by mutableLongStateOf(movie.delayMs)
    var playing by mutableStateOf(false)
        private set
    /** Media3 keeps playWhenReady set while another app temporarily holds audio focus. */
    private var interrupted by mutableStateOf(false)
    val advancing get() = playing && !waiting && !interrupted
    var waiting by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set
    /** The file ran out of data before its end. */
    var brokeOff by mutableStateOf(false)
        private set
    /** Width by height as the software player shows the picture. 0 until it is known. */
    var pictureAspect by mutableFloatStateOf(0f)
        private set
    var audio by mutableStateOf<List<VideoAudio>>(emptyList())
        private set
    var audioUnavailable by mutableStateOf(false)
        private set
    /** Play intent while opening or switching decoders. A panel can temporarily own it. */
    var startPlaying = autoplay
        private set
    private val awaitingPlayer get() = leaving || (player == null && software == null)
    val wantsToPlay get() = if (awaitingPlayer) startPlaying else playing
    private var resumePanel = false
    private var openingExternal: Job? = null
    var miningRevision by mutableLongStateOf(0)
        private set
    var surface: SurfaceView? = null
    val completed get() = !failed && !brokeOff && (ended || player?.playbackState == Player.STATE_ENDED)
    private var contentEnd: Long? = null
    private var checkpoints = VideoCheckpoints(VideoResume(movie, null))
    private val supply = VideoSupply()
    // Media3 is being replaced. Its clock no longer counts.
    private var leaving = false

    fun start(context: Context, resume: VideoResume) {
        if (player != null || software != null) return
        supportLog.record(SupportEvent.VIDEO_OPEN)
        checkpoints = VideoCheckpoints(resume)
        checkpoints.contentEnd = contentEnd
        duration = resume.movie.durationMs
        position = checkpoints.place
        delayMs = resume.movie.delayMs
        ended = false
        brokeOff = false
        leaving = false
        supply.reset()
        app = context.applicationContext
        failed = false
        interrupted = false
        waiting = true
        if (useSoftware) {
            startSoftware()
            return
        }
        val engine = ExoPlayer.Builder(context,
            DefaultRenderersFactory(context).setEnableDecoderFallback(true)).apply {
                if (movie.externalUri != null) setMediaSourceFactory(videoDriveSource(context, movie.id))
            }.build()
        player = engine
        engine.addListener(this)
        engine.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int,
                bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                if (player === engine && !leaving) supportLog.record(SupportEvent.VIDEO_AUDIO_UNDERRUN)
            }
        })
        engine.setAudioAttributes(AudioAttributes.DEFAULT, true)
        engine.setHandleAudioBecomingNoisy(true)
        engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage("ja")
            // Seiun renders the source track. Never let a default embedded translation overlay it.
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        engine.setMediaItem(MediaItem.fromUri(movie.playbackUri()), position)
        engine.setPlaybackSpeed(options.speed)
        engine.prepare()
        engine.playWhenReady = startPlaying && !blocked
    }

    private fun startSoftware() {
        val context = app ?: return
        miningRevision++
        useSoftware = true
        leaving = false
        position = checkpoints.place
        pictureAspect = 0f
        audio = emptyList()
        waiting = true
        interrupted = false
        playing = startPlaying && !blocked
        if (movie.externalUri == null) {
            attachSoftware(context, playing, null)
            return
        }
        // The document provider can block. VLC needs the descriptor to stay
        // open until the native player releases it, even if the drive goes away.
        openingExternal = CoroutineScope(Dispatchers.Main.immediate).launch {
            var fd: ParcelFileDescriptor? = null
            try {
                withContext(Dispatchers.IO) {
                    context.checkedVideoStream(movie.playbackUri(), movie.id).use {
                        fd = ParcelFileDescriptor.dup(it.fd)
                    }
                }
                if (isActive && fd != null) {
                    attachSoftware(context, startPlaying && !blocked, fd)
                    if (software != null) fd = null
                } else if (isActive) softwareState(false, false, failed = true)
            } catch (_: Exception) {
                if (isActive) softwareState(false, false, failed = true)
            } finally {
                runCatching { fd?.close() }
            }
        }
    }

    private fun attachSoftware(context: Context, autoplay: Boolean, descriptor: ParcelFileDescriptor?) {
        try {
            software = VideoSoftwarePlayer(context, this, autoplay, descriptor)
            // Panel state may have changed while the document provider was opening.
            playing = autoplay
        } catch (_: RuntimeException) {
            softwareState(false, false, failed = true)
        } catch (_: UnsatisfiedLinkError) {
            softwareState(false, false, failed = true)
        }
    }

    // Never release an engine from inside its own event dispatch. A route may be
    // closed before this runs; identity guards prevent starting off-screen audio.
    private fun fallback() {
        val old = player ?: return
        if (leaving) return
        supportLog.record(SupportEvent.VIDEO_FALLBACK)
        leaving = true
        // The audio route can disappear before this post runs or the provider opens.
        startPlaying = !blocked && old.playWhenReady && !interrupted
        old.volume = 0f
        main.post {
            if (old !== player) return@post
            old.removeListener(this)
            player = null
            old.release()
            startSoftware()
        }
    }

    fun softwareState(play: Boolean, buffer: Boolean, failed: Boolean = false, ended: Boolean = false) {
        if (failed && !this.failed) supportLog.record(SupportEvent.VIDEO_FAILED)
        this.failed = failed
        if (play) brokeOff = false
        // Opening a panel pauses again after the end. Play must still know to start over.
        this.ended = ended || this.ended && !play
        val paused = playing && !play
        playing = play
        waiting = buffer
        if (play && !buffer) checkpoints.active = true
        if (paused || ended) {
            save(true)
            checkpoints.active = false
        }
        if (ended) {
            position = checkpoints.place
            brokeOff = !failed && duration > 0L && position < duration
        }
    }

    /** Tells a finished file with a longer stated length from one that broke off. May come after the end. */
    fun contentEndsAt(end: Long?) {
        contentEnd = end
        checkpoints.contentEnd = end
        if (!brokeOff || !checkpoints.sawEverything) return
        save(true)
        position = checkpoints.place
        brokeOff = position < duration
    }

    /** Returns whether the clock could be believed. */
    fun softwareTime(ms: Long, length: Long): Boolean {
        if (length > 0L) duration = length
        // A clock past the end is a glitch. Clamping it would record the video as finished.
        if (ms < 0L || length > 0L && ms > length) return false
        // Nothing moves while paused. After a paused seek, libVLC can go on reporting the start of
        // the file, and the next jump would count from there instead of from the place on screen.
        if (!playing && abs(ms - position) > 500L) return false
        position = ms
        checkpoints.observe(ms)
        return true
    }

    fun softwarePicture(aspect: Float) { pictureAspect = aspect }

    fun softwareAudio(tracks: List<VideoAudio>) {
        audio = tracks
        if (tracks.isNotEmpty()) audioUnavailable = false
    }

    fun speed(value: Float) {
        player?.setPlaybackSpeed(value)
        software?.setSpeed(value)
    }

    fun selectAudio(choice: VideoAudio) {
        miningRevision++
        options.audioIndex = audio.indexOfFirst(choice::isSameTrack)
        if (choice.group == null) {
            software?.selectAudio(choice.id)
            return
        }
        if (!choice.supported) {
            fallback()
            return
        }
        val engine = player ?: return
        val override = TrackSelectionOverride(choice.group.mediaTrackGroup, choice.track)
        engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
            .setOverrideForType(override).build()
    }

    override fun onTracksChanged(tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        audio = groups.flatMap { group -> (0 until group.length).map {
            val format = group.getTrackFormat(it)
            val label = listOfNotNull(format.language, format.label, format.codecs).joinToString(" · ")
            VideoAudio(label, group.isTrackSelected(it), group, it, language = format.language,
                supported = group.isTrackSupported(it))
        } }
        audioUnavailable = audio.isNotEmpty() && audio.none { it.supported }
        if (!restoredAudio && options.audioIndex in audio.indices) {
            restoredAudio = true
            selectAudio(audio[options.audioIndex])
        }
        if (tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO } &&
            (!tracks.isTypeSupported(C.TRACK_TYPE_VIDEO) || needsSoftwareAudio(audio, options.audioIndex))) fallback()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
            supportLog.record(SupportEvent.VIDEO_AUDIO_FOCUS_LOST)
            startPlaying = false
            cancelPanelResume()
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (this.player !== player || leaving) return
        val suppressed = player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        if (interrupted != suppressed) {
            interrupted = suppressed
            if (suppressed) supportLog.record(SupportEvent.VIDEO_AUDIO_INTERRUPTED)
            else if (player.playWhenReady) supportLog.record(SupportEvent.VIDEO_AUDIO_RESUMED)
        }
        // Media3 answers every seek in a file without an index by starting over.
        if (player.cannotSeek() ||
            player.playbackState == Player.STATE_READY && !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
            fallback()
            return
        }
        val wasPlaying = playing
        playing = !failed && player.playWhenReady && player.playbackState != Player.STATE_ENDED
        waiting = !failed && player.playbackState == Player.STATE_BUFFERING
        tick()
        if (player.isPlaying) checkpoints.active = true
        if (wasPlaying && !playing) {
            save(true)
            checkpoints.active = false
        }
        if (player.playbackState == Player.STATE_ENDED) brokeOff = duration > 0L && checkpoints.place < duration
    }

    private fun Player.cannotSeek(): Boolean = !currentTimeline.isEmpty &&
        currentTimeline.getWindow(currentMediaItemIndex, Timeline.Window()).let { !it.isPlaceholder && !it.isSeekable }

    private fun ExoPlayer.output(): Long = listOfNotNull(videoDecoderCounters, audioDecoderCounters).sumOf {
        it.ensureUpdated()
        it.renderedOutputBufferCount.toLong() + it.skippedOutputBufferCount + it.droppedBufferCount
    }

    override fun onPlayerError(error: PlaybackException) {
        supportLog.record(SupportEvent.VIDEO_DECODER_ERROR)
        fallback()
    }

    fun tick() {
        software?.tick()
        val engine = player ?: return
        if (failed || leaving || engine.playbackState == Player.STATE_IDLE) return
        if (engine.duration > 0) duration = engine.duration
        position = engine.currentPosition.coerceAtLeast(0)
        val gap = supply.gap(engine.output(), position)
        if (gap <= VideoSupply.PAUSE_MS) checkpoints.observe(position)
        else if (gap > VideoSupply.MISSING_MS && engine.isPlaying && !checkpoints.sawEverything) fallback()
    }

    fun seek(ms: Long) {
        supportLog.record(SupportEvent.VIDEO_SEEK)
        miningRevision++
        position = ms.coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        player?.let { engine ->
            // Rewinding an ended item must not replay until the user chooses Play.
            if (engine.playbackState == Player.STATE_ENDED) engine.pause()
            engine.seekTo(position)
            supply.reset()
        }
        if (software != null) ended = false
        brokeOff = false
        software?.seek(position)
        checkpoints.seek(position)
        if (!playing || position == 0L) {
            save(true)
            if (!playing) checkpoints.active = false
        }
    }

    fun toggle() {
        supportLog.record(if (playing) SupportEvent.VIDEO_PAUSE_REQUEST else SupportEvent.VIDEO_PLAY_REQUEST)
        software?.let {
            if (playing) it.pause() else {
                // Start over after the end. Where a damaged file broke off, only try again.
                if (ended && !brokeOff) {
                    position = 0L
                    checkpoints.seek(0L)
                }
                it.play()
            }
            return
        }
        val engine = player ?: return
        if (playing) engine.pause() else {
            if (engine.playbackState == Player.STATE_ENDED) seek(if (brokeOff) checkpoints.place else 0L)
            engine.play()
        }
    }

    fun cancelPanelResume() { resumePanel = false }

    /** A tap on the last frame can beat the next UI tick. Never seek back into the opening. */
    fun beforeIntroEnd(target: Long) = !leaving &&
        (!advancing || (player?.currentPosition ?: software?.currentTime ?: position) < target)

    /** Cancel every deferred start, including the gap between releasing Media3 and binding VLC. */
    fun audioOutputLost() {
        supportLog.record(SupportEvent.VIDEO_AUDIO_OUTPUT_LOST)
        startPlaying = false
        cancelPanelResume()
        player?.pause()
        software?.pause()
        if (awaitingPlayer) playing = false
    }

    fun playFromPanel(ms: Long) {
        seek(ms)
        resumePanel = true
    }

    fun panel(open: Boolean) {
        if (open == blocked) return
        blocked = open
        if (open) {
            // A subtitle alert can arrive before start(), or while the provider is opening.
            // Move the intent so cancelling this panel also cancels a deferred start.
            resumePanel = wantsToPlay || (!leaving &&
                player?.let { it.playWhenReady && it.playbackState != Player.STATE_ENDED } == true)
            startPlaying = false
            player?.pause()
            software?.pause()
            if (awaitingPlayer) playing = false
        } else {
            val resume = resumePanel && !failed
            resumePanel = false
            if (!resume) return
            // Never send Play to a retiring Media3 instance or an unopened descriptor.
            if (awaitingPlayer) startPlaying = true else {
                player?.play()
                software?.play()
            }
        }
    }

    fun save(force: Boolean = false) {
        val completed = ended || player?.playbackState == Player.STATE_ENDED
        // tick() and softwareTime() have already judged the clock, so it is not read again here.
        checkpoints.capture(checkpoints.place, duration, delayMs, failed, completed, force)?.let { savePosition(movie.id, it) }
    }

    fun stop() {
        miningRevision++
        surface = null
        openingExternal?.cancel()
        openingExternal = null
        // Do not resume a dismissed lookup or a backgrounded movie when focus returns.
        startPlaying = false
        resumePanel = false
        val engine = player
        if (engine == null && software == null) return
        tick()
        save(true)
        options.save()
        player = null
        app = null
        software?.close()
        software = null
        engine?.removeListener(this)
        engine?.release()
        restoredAudio = false
        playing = false
        audio = emptyList()
    }
}
