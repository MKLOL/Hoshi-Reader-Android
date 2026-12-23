package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.storage.StorageCleanupWork
import moe.antimony.hoshi.features.sync.http.HttpSyncDownloadSpool
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.storage.writeSidecarAtomically

/** Without [progress] the download waits for its turn, the network or another attempt. */
internal data class VideoDownload(val progress: Float? = null, val error: Int? = null)

/** [installed] counts copies finished in this process. The library reads its folder again when it grows. */
internal data class VideoDownloadState(val items: Map<String, VideoDownload> = emptyMap(), val installed: Int = 0)

/**
 * The episodes someone asked for, in order. The list and every finished part are on disk, so a
 * lost connection, a stopped job or a killed process costs at most the part in progress.
 *
 * Partial data sits beside the book downloads. It is removed when its episode is installed or
 * cancelled, when the library changes or no longer has it, when storage is full, and a week after
 * a download failed.
 */
internal class VideoDownloads(
    filesDir: File,
    private val file: File,
    private val account: suspend () -> String?,
    private val transfer: suspend (owner: String, id: String, partial: File, progress: (Float) -> Unit) -> Unit,
    /** Asks Android to call [run]. */
    private val start: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private enum class Failure { STORAGE, SYNC }

    /** [stalls] counts the runs in a row that brought no new data. */
    @Serializable
    private data class Item(
        val owner: String, val id: String, val failure: Failure? = null, val failedAt: Long = 0, val stalls: Int = 0,
    )

    private val spool = File(filesDir, HttpSyncDownloadSpool.DIRECTORY)
    private val json = Json { ignoreUnknownKeys = true }
    private val runs = Mutex()
    // Guards everything below. Never held during a transfer.
    private val lock = Mutex()
    private var items: List<Item>? = null
    private val active = mutableMapOf<String, Job>()
    private var running = false
    private val fractions = ConcurrentHashMap<String, Float>()
    private var installed = 0
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val mutable = MutableStateFlow(VideoDownloadState())
    val state = mutable.asStateFlow()

    private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun load(): List<Item> = items ?: try {
        if (file.isFile) json.decodeFromString<List<Item>>(file.readText()) else emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }.also { items = it }

    /** Memory follows a failed write unless [durable]. The next start then only repeats a finished step. */
    private fun edit(durable: Boolean = false, change: (List<Item>) -> List<Item>) {
        val before = load()
        val after = change(before)
        if (after != before) {
            try {
                if (after.isEmpty()) file.delete() else writeSidecarAtomically(file, json.encodeToString(after))
            } catch (error: IOException) {
                if (durable) throw error
            }
            items = after
        }
        publish()
    }

    private fun publish() {
        val items = load()
        mutable.update {
            VideoDownloadState(items.associate { item ->
                item.id to when (item.failure) {
                    null -> VideoDownload(fractions[item.id])
                    Failure.STORAGE -> VideoDownload(error = R.string.video_bad_storage)
                    Failure.SYNC -> VideoDownload(error = R.string.video_sync_failed)
                }
            }, installed)
        }
    }

    private fun partial(id: String) = File(spool, "$PREFIX$id")

    suspend fun add(owner: String, id: String) {
        val idle = locked {
            edit(durable = true) { list ->
                if (list.any { it.owner == owner && it.id == id && it.failure == null }) list
                else list.filter { it.id != id } + Item(owner, id)
            }
            !running
        }
        wake.trySend(Unit)
        if (idle) start()
    }

    /** Taken off the list first, so that nothing can bring it back. */
    suspend fun cancel(id: String) {
        val saved = runCatching { locked { edit(durable = true) { list -> list.filter { it.id != id } } } }
        drop(setOf(id))
        // Full storage: the partial data that is gone now made room for the shorter list.
        if (saved.isFailure) locked { edit(durable = true) { list -> list.filter { it.id != id } } }
    }

    private suspend fun drop(ids: Set<String>) {
        locked { active.filterKeys { it in ids }.values.toList() }.forEach { it.cancelAndJoin() }
        locked {
            forgetEnded()
            ids.filter { it !in active }.forEach { partial(it).deleteRecursively() }
        }
        wake.trySend(Unit)
    }

    /** A transfer cancelled before its first step never got to remove itself. */
    private fun forgetEnded() = active.values.removeAll { it.isCompleted }

    /** Called whenever the app is shown and when the library changes. Another library's downloads end, as on iOS. */
    suspend fun reconnect() {
        val owner = account()
        val gone = locked {
            val before = load()
            edit { list ->
                list.filter { it.owner == owner && (it.failure == null || now() - it.failedAt < HttpSyncDownloadSpool.ABANDONED_DOWNLOAD_MILLIS) }
            }
            val known = load().map { it.id }.toSet()
            spool.listFiles().orEmpty().map { it.name }.filter { it.startsWith(PREFIX) }.map { it.removePrefix(PREFIX) }
                .plus(before.map { it.id }).filter { it !in known }.toSet()
        }
        if (gone.isNotEmpty()) drop(gone)
        if (locked { !running && load().any { it.failure == null } }) start()
    }

    /** Works through the list. True when some episodes should be tried again later. */
    suspend fun run(): Boolean = runs.withLock {
        val held = mutableSetOf<String>()
        try {
            coroutineScope {
                while (!locked { settle(held) }) wake.receive()
            }
        } finally {
            withContext(NonCancellable) {
                locked {
                    forgetEnded()
                    running = false
                }
            }
        }
        held.isNotEmpty()
    }

    /** Fills the free places. The last check and [running] change together, so [add] is never missed. */
    private fun CoroutineScope.settle(held: MutableSet<String>): Boolean {
        forgetEnded()
        for (item in load()) {
            if (active.size == PARALLEL) break
            if (item.failure == null && item.id !in active && item.id !in held) active[item.id] = launch { attempt(item, held) }
        }
        running = active.isNotEmpty()
        return !running
    }

    private suspend fun attempt(item: Item, held: MutableSet<String>) {
        try {
            var moved = false
            val end = StorageCleanupWork.hold(partial(item.id)).use { receive(item) { moved = true } }
            withContext(NonCancellable) {
                locked {
                    if (end != End.LATER && end != End.FAILED) partial(item.id).deleteRecursively()
                    fractions.remove(item.id)
                    if (end == End.INSTALLED) installed++
                    val stalls = if (moved) 0 else item.stalls + 1
                    if (end == End.LATER && stalls < MAX_STALLS) held.add(item.id)
                    edit { list ->
                        list.mapNotNull { current ->
                            if (current.id != item.id) return@mapNotNull current
                            when {
                                end == End.INSTALLED || end == End.OTHER_LIBRARY -> null
                                end == End.FULL -> current.copy(failure = Failure.STORAGE, failedAt = now(), stalls = 0)
                                item.id in held -> current.copy(stalls = stalls)
                                else -> current.copy(failure = Failure.SYNC, failedAt = now(), stalls = 0)
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                locked {
                    active.remove(item.id)
                    if (fractions.remove(item.id) != null) publish()
                }
            }
            wake.trySend(Unit)
        }
    }

    private enum class End { INSTALLED, OTHER_LIBRARY, FULL, GONE, FAILED, LATER }

    /** A short outage is waited out here. Leaving would give up the right to run in the background. */
    private suspend fun receive(item: Item, moved: () -> Unit): End {
        var best: Float? = null
        var failures = 0
        while (true) {
            var progressed = false
            try {
                transfer(item.owner, item.id, partial(item.id)) { fraction ->
                    val known = best
                    if (known != null && fraction > known) {
                        progressed = true
                        moved()
                    }
                    best = maxOf(known ?: fraction, fraction)
                    report(item.id, fraction)
                }
                return End.INSTALLED
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is VideoException) return when (error.problem) {
                    VideoProblem.DUPLICATE -> End.INSTALLED
                    VideoProblem.STORAGE -> End.FULL
                    else -> End.GONE
                }
                if (runCatching { account() }.getOrDefault(item.owner) != item.owner) return End.OTHER_LIBRARY
                if (error is VideoTransferRejected) return End.GONE
                if ((error as? HttpSyncException)?.httpCode.isFinal()) return End.FAILED
            }
            if (progressed) failures = 0
            if (failures == RETRY_MILLIS.size) return End.LATER
            pause(RETRY_MILLIS[failures++])
        }
    }

    // Timeouts, rate limits and server faults pass. Every other refusal stays the same.
    private fun Int?.isFinal() = this in 400..499 && this != 408 && this != 429

    private fun report(id: String, fraction: Float) {
        fractions[id] = fraction
        mutable.update { state ->
            // A cancelled transfer can still report once. It must not bring its row back.
            if (state.items[id]?.error != null || id !in state.items) state
            else state.copy(items = state.items + (id to VideoDownload(fraction)))
        }
    }

    private companion object {
        const val PREFIX = "video-"
        const val PARALLEL = 2
        /** With Android's growing pauses between runs, about an hour without any data. */
        const val MAX_STALLS = 8
        val RETRY_MILLIS = longArrayOf(5_000L, 15_000L, 45_000L)
    }
}
