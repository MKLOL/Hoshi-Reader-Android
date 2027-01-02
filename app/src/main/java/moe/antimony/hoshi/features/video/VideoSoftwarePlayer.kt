package moe.antimony.hoshi.features.video

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import moe.antimony.hoshi.features.report.SupportEvent
import moe.antimony.hoshi.features.report.supportLog
import java.util.concurrent.Executors
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Used only for local files that Media3 cannot play as wanted. No second codec is retained
 * while this player is running. Media3 normally handles focus and headphone removal.
 */
internal class VideoSoftwarePlayer(
    private val context: Context,
    private val session: VideoPlayback,
    startPlaying: Boolean,
    private val descriptor: ParcelFileDescriptor? = null,
) {
    private val vlc = LibVLC(context, mutableListOf("--android-display-chroma=RV32", "--no-video-title-show", "--no-sub-autodetect-file",
        "--audio-language=ja,jpn", "--no-metadata-network-access"))
    private val engine = MediaPlayer(vlc)
    private val manager = context.getSystemService(AudioManager::class.java)
    private var attached = false
    private var initialized = false
    private var closed = false
    private var ended = false
    private var wantsPlay = startPlaying
    private var renderStill = !startPlaying
    private var stillSince = 0L
    private var pendingSeek: Long? = null
    val settling get() = pendingSeek != null || renderStill || !frames
    val currentTime get() = engine.time
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setOnAudioFocusChangeListener { if (!closed) focusChanged(it) }
        .build()
    private val hold = VideoFocus()
    private var lastAudioSample = 0L
    private var lostAudioBuffers = 0
    private var frames = false
    private var appliedAudio = false
    private var lastSeekAt = 0L
    private var initial = session.position
    private val options = session.options

    init {
        engine.setEventListener { event ->
            if (closed) return@setEventListener
            when (event.type) {
                MediaPlayer.Event.Playing -> {
                    if (!initialized) {
                        initialized = true
                        engine.setSpuTrack(-1)
                        engine.rate = options.speed
                        (pendingSeek ?: initial).takeIf { it > 0 }?.let(::seek)
                    }
                    if (!wantsPlay && !renderStill) engine.pause()
                    session.softwareState(wantsPlay, renderStill)
                }
                MediaPlayer.Event.Vout -> if (event.voutCount > 0) {
                    frames = true
                    engine.currentVideoTrack?.let {
                        shownAspect(it.width, it.height, it.sarNum, it.sarDen, it.orientation)
                    }?.let(session::softwarePicture)
                }
                MediaPlayer.Event.TimeChanged -> {
                    // VLC reports Playing before any decoded image is visible. Let the
                    // muted decoder produce the saved frame before pausing a restored view.
                    // engine.time would only repeat the requested place until it gets there.
                    if (renderStill && frames && event.timeChanged >= initial) {
                        showStill()
                        seek(initial)
                    }
                }
                MediaPlayer.Event.Paused -> session.softwareState(false, false)
                MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected -> updateTracks()
                MediaPlayer.Event.EndReached -> {
                    ended = true
                    pendingSeek = null
                    manager.abandonAudioFocusRequest(focus)
                    session.softwareState(false, false, failed = !frames, ended = true)
                }
                MediaPlayer.Event.EncounteredError -> {
                    manager.abandonAudioFocusRequest(focus)
                    session.softwareState(false, false, failed = true)
                }
            }
        }
    }

    fun bind(view: VLCVideoLayout) {
        if (closed || attached) return
        attached = true
        // The view has the shape of the picture. By default, libVLC expects that of the screen
        // and turns a wide view on an upright phone.
        engine.setUseOrientationFromBounds(true)
        engine.attachViews(view, null, true, false)
        val media = try {
            if (descriptor != null) Media(vlc, descriptor.fileDescriptor) else Media(vlc, session.movie.playbackUri())
        } catch (_: RuntimeException) {
            session.softwareState(false, false, failed = true)
            return
        }
        try {
            // Off also for pictures the platform can decode. With its decoder, libVLC sometimes came back
            // to a paused video with the clock at 0:00, the first picture or none at all. Commit 7cee5dcc
            // turned it on. First, many returns in a row must show the right picture on real phones.
            media.setHWDecoderEnabled(false, false)
            media.addOption(":no-spu")
            engine.media = media
        } finally {
            media.release()
        }
        engine.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
        if (wantsPlay) play()
        // Decode a still after returning from the background, or during a call.
        if (!wantsPlay) playMuted()
    }

    /** Runs the decoder until the picture to show is there. */
    private fun playMuted() {
        renderStill = true
        stillSince = android.os.SystemClock.elapsedRealtime()
        engine.setVolume(0)
        engine.play()
        // After a stop, play() replaces the audio output, which starts at full volume again.
        engine.setVolume(0)
    }

    private fun showStill() {
        renderStill = false
        engine.pause()
    }

    /** The next start creates a new input, which knows nothing of the rate, the place or the audio track. */
    private fun reopen() {
        engine.stop()
        // A new input reads the same descriptor from where the last one left it, at the end.
        descriptor?.let {
            try {
                Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET)
            } catch (_: ErrnoException) {
                // Not every provider hands out a seekable file. libVLC reports it if it cannot read on.
            }
        }
        initialized = false
        appliedAudio = false
        ended = false
    }

    private fun focusChanged(change: Int) {
        when (hold.change(change, wantsPlay)) {
            VideoFocus.Step.Pause -> {
                supportLog.record(SupportEvent.VIDEO_AUDIO_FOCUS_LOST)
                pause()
            }
            VideoFocus.Step.Resume -> {
                play()
                if (wantsPlay) supportLog.record(SupportEvent.VIDEO_AUDIO_RESUMED)
            }
            VideoFocus.Step.Wait -> {
                supportLog.record(SupportEvent.VIDEO_AUDIO_INTERRUPTED)
                suspendPlayback()
            }
            VideoFocus.Step.Nothing -> Unit
        }
    }

    private fun updateTracks() {
        val tracks = engine.audioTracks.orEmpty().filter { it.id >= 0 }
        if (!appliedAudio && options.audioIndex in tracks.indices) {
            appliedAudio = true
            engine.setAudioTrack(tracks[options.audioIndex].id)
        }
        session.softwareAudio(tracks.map { VideoAudio(it.name.orEmpty(), engine.audioTrack == it.id, id = it.id) })
    }

    fun selectAudio(id: Int) {
        engine.setAudioTrack(id)
        updateTracks()
    }

    fun setSpeed(speed: Float) { engine.rate = speed }

    fun play() {
        if (closed || !attached) return
        wantsPlay = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!wantsPlay) {
            session.softwareState(false, renderStill)
            return
        }
        hold.decided()
        renderStill = false
        if (ended) reopen()
        // Playback goes on from the place on screen. Give the clock time to say so.
        pendingSeek = session.position
        lastSeekAt = android.os.SystemClock.elapsedRealtime()
        engine.setVolume(100)
        engine.play()
        session.softwareState(true, !initialized)
    }

    fun pause() {
        if (closed) return
        hold.decided()
        suspendPlayback()
        manager.abandonAudioFocusRequest(focus)
    }

    /** Keeps the audio focus request, so that the end of a call is reported. */
    private fun suspendPlayback() {
        wantsPlay = false
        // The muted decoder stops by itself once the picture is there.
        if (attached && !renderStill && engine.isPlaying) engine.pause()
        session.softwareState(false, renderStill)
    }

    fun seek(time: Long) {
        if (closed) return
        pendingSeek = time
        if (renderStill) initial = time
        if (ended) {
            initial = time
            // Seeking the completed timeline reopens at the requested cue, still paused.
            reopen()
            wantsPlay = false
            playMuted()
            return
        }
        if (!initialized) return
        lastSeekAt = android.os.SystemClock.elapsedRealtime()
        engine.setTime(time, false)
    }

    fun tick() {
        if (closed || !initialized || !attached || ended) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (wantsPlay && now - lastAudioSample >= 1000L) {
            lastAudioSample = now
            // getMedia retains its result. Keep only the counter, never a device or track name.
            engine.media?.let { media ->
                try {
                    val lost = media.stats?.lostAbuffers ?: return@let
                    if (lost > lostAudioBuffers) supportLog.record(SupportEvent.VIDEO_AUDIO_BUFFERS_LOST)
                    lostAudioBuffers = lost
                } finally { media.release() }
            }
        }
        if (renderStill) {
            // The place may be missing in a damaged file. Do not play all of it unseen.
            if (frames && android.os.SystemClock.elapsedRealtime() - stillSince > 10_000) showStill()
            return
        }
        val time = engine.time
        val target = pendingSeek
        if (target != null && kotlin.math.abs(target - time) > 500 &&
            android.os.SystemClock.elapsedRealtime() - lastSeekAt < 1700) return
        if (!frames && time > 2500 && engine.videoTracksCount == 0) {
            pause()
            session.softwareState(false, false, failed = true)
            return
        }
        if (session.softwareTime(time, engine.length)) pendingSeek = null
    }

    fun close() {
        if (closed) return
        closed = true
        manager.abandonAudioFocusRequest(focus)
        engine.setEventListener(null)
        if (attached) engine.detachViews()
        releaseWorker.execute {
            engine.stop()
            engine.release()
            runCatching { descriptor?.close() }
            vlc.release()
        }
    }

    private companion object {
        val releaseWorker = Executors.newSingleThreadExecutor()
    }
}
