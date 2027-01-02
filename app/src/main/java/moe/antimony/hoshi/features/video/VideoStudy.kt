package moe.antimony.hoshi.features.video

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Stable JSON Lines event names, shared with the iOS player. */
internal enum class VideoStudyEvent {
    start, playing, paused, waiting, suspend, resume, close, completed, playbackError,
    input, playRequest, pauseRequest, seek, subtitleJump, cue, trackChanged,
    speed, delay, furigana, keepLast, zoom, crop, subtitleSize, subtitleInset, subtitleOpacity, audioTrack,
    wordTap, lookupResult, dictionaryTap, popupDismiss, pronunciation,
    translationOpen, translationView, translationRequest, translationSaved, translationResult, translationHistory,
    translationReplay, subtitleList, frameTranslation, frameSelection, panel, gesture,
    cardAttempt, cardSent, cardFailure;

    fun renewsFocus(source: String?): Boolean = when (this) {
        input, wordTap, dictionaryTap, translationOpen, translationReplay, cardAttempt,
        subtitleJump, seek, frameSelection -> true
        pronunciation -> source == "button"
        else -> false
    }
}

@Serializable
internal data class VideoStudyMetrics(
    var watchedMs: Long = 0,
    var pausedMs: Long = 0,
    var focusedMs: Long = 0,
    var wordTaps: Long = 0,
    var lookups: Long = 0,
    var translations: Long = 0,
    var cues: Long = 0,
    var pauses: Long = 0,
    var inputs: Long = 0,
    var seeks: Long = 0,
    var replays: Long = 0,
    var completions: Long = 0,
    var cards: Long = 0,
    var frames: Long = 0,
    var linesSaved: Long = 0,
    var translationRequests: Long = 0,
) {
    val elapsedMs get() = watchedMs + pausedMs

    fun count(kind: VideoStudyEvent, source: String?, value: Double?, medium: MediaStudyKind) {
        when (kind) {
            VideoStudyEvent.pauseRequest -> pauses++
            VideoStudyEvent.wordTap -> wordTaps++
            VideoStudyEvent.lookupResult -> if (value == 1.0) lookups++
            VideoStudyEvent.translationView -> translations++
            VideoStudyEvent.translationRequest -> translationRequests++
            VideoStudyEvent.translationSaved -> if (value != null && value in 1.0..1_000_000.0 && value % 1 == 0.0) linesSaved += value.toLong()
            VideoStudyEvent.frameTranslation, VideoStudyEvent.frameSelection -> frames++
            VideoStudyEvent.cue -> cues++
            VideoStudyEvent.input -> inputs++
            VideoStudyEvent.seek -> seeks++
            VideoStudyEvent.translationReplay -> replays++
            VideoStudyEvent.subtitleJump -> when (source) {
                "previous", "replay", "keyboardPrevious", "transcriptReplay" -> replays++
                "transcript" -> if (medium == MediaStudyKind.Video) replays++
            }
            VideoStudyEvent.completed -> completions++
            VideoStudyEvent.cardSent -> cards++
            else -> Unit
        }
    }

    operator fun plusAssign(other: VideoStudyMetrics) {
        watchedMs += other.watchedMs
        pausedMs += other.pausedMs
        focusedMs += other.focusedMs
        wordTaps += other.wordTaps
        lookups += other.lookups
        translations += other.translations
        cues += other.cues
        pauses += other.pauses
        inputs += other.inputs
        seeks += other.seeks
        replays += other.replays
        completions += other.completions
        cards += other.cards
        frames += other.frames
        linesSaved += other.linesSaved
        translationRequests += other.translationRequests
    }
}

@Serializable
internal data class VideoStudyHour(
    /** Local epoch day * 24 + hour. Preserve the actual instant for travel and repeated DST hours. */
    val key: Long, val startMs: Long, var watchedMs: Long,
)

@Serializable
internal data class VideoStudySession(
    val id: String,
    val movieId: String,
    val title: String,
    val show: String?,
    val season: Int?,
    val episode: Int?,
    val startedMs: Long,
    val endedMs: Long,
    val startPositionMs: Long,
    val positionMs: Long,
    val durationMs: Long,
    val metrics: VideoStudyMetrics,
    val hours: List<VideoStudyHour>,
)

@Serializable
internal data class VideoStudyAction(
    val kind: VideoStudyEvent,
    val atMs: Long,
    val positionMs: Long,
    val speed: Float,
    val watchedMs: Long,
    val pausedMs: Long,
    val focusedMs: Long,
    val source: String? = null,
    val value: Double? = null,
    val cueStartMs: Long? = null,
    val cueEndMs: Long? = null,
)

internal data class VideoStudyBatch(
    val session: VideoStudySession,
    val actions: List<VideoStudyAction>,
    val hourly: Map<Long, VideoStudyMetrics>,
    val revision: Long,
)

@Composable
internal fun rememberVideoStudy(movie: VideoMovie): VideoStudy {
    val app = LocalContext.current.applicationContext
    val study = remember(movie.id, app) {
        val store = VideoStudyStore.get(app)
        VideoStudy(movie, store::enqueue, { store.revision })
    }
    DisposableEffect(study) { onDispose { study.finish() } }
    return study
}

/** Only the display metadata belongs in either journal. */
internal data class MediaStudyItem(
    val id: String, val title: String, val series: VideoSeries? = null,
    val kind: MediaStudyKind = MediaStudyKind.Video,
)

/**
 * Driven by one player (movie or podcast) on the main thread.
 * The UI thread never performs I/O. Record only timings, controls and numeric
 * attributes, never caption bodies, tapped words, provider settings or file URIs.
 */
internal class VideoStudy(
    private val movie: MediaStudyItem,
    private val write: (VideoStudyBatch) -> Unit,
    private val currentRevision: () -> Long = { 0L },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val sessionId: () -> String = { UUID.randomUUID().toString() },
) {
    constructor(
        movie: VideoMovie,
        write: (VideoStudyBatch) -> Unit,
        currentRevision: () -> Long = { 0L },
        clock: () -> Long = SystemClock::elapsedRealtime,
        wallClock: () -> Long = System::currentTimeMillis,
        zone: () -> ZoneId = ZoneId::systemDefault,
        sessionId: () -> String = { UUID.randomUUID().toString() },
    ) : this(MediaStudyItem(movie.id, movie.title, movie.series), write, currentRevision, clock, wallClock, zone, sessionId)

    private var revision = currentRevision()
    private var session: VideoStudySession? = null
    val hasSession get() = session != null
    private var phase = VideoStudyEvent.suspend
    private var completed = false
    private var position = 0L
    private var duration = 0L
    private var speed = 1f
    private var lastTick = 0L
    private var lastActivity = 0L
    private var lastWrite = 0L
    private var lastHourStart = 0L
    private var nextHour = 0L
    private var hourKey = 0L
    private var hourZone: ZoneId? = null
    private val heard = mutableSetOf<VideoCue>()
    private val hours = mutableListOf<VideoStudyHour>()
    private val pending = mutableListOf<VideoStudyAction>()
    private val hourly = mutableMapOf<Long, VideoStudyMetrics>()

    fun sample(
        positionMs: Long,
        durationMs: Long,
        speed: Float,
        playing: Boolean,
        waiting: Boolean,
        cues: List<VideoCue> = emptyList(),
        delayMs: Long = 0,
        playbackAdvanced: Boolean = true,
    ) {
        // An open player can outlive clearing or toggling history. Never write its old session back.
        checkRevision()
        if (completed && !playing) return
        val next = when {
            waiting -> VideoStudyEvent.waiting
            playing -> VideoStudyEvent.playing
            else -> VideoStudyEvent.paused
        }
        val now = clock()
        val wall = wallClock()
        val starting = session == null
        if (starting) {
            if (waiting) return
            completed = false
            lastTick = now
            lastActivity = now
            val series = movie.series
            session = VideoStudySession(
                sessionId(), movie.id, movie.title, series?.show, series?.season, series?.episode,
                wall, wall, positionMs.coerceAtLeast(0), positionMs.coerceAtLeast(0), durationMs.coerceAtLeast(0),
                VideoStudyMetrics(), emptyList(),
            )
            duration = 0
        }
        settle(now, wall, playbackAdvanced)
        position = positionMs.coerceAtLeast(0)
        if (durationMs > 0) duration = durationMs
        this.speed = speed.takeIf { it.isFinite() && it > 0 } ?: 1f
        if (starting) append(VideoStudyEvent.start, wall)
        else if (phase == VideoStudyEvent.suspend) append(VideoStudyEvent.resume, wall)
        if (next != phase) {
            phase = next
            if (next == VideoStudyEvent.paused) lastActivity = now
            append(next, wall)
        }
        if (next == VideoStudyEvent.playing) {
            val time = position - delayMs
            // Ignore lingering lines and don't recount a cue at each tick.
            heard.removeAll { time !in it.startMs until it.endMs || it !in cues }
            for (cue in cues) {
                if (time in cue.startMs until cue.endMs && heard.add(cue)) {
                    append(VideoStudyEvent.cue, wall, cue)
                }
            }
        }
        if (starting || now - lastWrite >= 15_000 || pending.size >= 64) flush(now, wall)
    }

    fun resetCues() = heard.clear()

    fun checkpoint() {
        checkRevision()
        // Opening statistics must not grant listening time before the next confirmed sample.
        flush(clock(), wallClock())
    }

    fun record(
        kind: VideoStudyEvent, cue: VideoCue? = null, source: String? = null, value: Double? = null,
        playbackAdvanced: Boolean = true,
    ) {
        checkRevision()
        val podcastJump = movie.kind == MediaStudyKind.Podcast &&
            (kind == VideoStudyEvent.subtitleJump || kind == VideoStudyEvent.seek)
        if (completed && (podcastJump || kind in listOf(VideoStudyEvent.wordTap, VideoStudyEvent.translationOpen,
                VideoStudyEvent.subtitleList, VideoStudyEvent.frameSelection, VideoStudyEvent.translationHistory))) {
            completed = false
            sample(position, duration, speed, playing = false, waiting = false)
        }
        if (session == null || phase == VideoStudyEvent.suspend &&
            kind != VideoStudyEvent.cardSent && kind != VideoStudyEvent.cardFailure) return
        val now = clock()
        val wall = wallClock()
        settle(now, wall, playbackAdvanced)
        if (kind.renewsFocus(source)) lastActivity = now
        append(kind, wall, cue, source, value?.takeIf(Double::isFinite))
        if (pending.size >= 64 || phase == VideoStudyEvent.suspend) flush(now, wall)
    }

    fun suspendTracking(playbackAdvanced: Boolean = true) {
        checkRevision()
        if (session == null || phase == VideoStudyEvent.suspend) return
        val now = clock()
        val wall = wallClock()
        settle(now, wall, playbackAdvanced)
        phase = VideoStudyEvent.suspend
        append(phase, wall)
        flush(now, wall)
    }

    fun complete() {
        if (!completed) {
            end(VideoStudyEvent.completed)
            completed = true
        }
    }

    fun finish() = end(VideoStudyEvent.close)

    private fun end(kind: VideoStudyEvent) {
        checkRevision()
        if (session == null) return
        val now = clock()
        val wall = wallClock()
        settle(now, wall)
        append(kind, wall)
        flush(now, wall)
        reset()
    }

    private fun checkRevision() {
        val current = currentRevision()
        if (current == revision) return
        // The writer discards stale session detail, retaining only the hourly increments.
        flush(clock(), wallClock())
        reset()
        revision = current
    }

    private fun reset() {
        session = null
        phase = VideoStudyEvent.suspend
        resetCues()
        hours.clear()
    }

    private fun hourAt(wall: Long): Long {
        val currentZone = zone()
        if (hourZone != currentZone || wall < lastHourStart || wall >= nextHour) {
            hourZone = currentZone
            val instant = Instant.ofEpochMilli(wall)
            val time = instant.atZone(currentZone)
            val hour = time.toOffsetDateTime().withMinute(0).withSecond(0).withNano(0).toInstant()
            // A half-hour DST transition can shorten either end of a local hour.
            val rules = currentZone.rules
            lastHourStart = if (rules.getOffset(hour) == time.offset) hour.toEpochMilli()
                else rules.previousTransition(instant.plusMillis(1))?.instant?.toEpochMilli() ?: wall
            nextHour = minOf(hour.toEpochMilli() + 3_600_000,
                rules.nextTransition(instant)?.instant?.toEpochMilli() ?: Long.MAX_VALUE)
            hourKey = time.toLocalDate().toEpochDay() * 24 + time.hour
        }
        return hourKey
    }

    private fun bucket(wall: Long) = hourly.getOrPut(hourAt(wall)) { VideoStudyMetrics() }

    private fun settle(now: Long, wall: Long, playbackAdvanced: Boolean = true) {
        val metrics = session?.metrics ?: return
        val was = lastTick
        lastTick = now
        if (now <= was) return
        when (phase) {
            VideoStudyEvent.playing -> {
                if (!playbackAdvanced) return
                // A stalled UI cannot turn one displayed frame into minutes watched.
                val elapsed = minOf(1_000L, now - was)
                metrics.watchedMs += elapsed
                metrics.focusedMs += elapsed
                var at = wall - elapsed
                while (at < wall) {
                    val hour = hourAt(at)
                    val delta = minOf(wall, maxOf(at + 1, nextHour)) - at
                    val day = hourly.getOrPut(hour) { VideoStudyMetrics() }
                    day.watchedMs += delta
                    day.focusedMs += delta
                    val previous = hours.lastOrNull()
                    if (previous?.startMs == lastHourStart && previous.key == hour) previous.watchedMs += delta
                    else hours += VideoStudyHour(hour, lastHourStart, delta)
                    at += delta
                }
            }
            VideoStudyEvent.paused -> {
                val elapsed = now - was
                val focused = (lastActivity + 15_000 - was).coerceIn(0, elapsed)
                metrics.pausedMs += elapsed
                metrics.focusedMs += focused
                // All foreground pause time counts for the episode. Split hours
                // using the wall clock; only the live focus window earns study time.
                var at = wall - elapsed
                val focusEnd = at + focused
                while (at < wall) {
                    val day = bucket(at)
                    val delta = minOf(wall, maxOf(at + 1, nextHour)) - at
                    day.pausedMs += delta
                    day.focusedMs += (focusEnd - at).coerceIn(0, delta)
                    at += delta
                }
            }
            else -> Unit
        }
    }

    private fun append(kind: VideoStudyEvent, wall: Long, cue: VideoCue? = null, source: String? = null, value: Double? = null) {
        val metrics = session?.metrics ?: return
        metrics.count(kind, source, value, movie.kind)
        bucket(wall).count(kind, source, value, movie.kind)
        val label = source?.takeIf { it.length <= 40 && it.all { c ->
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
        } }
        pending += VideoStudyAction(kind, wall, position, speed, metrics.watchedMs,
            metrics.pausedMs, metrics.focusedMs, label, value, cue?.startMs, cue?.endMs)
    }

    private fun flush(now: Long, wall: Long) {
        val state = session ?: return
        lastWrite = now
        if (hourly.isEmpty() && pending.isEmpty()) return
        val snapshot = state.copy(endedMs = wall, positionMs = position, durationMs = duration,
            metrics = state.metrics.copy(), hours = hours.map { it.copy() })
        write(VideoStudyBatch(snapshot, pending.toList(), hourly.toMap(), revision))
        pending.clear()
        hourly.clear()
    }
}
