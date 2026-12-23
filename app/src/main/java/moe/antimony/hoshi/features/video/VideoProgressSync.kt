package moe.antimony.hoshi.features.video

import java.util.concurrent.ConcurrentHashMap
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
}

/** Stored atomically with local timing, including on removal. Never sent over the wire. */
@Serializable
internal data class VideoProgressStamp(
    val at: Long,
    val account: String?,
    val pending: Boolean,
    val otherPending: Map<String, VideoProgress> = emptyMap(),
)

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
    val revision = MutableStateFlow(0L)

    private suspend fun account() = client()?.cacheIdentity

    suspend fun movies(): List<VideoMovie> = repository.list(account())

    // Every entry point, including a completed Book Sync download, goes through this
    // gate before either player starts. Slow or unavailable servers cannot hold playback.
    suspend fun resume(movie: VideoMovie, scope: CoroutineScope): VideoResume {
        var owner: String? = null
        retryVideoSyncLater { owner = account() }
        if (owner != null) {
            val request = scope.async {
                retryVideoSyncLater { sync(movie.id, owner) }
            }
            try {
                withTimeoutOrNull(1_500L) { request.await() }
            } finally {
                request.cancel()
            }
        }
        val latest = try {
            saves.withLock { repository.movie(movie.id, owner) }
        } catch (_: VideoException) {
            null
        }
        return VideoResume(latest ?: if (owner == null) movie else movie.copy(positionMs = 0), owner)
    }

    // Called in capture order on the application scope. Never hold this lock for HTTP.
    suspend fun save(id: String, checkpoint: VideoCheckpoint) {
        saves.withLock {
            repository.save(id, checkpoint.positionMs, checkpoint.durationMs,
                checkpoint.delayMs, checkpoint.account, checkpoint.changedAtMs) ?: return
        }
        if (checkpoint.flush) {
            revision.update { it + 1 }
            retryVideoSyncLater { push(id) }
        }
    }

    // Pause, seek and exit should not wait for an unrelated episode's downloads.
    suspend fun push(id: String) = withContext(Dispatchers.IO) {
        val transport = client() ?: return@withContext
        val owner = transport.cacheIdentity ?: return@withContext
        uploads.withLock {
            val progress = repository.pending(id, owner) ?: return@withLock
            if (!progress.valid(now())) return@withLock
            val key = "$VIDEO_PROGRESS_PREFIX$id/${repository.progressWriter()}.json"
            val body = Json.encodeToString(progress).encodeToByteArray()
            val reply = transport.put(key, "application/json", body)
            check(reply.key == key && reply.size == body.size.toLong() &&
                reply.etag == "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(body).toHexString())
            repository.acknowledge(id, owner, progress)
        }
    }

    suspend fun sync(id: String? = null, expectedAccount: String? = null) = withContext(Dispatchers.IO) {
        val ids = if (id == null) repository.progressIds() else setOf(id)
        if (ids.isEmpty()) return@withContext
        val transport = client() ?: return@withContext
        val owner = transport.cacheIdentity ?: return@withContext
        if (expectedAccount != null && expectedAccount != owner) return@withContext
        // Opening B must not wait behind a full-library pass fetching A. Downloads
        // may run concurrently. Merge compares against disk after every network read.
        val prefix = if (id == null) VIDEO_PROGRESS_PREFIX else "$VIDEO_PROGRESS_PREFIX$id/"
        val records = transport.listReaderKeys(prefix).groupBy { progressKey.matchEntire(it.key)?.groupValues?.get(1) }
        var changed = false
        var failure: Exception? = null
        for (movie in ids) {
            try {
                val latest = latest(transport, owner, records[movie].orEmpty())
                currentCoroutineContext().ensureActive()
                check(account() == owner)
                val result = repository.mergeProgress(movie, owner, latest, now())
                if (result.changed) changed = true
                if (result.pending) push(movie)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // Keep a single broken transfer from stranding other episodes' saves.
                failure = error
            }
        }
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
        val records = try {
            transport.listReaderKeys(VIDEO_PROGRESS_PREFIX)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            check(account() == owner)
            return@withContext entries.map { it.copy(historyKnown = false) }
        }.groupBy { progressKey.matchEntire(it.key)?.groupValues?.get(1) }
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

internal data class VideoMerge(val changed: Boolean = false, val pending: Boolean = false)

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
