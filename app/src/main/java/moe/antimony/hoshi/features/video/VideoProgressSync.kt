package moe.antimony.hoshi.features.video

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncTooLargeException
import moe.antimony.hoshi.features.sync.http.listReaderKeys

internal const val VIDEO_PROGRESS_PREFIX = "sync/maps/video-progress/v1/"
private const val MAX_PROGRESS_BYTES = 4096
private const val RECORDS_PER_SAVE = 50
private val progressKey = Regex("${VIDEO_PROGRESS_PREFIX}([a-f0-9]{64})/[a-f0-9]{32}\\.json")

/** A later seek wins even when the viewer went backwards or restarted the episode. */
@Serializable
internal data class VideoProgress(
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long,
) : Comparable<VideoProgress> {
    override fun compareTo(other: VideoProgress) = compareValuesBy(
        this, other, VideoProgress::updatedAtMs, VideoProgress::positionMs, VideoProgress::durationMs,
    )

    fun valid(now: Long) = updatedAtMs in 1..(now + 86_400_000L) &&
        durationMs in 0..Int.MAX_VALUE.toLong() && positionMs in 0..Int.MAX_VALUE.toLong() &&
        (durationMs == 0L || positionMs <= durationMs)

    /** Where the player begins. A finished video starts over. */
    val startMs get() = videoResumePosition(positionMs, durationMs)
}

/** One device's record as last read, with the ETag that identifies it. */
@Serializable
internal data class VideoProgressRecord(val etag: String, val progress: VideoProgress)

/** By library, then by key. */
internal typealias VideoProgressRecords = Map<String, Map<String, VideoProgressRecord>>

/** Stored atomically with local timing, including on removal. Never sent over the wire. */
@Serializable
internal data class VideoProgressStamp(
    val at: Long,
    val account: String?,
    val pending: Boolean,
    val otherPending: Map<String, VideoProgress> = emptyMap(),
    /** By library, for positions made while its server could not be asked: the last revision known then. */
    val comparedUntil: Map<String, Long> = emptyMap(),
    /** Positions other libraries already have. Shown again when one returns, also without a connection. */
    val otherSent: Map<String, VideoProgress> = emptyMap(),
    /** Goes with [comparedUntil]: the furthest position made since. */
    val reached: Map<String, Long> = emptyMap(),
) {
    /** What an inactive library holds here. */
    fun of(library: String) = otherPending[library] ?: otherSent[library]
}

/**
 * The rule: the later position wins, unless it was made without knowing of a newer place elsewhere
 * and playback here never got as far as that place.
 *
 * Nobody here knew of a place newer than [comparedUntil], the last revision seen before the server
 * could not be asked. [reached] is the furthest position made since then. Once that has passed the
 * place, going back or starting over is a choice and counts like any other. A stamp without it
 * comes from an earlier version.
 */
internal fun VideoProgress.yieldsTo(remote: VideoProgress, comparedUntil: Long?, reached: Long?) = remote >= this ||
    comparedUntil != null && remote.updatedAtMs > comparedUntil && remote.startMs > maxOf(positionMs, reached ?: 0L)

/**
 * One small key per installation and episode. An offline save can only overwrite this
 * installation's own key. Acknowledging a PUT rechecks the on-disk revision under the
 * repository lock so completing an older request never clears a newer pending seek.
 */
internal class VideoProgressSync(
    val repository: VideoRepository,
    private val now: () -> Long = System::currentTimeMillis,
    private val client: suspend () -> HttpSyncKvTransport?,
) {
    private val saves = Mutex()
    private val uploads = Mutex()
    private val cached = ConcurrentHashMap<Pair<String, String>, Pair<String, VideoProgress>>()
    private val records = Mutex()
    private var restored = false
    /** Records read since they were last saved. */
    private val unsaved = AtomicInteger()

    /** What the last poll saw. A video whose records are still the same has nothing to do. */
    private class Seen(val owner: String, val ids: Set<String>, val records: Map<String?, List<Pair<String, String>>>)

    private val polls = Mutex()
    private var settled: Seen? = null
    private var retryAt = 0L
    @Volatile private var unsent = true

    // Videos opened before their saved place could be read, until it has been.
    private val unchecked: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()
    // Such a place that arrived while the video was playing. The player never jumps by itself.
    private val ahead = ConcurrentHashMap<Pair<String, String>, Long>()
    val revision = MutableStateFlow(0L)

    private suspend fun account() = client()?.cacheIdentity

    suspend fun movies(): List<VideoMovie> = repository.list(account())

    // Every entry point, including a completed Book Sync download, goes through this
    // gate before either player starts. Slow or unavailable servers cannot hold playback.
    suspend fun resume(movie: VideoMovie, scope: CoroutineScope): VideoResume {
        var owner: String? = null
        retryVideoSyncLater { owner = account() }
        val video = owner?.let { it to movie.id }
        if (video != null) {
            ahead.remove(video)
            unchecked.add(video)
            val request = scope.async {
                retryVideoSyncLater { sync(movie.id, owner) }
            }
            try {
                withTimeoutOrNull(1_500L) { request.await() }
            } finally {
                request.cancel()
            }
        }
        var known = true
        val latest = try {
            saves.withLock {
                repository.movie(movie.id, owner).also {
                    val start = if (it == null) 0L else videoResumePosition(it.positionMs, it.durationMs)
                    if (video != null && start >= (ahead[video] ?: 0L)) ahead.remove(video)
                }
            }
        } catch (_: VideoException) {
            // Playing from the start for lack of a place says nothing about that place.
            known = false
            null
        }
        return VideoResume(latest ?: if (owner == null) movie else movie.copy(positionMs = 0), owner, known)
    }

    // Called in capture order on the application scope. Never hold this lock for HTTP.
    suspend fun save(id: String, checkpoint: VideoCheckpoint) {
        saves.withLock {
            val video = checkpoint.account?.let { it to id }
            // Keep the further place that arrived after opening until playback has passed it.
            val behind = video != null && ahead[video].let { it != null && checkpoint.positionMs < it }
            if (video != null && !behind && checkpoint.changedAtMs != null) ahead.remove(video)
            repository.save(id, checkpoint.positionMs, checkpoint.durationMs,
                checkpoint.delayMs, checkpoint.account, checkpoint.changedAtMs.takeUnless { behind },
                unchecked = video != null && video in unchecked) ?: return
        }
        if (checkpoint.flush) {
            revision.update { it + 1 }
            publish(id)
        }
    }

    /** A deliberate seek, never a playback session. Do not read media or send HTTP under the lock. */
    suspend fun setWatched(
        movie: VideoMovie, watched: Boolean, owner: String?, scope: CoroutineScope,
        metadataTimeoutMs: Long = 15_000L, readDuration: suspend () -> Long?,
    ): Boolean {
        if (!movie.playable || movie.isWatched == watched || account() != owner) return false
        val duration = movie.durationMs.takeIf { it > 0 }
            ?: withTimeoutOrNull(metadataTimeoutMs) { readDuration() } ?: return false
        if (duration !in 1L..Int.MAX_VALUE.toLong()) return false
        saves.withLock {
            if (account() != owner) return false
            repository.save(movie.id, if (watched) duration else 0L, duration, movie.delayMs,
                owner, now(), expected = movie) ?: return false
            if (owner != null) {
                unchecked.remove(owner to movie.id)
                ahead.remove(owner to movie.id)
            }
        }
        revision.update { it + 1 }
        if (owner != null) scope.launch { publish(movie.id) }
        return true
    }

    private suspend fun publish(id: String) {
        var sent = false
        retryVideoSyncLater {
            push(id)
            sent = true
        }
        if (!sent) unsent = true
    }

    /**
     * Uses the listing the regular sync has just read, as on iOS, so an unchanged library costs no
     * request. Sends what could not be sent before and shows where other devices are now.
     */
    suspend fun poll(owner: String?, listing: List<HttpSyncKvKeyMeta>) {
        if (owner == null || !polls.tryLock()) return
        try {
            val ids = repository.progressIds()
            val records = listing.filter { it.key.startsWith(VIDEO_PROGRESS_PREFIX) }
            val current = Seen(owner, ids, records.groupBy({ progressKey.matchEntire(it.key)?.groupValues?.get(1) }) { it.key to it.etag })
            val before = settled?.takeIf { it.owner == owner && it.ids == ids && !unsent }
            val due = if (before == null) ids else ids.filterTo(mutableSetOf()) { current.records[it] != before.records[it] }
            if (due.isEmpty() || now() < retryAt) return
            retryAt = now() + 30_000L
            unsent = false
            try {
                pass(null, owner, listing = records, videos = due)
            } catch (error: Exception) {
                unsent = true
                throw error
            }
            settled = current
            retryAt = 0L
        } finally {
            polls.unlock()
        }
    }

    private suspend fun restoreRecords() = records.withLock {
        if (restored) return@withLock
        for ((owner, saved) in repository.progressRecords()) {
            for ((key, record) in saved) cached.putIfAbsent(owner to key, record.etag to record.progress)
        }
        restored = true
    }

    /** [listed] holds every key this library has. Records of deleted keys are dropped. */
    private suspend fun saveRecords(owner: String, listed: Set<String>) = records.withLock {
        if (cached.keys.removeAll { (library, key) -> library == owner && key !in listed }) unsaved.incrementAndGet()
        if (unsaved.getAndSet(0) == 0) return@withLock
        retryVideoSyncLater {
            repository.saveProgressRecords(cached.entries.groupBy({ it.key.first }) {
                it.key.second to VideoProgressRecord(it.value.first, it.value.second)
            }.mapValues { it.value.toMap() })
        }
    }

    // Pause, seek and exit should not wait for an unrelated episode's downloads.
    suspend fun push(id: String) = withContext(Dispatchers.IO) {
        val transport = client() ?: return@withContext
        val owner = transport.cacheIdentity ?: return@withContext
        if (repository.isUnchecked(id, owner)) return@withContext sync(id, owner)
        uploads.withLock {
            val progress = repository.pending(id, owner) ?: return@withLock
            if (!progress.valid(now())) return@withLock
            val key = "$VIDEO_PROGRESS_PREFIX$id/${repository.progressWriter()}.json"
            val body = Json.encodeToString(progress).encodeToByteArray()
            val reply = transport.put(key, "application/json", body)
            check(reply.key == key && reply.size == body.size.toLong() &&
                reply.etag == "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(body).toHexString())
            cached[owner to key] = reply.etag to progress
            unsaved.incrementAndGet()
            repository.acknowledge(id, owner, progress)
        }
    }

    /**
     * [create] also keeps the position of a video that is not installed yet. A full pass and the
     * regular poll read the same records, so they never run at the same time.
     */
    suspend fun sync(id: String? = null, expectedAccount: String? = null, create: Boolean = false) =
        if (id == null) polls.withLock { pass(null, expectedAccount) } else pass(id, expectedAccount, create)

    private suspend fun pass(
        id: String?, expectedAccount: String?, create: Boolean = false,
        listing: List<HttpSyncKvKeyMeta>? = null, videos: Set<String>? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val ids = videos ?: if (id == null) repository.progressIds() else setOf(id)
        if (ids.isEmpty()) return@withContext
        val transport = client() ?: return@withContext
        val owner = transport.cacheIdentity ?: return@withContext
        if (expectedAccount != null && expectedAccount != owner) return@withContext
        restoreRecords()
        // Opening B must not wait behind a full-library pass fetching A. Downloads
        // may run concurrently. Merge compares against disk after every network read.
        val prefix = if (id == null) VIDEO_PROGRESS_PREFIX else "$VIDEO_PROGRESS_PREFIX$id/"
        val keys = listing ?: transport.listReaderKeys(prefix)
        val records = keys.groupBy { progressKey.matchEntire(it.key)?.groupValues?.get(1) }
        val listed by lazy { keys.mapTo(mutableSetOf()) { it.key } }
        var changed = false
        var failure: Exception? = null
        for (movie in ids) {
            try {
                val latest = latest(transport, owner, records[movie].orEmpty())
                currentCoroutineContext().ensureActive()
                check(account() == owner)
                val result = saves.withLock {
                    repository.mergeProgress(movie, owner, latest, now(), create).also {
                        if (unchecked.remove(owner to movie) && it.changed && !it.pending && latest != null) {
                            ahead[owner to movie] = it.startMs
                        }
                    }
                }
                if (result.changed) changed = true
                if (result.pending) push(movie)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // Keep a single broken transfer from stranding other episodes' saves.
                failure = error
            }
            // The first pass over a large library takes minutes. The next start continues from here.
            if (id == null && unsaved.get() >= RECORDS_PER_SAVE) saveRecords(owner, listed)
        }
        // Polls leave the last few alone. The next return to the app writes what they read.
        if (id == null && videos == null) saveRecords(owner, listed)
        if (changed) revision.update { it + 1 }
        failure?.let { throw it }
        Unit
    }

    /** A new device can suggest the right episode without fetching any media or
     * creating local resume files for the rest of the catalogue. */
    suspend fun catalogue(entries: List<CloudVideo>): List<CloudVideo> = withContext(Dispatchers.IO) {
        val owner = entries.firstOrNull()?.account ?: return@withContext entries
        val transport = client() ?: throw VideoSyncNotConfigured()
        check(transport.cacheIdentity == owner && entries.all { it.account == owner })
        restoreRecords()
        val keys = try {
            transport.listReaderKeys(VIDEO_PROGRESS_PREFIX)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            check(account() == owner)
            return@withContext entries.map { it.copy(historyKnown = false) }
        }
        val records = keys.groupBy { progressKey.matchEntire(it.key)?.groupValues?.get(1) }
        val known = repository.progressIds()
        val result = entries.chunked(6).flatMap { group ->
            group.map { entry ->
                async {
                    var complete = true
                    val remote = latest(transport, owner, records[entry.id].orEmpty()) { complete = false }
                    val local = if (entry.id in known) repository.savedProgress(entry.id, owner) else null
                    val progress = listOfNotNull(remote, local?.takeIf { it.valid(now()) }).maxOrNull()
                    if (progress == null) entry.copy(historyKnown = complete) else entry.copy(
                        positionMs = progress.positionMs, durationMs = progress.durationMs,
                        updatedAtMs = progress.updatedAtMs, historyKnown = complete,
                    )
                }
            }.awaitAll()
        }
        check(account() == owner)
        saveRecords(owner, keys.mapTo(mutableSetOf()) { it.key })
        result
    }

    private suspend fun latest(
        transport: HttpSyncKvTransport, owner: String, records: List<HttpSyncKvKeyMeta>, onUnread: (() -> Unit)? = null,
    ): VideoProgress? {
        var latest: VideoProgress? = null
        for (meta in records) {
            if (meta.size !in 1L..MAX_PROGRESS_BYTES.toLong()) continue
            val cacheKey = owner to meta.key
            val hit = cached[cacheKey]?.takeIf { it.first == meta.etag && it.first.isNotBlank() }
            val value = hit?.second ?: try {
                val fetched = read(transport, meta.key) ?: continue
                if (!fetched.valid(now())) continue
                cached[cacheKey] = meta.etag to fetched
                unsaved.incrementAndGet()
                fetched
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (onUnread == null) throw failure
                onUnread()
                // The catalogue can show the old position, but sync must retry the new ETag.
                cached[cacheKey]?.second
            } ?: continue
            if (!value.valid(now())) continue
            latest = maxOf(latest ?: value, value)
        }
        return latest
    }

    private suspend fun read(transport: HttpSyncKvTransport, key: String): VideoProgress? {
        val body = try {
            transport.getBounded(key, MAX_PROGRESS_BYTES)?.body ?: return null
        } catch (_: HttpSyncTooLargeException) {
            return null
        }
        return runCatching {
            val obj = Json.parseToJsonElement(body.decodeToString(throwOnInvalidSequence = true)).jsonObject
            fun integer(key: String): Long {
                val number = obj.getValue(key).jsonPrimitive
                require(!number.isString)
                return checkNotNull(number.longOrNull)
            }
            VideoProgress(integer("positionMs"), integer("durationMs"), integer("updatedAtMs"))
        }.getOrNull()
    }
}

/** [startMs] is where the player begins after another device's position was taken over. */
internal data class VideoMerge(val changed: Boolean = false, val pending: Boolean = false, val startMs: Long = 0L)

// Playback stays available offline. The pending stamp survives failures and process death.
internal suspend fun retryVideoSyncLater(block: suspend () -> Unit) {
    try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // Retried on foreground, manual sync, the next playback or a later pause.
    }
}
