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

/** One download as the app runs it, together with the place other devices have reached. */
internal fun videoTransfer(
    sync: VideoBookSync, positions: VideoProgressSync, scope: CoroutineScope, grammar: VideoGrammarRepository? = null,
): suspend (owner: String, id: String, partial: File, progress: (Float) -> Unit) -> Unit = { owner, id, partial, progress ->
    // The request may be days old. Read the current entry and check the library again.
    val item = sync.fetch(id, owner)
    positions.repository.checkDownload(id)
    // Fetch the saved place first. The device may go offline right after the last byte.
    retryVideoSyncLater { positions.sync(id, owner, create = true) }
    val installed = sync.download(item, positions.repository, partial, progress)
    // The existing movie and subtitles are usable even on servers with no lesson files.
    if (grammar != null) scope.launch { grammar.notes(owner, installed, item).collect {} }
    // Someone may have watched on while it was downloading. The episode is ready without waiting for this.
    scope.launch { retryVideoSyncLater { positions.sync(id, owner) } }
}

/**
 * The episodes someone asked for, in order. The list and every finished part are on disk, so a
 * lost connection, a stopped job or a killed process costs at most the part in progress.
 *
 * Partial data sits beside the book downloads. It is removed when its episode is installed or
 * cancelled, when the library changes or no longer has it, and a week after a download failed. Full
 * storage keeps it, because another transfer may have filled it only for a while.
 */
internal class VideoDownloads(
    filesDir: File,
    private val file: File,
    private val account: suspend () -> String?,
    /** Reports a progress of 1 once the episode is in the library. A cancel after that comes too late. */
    private val transfer: suspend (owner: String, id: String, partial: File, progress: (Float) -> Unit) -> Unit,
    /** Asks Android to call [run]. */
    private val start: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private enum class Failure { STORAGE, SYNC, DAMAGED }

    /** [stalls] counts the runs in a row that brought no new data. [damaged] is the last part that did not match its hash. */
    @Serializable
    private data class Item(
        val owner: String, val id: String, val failure: Failure? = null, val failedAt: Long = 0, val stalls: Int = 0,
        val damaged: String? = null,
    )

    private val spool = File(filesDir, HttpSyncDownloadSpool.DIRECTORY)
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

    private fun load(): List<Item> = items ?: read(file).also { items = it }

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
                    Failure.DAMAGED -> VideoDownload(error = R.string.video_copy_damaged)
                }
            }, installed)
        }
    }

    private fun partial(id: String) = File(spool, "$PREFIX$id")

    /** What another attempt can continue from. A damaged part is gone again, and headers alone bring nothing. */
    private fun kept(id: String) =
        partial(id).walkTopDown().filter { it.isFile && it.extension != "resume" }.sumOf { it.length() }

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
            if (item.failure == null && item.id !in active && item.id !in held) {
                val before = kept(item.id)
                active[item.id] = launch { attempt(item, before, held) }
            }
        }
        running = active.isNotEmpty()
        return !running
    }

    private suspend fun attempt(item: Item, before: Long, held: MutableSet<String>) {
        var end: End? = null
        try {
            end = StorageCleanupWork.hold(partial(item.id)).use { receive(item, before) }
        } finally {
            withContext(NonCancellable) {
                locked {
                    // Cancelled or stopped by Android, but the episode was installed just before.
                    if (end == null && fractions[item.id] == 1f) end = End.INSTALLED
                    finish(item, end, stalls = if (kept(item.id) > before) 0 else item.stalls + 1, held)
                }
            }
            wake.trySend(Unit)
        }
    }

    /** Without an [end] the run was cut short. That is no stall, but new data still ends a series of them. */
    private fun finish(item: Item, end: End?, stalls: Int, held: MutableSet<String>) {
        active.remove(item.id)
        fractions.remove(item.id)
        if (end == End.INSTALLED) installed++
        if (end == End.LATER && stalls < MAX_STALLS) held.add(item.id)
        val failure = when (end) {
            End.FULL -> Failure.STORAGE
            End.DAMAGED -> Failure.DAMAGED
            End.GONE, End.FAILED -> Failure.SYNC
            End.LATER -> Failure.SYNC.takeIf { item.id !in held }
            End.INSTALLED, End.OTHER_LIBRARY, null -> null
        }
        if (end == End.INSTALLED || end == End.OTHER_LIBRARY || end == End.GONE) {
            partial(item.id).deleteRecursively()
        }
        edit { list ->
            list.mapNotNull { current ->
                when {
                    current.id != item.id -> current
                    end == End.INSTALLED || end == End.OTHER_LIBRARY -> null
                    failure != null -> current.copy(failure = failure, failedAt = now(), stalls = 0)
                    end != null || stalls == 0 -> current.copy(stalls = stalls)
                    else -> current
                }
            }
        }
    }

    private enum class End { INSTALLED, OTHER_LIBRARY, FULL, DAMAGED, GONE, FAILED, LATER }

    /** A short outage is waited out here. Leaving would give up the right to run in the background. */
    private suspend fun receive(item: Item, before: Long): End {
        var best = before
        var damaged = item.damaged
        var failures = 0
        while (true) {
            try {
                transfer(item.owner, item.id, partial(item.id)) { report(item.id, it) }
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
                if (error is VideoPartDamaged) {
                    // Once can be the way here. The same again is the file on the server.
                    if (error.part == damaged) return End.DAMAGED
                    damaged = error.part
                    locked { edit { list -> list.map { if (it.id == item.id) it.copy(damaged = error.part) else it } } }
                }
            }
            val here = withContext(Dispatchers.IO) { kept(item.id) }
            if (here > best) {
                best = here
                failures = 0
            }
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

    companion object {
        private const val PREFIX = HttpSyncDownloadSpool.VIDEO_PREFIX
        private const val PARALLEL = 2
        /** With Android's growing pauses between runs, one to two hours without any data. */
        private const val MAX_STALLS = 8
        private val RETRY_MILLIS = longArrayOf(5_000L, 15_000L, 45_000L)
        private val json = Json { ignoreUnknownKeys = true }

        private fun read(file: File): List<Item> = try {
            if (file.isFile) json.decodeFromString<List<Item>>(file.readText()) else emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }

        /** Whether the list in [file] has something to download. Needs nothing else of the app. */
        fun isWaiting(file: File): Boolean = runCatching { read(file) }.getOrDefault(emptyList()).any { it.failure == null }
    }
}
