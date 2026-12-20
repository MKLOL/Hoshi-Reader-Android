package moe.antimony.hoshi.features.video

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Used only for local files when the platform decoder rejects a track. No second codec is
 * retained while this player is running. Media3 normally handles focus and headphone removal.
 */
internal class VideoSoftwarePlayer(
    private val context: Context,
    private val session: VideoPlayback,
    private val startPlaying: Boolean,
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
    private var pendingSeek: Long? = null
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setOnAudioFocusChangeListener { if (it < 0 && !closed) pause() }
        .build()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !closed) pause()
        }
    }
    private var frames = false
    private var appliedAudio = false
    private var lastSeekAt = 0L
    private var initial = session.position
    private val options = session.options

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        engine.setEventListener { event ->
            if (closed) return@setEventListener
            when (event.type) {
                MediaPlayer.Event.Playing -> {
                    if (!initialized) {
                        initialized = true
                        if (session.external) engine.setSpuTrack(-1)
                        engine.rate = options.speed
                        (pendingSeek ?: initial).takeIf { it > 0 }?.let(::seek)
                    }
                    if (!wantsPlay && !renderStill) engine.pause()
                    session.softwareState(wantsPlay, renderStill)
                }
                MediaPlayer.Event.Vout -> if (event.voutCount > 0) frames = true
                MediaPlayer.Event.TimeChanged -> {
                    // VLC reports Playing before any decoded image is visible. Let the
                    // muted decoder produce the saved frame before pausing a restored view.
                    if (renderStill && frames && engine.time >= initial) {
                        renderStill = false
                        engine.pause()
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
        engine.attachViews(view, null, true, false)
        val media = Media(vlc, Uri.fromFile(session.movie.file))
        try {
            media.setHWDecoderEnabled(false, false)
            if (session.external) media.addOption(":no-spu")
            engine.media = media
        } finally {
            media.release()
        }
        setFill(options.fill)
        if (startPlaying) play()
        else {
            // Decode a still after returning from the background, without playing audio.
            engine.setVolume(0)
            engine.play()
        }
    }

    fun setFill(fill: Boolean) {
        if (closed || !attached) return
        val scale = if (fill) MediaPlayer.ScaleType.SURFACE_FIT_SCREEN else MediaPlayer.ScaleType.SURFACE_BEST_FIT
        if (engine.videoScale != scale) engine.videoScale = scale
    }

    fun setExternal() { if (!closed) engine.setSpuTrack(-1) }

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
        renderStill = false
        wantsPlay = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!wantsPlay) {
            session.softwareState(false, false)
            return
        }
        if (ended) {
            engine.stop()
            initialized = false
            ended = false
            if (pendingSeek == null) pendingSeek = 0L
        }
        engine.setVolume(100)
        engine.play()
        session.softwareState(true, !initialized)
    }

    fun pause() {
        if (closed) return
        wantsPlay = false
        if (attached && engine.isPlaying) engine.pause()
        manager.abandonAudioFocusRequest(focus)
        session.softwareState(false, false)
    }

    fun seek(time: Long) {
        if (closed) return
        pendingSeek = time
        if (ended) {
            initial = time
            // Seeking the completed timeline reopens at the requested cue, still paused.
            engine.stop()
            initialized = false
            ended = false
            wantsPlay = false
            renderStill = true
            engine.setVolume(0)
            engine.play()
            return
        }
        if (!initialized) return
        lastSeekAt = android.os.SystemClock.elapsedRealtime()
        engine.setTime(time, false)
    }

    fun tick() {
        if (closed || !initialized || !attached || ended || renderStill) return
        val time = engine.time
        val target = pendingSeek
        if (target != null && kotlin.math.abs(target - time) > 500 &&
            android.os.SystemClock.elapsedRealtime() - lastSeekAt < 1700) return
        pendingSeek = null
        if (!frames && time > 2500 && engine.videoTracksCount == 0) {
            pause()
            session.softwareState(false, false, failed = true)
            return
        }
        session.softwareTime(time, engine.length)
    }

    fun close() {
        if (closed) return
        closed = true
        context.unregisterReceiver(receiver)
        manager.abandonAudioFocusRequest(focus)
        engine.setEventListener(null)
        if (attached) engine.detachViews()
        releaseWorker.execute {
            engine.stop()
            engine.release()
            vlc.release()
        }
    }

    private companion object {
        val releaseWorker = Executors.newSingleThreadExecutor()
    }
}
