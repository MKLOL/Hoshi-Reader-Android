package moe.antimony.hoshi.features.podcasts

import android.view.KeyEvent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.compose.LifecycleResumeEffect
import moe.antimony.hoshi.features.video.MediaStatistics
import moe.antimony.hoshi.features.video.MediaStudyItem
import moe.antimony.hoshi.features.video.MediaStudyKind
import moe.antimony.hoshi.features.video.VideoCue
import moe.antimony.hoshi.features.video.VideoStudy
import moe.antimony.hoshi.features.video.VideoStudyEvent
import java.security.MessageDigest

/** The lesson and original have separate clocks. Never put a controller's account ID in the journal. */
internal fun PodcastMediaRef.studyId(): String {
    val kind = if (original) "original" else "lesson"
    val identity = "$kind|$account|$episode"
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).toHexString()
}

/** One main-thread clock for the service and both screens. A hidden player keeps earning
 * listening time while it plays, but only a visible player can earn paused study time. */
internal class PodcastStudy(private val create: (MediaStudyItem) -> VideoStudy) {
    private data class Session(val mediaId: String, val id: String, val tracker: VideoStudy)
    private var session by mutableStateOf<Session?>(null)
    val currentId get() = session?.id
    val tracker get() = session?.tracker
    private val mediaId get() = session?.mediaId
    private val screens = mutableMapOf<Any, String?>()
    private var timings = emptyList<VideoCue>()
    private var position = 0L
    private var duration = 0L
    private var rate = 1f
    private var playing = false
    private var waiting = false
    private var ready = false
    private var finished = false
    private var seeking = false
    private val visible get() = screens.values.any { it == null || it == mediaId }

    fun open(id: String, item: MediaStudyItem) {
        close()
        session = Session(id, item.id, create(item.copy(kind = MediaStudyKind.Podcast)))
    }

    fun close() {
        tracker?.finish()
        session = null
        finished = false
        timings = emptyList()
        idle()
        position = 0L
    }

    fun idle() {
        tracker?.suspendTracking()
        ready = false
        playing = false
        waiting = false
        seeking = false
    }

    fun show(owner: Any, id: String?) {
        screens[owner] = id
        val active = tracker ?: return
        // Only resume a finished episode when the user actually reopened study on its transcript.
        if ((ready || (finished && active.hasSession)) && !playing && !waiting && visible) {
            active.sample(position, duration, rate, false, false)
        }
    }

    fun hide(owner: Any) {
        screens.remove(owner)
        if (!visible) {
            if (playing) tracker?.checkpoint() else tracker?.suspendTracking()
        }
    }

    /** Keep only timings for background listening after the transcript leaves composition. */
    fun transcript(id: String, lines: List<PodcastTranscriptLine>) {
        if (mediaId != id) return
        timings = lines.map { VideoCue((it.start * 1000).toLong(), (it.end * 1000).toLong(), "") }
        if (playing) tracker?.sample(position, duration, rate, true, false, cues = cueAt(position), playbackAdvanced = false)
    }

    private fun cueAt(position: Long): List<VideoCue> {
        val index = timings.binarySearchBy(position) { it.startMs }
        val cue = timings.getOrNull(if (index < 0) -index - 2 else index)
        return if (cue != null && position < cue.endMs) listOf(cue) else emptyList()
    }

    fun sample(positionMs: Long, durationMs: Long, speed: Float, isPlaying: Boolean, buffering: Boolean, ended: Boolean) {
        val tracker = this.tracker ?: return
        // Pausing for a lookup can emit another ended callback after a new paused session opened.
        if (ended && finished) return
        finished = ended
        val advanced = !seeking && positionMs > position
        seeking = false
        position = positionMs
        duration = durationMs
        rate = speed
        playing = isPlaying
        waiting = buffering && !ended
        ready = !ended
        if (!ended && !playing && !visible) {
            tracker.suspendTracking(playbackAdvanced = advanced)
            return
        }
        tracker.sample(position, duration, rate, playing, waiting || ended,
            cues = if (playing) cueAt(position) else emptyList(), playbackAdvanced = advanced)
        if (ended) tracker.complete()
    }

    fun transcriptJump(id: String, fromMs: Long, toMs: Long) {
        target(id)?.record(VideoStudyEvent.subtitleJump,
            source = if (toMs < fromMs) "transcriptReplay" else "transcript")
    }

    fun seek(id: String, previousPosition: Long) {
        if (id != mediaId) return
        seeking = true
        tracker?.resetCues()
        tracker?.record(VideoStudyEvent.seek, playbackAdvanced = previousPosition > position)
    }

    fun input(id: String?, source: String) {
        if (visible && (id == null || id == mediaId)) tracker?.record(VideoStudyEvent.input, source = source)
    }

    /** Pin asynchronous lookup results to the clock that received the tap. */
    fun target(id: String): VideoStudy? = tracker?.takeIf { id == mediaId && visible }
}

/** Observe a gesture once, leaving taps, scrolling and keyboard controls to their normal handlers. */
internal fun Modifier.podcastStudyInputs(study: PodcastStudy, mediaId: String?) = pointerInput(study, mediaId) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        study.input(mediaId, "touch")
    }
}.onPreviewKeyEvent { key ->
    val event = key.nativeKeyEvent
    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) study.input(mediaId, "keyboard")
    false
}

// A lazy list can keep its header composed even when the controls are offscreen.
@Composable
internal fun Modifier.podcastPlayerStudy(study: PodcastStudy, covered: Boolean): Modifier {
    var visible by remember { mutableStateOf(false) }
    if (visible && !covered) PodcastStudyControls(study, null)
    return onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }.podcastStudyInputs(study, null)
}

@Composable
internal fun PodcastStudyControls(study: PodcastStudy, mediaId: String?) {
    val owner = remember { Any() }
    LifecycleResumeEffect(study, mediaId) {
        study.show(owner, mediaId)
        onPauseOrDispose { study.hide(owner) }
    }
}

@Composable
internal fun PodcastStatistics(study: PodcastStudy, dismiss: () -> Unit) =
    MediaStatistics(MediaStudyKind.Podcast, study.currentId, dismiss)
