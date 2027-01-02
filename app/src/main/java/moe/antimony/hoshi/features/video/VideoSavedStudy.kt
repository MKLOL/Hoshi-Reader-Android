package moe.antimony.hoshi.features.video

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.ZonedDateTime
import moe.antimony.hoshi.features.statistics.streakDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.AnkiMiningPayload

/** A past subtitle is independent of the current decoder position and selected line. */
@Serializable
internal data class SavedSubtitle(
    val movieId: String, val title: String, val cue: VideoCue, val delay: Long, val duration: Long,
    val audio: Int, val trackCount: Int, val language: String?,
    val crop: VideoCrop = VideoCrop(),
) {
    val start get() = cue.playbackStart(delay)
    val range get() = videoMiningRange(cue, delay, duration)
    val hasAudio get() = audio in 0 until trackCount
    val canExport get() = hasAudio && range != null

    /** Only an unusable snapshot can be repaired, using this cue from the same movie. */
    fun withPlayableClip(current: SavedSubtitle?): SavedSubtitle {
        if (canExport || current == null || !sameLine(current) || !current.canExport) return this
        return copy(delay = current.delay, duration = current.duration, audio = current.audio,
            trackCount = current.trackCount, language = current.language, crop = current.crop)
    }
    val midpoint get() = start + (minOf(cue.endMs + delay, duration.takeIf { it > 0 } ?: Long.MAX_VALUE) - start) / 2

    /** Replays use the current timing. Export always uses the bookmarked clip. */
    fun replayable(movie: String, delayMs: Long, durationMs: Long): Boolean {
        val start = cue.startMs + delayMs
        return movie == movieId && cue.endMs + delayMs > 0L && (durationMs <= 0L || start < durationMs)
    }

    // A new translation or revised ruby must not undo a bookmark or duplicate a queued word.
    fun sameCue(other: VideoCue) = cue.startMs == other.startMs && cue.endMs == other.endMs && cue.text == other.text
    fun sameLine(other: SavedSubtitle) = movieId == other.movieId && sameCue(other.cue)

    companion object {
        fun of(playback: VideoPlayback, cue: VideoCue): SavedSubtitle {
            val selected = playback.audio.indexOfFirst { it.selected }
            val picture = playback.options.picture
            return SavedSubtitle(playback.movie.id, playback.movie.title, cue, playback.delayMs, playback.duration,
                selected, playback.audio.size, playback.audio.getOrNull(selected)?.language, picture.crop(picture.frameAspect))
        }
    }
}

@Serializable
internal data class SavedWord(val expression: String, val reading: String, val matched: String, val offset: Int, val meaning: String)

@Serializable
internal data class VideoMark(
    val subtitle: SavedSubtitle, val word: SavedWord? = null,
    val id: String = UUID.randomUUID().toString(),
    /** Set durably before contacting the backend. A process restart must never silently retry this word. */
    val unconfirmed: Boolean = false,
    val destination: String? = null,
) {
    fun sameChoice(other: VideoMark) = subtitle.sameLine(other.subtitle) &&
        word?.expression == other.word?.expression && word?.reading == other.word?.reading && word?.offset == other.word?.offset

    fun matches(query: String): Boolean = query.isBlank() || subtitle.title.contains(query, true) ||
        subtitle.cue.matches(query) || subtitle.cue.readings.any { it.reading.contains(query, true) } ||
        subtitle.cue.translation?.contains(query, true) == true ||
        word?.let { it.expression.contains(query, true) || it.reading.contains(query, true) || it.meaning.contains(query, true) } == true
}

@Serializable
internal data class SavedStudyIndex(
    val items: List<VideoMark> = emptyList(),
    // Earlier versions retained just the last study day's count. Keep its original label.
    val addedDay: String = "",
    val addedToday: Int = 0,
    val addedHours: Map<Long, Int> = emptyMap(),
) {
    fun selected(ids: Set<String>, query: String): List<VideoMark> =
        items.asReversed().filter { it.word != null && it.subtitle.canExport && it.id in ids && it.matches(query) }

    // An uncertain add must be reselected individually, after checking the destination for duplicates.
    fun bulkIds(query: String): Set<String> = items.asSequence()
        .filter { it.word != null && it.subtitle.canExport && !it.unconfirmed && it.matches(query) }.map { it.id }.toSet()

    fun confirmed(now: ZonedDateTime): SavedStudyIndex {
        val key = now.toLocalDate().toEpochDay() * 24 + now.hour
        return copy(addedHours = addedHours + (key to (addedHours.getOrDefault(key, 0) + 1)))
    }

    /** Record each confirmed addition in the same atomic write that consumes the queued word. */
    fun accepted(id: String, now: ZonedDateTime, uploaded: Boolean): SavedStudyIndex {
        val next = if (uploaded) confirmed(now) else this
        return next.copy(items = items.filterNot { it.id == id })
    }

    fun dailyAdds(resetHour: Int): Map<LocalDate, Int> = buildMap {
        if (addedToday > 0) runCatching { LocalDate.parse(addedDay) }.getOrNull()?.let { put(it, addedToday) }
        for ((hour, count) in addedHours) {
            val day = LocalDate.ofEpochDay(Math.floorDiv(hour - resetHour, 24L))
            put(day, getOrDefault(day, 0) + count)
        }
    }
}

internal sealed interface VideoCardResult {
    data class Accepted(val uploaded: Boolean, val missingPronunciation: Boolean = false) : VideoCardResult
    data class Failed(@param:androidx.annotation.StringRes val reason: Int = R.string.video_batch_retry) : VideoCardResult
    data object Unconfirmed : VideoCardResult
}

internal data class VideoBatch(
    val size: Int, val added: Int = 0, val offline: Int = 0, val failed: Int = 0,
    val missingPronunciation: Int = 0, val celebrationDay: LocalDate? = null,
    val stopping: Boolean = false, val finished: Boolean = false,
) {
    val done get() = added + offline + failed
    val remaining get() = size - added - offline

    /** Keep a successful receipt live as earlier queued cards arrive, but never promote
     * a partial batch or carry yesterday’s celebration into the next study day. */
    fun celebration(index: SavedStudyIndex?, now: ZonedDateTime, resetHour: Int): Int? {
        val day = celebrationDay ?: return null
        if (!finished || added != size || day != streakDate(now, resetHour)) return null
        return index?.dailyAdds(resetHour)?.get(day)?.takeIf { it > 0 }
    }
}

/**
 * The index and each dictionary payload live in private no-backup storage. A small atomic index
 * owns the queue, separate from Book Sync's durable upload outbox. Never overwrite a damaged index.
 */
internal class VideoSavedStudy(
    private val dir: File, private val scope: CoroutineScope, private val clock: () -> ZonedDateTime = { ZonedDateTime.now() },
) {
    private val lock = Mutex()
    private val index = File(dir, "index.json")
    private val mutable = MutableStateFlow<SavedStudyIndex?>(null)
    val state = mutable.asStateFlow()
    private val problem = MutableStateFlow(false)
    val error = problem.asStateFlow()
    private val progress = MutableStateFlow<VideoBatch?>(null)
    val batch = progress.asStateFlow()
    // Resource IDs are only meaningful for this installation and must never be written into the queue.
    private val failures = MutableStateFlow<Map<String, Int>>(emptyMap())
    val problems = failures.asStateFlow()

    private val initialLoad = scope.launch(Dispatchers.IO) {
        try {
            lock.withLock {
                val restored = if (index.exists()) Json.decodeFromString<SavedStudyIndex>(index.readText()) else SavedStudyIndex()
                require(restored.items.all { UUID.fromString(it.id).toString() == it.id })
                mutable.value = restored
                // An interruption between the index commit and payload cleanup leaves only an orphan.
                val used = restored.items.mapTo(mutableSetOf()) { it.id + ".note" }
                dir.listFiles()?.filter { it.extension == "note" && it.name !in used }?.forEach { it.delete() }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { problem.value = true }
    }

    /** The Book Sync worker may run before anyone opens the video library. */
    suspend fun queuedBatchDelivered() = withContext(Dispatchers.IO) {
        initialLoad.join()
        lock.withLock {
            val current = mutable.value ?: return@withLock
            try { commit(current.confirmed(clock())) }
            catch (_: java.io.IOException) { problem.value = true }
        }
    }

    private fun File.replaceContents(text: String) {
        dir.mkdirs()
        val temp = File.createTempFile("mark-", ".tmp", dir)
        try {
            FileOutputStream(temp).use { output ->
                output.write(text.encodeToByteArray())
                output.fd.sync()
            }
            Files.move(temp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun commit(next: SavedStudyIndex) {
        index.replaceContents(Json.encodeToString(next))
        mutable.value = next
    }

    private fun note(id: String) = File(dir, UUID.fromString(id).toString() + ".note")

    suspend fun add(mark: VideoMark, payload: String? = null): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = mutable.value ?: return@withLock false
            val existing = current.items.firstOrNull { it.sameChoice(mark) }
            if (existing != null) return@withLock true
            if (current.items.any { it.id == mark.id } || mark.unconfirmed) return@withLock false
            if (mark.word != null) {
                if (!mark.subtitle.canExport) return@withLock false
                val raw = requireNotNull(payload)
                val content = AnkiMiningPayload.fromJson(raw)
                val word = mark.word
                require(content.expression == word.expression && content.reading == word.reading &&
                    content.matched == word.matched && word.matched.isNotBlank() &&
                    videoCaptionSentence(mark.subtitle.cue).text.startsWith(word.matched, word.offset))
                note(mark.id).replaceContents(raw)
            }
            commit(current.copy(items = listOf(mark) + current.items))
            true
        }
    }

    suspend fun repair(mark: VideoMark, replacement: SavedSubtitle): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = mutable.value ?: return@withLock false
            val repaired = mark.subtitle.withPlayableClip(replacement)
            if (progress.value?.finished == false || mark.word == null || mark !in current.items ||
                repaired == mark.subtitle
            ) return@withLock false
            commit(current.copy(items = current.items.map { if (it == mark) it.copy(subtitle = repaired) else it }))
            true
        }
    }

    suspend fun remove(mark: VideoMark) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(progress.value?.finished != false)
            val current = checkNotNull(mutable.value)
            if (mark in current.items) {
                commit(current.copy(items = current.items - mark))
                failures.update { it - mark.id }
                note(mark.id).delete()
            }
        }
    }

    suspend fun payload(mark: VideoMark): String = withContext(Dispatchers.IO) { note(mark.id).readText() }

    fun stop() {
        progress.update { it?.copy(stopping = true) }
    }

    fun dismiss() {
        if (progress.value?.finished == true) progress.value = null
    }

    /** Stop between attempts only. Sending and its receipt survive dismissing or rotating the player. */
    fun send(
        selected: List<VideoMark>, resetHour: Int, destination: String? = null,
        export: suspend (VideoMark, String) -> VideoCardResult,
    ) {
        if (selected.isEmpty() || selected.any { it.word == null || !it.subtitle.canExport } ||
            !progress.compareAndSet(null, VideoBatch(selected.size))) return
        scope.launch(Dispatchers.IO) {
            try {
                for (mark in selected) {
                    if (progress.value?.stopping != false) break
                    // If this attempt loses its reply, remember the target actually attempted,
                    // including an explicit change of deck or account during confirmation.
                    val sending = mark.copy(unconfirmed = true, destination = destination ?: mark.destination)
                    lock.withLock {
                        val current = checkNotNull(mutable.value)
                        check(mark in current.items)
                        commit(current.copy(items = current.items.map { if (it.id == mark.id) sending else it }))
                    }
                    failures.update { it - mark.id }
                    val raw = try {
                        payload(mark)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null // A local read failure cannot have created a card.
                    }
                    val result = if (raw == null) VideoCardResult.Failed(R.string.video_bad_storage) else try {
                        export(mark, raw)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        VideoCardResult.Unconfirmed
                    }
                    val now = clock()
                    lock.withLock {
                        val current = checkNotNull(mutable.value)
                        val updated = when (result) {
                            is VideoCardResult.Accepted -> current.accepted(mark.id, now, result.uploaded)
                            is VideoCardResult.Failed -> current.copy(items = current.items.map { if (it.id == mark.id) mark else it })
                            VideoCardResult.Unconfirmed -> current
                        }
                        commit(updated)
                        if (result is VideoCardResult.Accepted) note(mark.id).delete()
                    }
                    if (result is VideoCardResult.Failed) failures.update { it + (mark.id to result.reason) }
                    progress.update {
                        val p = checkNotNull(it)
                        if (result !is VideoCardResult.Accepted) p.copy(failed = p.failed + 1)
                        else p.copy(
                            added = if (result.uploaded) p.added + 1 else p.added,
                            offline = if (result.uploaded) p.offline else p.offline + 1,
                            missingPronunciation = if (result.missingPronunciation) p.missingPronunciation + 1 else p.missingPronunciation,
                            celebrationDay = if (result.uploaded && p.added + 1 == p.size) streakDate(now, resetHour) else null,
                        )
                    }
                    if (result == VideoCardResult.Unconfirmed) break
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                problem.value = true
            } finally {
                progress.update { it?.copy(finished = true) }
            }
        }
    }
}
