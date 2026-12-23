package moe.antimony.hoshi.features.video

import kotlin.math.abs

/** [known] is false when the saved place could not be read. */
internal data class VideoResume(val movie: VideoMovie, val account: String?, val known: Boolean = true)

internal data class VideoCheckpoint(
    val positionMs: Long,
    val durationMs: Long,
    val delayMs: Long,
    val account: String?,
    val changedAtMs: Long?,
    val flush: Boolean,
)

// A player lands on a frame near the requested time, not exactly on it.
private const val LANDING_MS = 1_000L
// As on iOS: a video that stops further from its end than this is damaged, not finished.
private const val END_MS = 2_000L
private const val SEEK_LIMIT_MS = 15_000L

/**
 * Where the viewer is, for both players. A player's clock alone cannot say that: it shows zero when
 * a file cannot seek or a still picture is being prepared, and repeats a requested time it may never
 * reach. So playback only moves the place on, and going back takes a choice by the viewer.
 */
internal class VideoCheckpoints(resume: VideoResume) {
    private val account = resume.account
    private var last = resume.movie.positionMs
    private var lastFlush = System.currentTimeMillis()

    /** The last place that was seen or chosen. The player starts here, also after a handover. */
    var place = videoResumePosition(resume.movie.positionMs, resume.movie.durationMs)
        private set
    // The place before a seek that has not arrived yet, to return to if it never does.
    private var origin: Long? = null
    private var soughtAt = 0L
    // The old picture kept moving after the seek, so nothing has jumped yet.
    private var ranOn = false
    // Where a damaged file broke off. A choice beyond it counts once it has been seen.
    private var missingFrom: Long? = null
    // What moved the place since the last save.
    private var chosen = false
    private var played = false
    private var known = resume.known

    /** Real playback, as opposed to preparing a picture. */
    var active = false

    /** Where the last picture or sound ends, if that is known to be before the stated length. */
    var contentEnd: Long? = null
    val sawEverything get() = contentEnd?.let { place >= it - END_MS } == true

    fun seek(target: Long, now: Long = System.currentTimeMillis()) {
        val from = origin ?: place
        origin = from.takeIf { abs(target - it) > LANDING_MS }
        place = target
        soughtAt = now
        ranOn = false
        chosen = true
        known = true
    }

    /** Takes the player's clock into account. */
    fun observe(position: Long, now: Long = System.currentTimeMillis()) {
        origin?.let { from ->
            when {
                position == place -> return // The request itself, or a paused picture.
                abs(position - place) < abs(position - from) -> {
                    origin = null
                    place = position
                }
                now - soughtAt < SEEK_LIMIT_MS -> {
                    ranOn = position > from + 3 * LANDING_MS
                    return
                }
                else -> undoSeek()
            }
        }
        if (active && known && position > 0L && position >= place - LANDING_MS) {
            place = position
            played = true
        }
    }

    private fun undoSeek() {
        place = origin ?: return
        origin = null
        chosen = true // The target may have been saved already.
    }

    /** Nothing is left to play. Without a known length there is no telling whether that is the end. */
    private fun finish(duration: Long) {
        if (duration > 0L && (place >= duration - END_MS || sawEverything)) {
            origin = null
            place = duration
            chosen = true
        } else {
            undoSeek()
            if (duration > 0L) missingFrom = place
        }
    }

    fun capture(
        position: Long, duration: Long, delay: Long, failed: Boolean, ended: Boolean,
        force: Boolean, now: Long = System.currentTimeMillis(),
    ): VideoCheckpoint? {
        // Some files cannot seek at all. Leaving soon after a jump must not store its target.
        if (failed || force && ranOn) undoSeek()
        else observe(position.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE), now)
        if (ended && !failed) finish(duration)
        // Leaving or pausing keeps a chosen target that is still loading. A regular save waits for it.
        val settled = origin == null || force && place <= (missingFrom ?: Long.MAX_VALUE)
        val changed = settled && (chosen || played && !failed) && place != last
        if (settled) {
            chosen = false
            played = false
        }
        if (!changed && !force) return null
        // Retain completion for other devices. Only the player maps the final second
        // to the beginning, so finishing and intentionally rewinding stay distinct.
        if (changed) last = place
        val flush = force || now - lastFlush >= 30_000L
        if (flush) lastFlush = now
        return VideoCheckpoint(last, duration, delay, account, now.takeIf { changed }, flush)
    }
}

/**
 * Media3 lets its clock run on to the stated length after a damaged file has nothing more to show.
 * This is how long that has been so: the time since a picture or sound last came out.
 */
internal class VideoSupply {
    private var count = -1L
    private var arrivedAt = 0L

    fun reset() { count = -1L }

    fun gap(count: Long, position: Long): Long {
        if (count != this.count || position < arrivedAt) {
            this.count = count
            arrivedAt = position
        }
        return position - arrivedAt
    }

    companion object {
        /** Quiet still pictures are normal. The place waits for the next one. */
        const val PAUSE_MS = 2_000L
        /** The software player can tell a long still picture from missing data. */
        const val MISSING_MS = 5_000L
    }
}
