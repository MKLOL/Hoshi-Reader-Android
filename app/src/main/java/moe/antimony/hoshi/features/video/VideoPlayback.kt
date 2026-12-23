package moe.antimony.hoshi.features.video

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.net.Uri
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import java.util.Locale

internal fun videoTime(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s < 3600) String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}

// Live Japanese can be laid out together. Keep notes paired with their own cue.
internal data class VideoCaptionFrame(val source: VideoCue, val translations: List<VideoCue>)

internal fun captionFor(cues: List<VideoCue>, index: List<Int>): VideoCaptionFrame? {
    if (index.isEmpty()) return null
    val lines = index.map(cues::get)
    val translated = lines.filterNot { it.translation.isNullOrBlank() }
    if (lines.size == 1) return VideoCaptionFrame(lines.first(), translated)
    val readings = mutableListOf<VideoReading>()
    val text = buildString {
        lines.forEach { line ->
            if (isNotEmpty()) append('\n')
            val start = length
            readings += line.readings.map { it.copy(offset = it.offset + start) }
            append(line.text)
        }
    }
    return VideoCaptionFrame(VideoCue(lines.minOf { it.startMs }, lines.maxOf { it.endMs }, text, readings = readings), translated)
}

internal fun videoResumePosition(position: Long, duration: Long): Long =
    if (duration > 0 && position >= duration - 1000L) 0L else position.coerceAtLeast(0L)

internal fun subtitleOffsetMs(text: String): Long? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
        ?.let { Math.round(it.coerceIn(-600.0, 600.0) * 1000.0) }

internal fun adjacentPosition(cues: List<VideoCue>, position: Long, delay: Long, forward: Boolean): Long? {
    val time = position - delay
    val cue = if (forward) cues.firstOrNull { it.startMs > time + 100 }
        else cues.lastOrNull { it.startMs < time - 400 }
    return cue?.let { (it.startMs + delay + 20).coerceAtLeast(0) }
}

internal class VideoPreferences(context: Context, private val id: String) {
    private val prefs = context.getSharedPreferences("video-viewer", Context.MODE_PRIVATE)
    var keep by mutableStateOf(prefs.getBoolean("keep", true))
    var furigana by mutableStateOf(prefs.getBoolean("furigana.$id", true))
    var size by mutableFloatStateOf(prefs.getFloat("size.$id", 28f))
    var opacity by mutableFloatStateOf(prefs.getFloat("opacity.$id", 0.58f))
    var inset by mutableFloatStateOf(prefs.getFloat("inset.$id", 16f))
    var seek by mutableIntStateOf(prefs.getInt("seek", 10))
    var speed by mutableFloatStateOf(prefs.getFloat("speed.$id", 1f))
    val picture = VideoPicturePreferences(context, id)
    var audioIndex by mutableIntStateOf(prefs.getInt("audio.$id", -1))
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

internal data class VideoAudio(val name: String, val selected: Boolean,
    val group: Tracks.Group? = null, val track: Int = 0, val id: Int = -1)

internal data class VideoResume(val movie: VideoMovie, val account: String?)

internal data class VideoCheckpoint(
    val positionMs: Long,
    val durationMs: Long,
    val delayMs: Long,
    val account: String?,
    val changedAtMs: Long?,
    val flush: Boolean,
)

/** Pure checkpoint policy shared by Media3 and the software fallback. A paused
 * surface may report zero while it is preparing a still image. Only real playback,
 * a completed episode, or an explicit seek can create a new position timestamp. */
internal class VideoCheckpoints(resume: VideoResume) {
    private val account = resume.account
    private var last = resume.movie.positionMs
    private var lastFlush = System.currentTimeMillis()
    var active = false
    var seeking = false

    fun capture(
        position: Long, duration: Long, delay: Long, failed: Boolean, ended: Boolean,
        force: Boolean, now: Long = System.currentTimeMillis(),
    ): VideoCheckpoint? {
        // Retain completion for other devices. Only the player maps the final second
        // to the beginning, so finishing and intentionally rewinding stay distinct.
        val next = if (ended && duration > 0) duration
            else position.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val changed = !failed && (seeking || ended || active && position > 0) && next != last
        seeking = false
        if (!changed && !force) return null
        if (changed) last = next
        val flush = force || now - lastFlush >= 30_000L
        if (flush) lastFlush = now
        return VideoCheckpoint(last, duration, delay, account, now.takeIf { changed }, flush)
    }
}

/** This session is owned by one visible player route. The codec and surface never survive ON_STOP. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VideoPlayback(
    val movie: VideoMovie,
    val options: VideoPreferences,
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
    var position by mutableLongStateOf(videoResumePosition(movie.positionMs, movie.durationMs))
        private set
    var duration by mutableLongStateOf(movie.durationMs)
        private set
    var delayMs by mutableLongStateOf(movie.delayMs)
    var playing by mutableStateOf(false)
        private set
    var waiting by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set
    var audio by mutableStateOf<List<VideoAudio>>(emptyList())
        private set
    var audioUnavailable by mutableStateOf(false)
        private set
    private var startPlaying = true
    private var resumePanel = false
    private var checkpoints = VideoCheckpoints(VideoResume(movie, null))

    fun start(context: Context, resume: VideoResume) {
        if (player != null || software != null) return
        checkpoints = VideoCheckpoints(resume)
        duration = resume.movie.durationMs
        position = videoResumePosition(resume.movie.positionMs, duration)
        delayMs = resume.movie.delayMs
        ended = false
        app = context.applicationContext
        failed = false
        waiting = true
        if (useSoftware) {
            startSoftware(startPlaying && !blocked)
            return
        }
        val engine = ExoPlayer.Builder(context,
            DefaultRenderersFactory(context).setEnableDecoderFallback(true)).build()
        player = engine
        engine.addListener(this)
        engine.setAudioAttributes(AudioAttributes.DEFAULT, true)
        engine.setHandleAudioBecomingNoisy(true)
        engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage("ja")
            // Seiun renders the source track. Never let a default embedded translation overlay it.
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        engine.setMediaItem(MediaItem.fromUri(Uri.fromFile(movie.file)), position)
        engine.setPlaybackSpeed(options.speed)
        engine.prepare()
        engine.playWhenReady = startPlaying && !blocked
    }

    private fun startSoftware(autoplay: Boolean) {
        val context = app ?: return
        useSoftware = true
        audio = emptyList()
        waiting = true
        playing = autoplay
        try {
            software = VideoSoftwarePlayer(context, this, autoplay)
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
        val autoplay = old.playWhenReady
        main.post {
            if (old !== player) return@post
            old.removeListener(this)
            player = null
            old.release()
            startSoftware(autoplay && !blocked)
        }
    }

    fun softwareState(play: Boolean, buffer: Boolean, failed: Boolean = false, ended: Boolean = false) {
        this.failed = failed
        this.ended = ended
        if (ended) position = duration
        val paused = playing && !play
        playing = play
        waiting = buffer
        if (play && !buffer) checkpoints.active = true
        if (paused || ended) {
            save(true)
            checkpoints.active = false
        }
    }

    fun softwareTime(ms: Long, length: Long) {
        if (length > 0L) duration = length
        if (ms >= 0L) position = ms
    }

    fun softwareAudio(tracks: List<VideoAudio>) {
        audio = tracks
        if (tracks.isNotEmpty()) audioUnavailable = false
    }

    fun speed(value: Float) {
        player?.setPlaybackSpeed(value)
        software?.setSpeed(value)
    }

    fun selectAudio(choice: VideoAudio) {
        options.audioIndex = audio.indexOf(choice)
        if (choice.group == null) {
            software?.selectAudio(choice.id)
            return
        }
        val engine = player ?: return
        val override = TrackSelectionOverride(choice.group.mediaTrackGroup, choice.track)
        engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon()
            .setOverrideForType(override).build()
    }

    override fun onTracksChanged(tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        audio = groups.flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it) }
            .map {
                val format = group.getTrackFormat(it)
                val label = listOfNotNull(format.language, format.label, format.codecs).joinToString(" · ")
                VideoAudio(label, group.isTrackSelected(it), group, it)
            } }
        audioUnavailable = groups.isNotEmpty() && audio.isEmpty()
        if (!restoredAudio && options.audioIndex in audio.indices) {
            restoredAudio = true
            selectAudio(audio[options.audioIndex])
        }
        if (tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO } &&
            (!tracks.isTypeSupported(C.TRACK_TYPE_VIDEO) || audioUnavailable)) fallback()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (this.player !== player) return
        if (player.playbackState == Player.STATE_READY && !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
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
    }

    override fun onPlayerError(error: PlaybackException) {
        fallback()
    }

    fun tick() {
        software?.tick()
        val engine = player ?: return
        if (failed || engine.playbackState == Player.STATE_IDLE) return
        if (engine.duration > 0) duration = engine.duration
        position = engine.currentPosition.coerceAtLeast(0)
    }

    fun seek(ms: Long) {
        position = ms.coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        player?.let { engine ->
            // Rewinding an ended item must not replay until the user chooses Play.
            if (engine.playbackState == Player.STATE_ENDED) engine.pause()
            engine.seekTo(position)
        }
        if (software != null) ended = false
        software?.seek(position)
        checkpoints.seeking = true
        if (!playing || position == 0L) {
            save(true)
            if (!playing) checkpoints.active = false
        }
    }

    fun toggle() {
        software?.let {
            if (playing) it.pause() else it.play()
            return
        }
        val engine = player ?: return
        if (playing) engine.pause() else {
            if (engine.playbackState == Player.STATE_ENDED) seek(0)
            engine.play()
        }
    }

    fun cancelPanelResume() { resumePanel = false }

    fun panel(open: Boolean) {
        if (open == blocked) return
        blocked = open
        if (open) {
            resumePanel = playing || (player?.let { it.playWhenReady && it.playbackState != Player.STATE_ENDED } == true)
            player?.pause()
            software?.pause()
        } else {
            if (resumePanel && !failed) {
                player?.play()
                software?.play()
            }
            resumePanel = false
        }
    }

    fun save(force: Boolean = false) {
        val completed = ended || player?.playbackState == Player.STATE_ENDED
        checkpoints.capture(position, duration, delayMs, failed, completed, force)?.let { savePosition(movie.id, it) }
    }

    fun stop() {
        val engine = player
        if (engine == null && software == null) return
        // Do not resume a dismissed lookup or a backgrounded movie when focus returns.
        startPlaying = false
        resumePanel = false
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
