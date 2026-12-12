package moe.antimony.hoshi.epub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import moe.antimony.hoshi.core.shared.HoshiCore
import moe.antimony.hoshi.features.sync.http.deriveSyncId
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.storage.writeSidecarAtomically
import java.io.File
import java.io.FileNotFoundException
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@Serializable
data class ReadingPosition(val chapterIndex: Int, val progress: Double, val characterCount: Int) {
    fun bookmark(stamp: Double) = Bookmark(chapterIndex, progress, characterCount, stamp)
    fun samePlace(other: ReadingPosition) = chapterIndex == other.chapterIndex &&
        kotlin.math.abs(progress - other.progress) < 0.00000001
    fun isValid() = chapterIndex >= 0 && progress.isFinite() && progress in 0.0..1.0 && characterCount >= 0
}

fun Bookmark.readingPosition() = ReadingPosition(chapterIndex, progress, characterCount)

@Serializable
data class ReadingPositionEvent(
    val id: String,
    val deviceId: String,
    val deviceName: String,
    val originId: String,
    val sequence: Long,
    val sessionId: String,
    val action: String,
    val from: ReadingPosition?,
    val position: ReadingPosition,
    /** Actual action time; never refreshed by disk writes, retries or sync application. */
    val occurredAt: Double,
    /** Monotonic compatibility timestamp for released timestamp-only clients. */
    val compatibilityAt: Double,
    val basedOn: String? = null,
    val seen: Map<String, Long> = emptyMap(),
    val missingTimestamp: Boolean = false,
    val bookId: String = "",
) {
    fun bookmark(): Bookmark = position.bookmark(compatibilityAt).let {
        if (missingTimestamp) it.copy(lastModified = null) else it
    }
    fun isValid() = id.isNotBlank() && id.length <= 128 && deviceId.isNotBlank() &&
        originId.isNotBlank() && originId.length <= 128 && sequence > 0 &&
        position.isValid() && (from?.isValid() != false) && abs(occurredAt) <= MAX_POSITION_SECONDS &&
        compatibilityAt <= MAX_POSITION_SECONDS && compatibilityAt >= occurredAt && seen.size <= 256 &&
        seen.all { it.key.length in 1..128 && it.value >= 0 }
}

/** Own-writer wire format, stored separately from all released bookmark formats. */
@Serializable
data class ReadingPositionJournal(
    val version: Int = 1,
    val bookId: String,
    val deviceId: String,
    val events: List<ReadingPositionEvent>,
    val heads: List<ReadingPositionEvent>,
)

@Serializable
data class ReadingPositionState(
    val bookId: String,
    val heads: Map<String, ReadingPositionEvent> = emptyMap(),
    val events: List<ReadingPositionEvent> = emptyList(),
    val pending: Set<String> = emptySet(),
) {
    private val graph: PositionGraph by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Json.decodeFromJsonElement(HoshiCore.call("conflicts.position-graph", buildJsonObject {
            put("heads", Json.encodeToJsonElement(heads.map { (origin, event) -> event.summary(origin) }))
        }))
    }

    fun frontier(): Map<String, Long> = graph.frontier.associate { it.origin to it.sequence }

    fun winner(): ReadingPositionEvent? = graph.winner?.let { heads.values.elementAt(it) }

    fun merging(incoming: Collection<ReadingPositionEvent>, ownPending: Set<String> = emptySet()): ReadingPositionState {
        require(incoming.all(ReadingPositionEvent::isValid)) { "Invalid reading position event" }
        val additions = incoming.toList()
        val plan = Json.decodeFromJsonElement<PositionMergePlan>(
            HoshiCore.call("conflicts.position-merge", buildJsonObject {
                put("heads", Json.encodeToJsonElement(heads.map { (origin, event) -> event.summary(origin, withSeen = false) }))
                put("history", Json.encodeToJsonElement(events.map { it.historySummary() }))
                put("incoming", Json.encodeToJsonElement(additions.map { it.historySummary(withOrigin = true) }))
                put("pending", Json.encodeToJsonElement(pending + ownPending))
            }),
        )
        val mergedHeads = heads.toMutableMap()
        for (index in plan.updatedHeads) {
            val event = additions[index]
            mergedHeads[event.originId] = event
        }
        val allEvents = events + additions
        return copy(heads = mergedHeads, events = plan.events.map(allEvents::get), pending = plan.pending.toSet())
    }
}

@Serializable
private data class PositionGraph(val winner: Int?, val frontier: List<PositionObservation>)

@Serializable
private data class PositionObservation(val origin: String, val sequence: Long)

@Serializable
private data class PositionMergePlan(val updatedHeads: List<Int>, val events: List<Int>, val pending: List<String>)

@Serializable
private data class PositionHeadSummary(
    val key: String,
    val id: String,
    val originId: String,
    val sequence: Long,
    val compatibilityAt: Double,
    val occurredAt: Double,
    val seen: List<PositionObservation> = emptyList(),
)

@Serializable
private data class PositionHistorySummary(
    val id: String,
    val deviceId: String,
    val compatibilityAt: Double,
    val originId: String = "",
    val sequence: Long = 0,
)

private fun ReadingPositionEvent.summary(key: String, withSeen: Boolean = true) = PositionHeadSummary(
    key, id, originId, sequence, compatibilityAt, occurredAt,
    if (withSeen) seen.map { (origin, number) -> PositionObservation(origin, number) } else emptyList(),
)

private fun ReadingPositionEvent.historySummary(withOrigin: Boolean = false) =
    if (withOrigin) PositionHistorySummary(id, deviceId, compatibilityAt, originId, sequence)
    else PositionHistorySummary(id, deviceId, compatibilityAt)

/**
 * Frozen observed context: an old reader cannot claim it saw a later remote bookmark, except
 * one at exactly the position it shows ([adoptSamePlace]), which reopening would show too.
 */
class ReadingPositionSession internal constructor(
    val initialBookmark: Bookmark?,
    private val device: DeviceIdentity,
    private val originId: String,
    private val sequence: AtomicLong,
    initialState: ReadingPositionState,
) {
    private val sessionId = UUID.randomUUID().toString()
    private var previous = initialBookmark?.readingPosition() ?: ReadingPosition(0, 0.0, 0)
    private var parent = initialState.winner()?.id
    private var stamp = initialBookmark?.lastModified ?: 0.0
    private var lastNavigationSequence = 0L
    private var seen = initialState.frontier().toMutableMap()
    internal val bookId = initialState.bookId

    /** An older disk snapshot may still be catching up with this session's own page turn. */
    @Synchronized
    internal fun needsReload(state: ReadingPositionState): Boolean {
        val winner = state.winner() ?: return false
        if (previous.samePlace(winner.position)) return false
        val localWritePending = (state.heads[originId]?.sequence ?: 0L) < lastNavigationSequence
        return !localWritePending || (seen[winner.originId] ?: 0L) < winner.sequence
    }

    @Synchronized
    fun navigate(bookmark: Bookmark, action: String = "pageTurn"): ReadingPositionEvent? {
        val position = bookmark.readingPosition()
        require(position.isValid())
        if (position.samePlace(previous)) return null
        val time = requireNotNull(bookmark.lastModified).also { require(it.isFinite()) }
        val number = sequence.incrementAndGet()
        // Old clients still order by this timestamp. Causal backwards movement must remain
        // newer even if the device's wall clock went backwards; occurredAt remains factual.
        val nextStamp = nextCompatibilityTimestamp(time, stamp)
        val event = ReadingPositionEvent(UUID.randomUUID().toString(), device.id, device.name,
            originId, number, sessionId, action, previous, position, time, nextStamp, parent, seen.toMap(), bookId = bookId)
        previous = position
        parent = event.id
        stamp = nextStamp
        seen[originId] = number
        lastNavigationSequence = number
        return event
    }

    /**
     * A newer winner from elsewhere landed exactly where this reader is (an older build
     * re-saving the page it shows, another device stopping on it). Nothing moves on screen, so
     * the reader is not reloaded; it continues from that winner as a reopened reader would:
     * later moves observe it and are stamped after it, whatever this device's clock says.
     */
    @Synchronized
    internal fun adoptSamePlace(state: ReadingPositionState) {
        val winner = state.winner() ?: return
        if (winner.originId == originId || (seen[winner.originId] ?: 0) >= winner.sequence) return
        if (!winner.position.samePlace(previous)) return
        // Superseded synthetic heads are never exported; a long session must not collect them.
        seen.keys.removeAll { it.startsWith("legacy-") && it !in state.heads }
        seen[winner.originId] = winner.sequence
        parent = winner.id
        stamp = maxOf(stamp, winner.compatibilityAt)
    }
}

/**
 * Owns bookmark intent/history and the durable event outbox. bookmark.json remains the exact
 * released projection. Journal writes precede projection writes, so reopening recovers a crash
 * between the two. Every local/remote projection writer uses the same per-book mutex here.
 */
class ReadingPositionRepository(
    directory: File,
    private val storage: BookSidecarDataSource,
    private val suppliedDevice: DeviceIdentity? = null,
    booksDirectory: File? = null,
) {
    // No file access during app construction. The ID is generated locally during restore,
    // never trusted from the archive, and lives inside the atomically replaced Books folder.
    val directory: File by lazy {
        val marker = booksDirectory?.resolve(RESTORED_POSITION_STORE)
        if (marker == null || !marker.isFile) directory
        else directory.resolve(UUID.fromString(marker.readText()).toString())
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val identityLock = Mutex()
    private var origin: String? = null
    private var device: DeviceIdentity? = null
    private val sequence = AtomicLong()
    /** Per book with this device's history: its unsent event ids. Polls read this, not every journal. */
    private val outbox = ConcurrentHashMap<String, Set<String>>()
    private val scanLock = Mutex()

    // Keep a mixed legacy journal available for manual recovery without attributing it to
    // either title. The directory also records keys that cached map uploads must omit.
    private val ambiguousDirectory get() = directory.resolve("ambiguous")
    private val ambiguous by lazy {
        ConcurrentHashMap.newKeySet<String>().apply {
            ambiguousDirectory.listFiles().orEmpty().filter { it.extension == "json" }
                .forEach { add(it.nameWithoutExtension) }
        }
    }

    internal suspend fun quarantineCollision(id: String) = withContext(Dispatchers.IO) {
        require(id.matches(Regex("[a-z0-9_]+")))
        scanLock.withLock {
            locks.getOrPut(id) { Mutex() }.withLock {
                val original = fileFor(id)
                ambiguousDirectory.mkdirs()
                ambiguousDirectory.resolve("$id.pending").createNewFile()
                val target = ambiguousDirectory.resolve("$id.json")
                if (original.exists()) {
                    // A lone book may reuse a slug between two splits. Keep both histories.
                    val backup = if (target.exists()) target.resolveSibling(target.name + "." + UUID.randomUUID()) else target
                    java.nio.file.Files.move(original.toPath(), backup.toPath())
                } else if (!target.exists()) {
                    java.nio.file.Files.createFile(target.toPath())
                }
                ambiguous.add(id)
                outbox.remove(id)
                sessions.remove(id)
            }
        }
    }

    // The journal stays quarantined permanently, but only an unfinished metadata rewrite
    // should rekey a singleton. A new remote book may legitimately reuse this slug.
    internal suspend fun splitPending(id: String) = withContext(Dispatchers.IO) {
        ambiguousDirectory.resolve("$id.pending").isFile
    }

    internal suspend fun finishSplit(id: String) = withContext(Dispatchers.IO) {
        java.nio.file.Files.deleteIfExists(ambiguousDirectory.resolve("$id.pending").toPath())
    }

    internal val quarantinedKeys: Set<String> get() = ambiguous

    internal fun ambiguousMapKeys(entries: List<BookEntry>): Set<String> =
        if (ambiguous.isEmpty()) emptySet() else ambiguous - entries.mapNotNull { syncIdForMetadata(it.metadata) }

    @Volatile private var scanned = false
    private val syncIndexFile get() = this.directory.resolve("sync-index.json")
    /** Readers' sessions, by book; dropped once a reader lets go of its session. */
    private val sessions = ConcurrentHashMap<String, MutableList<WeakReference<ReadingPositionSession>>>()
    private val syncIndexLock = Mutex()
    private var syncIndexGeneration = 0L

    private suspend fun identity(): Pair<DeviceIdentity, String> = identityLock.withLock {
        if (origin == null) {
            val file = directory.resolve("origin")
            val stored = file.takeIf { it.exists() }
                ?.let { runCatching { UUID.fromString(it.readText().trim()).toString() }.getOrNull() }
            // An unreadable origin is replaced: a fresh origin never collides with old sequences.
            val id = stored ?: UUID.randomUUID().toString().also {
                directory.mkdirs()
                writeSidecarAtomically(file, it)
            }
            origin = id
            device = suppliedDevice ?: DeviceIdentity(id, "Android")
        }
        requireNotNull(device) to requireNotNull(origin)
    }

    /** Starts a new causal counter, for when a lost journal hides how far the old one got. */
    private suspend fun rotateOrigin() = identityLock.withLock {
        directory.mkdirs()
        writeSidecarAtomically(directory.resolve("origin"), UUID.randomUUID().toString())
        origin = null
        device = null
    }

    suspend fun deviceId(): String = withContext(Dispatchers.IO) { identity().first.id }

    suspend fun bookId(root: File): String = storage.loadMetadata(root)?.let(::syncIdForMetadata)
        ?: requireNotNull(deriveSyncId(root.name))

    suspend fun open(root: File): ReadingPositionSession = withContext(Dispatchers.IO) {
        val id = bookId(root)
        locks.getOrPut(id) { Mutex() }.withLock {
            val state = observedProjection(id, root, read(id))
            // After the read: setting aside an unreadable journal starts a new origin.
            val (device, origin) = identity()
            val winner = state.winner()
            if (winner != null) persist(state, root)
            sequence.updateAndGet { maxOf(it, state.heads[origin]?.sequence ?: 0) }
            ReadingPositionSession(winner?.bookmark() ?: storage.loadBookmark(root),
                device, origin, sequence, state).also { session ->
                val open = sessions.getOrPut(id) { mutableListOf() }
                synchronized(open) {
                    open.removeAll { it.get() == null }
                    open += WeakReference(session)
                }
            }
        }
    }

    /** Called with the per-book lock held, after every write of [state]. */
    private fun adoptIntoOpenSessions(state: ReadingPositionState) {
        val open = sessions[state.bookId] ?: return
        val live = synchronized(open) {
            open.removeAll { it.get() == null }
            open.mapNotNull { it.get() }
        }
        for (session in live) session.adoptSamePlace(state)
    }

    suspend fun record(root: File, event: ReadingPositionEvent) = withContext(Dispatchers.IO + NonCancellable) {
        val id = event.bookId.ifBlank { bookId(root) }
        locks.getOrPut(id) { Mutex() }.withLock {
            val state = observedProjection(id, root, read(id)).merging(listOf(event), setOf(event.id))
            persist(state, root)
        }
    }

    /**
     * Existing clients/importers supply a projection; importing it never assigns a new time.
     * @return whether it was adopted (it is not older than the current position).
     */
    suspend fun saveLegacy(
        root: File, bookmark: Bookmark, beforeWrite: suspend () -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        val id = bookId(root)
        locks.getOrPut(id) { Mutex() }.withLock {
            val state = observedProjection(id, root, read(id))
            val current = state.winner()
            val time = bookmark.lastModified ?: 0.0
            beforeWrite()
            if (current == null || positionWireMillis(time) > positionWireMillis(current.compatibilityAt) ||
                (positionWireMillis(time) == positionWireMillis(current.compatibilityAt) && bookmark != current.bookmark())) {
                persist(importLegacy(state, bookmark), root)
                true
            } else {
                persist(state, root)
                false
            }
        }
    }

    suspend fun merge(
        journal: ReadingPositionJournal, root: File?, beforeWrite: suspend () -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        require(journal.version == 1 && journal.bookId.isNotBlank())
        val incoming = (journal.events + journal.heads).distinctBy { it.id }
        require(incoming.size <= 512 && incoming.all { it.deviceId == journal.deviceId &&
            it.bookId == journal.bookId && it.isValid() })
        locks.getOrPut(journal.bookId) { Mutex() }.withLock {
            val before = root?.let { observedProjection(journal.bookId, it, read(journal.bookId)) } ?: read(journal.bookId)
            val old = root?.let { storage.loadBookmark(it) }?.readingPosition()
            val state = before.merging(incoming)
            beforeWrite()
            persist(state, root)
            val winner = state.winner()?.position
            winner != null && (old == null || !winner.samePlace(old)) && root != null
        }
    }

    suspend fun export(bookId: String): ReadingPositionJournal? = withContext(Dispatchers.IO) {
        locks.getOrPut(bookId) { Mutex() }.withLock {
            val own = identity().first.id
            val state = read(bookId)
            val heads = state.heads.values.filter { it.deviceId == own }
            if (heads.isEmpty()) return@withLock null
            val events = state.events.filter { it.deviceId == own }
            // Sorted, so the body published before acknowledgement hashes the same after it.
            val batch = (events.filter { it.id in state.pending }.take(200) + events.takeLast(50)).distinctBy { it.id }
                .sortedWith(compareBy<ReadingPositionEvent> { it.compatibilityAt }.thenBy { it.id })
            ReadingPositionJournal(bookId = bookId, deviceId = own, events = batch, heads = heads)
        }
    }

    suspend fun acknowledge(bookId: String, ids: Set<String>) = withContext(Dispatchers.IO + NonCancellable) {
        locks.getOrPut(bookId) { Mutex() }.withLock {
            val state = read(bookId)
            persist(state.copy(pending = state.pending - ids).merging(emptyList()), null)
        }
    }

    /**
     * Every book with a history written by this device, with its unsent event ids. The
     * directory is read once; later calls come from memory, kept current by every write.
     */
    suspend fun ownHistories(): Map<String, Set<String>> = withContext(Dispatchers.IO) {
        if (!scanned) scanLock.withLock {
            if (!scanned) {
                val own = identity().first.id
                for (file in directory.listFiles().orEmpty()) {
                    if (!file.name.startsWith("book-") || !file.name.endsWith(".json")) continue
                    // An unreadable journal is set aside when its book is next read.
                    val state = decode(file) ?: continue
                    // A write during the scan already recorded a newer state.
                    if (state.heads.values.any { it.deviceId == own }) outbox.putIfAbsent(state.bookId, state.pending)
                }
                scanned = true
            }
        }
        outbox.toMap()
    }

    /** The position sync's acknowledgements, kept beside the journals they describe. */
    internal suspend fun loadSyncIndex(): Pair<String?, Long> = withContext(Dispatchers.IO) {
        syncIndexLock.withLock {
            syncIndexFile.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() } to syncIndexGeneration
        }
    }

    /** Dropped when a journal was set aside since [generation]: it describes the lost journal. */
    internal suspend fun saveSyncIndex(text: String, generation: Long) = withContext(Dispatchers.IO + NonCancellable) {
        syncIndexLock.withLock {
            if (generation != syncIndexGeneration) return@withLock
            directory.mkdirs()
            if (!syncIndexFile.exists() || syncIndexFile.readText() != text) writeSidecarAtomically(syncIndexFile, text)
        }
    }

    /** Includes legacy writers that update the projection without a live reader notification. */
    internal suspend fun needsReaderReload(root: File, session: ReadingPositionSession): Boolean = withContext(Dispatchers.IO) {
        val id = session.bookId
        locks.getOrPut(id) { Mutex() }.withLock {
            session.needsReload(observedProjection(id, root, read(id)))
        }
    }

    suspend fun snapshot(root: File): ReadingPositionState = withContext(Dispatchers.IO) {
        val id = bookId(root)
        locks.getOrPut(id) { Mutex() }.withLock { read(id) }
    }

    /** The released bookmark map also sees a journal committed just before a process death. */
    internal suspend fun bookmarkForMap(bookId: String, root: File): Bookmark? = withContext(Dispatchers.IO) {
        if (scanned && outbox[bookId].isNullOrEmpty()) return@withContext storage.loadBookmark(root)
        locks.getOrPut(bookId) { Mutex() }.withLock {
            val projected = storage.loadBookmark(root)
            val state = fileFor(bookId).takeIf { it.isFile }?.let(::decode)
            if (state == null || state.bookId != bookId || state.pending.isEmpty()) return@withLock projected
            val winner = state.winner() ?: return@withLock projected
            if (projected == null || positionWireMillis(projected.lastModified ?: 0.0) <= positionWireMillis(winner.compatibilityAt)) {
                // A process may have died between the journal write and this projection.
                // Repair it while still holding the journal lock, before a successful exchange
                // can release the outbox entry and return to the cheap projection-only path.
                val recovered = winner.bookmark()
                if (projected != recovered && root.isDirectory) storage.saveBookmark(root, recovered)
                recovered
            } else projected
        }
    }

    private suspend fun observedProjection(id: String, root: File, state: ReadingPositionState): ReadingPositionState {
        val bookmark = storage.loadBookmark(root) ?: return state
        val winner = state.winner()
        val time = bookmark.lastModified ?: 0.0
        // This file is a projection. At an equal timestamp the durable journal wins,
        // including a crash after journal commit but before its projection was replaced.
        // Protocol-resolved equal-time changes enter explicitly through saveLegacy().
        return if (winner == null || positionWireMillis(time) > positionWireMillis(winner.compatibilityAt)) {
            importLegacy(state, bookmark)
        } else state
    }

    private fun importLegacy(state: ReadingPositionState, projected: Bookmark): ReadingPositionState {
        // Older clients and other devices' maps can hold values navigation never produces.
        // Clamp them, as the readers do, instead of making the book unopenable or a sync fail.
        val bookmark = projected.copy(
            chapterIndex = projected.chapterIndex.coerceAtLeast(0),
            progress = projected.progress.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0,
            characterCount = projected.characterCount.coerceAtLeast(0),
            lastModified = projected.lastModified?.takeIf { abs(it) <= MAX_POSITION_SECONDS },
        )
        val time = bookmark.lastModified ?: 0.0
        val id = "legacy-${digest(json.encodeToString(bookmark))}"
        // Legacy callers have already resolved timestamp/revision/ETag ties. Each exact
        // projection has a stable origin, so two devices never mistake different imported
        // positions for the same causal counter. Only its current synthetic head is needed.
        val event = ReadingPositionEvent(id, "legacy", "Legacy client", id,
            1, "legacy", "legacy", null, bookmark.readingPosition(), time, time,
            seen = state.frontier().filterKeys { it != id },
            missingTimestamp = bookmark.lastModified == null, bookId = state.bookId)
        return state.copy(heads = state.heads.filterValues { it.action != "legacy" })
            .merging(listOf(event))
    }

    private suspend fun read(id: String): ReadingPositionState {
        val file = fileFor(id)
        if (!file.exists()) return ReadingPositionState(id)
        decode(file)?.takeIf { it.bookId == id }?.let { return it }
        // One unreadable journal must not make its book unopenable or stop every sync.
        // bookmark.json still holds the position; the next sync restores this device's
        // published history. A new origin keeps new events ahead of the lost sequence.
        file.renameTo(file.resolveSibling("${file.name}.corrupt"))
        outbox.remove(id)
        // The sync's acknowledgements cover the published history that must now be read back.
        syncIndexLock.withLock {
            syncIndexGeneration++
            syncIndexFile.delete()
        }
        rotateOrigin()
        return ReadingPositionState(id)
    }

    private fun decode(file: File): ReadingPositionState? =
        runCatching { json.decodeFromString<ReadingPositionState>(file.readText()) }.getOrNull()

    private suspend fun persist(state: ReadingPositionState, root: File?) {
        directory.mkdirs()
        val file = fileFor(state.bookId)
        val text = json.encodeToString(state)
        if (!file.exists() || file.readText() != text) writeSidecarAtomically(file, text)
        val own = identity().first.id
        if (state.heads.values.any { it.deviceId == own }) outbox[state.bookId] = state.pending
        else outbox.remove(state.bookId)
        // Never resurrect a book deleted while a reader's final IO was still queued: the
        // projection is written only into the existing folder, and one removed meanwhile (even
        // between a check and the write) just has no projection left to update.
        if (root != null) state.winner()?.let { winner ->
            val bookmark = winner.bookmark()
            if (storage.loadBookmark(root) != bookmark) {
                try {
                    storage.saveBookmark(root, bookmark)
                } catch (error: FileNotFoundException) {
                    // Opening a temporary file can also fail on a full disk. Only a
                    // genuinely removed book makes the projection unnecessary.
                    if (root.isDirectory) throw error
                }
            }
        }
        adoptIntoOpenSessions(state)
    }

    private fun fileFor(id: String) = directory.resolve("book-${digest(id)}.json")
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Far beyond any real clock, and far below where wire milliseconds would overflow a Long. */
internal const val MAX_POSITION_SECONDS = 1e12
internal const val RESTORED_POSITION_STORE = ".reading-positions-generation"

/** Advance at least one representable wire millisecond, including after wall-clock correction. */
internal fun nextCompatibilityTimestamp(actionTime: Double, previous: Double): Double {
    val priorMillis = positionWireMillis(previous)
    require(priorMillis < Long.MAX_VALUE - 1) { "Reading position timestamp is out of range" }
    var next = maxOf(actionTime, (priorMillis + 1) / 1000.0 - 978_307_200L)
    while (positionWireMillis(next) <= priorMillis) next = Math.nextUp(next)
    return next
}

private fun positionWireMillis(time: Double) = ((time + 978_307_200L) * 1000.0).toLong()
