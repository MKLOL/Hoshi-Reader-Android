package moe.antimony.hoshi.features.video

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Writer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import moe.antimony.hoshi.features.statistics.streakDate
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal enum class MediaStudyKind(val key: String) { Video("video"), Podcast("podcast") }

/** Resolve each local reset independently. A study day can be shorter or longer than 24 hours. */
internal fun mediaReset(date: LocalDate, hour: Int, zone: ZoneId): Instant {
    val local = date.atTime(hour.coerceIn(0, 23), 0)
    val gap = zone.rules.getTransition(local)?.takeIf { it.isGap }
    return gap?.instant ?: local.atZone(zone).toInstant()
}

internal data class VideoStudyEpisode(
    val latest: VideoStudySession,
    val sessions: List<VideoStudySession>,
    val metrics: VideoStudyMetrics,
    val firstFinishMs: Long?,
)

internal data class VideoStudyStreak(val current: Int, val longest: Int, val daysMet: Int)

@Serializable
internal data class VideoStudyDay(
    /** Older journals kept only a calendar-day total. Preserve it even when detailed history was cleared. */
    val metrics: VideoStudyMetrics,
    val goal: Int,
    val byHour: Map<Int, VideoStudyMetrics> = emptyMap(),
)

/** Split only the part of a legacy total proved by retained episode hours. Newer hourly
 * counts can overlap those sessions, so subtract those first. No episode identity is retained. */
internal fun recoverVideoHours(
    days: Map<LocalDate, VideoStudyDay>, sessions: List<VideoStudySession>,
): Map<LocalDate, VideoStudyDay> {
    if (sessions.isEmpty() || days.values.none { it.metrics.watchedMs > 0 }) return days
    val watched = mutableMapOf<Long, Long>()
    for (session in sessions) for ((key, _, ms) in session.hours) {
        watched[key] = watched.getOrDefault(key, 0L) + ms
    }
    return days.mapValues { (date, day) ->
        if (day.metrics.watchedMs <= 0) return@mapValues day
        val old = day.metrics.copy()
        val hours = day.byHour.toMutableMap()
        for (hour in 0..23) {
            val total = watched[date.toEpochDay() * 24 + hour] ?: continue
            val known = hours[hour] ?: VideoStudyMetrics()
            val moved = (total - known.watchedMs).coerceIn(0L, old.watchedMs)
            if (moved == 0L) continue
            val focus = minOf(moved, old.focusedMs)
            old.watchedMs -= moved
            old.focusedMs -= focus
            hours[hour] = known.copy(watchedMs = known.watchedMs + moved, focusedMs = known.focusedMs + focus)
        }
        day.copy(metrics = old, byHour = hours)
    }
}

/** Reproject hourly counts when the reader changes the streak boundary, without rewriting history. */
internal fun videoStudyDays(
    days: Map<LocalDate, VideoStudyDay>, resetHour: Int, sessions: List<VideoStudySession> = emptyList(),
): Map<LocalDate, VideoStudyDay> {
    val projected = mutableMapOf<LocalDate, VideoStudyDay>()
    for ((date, day) in recoverVideoHours(days, sessions)) {
        fun add(target: LocalDate, counts: VideoStudyMetrics) {
            val bucket = projected.getOrPut(target) { VideoStudyDay(VideoStudyMetrics(), days[target]?.goal ?: day.goal) }
            bucket.metrics += counts
        }
        if (day.metrics != VideoStudyMetrics()) add(date, day.metrics)
        for ((hour, counts) in day.byHour) add(if (hour < resetHour) date.minusDays(1) else date, counts)
    }
    return projected
}

internal data class VideoDashboard(
    val today: LocalDate,
    val days: Map<LocalDate, VideoStudyDay>,
    val totals: VideoStudyMetrics,
    val goal: Int,
    val streak: VideoStudyStreak,
    val episodes: List<VideoStudyEpisode>,
    val recording: Boolean,
    val bytes: Long,
    val incomplete: Boolean,
    val resetHour: Int = 0,
    val zone: ZoneId = ZoneId.systemDefault(),
    val kind: MediaStudyKind = MediaStudyKind.Video,
    val historyUnavailable: Boolean = false,
    val version: Long = 0,
) {
    /** Daily totals keep the local date where they were earned. The timeline shows
     * actual playback instants in the current zone, including a repeated hour. */
    fun timeline(): Map<String, LongArray> {
        val start = mediaReset(today, resetHour, zone).toEpochMilli()
        val end = mediaReset(today.plusDays(1), resetHour, zone).toEpochMilli()
        val rows = mutableMapOf<String, LongArray>()
        for (episode in episodes) for (session in episode.sessions) for (hour in session.hours) {
            var at = maxOf(start, hour.startMs)
            val until = minOf(end, hour.startMs + hour.watchedMs.coerceIn(0, 3_600_000))
            while (at < until) {
                val instant = Instant.ofEpochMilli(at)
                val time = instant.atZone(zone)
                val nextHour = time.toOffsetDateTime().withMinute(0).withSecond(0).withNano(0).plusHours(1)
                val next = minOf(until, nextHour.toInstant().toEpochMilli(),
                    zone.rules.nextTransition(instant)?.instant?.toEpochMilli() ?: Long.MAX_VALUE)
                val row = rows.getOrPut(session.title) { LongArray(24) }
                row[(time.hour + 24 - resetHour) % 24] += next - at
                at = next
            }
        }
        return rows
    }

    /** A batch can span many movies, with no player open. Do not attribute it to a playback session. */
    fun includingBatchCards(counts: Map<LocalDate, Int>): VideoDashboard {
        if (kind != MediaStudyKind.Video || counts.isEmpty()) return this
        val recent = days.toMutableMap()
        for ((date, added) in counts) {
            if (date > today || date <= today.minusDays(366)) continue
            val row = recent[date] ?: VideoStudyDay(VideoStudyMetrics(), goal)
            recent[date] = row.copy(metrics = row.metrics.copy(cards = row.metrics.cards + added))
        }
        return copy(days = recent, totals = totals.copy(cards = totals.cards + counts.values.sumOf { it.toLong() }))
    }

    companion object {
        /** Sessions are in insertion order, even when the wall clock changes. */
        fun build(
            today: LocalDate, days: Map<LocalDate, VideoStudyDay>, goal: Int,
            sessions: List<VideoStudySession>, recording: Boolean, bytes: Long, incomplete: Boolean, resetHour: Int = 0,
        ): VideoDashboard {
            val episodes = sessions.groupBy { it.movieId }.values.map { group ->
                var first: Long? = null
                val metrics = VideoStudyMetrics()
                group.forEach { session ->
                    metrics += session.metrics
                    if (first == null && session.metrics.completions > 0) first = metrics.elapsedMs
                }
                VideoStudyEpisode(group.last(), group.asReversed(), metrics, first)
            }.sortedByDescending { it.latest.endedMs }
            val totals = VideoStudyMetrics()
            var longest = 0
            var run = 0
            var last: LocalDate? = null
            var met = 0
            days.toSortedMap().forEach { (date, day) ->
                totals += day.metrics
                if (date <= today && day.metrics.watchedMs >= day.goal * 60_000L) {
                    run = if (last?.plusDays(1) == date) run + 1 else 1
                    met++
                    longest = maxOf(longest, run)
                    last = date
                }
            }
            val current = if (last == today || last == today.minusDays(1)) run else 0
            val recent = days.filterKeys { it <= today && it > today.minusDays(366) }
            return VideoDashboard(today, recent, totals, goal, VideoStudyStreak(current, longest, met),
                episodes, recording, bytes, incomplete, resetHour)
        }
    }
}

/** One JSON object per line, using the same time units and envelopes as iOS. */
internal object VideoHistoryExport {
    fun header(kind: MediaStudyKind) = """{"type":"format","version":1,"medium":"${kind.key}","dates":"unixMilliseconds","times":"seconds"}"""

    fun session(value: VideoStudySession): JsonObject = buildJsonObject {
        put("type", "session")
        put("data", buildJsonObject {
            put("id", value.id)
            put("movieID", value.movieId)
            put("title", value.title)
            value.show?.let { put("show", it) }
            value.season?.let { put("season", it) }
            value.episode?.let { put("episode", it) }
            put("started", value.startedMs)
            put("ended", value.endedMs)
            put("startPosition", value.startPositionMs / 1000.0)
            put("position", value.positionMs / 1000.0)
            put("duration", value.durationMs / 1000.0)
            put("metrics", buildJsonObject {
                val m = value.metrics
                put("watched", m.watchedMs / 1000.0)
                put("paused", m.pausedMs / 1000.0)
                put("focused", m.focusedMs / 1000.0)
                put("pauses", m.pauses)
                put("wordTaps", m.wordTaps)
                put("lookups", m.lookups)
                put("translations", m.translations)
                put("cues", m.cues)
                put("translationRequests", m.translationRequests)
                put("linesSaved", m.linesSaved)
                put("frameRequests", m.frames)
                put("inputs", m.inputs)
                put("seeks", m.seeks)
                put("replays", m.replays)
                put("completions", m.completions)
                put("cards", m.cards)
            })
            putJsonArray("hours") {
                value.hours.forEach { hour ->
                    add(buildJsonObject {
                        put("start", hour.startMs)
                        put("seconds", hour.watchedMs / 1000.0)
                    })
                }
            }
        })
    }

    fun event(session: String, event: VideoStudyAction): JsonObject = buildJsonObject {
        put("type", "event")
        put("data", buildJsonObject {
            put("sessionID", session)
            put("kind", event.kind.name)
            put("at", event.atMs)
            put("position", event.positionMs / 1000.0)
            put("rate", event.speed)
            put("watched", event.watchedMs / 1000.0)
            put("paused", event.pausedMs / 1000.0)
            put("focused", event.focusedMs / 1000.0)
            event.source?.let { put("source", it) }
            event.value?.let { put("value", it) }
            event.cueStartMs?.let { put("cueStart", it / 1000.0) }
            event.cueEndMs?.let { put("cueEnd", it / 1000.0) }
        })
    }

    fun compressed(session: String, events: List<VideoStudyAction>): ByteArray {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).bufferedWriter().use { output ->
            events.forEach { output.appendLine(event(session, it).toString()) }
        }
        return bytes.toByteArray()
    }

    fun expand(bytes: ByteArray, destination: Writer) {
        GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader().use { it.copyTo(destination) }
    }
}

/**
 * The private journal is never placed in a book folder or backup. Reads and
 * writes share one serial lane. Sessions replace earlier checkpoints by id;
 * event blocks and daily increments append in the same transaction.
 */
internal class VideoStudyStore @VisibleForTesting constructor(
    private val context: Context, private val eventLimit: Long = 24L * 1024 * 1024,
    private val clock: () -> ZonedDateTime = { ZonedDateTime.now() },
    private val kind: MediaStudyKind = MediaStudyKind.Video,
) {
    private val lane = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(lane + SupervisorJob())
    private val file by lazy { context.noBackupFilesDir.resolve("${kind.key}-study.sqlite") }
    private val db by lazy {
        SQLiteDatabase.openOrCreateDatabase(file, null).also { connection ->
            connection.execSQL("CREATE TABLE IF NOT EXISTS options (name TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            connection.execSQL("CREATE TABLE IF NOT EXISTS daily (day INTEGER PRIMARY KEY, data TEXT NOT NULL)")
            connection.execSQL("CREATE TABLE IF NOT EXISTS sessions (uid TEXT UNIQUE, data TEXT NOT NULL)")
            connection.execSQL("CREATE TABLE IF NOT EXISTS blocks (data BLOB NOT NULL)")
        }
    }
    private val backlog = ArrayDeque<VideoStudyBatch>()
    private var incomplete = false

    @Volatile
    var revision = 0L
        private set

    @Volatile
    var version = 0L
        private set

    private fun option(key: String, default: Long): Long =
        db.rawQuery("SELECT value FROM options WHERE name=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getLong(0) else default
        }

    private fun set(key: String, value: Long) = db.execSQL(
        "INSERT OR REPLACE INTO options(name,value) VALUES(?,?)", arrayOf<Any>(key, value),
    )

    private inline fun transaction(action: () -> Unit) {
        db.beginTransaction()
        try {
            action()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun enqueue(batch: VideoStudyBatch) {
        scope.launch {
            if (backlog.size >= 32) {
                backlog.removeFirst()
                incomplete = true
            }
            backlog.addLast(batch)
            // Storage can fill during playback. Keep failed batches for the
            // next write, and surface persistent failures on the dashboard.
            try { flush() } catch (_: Exception) { /* retry pending */ }
        }
    }

    private fun day(date: Long): VideoStudyDay? =
        db.rawQuery("SELECT data FROM daily WHERE day=?", arrayOf(date.toString())).use {
            if (it.moveToFirst()) Json.decodeFromString<VideoStudyDay>(it.getString(0)) else null
        }

    private fun save(date: Long, day: VideoStudyDay) {
        db.execSQL("INSERT OR REPLACE INTO daily(day,data) VALUES(?,?)", arrayOf<Any>(date, Json.encodeToString(day)))
    }

    private fun flush() {
        if (backlog.isEmpty()) return
        transaction {
            val goal = option("goal", 10).toInt()
            val recording = option("enabled", 1) == 1L
            var bytes = option("bytes", 0)
            for (batch in backlog) {
                for ((hourKey, counts) in batch.hourly) {
                    val key = Math.floorDiv(hourKey, 24L)
                    val hour = Math.floorMod(hourKey, 24L).toInt()
                    val total = day(key) ?: VideoStudyDay(VideoStudyMetrics(), goal)
                    val hours = total.byHour.toMutableMap()
                    hours.getOrPut(hour) { VideoStudyMetrics() } += counts
                    save(key, total.copy(byHour = hours))
                }
                if (!recording || batch.revision != revision) continue
                val session = batch.session
                val data = Json.encodeToString(session)
                // Keep the original rowid when replacing a checkpoint.
                db.execSQL("INSERT OR IGNORE INTO sessions(uid,data) VALUES(?,?)", arrayOf(session.id, data))
                db.execSQL("UPDATE sessions SET data=? WHERE uid=?", arrayOf(data, session.id))
                if (batch.actions.isEmpty()) continue
                val block = VideoHistoryExport.compressed(session.id, batch.actions)
                db.execSQL("INSERT INTO blocks(data) VALUES(?)", arrayOf(block))
                bytes += block.size
            }
            if (bytes > eventLimit) {
                var cutoff = 0L
                db.rawQuery("SELECT rowid,length(data) FROM blocks ORDER BY rowid", null).use {
                    while (bytes > eventLimit * 7 / 8 && it.moveToNext()) {
                        cutoff = it.getLong(0)
                        bytes -= it.getLong(1)
                    }
                }
                db.execSQL("DELETE FROM blocks WHERE rowid<=?", arrayOf(cutoff))
                set("trimmed", 1L)
            }
            set("bytes", bytes)
        }
        backlog.clear()
        version++
    }

    private fun sessions(read: (VideoStudySession) -> Unit) {
        db.rawQuery("SELECT data FROM sessions ORDER BY rowid", null).use {
            while (it.moveToNext()) read(Json.decodeFromString(it.getString(0)))
        }
    }

    private fun calendarDays(after: Long = Long.MIN_VALUE): Map<LocalDate, VideoStudyDay> {
        val days = mutableMapOf<LocalDate, VideoStudyDay>()
        db.rawQuery("SELECT day,data FROM daily WHERE day > ? ORDER BY day", arrayOf(after.toString())).use {
            while (it.moveToNext()) days[LocalDate.ofEpochDay(it.getLong(0))] = Json.decodeFromString(it.getString(1))
        }
        return days
    }

    suspend fun load(resetHour: Int = 3): VideoDashboard = withContext(lane) {
        flush()
        val days = calendarDays()
        val rows = mutableListOf<VideoStudySession>()
        // A damaged timeline must not hide totals, stop the reset clock or permit a partial export.
        val historyUnavailable = try {
            sessions { rows.add(it) }
            false
        } catch (_: android.database.SQLException) {
            rows.clear()
            true
        } catch (_: IllegalArgumentException) {
            rows.clear()
            true
        }
        val now = clock()
        VideoDashboard.build(streakDate(now, resetHour), videoStudyDays(days, resetHour, rows),
            option("goal", 10).toInt(), rows, option("enabled", 1) == 1L,
            file.length(), incomplete || option("trimmed", 0) != 0L, resetHour)
            .copy(zone = now.zone, kind = kind, historyUnavailable = historyUnavailable, version = version)
    }

    suspend fun goal(minutes: Int, resetHour: Int = 3) = withContext(lane) {
        require(minutes in 1..600)
        flush()
        transaction {
            set("goal", minutes.toLong())
            val now = clock()
            val today = streakDate(now, resetHour).toEpochDay()
            val previous = day(today)
            // A day watched exclusively after midnight has no calendar row of its own.
            // Preserve its fallback even if the user temporarily chose a midnight reset.
            if (previous != null && day(today - 1) == null) {
                save(today - 1, VideoStudyDay(VideoStudyMetrics(), previous.goal))
            }
            save(today, previous?.copy(goal = minutes) ?: VideoStudyDay(VideoStudyMetrics(), minutes))
            // Both early hours before the reset and westward travel can leave later dates on disk.
            for ((date, row) in calendarDays(after = today)) {
                if (row.goal != minutes) save(date.toEpochDay(), row.copy(goal = minutes))
            }
        }
        version++
    }

    suspend fun recording(enabled: Boolean) = withContext(lane) {
        flush()
        set("enabled", if (enabled) 1L else 0L)
        revision++
        version++
    }

    suspend fun clear() = withContext(lane) {
        flush()
        transaction {
            // Keep the overview and streak intact when session detail is removed.
            val calendar = calendarDays()
            if (calendar.values.any { it.metrics.watchedMs > 0 }) {
                val rows = mutableListOf<VideoStudySession>()
                sessions { rows.add(it) }
                for ((date, row) in recoverVideoHours(calendar, rows)) {
                    if (row != calendar[date]) save(date.toEpochDay(), row)
                }
            }
            db.execSQL("DELETE FROM sessions")
            db.execSQL("DELETE FROM blocks")
            set("bytes", 0)
            set("trimmed", 0)
        }
        revision++
        version++
        incomplete = false
        // Compact only after explicit deletion, outside the transaction.
        runCatching { db.execSQL("VACUUM") }
        Unit
    }

    suspend fun export(uri: Uri) = withContext(lane) {
        flush()
        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { out ->
            out.appendLine(VideoHistoryExport.header(kind))
            sessions { row ->
                ensureActive()
                out.appendLine(VideoHistoryExport.session(row).toString())
            }
            db.rawQuery("SELECT data FROM blocks ORDER BY rowid", null).use {
                while (it.moveToNext()) {
                    ensureActive()
                    VideoHistoryExport.expand(it.getBlob(0), out)
                }
            }
        }
    }

    @VisibleForTesting
    suspend fun close() = withContext(lane) {
        scope.cancel()
        db.close()
    }

    companion object {
        private val shared = mutableMapOf<MediaStudyKind, VideoStudyStore>()

        fun get(context: Context, kind: MediaStudyKind = MediaStudyKind.Video): VideoStudyStore = synchronized(this) {
            shared.getOrPut(kind) { VideoStudyStore(context.applicationContext, kind = kind) }
        }
    }
}
