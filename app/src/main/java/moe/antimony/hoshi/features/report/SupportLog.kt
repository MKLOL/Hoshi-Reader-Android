package moe.antimony.hoshi.features.report

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Closed event vocabulary only. Never copy Logcat, exception messages, file names or page content. */
internal enum class SupportEvent {
    APP_STARTED, FOREGROUND, BACKGROUND,
    BOOK_OPEN, MANGA_OPEN, PODCAST_TRANSCRIPT,
    VIDEO_OPEN, VIDEO_PLAY_REQUEST, VIDEO_PAUSE_REQUEST, VIDEO_SEEK,
    VIDEO_DECODER_ERROR, VIDEO_FALLBACK, VIDEO_FAILED,
    VIDEO_AUDIO_OUTPUT_LOST, VIDEO_AUDIO_INTERRUPTED, VIDEO_AUDIO_RESUMED,
    VIDEO_AUDIO_FOCUS_LOST, VIDEO_AUDIO_UNDERRUN, VIDEO_AUDIO_BUFFERS_LOST,
    SYNC_STARTED, SYNC_FINISHED, SYNC_PARTIAL, SYNC_CANCELLED, SYNC_FAILED,
    REPORT_OPEN,
}

/** A short process-local trace. No disk writes, wall clock dates or persistent identifiers. */
internal class SupportLog(private var now: () -> Long = System::nanoTime) {
    private val events = ArrayDeque<Pair<Long, SupportEvent>>()

    private val generation = MutableStateFlow(0L)
    val connection = generation.asStateFlow()

    @Synchronized
    fun start(clock: () -> Long) {
        now = clock
        events.clear()
        record(SupportEvent.APP_STARTED)
    }

    /** Invalidate even an already open preview without ever storing an account identifier here. */
    @Synchronized
    fun connectionChanged() {
        events.clear()
        generation.value++
    }

    @Synchronized
    fun record(event: SupportEvent) {
        if (events.size == 48) events.removeFirst()
        events.addLast(now() to event)
    }

    @Synchronized
    fun snapshot(): SupportSnapshot {
        val opened = now()
        val recent = events.mapNotNull { (time, event) ->
            val age = TimeUnit.NANOSECONDS.toSeconds(opened - time)
            if (age in 0 until 900) age to event else null
        }
        return SupportSnapshot(recent + (0L to SupportEvent.REPORT_OPEN), connection)
    }
}

internal val supportLog = SupportLog()

internal class SupportSnapshot(events: List<Pair<Long, SupportEvent>>, private val connection: StateFlow<Long>) {
    private val generation = connection.value
    val current get() = generation == connection.value
    private val lines = events.map { (age, event) -> "T-${age}s ${event.name}" }

    /** Only ASCII diagnostic codes. Count user input separately in Unicode code points. */
    fun block(available: Int): String? {
        val header = "\n\n--- Seiun diagnostics ---"
        var remaining = available - header.length
        var start = lines.size
        while (start > 0) {
            val size = lines[start - 1].length + 1
            if (size > remaining) break
            remaining -= size
            start--
        }
        // A report-open marker alone must not crowd out all available history.
        if (lines.size - start < minOf(2, lines.size)) return null
        return lines.subList(start, lines.size).joinToString("\n", "$header\n")
    }
}
