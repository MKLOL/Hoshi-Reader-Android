package moe.antimony.hoshi.features.podcasts

import kotlinx.coroutines.Job
import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.antimony.hoshi.MainActivity
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.video.MediaStudyItem
import moe.antimony.hoshi.features.video.VideoSeries
import moe.antimony.hoshi.features.video.VideoStudyEvent

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PodcastPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var positionUpdates: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val positions by lazy { getSharedPreferences(PodcastKeys.POSITIONS_PREFS, MODE_PRIVATE) }
    private val repository by lazy { PodcastRepository.getInstance(this) }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this).setSeekBackIncrementMs(15_000).setSeekForwardIncrementMs(15_000)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_LOCAL).build()
        val study = repository.study
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val id = mediaItem?.mediaId
                val ref = id?.let(::parsePodcastMediaId)
                if (mediaItem == null || id == null || ref == null) {
                    study.close()
                    return
                }
                val title = podcastDisplayText(mediaItem.mediaMetadata.title?.toString())
                    ?: getString(R.string.podcasts_stats_recording)
                val label = if (ref.original) R.string.podcasts_stats_original else R.string.podcasts_stats_lesson
                val show = podcastDisplayText(mediaItem.mediaMetadata.artist?.toString())
                study.open(id, MediaStudyItem(ref.studyId(), getString(label, title), show?.let { VideoSeries(it) }))
            }
            override fun onEvents(player: Player, events: Player.Events) {
                sampleStudy(player)
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    player.currentMediaItem?.mediaId?.let { study.target(it)?.record(VideoStudyEvent.pauseRequest) }
                }
            }
            override fun onPlaybackStateChanged(playbackState: Int) { savePosition() }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                positionUpdates?.cancel()
                savePosition()
                if (isPlaying) positionUpdates = scope.launch {
                    while (true) {
                        repeat(10) { delay(500); sampleStudy(player) }
                        savePosition()
                    }
                }
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) newPosition.mediaItem?.mediaId?.let {
                    study.seek(it, oldPosition.positionMs)
                }
                // A seek within the lesson must remember where it landed, not where it left.
                if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) savePosition()
                else oldPosition.mediaItem?.mediaId?.let { positions.edit().putLong(it, oldPosition.positionMs).apply() }
            }
        })
        val activity = PendingIntent.getActivity(this, 902, Intent(this, MainActivity::class.java).putExtra(PodcastKeys.OPEN_EXTRA, true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player).setSessionActivity(activity)
            .setCallback(object : MediaSession.Callback {
                override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
                    val account = repository.account.value
                    val accepted = mediaItems.mapNotNull { item ->
                        val ref = parsePodcastMediaId(item.mediaId)
                        if (account == null || ref == null || ref.account != account) return@mapNotNull null
                        val file = if (ref.original) repository.files.original(account, ref.episode) else repository.files.audio(account, ref.episode)
                        // Accept only the id and display metadata. Always resolve the file ourselves.
                        if (!file.isFile) null
                        else MediaItem.Builder().setMediaId(item.mediaId).setUri(android.net.Uri.fromFile(file))
                            .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(item.mediaMetadata.title)
                                .setArtist(item.mediaMetadata.artist).build()).build()
                    }
                    return Futures.immediateFuture(accepted)
                }
            }).build()
        scope.launch {
            repository.account.collect { account ->
                val currentAccount = player.currentMediaItem?.mediaId?.substringBefore(':')
                if (account == null || (currentAccount != null && currentAccount != account)) {
                    savePosition()
                    player.stop()
                    player.clearMediaItems()
                }
            }
        }
    }

    private fun sampleStudy(player: Player) {
        if (player.currentMediaItem == null) return
        if (player.playbackState == Player.STATE_IDLE) return repository.study.idle()
        repository.study.sample(player.currentPosition, player.duration, player.playbackParameters.speed,
            isPlaying = player.isPlaying, buffering = !player.isPlaying && player.playWhenReady,
            ended = player.playbackState == Player.STATE_ENDED)
    }

    private fun savePosition() {
        val player = session?.player ?: return
        val id = player.currentMediaItem?.mediaId ?: return
        positions.edit().putLong(id, if (player.playbackState == Player.STATE_ENDED) 0 else player.currentPosition).apply()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (controllerInfo.packageName == packageName || controllerInfo.isTrusted) session else null

    override fun onDestroy() {
        savePosition()
        scope.cancel()
        repository.study.close()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
