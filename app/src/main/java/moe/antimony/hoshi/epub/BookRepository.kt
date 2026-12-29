package moe.antimony.hoshi.epub

import android.content.ContentResolver
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import moe.antimony.hoshi.mokuro.MangaTextStatistic
import moe.antimony.hoshi.mokuro.attributedTo
import moe.antimony.hoshi.mokuro.deduplicateMangaTextStatistics
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.ai.PretranslationStore
import moe.antimony.hoshi.features.sync.http.HttpSyncActiveBooks
import moe.antimony.hoshi.features.sync.http.HttpSyncBookLocks
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadCodec
import moe.antimony.hoshi.features.sync.http.PAYLOAD_EXCLUDED_FILES
import moe.antimony.hoshi.storage.BookCollectionAccess
import moe.antimony.hoshi.features.sync.http.deriveSyncId
import moe.antimony.hoshi.features.sync.http.holdsBook
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.importDisplayName
import moe.antimony.hoshi.importing.validateImportFile
import moe.antimony.hoshi.mokuro.MokuroBookParser
import moe.antimony.hoshi.mokuro.MokuroImportResult
import moe.antimony.hoshi.mokuro.MokuroImporter
import moe.antimony.hoshi.mokuro.sameMokuroVolume
import moe.antimony.hoshi.storage.isSidecarTemporaryFile
import moe.antimony.hoshi.storage.writeSidecarAtomically
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlin.math.abs

/**
 * Cover file materialized by a sync receiver for a book whose payload shipped none. The name is
 * excluded from the cross-platform payload content hash (see `PAYLOAD_EXCLUDED_FILES`) so a
 * receiver-generated file never makes local content look different from the origin's. Must stay
 * identical to iOS `FileNames.generatedCover`.
 */
internal const val GENERATED_COVER_FILENAME: String = ".generated_cover.jpg"

/** What [BookRepository.mergeDayTotals] applied. */
class MergedDayTotals(
    /** The day totals the merge returned; empty for a book folder that no longer exists. */
    val totals: List<ReadingStatistics>,
    /** The sidecar was rewritten, possibly with checkpoint metadata only. */
    val written: Boolean,
    /** Some day's reading time or characters here now differ from before the merge. */
    val totalsChanged: Boolean,
)

class BookRepository(
    filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fileDataSource: BookFileDataSource = BookFileDataSource(filesDir, ioDispatcher),
    private val sidecarDataSource: BookSidecarDataSource = BookSidecarDataSource(ioDispatcher),
    private val clock: BookClock = SystemBookClock,
    private val bookLocks: HttpSyncBookLocks = HttpSyncBookLocks(),
    /**
     * The device statistics entries without a device are attributed to: everything this
     * install recorded before devices were tracked, plus anything handed in without one (a
     * ッツ import). Null only in tests that do not care about devices.
     */
    private val deviceIdentity: DeviceIdentity? = null,
    private val positionDirectory: File = File(filesDir, "ReadingPositions"),
) : ReaderRouteBookRepository, SasayakiSidecarRepository {
    private var positionGeneration = -1L
    private var positions: ReadingPositionRepository? = null

    // Restore replaces all Books sidecars in one swap. Discard the corresponding in-memory
    // sessions, pending events and sync index together, including on an already running device.
    val readingPositions: ReadingPositionRepository
        @Synchronized get() {
            val generation = BookCollectionAccess.generation
            positions?.takeIf { positionGeneration == generation }?.let { return it }
            return ReadingPositionRepository(positionDirectory, sidecarDataSource, deviceIdentity, booksDirectory).also {
                positionGeneration = generation
                positions = it
            }
        }
    private val importDataSource = BookImportDataSource(
        filesDir = filesDir,
        fileDataSource = fileDataSource,
        ioDispatcher = ioDispatcher,
        sidecarDataSource = sidecarDataSource,
        bookLocks = bookLocks,
        clock = clock,
    )

    val currentBookFile: File get() = fileDataSource.currentBookFile
    val booksDirectory: File get() = fileDataSource.booksDirectory

    suspend fun loadAllBooks(): List<File> = fileDataSource.loadAllBooks()

    suspend fun loadBookEntries(sortOption: BookSortOption = BookSortOption.Recent): List<BookEntry> {
        val idReplacements = linkedMapOf<String, String>()
        val entries = loadAllBooks()
            .mapNotNull { root ->
                val migration = readBookRecord(root) ?: return@mapNotNull null
                if (migration.oldId != migration.metadata.id) {
                    idReplacements[migration.oldId] = migration.metadata.id
                }
                BookEntry(root = root, metadata = migration.metadata)
            }
        if (idReplacements.isNotEmpty()) {
            replaceShelfBookIds(idReplacements)
        }
        // Keep explicit server keys and unambiguous legacy IDs. Only split an old automatically
        // generated key when it actually aliases two books. The old shared journal cannot safely
        // be attributed to either title. Each new identity starts from its own bookmark.json.
        val counts = entries.mapNotNull { syncIdForMetadata(it.metadata) }.groupingBy { it }.eachCount()
        val duplicates = counts.filterValues { it > 1 }.keys.toMutableSet()
        // A crash between metadata writes can leave only one alias. After a completed
        // split another book may legitimately hold the old slug.
        val retired = readingPositions.quarantinedKeys
        if (retired.any { it in counts }) {
            for ((root, metadata) in entries) {
                val slug = deriveSyncId(metadata.title) ?: continue
                if (slug in retired && slug in counts && metadata.syncId != slug &&
                    metadata.syncId == deriveSyncId(metadata.title, root.name) && readingPositions.splitPending(slug)
                ) duplicates.add(slug)
            }
        }
        val distinct = if (duplicates.isEmpty()) entries else entries.map { entry ->
            val metadata = entry.metadata
            val legacy = metadata.syncId
            if (legacy !in duplicates || legacy != deriveSyncId(metadata.title)) return@map entry
            val id = deriveSyncId(metadata.title, entry.root.name) ?: return@map entry
            if (id == legacy) return@map entry
            val updated = metadata.copy(syncId = id)
            entry.copy(metadata = updated)
        }
        if (duplicates.isNotEmpty()) {
            val unused = duplicates - distinct.mapNotNull { syncIdForMetadata(it.metadata) }
            for (key in unused) readingPositions.quarantineCollision(key)
            for (i in entries.indices) {
                if (entries[i] !== distinct[i]) saveMetadata(entries[i].root, distinct[i].metadata)
            }
            for (key in unused) readingPositions.finishSplit(key)
        }
        return when (sortOption) {
            BookSortOption.Recent -> distinct.sortedByDescending { it.metadata.lastAccess }
            BookSortOption.Title -> distinct.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayTitle })
        }
    }

    override suspend fun loadBookEntry(bookId: String): BookEntry? {
        for (root in loadAllBooks()) {
            val migration = readBookRecord(root) ?: continue
            if (migration.oldId != migration.metadata.id) {
                replaceShelfBookIds(mapOf(migration.oldId to migration.metadata.id))
            }
            if (migration.metadata.id == bookId || migration.oldId == bookId) {
                val metadata = migration.metadata
                if (metadata.syncId != null && metadata.syncId == deriveSyncId(metadata.title) &&
                    metadata.syncId != deriveSyncId(metadata.title, root.name)
                ) {
                    // Direct resume may run before the first shelf scan after an upgrade.
                    return loadBookEntries().firstOrNull { it.root == root }
                }
                return BookEntry(root = root, metadata = metadata)
            }
        }
        return null
    }

    suspend fun createBookDirectory(folder: String = UUID.randomUUID().toString()): File =
        fileDataSource.createBookDirectory(folder)

    suspend fun createBookDirectoryForImportedTitle(title: String): File =
        fileDataSource.createBookDirectoryForImportedTitle(title)

    suspend fun loadMetadata(bookRoot: File): BookMetadata? =
        sidecarDataSource.loadMetadata(bookRoot)

    override suspend fun saveMetadata(bookRoot: File, metadata: BookMetadata) {
        sidecarDataSource.saveMetadata(bookRoot, metadata)
    }

    suspend fun coverFile(entry: BookEntry): File? = fileDataSource.coverFile(entry)

    suspend fun metadataCoverPath(bookRoot: File, coverHref: String?): String? =
        fileDataSource.metadataCoverPath(bookRoot, coverHref)

    override suspend fun syncedCoverPath(bookRoot: File, coverHref: String?): String? =
        fileDataSource.syncedCoverPath(bookRoot, coverHref)

    suspend fun deleteBook(
        bookRoot: File,
        releasePersistedSasayakiAudioUri: (String) -> Unit = {},
    ) {
        val metadata = loadMetadata(bookRoot)
        val removedId = metadata?.id ?: bookRoot.name
        loadSasayakiPlayback(bookRoot)?.audioUri?.let { uri ->
            val stillLinked = withContext(Dispatchers.IO) {
                moe.antimony.hoshi.features.sasayaki.hasLinkedAudiobook(bookRoot.parentFile, uri, excluding = bookRoot)
            }
            if (!stillLinked) runCatching { releasePersistedSasayakiAudioUri(uri) }
        }
        // The book goes, its reading history stays: Today, the streak and every total still
        // count the days read in it, here and (through sync) on every other device. The folder
        // is first moved aside in one step, so a statistics save landing meanwhile (a reader's
        // last one included) either went into it and is kept from the moved copy, or finds it
        // gone and goes to the history. Nothing here takes the per-book sync lock: sync
        // deletes inside its open-book gate, and re-imports take the book lock before that gate.
        val syncId = metadata?.let(::syncIdForMetadata)?.takeIf(::isUsableStatisticsHistoryName)
        if (syncId != null) retiredBookRoots[bookRoot.canonicalPath] = syncId
        // Once started, never stopped halfway: a moved folder would hide the book's days.
        withContext(NonCancellable) {
            val retired = moe.antimony.hoshi.features.ai.AiChatHistoryStore.retiring(bookRoot) {
                fileDataSource.retireBook(bookRoot)
            } ?: return@withContext
            retiring += retired.name
            try {
                suspend fun keep(): Boolean = syncId == null || try {
                    keepStatisticsHistory(retired, syncId, metadata.displayTitle)
                    true
                } catch (_: Exception) {
                    false
                }
                // Copying the history fails on a full disk. The book's own files are of no use any
                // more, and removing them first may be all the room that needs.
                val kept = keep() || run {
                    fileDataSource.deleteRetiredContent(retired)
                    keep()
                }
                // A failed copy leaves the moved folder (off the shelf already) for the next start.
                if (kept) fileDataSource.deleteRetired(retired)
            } finally {
                retiring -= retired.name
            }
        }
        invalidateHistoryNames()
        statisticsChangeCounter.update { it + 1 }
        // The files are gone, so the shelf must know even when its own list cannot be saved.
        noteLibraryChange()
        try {
            updateShelves { it.placing(setOf(removedId), shelfName = null) }
        } finally {
            announceLibraryChanges()
        }
    }

    suspend fun loadShelves(): List<BookShelf> =
        sidecarDataSource.loadShelves(fileDataSource.booksDirectory).orEmpty()

    /** Like [loadShelves], but a damaged file throws [DamagedSidecarException] instead of reading as no shelves. */
    suspend fun readShelvesStrictly(): List<BookShelf> =
        sidecarDataSource.readShelvesStrictly(booksDirectory).orEmpty()

    /** For a list made elsewhere. A change to the current shelves goes through [updateShelves]. */
    suspend fun saveShelves(shelves: List<BookShelf>) {
        sidecarDataSource.saveShelves(fileDataSource.booksDirectory, shelves)
    }

    /**
     * Changes the shelves as they are at this moment, in one step: the user and a running sync edit
     * them at the same time, and one saving a list it had read earlier undid the other's change,
     * which sync then published as the newest choice. Returns whether [change] changed anything.
     */
    suspend fun updateShelves(change: (List<BookShelf>) -> List<BookShelf>): Boolean = shelfEdits.withLock {
        val before = try {
            readShelvesStrictly()
        } catch (damaged: DamagedSidecarException) {
            // The next save would replace every shelf in it, so its bytes are kept first.
            if (!preserveUnreadable(damaged.file)) throw damaged
            emptyList()
        }
        val after = change(before)
        if (after == before) return@withLock false
        saveShelves(after)
        noteLibraryChange()
        true
    }

    private val unannouncedChange = java.util.concurrent.atomic.AtomicBoolean()
    private val libraryVersionCounter = MutableStateFlow(0L)

    /** Moves when a shelf on screen has something else to show than when it was last read. */
    val libraryVersion: StateFlow<Long> = libraryVersionCounter

    /**
     * Sync added, replaced or moved a book. A shelf hears of it from [announceLibraryChanges], once
     * the pass has also given the book its position: opened before that, the first page would be
     * published as the newest one.
     */
    internal fun noteLibraryChange() = unannouncedChange.set(true)

    internal fun announceLibraryChanges() {
        if (unannouncedChange.getAndSet(false)) libraryVersionCounter.update { it + 1 }
    }

    suspend fun shelvesLastModifiedMillis(): Long? =
        sidecarDataSource.shelvesLastModifiedMillis(fileDataSource.booksDirectory)

    private suspend fun replaceShelfBookIds(idReplacements: Map<String, String>) {
        updateShelves { shelves ->
            shelves.map { shelf -> shelf.copy(bookIds = shelf.bookIds.map { idReplacements[it] ?: it }) }
        }
    }

    override suspend fun loadBookmark(bookRoot: File): Bookmark? =
        sidecarDataSource.loadBookmark(bookRoot)

    override suspend fun saveBookmark(bookRoot: File, bookmark: Bookmark) {
        readingPositions.saveLegacy(bookRoot, bookmark)
    }

    /** Explicit shelf actions observe the current position, including after a clock correction. */
    suspend fun navigateReadingPosition(bookRoot: File, bookmark: Bookmark, action: String) {
        readingPositions.open(bookRoot).navigate(bookmark, action)?.let { readingPositions.record(bookRoot, it) }
    }

    /**
     * A position the reader explicitly asked to import (ッツ "Import"). As on iOS it replaces the
     * current one even when its source is older. A newer one keeps its source time; an older one
     * becomes this device's navigation now, so HTTP sync and released map clients adopt it too.
     */
    suspend fun importReadingPosition(bookRoot: File, bookmark: Bookmark, action: String) {
        if (readingPositions.saveLegacy(bookRoot, bookmark)) return
        navigateReadingPosition(bookRoot, bookmark.copy(lastModified = currentAppleReferenceDateSeconds()), action)
    }

    override suspend fun openReadingPosition(bookRoot: File): ReadingPositionSession = readingPositions.open(bookRoot)

    override suspend fun recordReadingPosition(bookRoot: File, event: ReadingPositionEvent) {
        readingPositions.record(bookRoot, event)
    }

    override suspend fun loadStatistics(bookRoot: File): List<ReadingStatistics> {
        foldStatisticsHistorySafely(bookRoot)
        return bookLocks.withBookLock(bookRoot) {
            val onDisk = readStatisticsSidecar(bookRoot)
            val attributed = onDisk.legacyAttributed(bookRoot)
            // A file from before devices were tracked is rewritten once, so every reader of the
            // file (screens, sync uploads) sees the same attribution.
            if (attributed != onDisk) runCatching { sidecarDataSource.saveStatistics(bookRoot, attributed) }
            attributed
        }
    }

    /**
     * Merges [statistics] into the sidecar entry by entry (newest `lastStatisticModified` wins
     * per day and device) instead of overwriting it. A reader only knows the days it loaded
     * plus today, so a plain overwrite would drop days that a sync import added while the book
     * was open. Entries without a device are stored as they are (see [legacyAttributed]).
     * A save never brings a deleted book's folder back: one for a book deleted meanwhile goes
     * to its reading history, any other is dropped.
     */
    override suspend fun saveStatistics(bookRoot: File, statistics: List<ReadingStatistics>) {
        // Not cancellable: the manga reader cancels its debounced save when the next page turn
        // arrives, and a write that has already reached the file must still signal the change.
        withContext(NonCancellable) {
            writeStatistics(bookRoot) { target ->
                val onDisk = readStatisticsSidecar(target, forWrite = true).legacyAttributed(target)
                sidecarDataSource.saveStatistics(target, (statistics + onDisk).deduplicateReadingStatistics())
            }
            statisticsChangeCounter.update { it + 1 }
        }
    }

    /** Overwrites the sidecar wholesale; readers never call this. */
    suspend fun replaceStatistics(bookRoot: File, statistics: List<ReadingStatistics>) {
        withContext(NonCancellable) {
            writeStatistics(bookRoot) { target -> sidecarDataSource.saveStatistics(target, statistics) }
            statisticsChangeCounter.update { it + 1 }
        }
    }

    /** Deleted book folders -> their sync id, so a statistics save landing after the delete reaches the history. */
    private val retiredBookRoots = ConcurrentHashMap<String, String>()

    /**
     * Runs a statistics write on [bookRoot] under its lock, only while the folder exists: the
     * sidecar writes never create a folder, so a write racing a delete fails instead of bringing
     * the deleted book back as an untitled one. A write for a book deleted meanwhile is redone
     * on its history folder; any other write for a missing folder is dropped.
     */
    private suspend fun writeStatistics(bookRoot: File, write: suspend (File) -> Unit) {
        val wrote = try {
            bookLocks.withBookLock(bookRoot) {
                if (!bookRoot.isDirectory) return@withBookLock false
                write(bookRoot)
                true
            }
        } catch (error: IOException) {
            // A live book needs a visible retry, including the last save on reader exit.
            if (bookRoot.isDirectory) throw error
            false
        }
        if (wrote) return
        val syncId = retiredBookRoots[bookRoot.canonicalPath] ?: return
        try {
            writeHistory(syncId, write = write)
        } catch (_: IOException) {
        }
    }

    /**
     * A statistics sidecar's entries. An unreadable file is moved to `Books/.unreadable/` first:
     * the next save then starts from the entries that are readable instead of overwriting the
     * only copy of the rest.
     */
    private suspend fun readStatisticsSidecar(root: File, forWrite: Boolean = false): List<ReadingStatistics> =
        readSidecar(forWrite) { sidecarDataSource.readStatisticsStrictly(root) }

    private suspend fun readMangaTextSidecar(root: File, forWrite: Boolean = false): List<MangaTextStatistic> =
        readSidecar(forWrite) { sidecarDataSource.readMangaTextStatisticsStrictly(root) }

    /**
     * A damaged file (it cannot be decoded) is set aside and reads as empty. A file that cannot
     * be read at the moment reads as empty for display, but fails a read made to write: writing
     * then would replace days that are still there.
     */
    private suspend fun <T> readSidecar(forWrite: Boolean, read: suspend () -> List<T>?): List<T> = try {
        read().orEmpty()
    } catch (damaged: DamagedSidecarException) {
        if (!preserveUnreadable(damaged.file) && forWrite) throw damaged
        emptyList()
    } catch (error: IOException) {
        if (forWrite) throw error
        emptyList()
    }

    private fun preserveUnreadable(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return true
        val aside = booksDirectory.resolve(UNREADABLE_DIRECTORY_NAME)
        aside.mkdirs()
        val target = aside.resolve("${file.parentFile?.name}-${file.name}-${System.currentTimeMillis()}")
        return file.renameTo(target) || runCatching { file.copyTo(target) }.isSuccess
    }

    /**
     * Imports a collapsed TTU day under one shared identity. Device entries remain actual
     * readings; the external bucket contains only the remainder after counters already
     * included in that total. Checkpoints merge across independently importing devices, so
     * phone + tablet cannot count the same external history twice.
     *
     * Older unmarked per-device entries remain device reading: their origin cannot safely be
     * inferred. A matching re-import is a no-op, including files just exported by this device.
     */
    suspend fun applyDayTotals(
        bookRoot: File,
        dayTotals: List<ReadingStatistics>,
        replaceOtherDays: Boolean,
    ): Boolean = writeDayTotals(bookRoot, replaceOtherDays) { dayTotals }.written

    /**
     * [applyDayTotals] for totals merged with this book's days, which [merge] receives collapsed
     * by day under the book lock. A statistics save landing between a snapshot read before a
     * slow download and the write would otherwise be counted among the included counters and
     * vanish from the imported remainder.
     */
    suspend fun mergeDayTotals(
        bookRoot: File,
        replaceOtherDays: Boolean,
        merge: (localDays: List<ReadingStatistics>) -> List<ReadingStatistics>,
    ): MergedDayTotals {
        foldStatisticsHistorySafely(bookRoot)
        return writeDayTotals(bookRoot, replaceOtherDays, merge)
    }

    private suspend fun writeDayTotals(
        bookRoot: File,
        replaceOtherDays: Boolean,
        merge: (localDays: List<ReadingStatistics>) -> List<ReadingStatistics>,
    ): MergedDayTotals = withContext(NonCancellable) {
        var applied = emptyList<ReadingStatistics>()
        var totalsChanged = false
        val changed = bookLocks.withBookLock(bookRoot) {
            if (!bookRoot.isDirectory) return@withBookLock false
            val original = readStatisticsSidecar(bookRoot, forWrite = true).legacyAttributed(bookRoot)
            val before = original.collapsedByDay()
            applied = merge(before)
            if (applied.isEmpty() && !replaceOtherDays) return@withBookLock false
            val next = original.toMutableList()
            val totals = applied.collapsedByDay()
            for (total in totals) {
                val sameDay = next.filter { it.dateKey == total.dateKey }
                val current = sameDay.readingTotals()
                val sameTotal = current.readingTime == total.readingTime && current.charactersRead == total.charactersRead
                val previous = sameDay.firstOrNull { it.deviceId == TTU_STATISTICS_DEVICE_ID }
                val included = sameDay.filter { it.deviceId != TTU_STATISTICS_DEVICE_ID }.associate { entry ->
                    // The null bucket is shared legacy history, not this importing device.
                    (entry.deviceId ?: "") to ImportedReadingCheckpoint(
                        entry.charactersRead, entry.readingTime, entry.lastStatisticModified,
                        entry.readingTimeByHour, entry.timeZone,
                    )
                }.toSortedMap()
                val previousBaseline = previous?.importedBaseline
                val sourceHours = total.readingTimeByHour.ifEmpty {
                    previousBaseline?.readingTimeByHour
                        ?.takeIf { previousBaseline.readingTime == total.readingTime }.orEmpty()
                }
                val baseline = ImportedReadingBaseline(
                    charactersRead = total.charactersRead,
                    readingTime = total.readingTime,
                    sourceModified = total.lastStatisticModified,
                    readingTimeByHour = sourceHours,
                    timeZone = total.timeZone ?: previousBaseline?.timeZone,
                    includedDevices = included,
                )
                // Real device counters can already exceed an older external total. The
                // baseline is still unchanged; do not rewrite it on every repeated import.
                if (previousBaseline == baseline) continue
                val imported = total.copy(
                    deviceId = TTU_STATISTICS_DEVICE_ID,
                    deviceName = null,
                    // A metadata-only checkpoint does not advance the exported source time.
                    lastStatisticModified = if (sameTotal) maxOf(total.lastStatisticModified, previous?.lastStatisticModified ?: 0L)
                        else maxOf(total.lastStatisticModified, (previous?.lastStatisticModified ?: -1L) + 1),
                    importedBaseline = baseline,
                ).withImportedResidual()
                if (previous != null) next.remove(previous)
                next += imported
            }
            if (replaceOtherDays) {
                val keep = totals.map { it.dateKey }.toSet()
                // Absence cannot delete a bucket in HTTP's union merge: a stale server or
                // second device would restore it. Retain a newer zero checkpoint instead,
                // replacing external history without removing anyone's actual reading.
                for (index in next.indices) {
                    val previous = next[index]
                    if (previous.deviceId != TTU_STATISTICS_DEVICE_ID || previous.dateKey in keep) continue
                    val cleared = ImportedReadingBaseline(charactersRead = 0, readingTime = 0.0, sourceModified = 0L)
                    if (previous.importedBaseline == cleared) continue
                    next[index] = previous.copy(
                        lastStatisticModified = previous.lastStatisticModified + 1,
                        minReadingSpeed = 0,
                        altMinReadingSpeed = 0,
                        maxReadingSpeed = 0,
                        importedBaseline = cleared,
                    ).withImportedResidual()
                }
            }
            val merged = next.deduplicateReadingStatistics()
            if (merged == original) false else {
                sidecarDataSource.saveStatistics(bookRoot, merged)
                // A rewrite can be checkpoint metadata only: this device's counters included in
                // an unchanged total.
                totalsChanged = !merged.collapsedByDay().sameDayTotals(before)
                true
            }
        }
        if (changed) statisticsChangeCounter.update { it + 1 }
        MergedDayTotals(applied, changed, totalsChanged)
    }

    /** Days whose totals are both zero carry no reading, e.g. a cleared ッツ day's checkpoint. */
    private fun List<ReadingStatistics>.sameDayTotals(other: List<ReadingStatistics>): Boolean {
        val mine = associateBy { it.dateKey }
        val theirs = other.associateBy { it.dateKey }
        return (mine.keys + theirs.keys).all { day ->
            val a = mine[day]
            val b = theirs[day]
            (a?.charactersRead ?: 0) == (b?.charactersRead ?: 0) &&
                abs((a?.readingTime ?: 0.0) - (b?.readingTime ?: 0.0)) < 0.001
        }
    }

    suspend fun loadMangaTextStatistics(bookRoot: File): List<MangaTextStatistic> {
        foldStatisticsHistorySafely(bookRoot)
        return bookLocks.withBookLock(bookRoot) {
            val onDisk = readMangaTextSidecar(bookRoot)
            val attributed = onDisk.legacyAttributed(bookRoot)
            if (attributed != onDisk) runCatching { sidecarDataSource.saveMangaTextStatistics(bookRoot, attributed) }
            attributed
        }
    }

    /** Same day-by-day merge, and the same rule for deleted folders, as [saveStatistics]. */
    suspend fun saveMangaTextStatistics(bookRoot: File, statistics: List<MangaTextStatistic>) {
        withContext(NonCancellable) {
            writeStatistics(bookRoot) { target ->
                val onDisk = readMangaTextSidecar(target, forWrite = true).legacyAttributed(target)
                sidecarDataSource.saveMangaTextStatistics(target, (statistics + onDisk).deduplicateMangaTextStatistics())
            }
            statisticsChangeCounter.update { it + 1 }
        }
    }

    private val statisticsRestoreCounter = AtomicLong()
    internal val statisticsRestoreVersion: Long get() = statisticsRestoreCounter.get()

    /** For paths that replace book directories wholesale (backup restore) and cannot go through a save. */
    fun notifyStatisticsChanged() {
        statisticsRestoreCounter.incrementAndGet()
        invalidateHistoryNames()
        statisticsChangeCounter.update { it + 1 }
    }

    /** Where the [StatisticsHistoryEntry] folders live. */
    val statisticsHistoryDirectory: File get() = booksDirectory.resolve(STATISTICS_HISTORY_DIRECTORY_NAME)

    /** Every book whose reading history this install keeps without the book's folder. */
    suspend fun loadStatisticsHistory(): List<StatisticsHistoryEntry> = withContext(ioDispatcher) {
        recoverRetiredBooks()
        statisticsHistoryDirectory.listFiles().orEmpty()
            .filter { it.isDirectory && isUsableStatisticsHistoryName(it.name) }
            .mapNotNull { root ->
                val info = readStatisticsHistoryInfo(root) ?: return@mapNotNull null
                StatisticsHistoryEntry(
                    syncId = info.syncId,
                    root = root,
                    title = info.title?.takeIf { it.isNotBlank() } ?: info.syncId,
                    contentType = statisticsContentType(root),
                    progress = info.progress,
                )
            }
            .sortedBy { it.syncId }
    }

    /**
     * The history folder of [syncId], created on first use; null for a name that is not a
     * usable folder name. A [title], [contentType] or [progress] fills in one the folder does
     * not know yet. A new folder starts from [seedExchangeState] (the deleted book's HTTP
     * exchange state) or else an empty one: its presence means device-less days in the folder
     * came from other installs, so they are never claimed as this device's own (see
     * [legacyAttributed]).
     */
    suspend fun statisticsHistoryRoot(
        syncId: String,
        title: String? = null,
        contentType: ContentType? = null,
        seedExchangeState: File? = null,
        progress: Double? = null,
    ): File? = writeHistory(syncId, title, contentType, seedExchangeState, progress) {}

    /**
     * Creates or completes [syncId]'s history folder and runs [write] on it under one lock, so a
     * fold that removes the folder can never fall between the two.
     */
    private suspend fun writeHistory(
        syncId: String,
        title: String? = null,
        contentType: ContentType? = null,
        seedExchangeState: File? = null,
        progress: Double? = null,
        write: suspend (File) -> Unit,
    ): File? = withContext(ioDispatcher) {
        if (!isUsableStatisticsHistoryName(syncId)) return@withContext null
        val root = statisticsHistoryDirectory.resolve(syncId)
        bookLocks.withBookLock(root) {
            val existing = readStatisticsHistoryInfo(root)
            val info = StatisticsHistoryInfo(
                syncId = syncId,
                title = existing?.title?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() },
                contentType = existing?.contentType ?: contentType,
                progress = progress ?: existing?.progress,
            )
            val state = root.resolve(STATISTICS_SYNC_STATE_FILE_NAME)
            if (!state.isFile) {
                root.mkdirs()
                val seed = seedExchangeState?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
                writeSidecarAtomically(state, seed ?: "{}")
            }
            if (info != existing) writeStatisticsHistoryInfo(root, info)
            write(root)
        }
        invalidateHistoryNames()
        root
    }

    /**
     * Moves a history folder's days into [bookRoot] once that book is installed again, then
     * removes the folder. Normally done by [loadStatistics] before anything reads the book's
     * statistics, so a reader opening the reinstalled book continues today's count instead of
     * starting it again at zero (which would replace it: the newest entry of a day wins).
     */
    suspend fun absorbStatisticsHistory(history: StatisticsHistoryEntry, bookRoot: File) {
        absorbStatisticsHistory(history.root, bookRoot)
    }

    private suspend fun absorbStatisticsHistory(history: File, bookRoot: File) {
        withContext(NonCancellable + ioDispatcher) {
            // No lock is held while waiting for another: sync deletes hold the open-book gate
            // while they keep history, and re-imports hold the book lock before that gate.
            val snapshot = bookLocks.withBookLock(history) {
                if (readStatisticsHistoryInfo(history) == null) return@withBookLock null
                Triple(
                    readStatisticsSidecar(history, forWrite = true),
                    readMangaTextSidecar(history, forWrite = true),
                    historyStamp(history),
                )
            } ?: return@withContext
            val (reading, mangaText, stamp) = snapshot
            val merged = bookLocks.withBookLock(bookRoot) {
                if (!bookRoot.isDirectory) return@withBookLock false
                // Claim the book's own pre-device days first, then mark it exchanged, so the
                // device-less days of other installs the history held are never claimed.
                val ownReading = readStatisticsSidecar(bookRoot, forWrite = true).legacyAttributed(bookRoot)
                val ownMangaText = readMangaTextSidecar(bookRoot, forWrite = true).legacyAttributed(bookRoot)
                val state = bookRoot.resolve(STATISTICS_SYNC_STATE_FILE_NAME)
                if (!state.isFile) writeSidecarAtomically(state, "{}")
                if (reading.isNotEmpty() || ownReading.isNotEmpty()) {
                    sidecarDataSource.saveStatistics(bookRoot, (reading + ownReading).deduplicateReadingStatistics())
                }
                if (mangaText.isNotEmpty() || ownMangaText.isNotEmpty()) {
                    sidecarDataSource.saveMangaTextStatistics(bookRoot, (mangaText + ownMangaText).deduplicateMangaTextStatistics())
                }
                true
            }
            // The book vanished meanwhile (deleted): the history stays.
            if (!merged) return@withContext
            bookLocks.withBookLock(history) {
                // Days that reached the history meanwhile stay for the next fold.
                if (historyStamp(history) != stamp) return@withBookLock
                // history.json first: a folder half removed by a crash is never taken for history.
                history.resolve(STATISTICS_HISTORY_INFO_FILE_NAME).delete()
                history.deleteRecursively()
            }
            invalidateHistoryNames()
            statisticsChangeCounter.update { it + 1 }
        }
    }

    /** Identity, time and size of the history's statistics files: an atomic replace changes the identity. */
    private fun historyStamp(history: File): List<Any?> =
        listOf(STATISTICS_FILE_NAME, MANGA_STATISTICS_FILE_NAME).map { name ->
            runCatching {
                val attributes = Files.readAttributes(history.resolve(name).toPath(), BasicFileAttributes::class.java)
                Triple(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size())
            }.getOrNull()
        }

    /** [foldStatisticsHistory] that never fails a load: the history then stays for the next attempt. */
    private suspend fun foldStatisticsHistorySafely(bookRoot: File) {
        try {
            foldStatisticsHistory(bookRoot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /** Folds the history kept for [bookRoot]'s book back into it (see [absorbStatisticsHistory]). */
    private suspend fun foldStatisticsHistory(bookRoot: File) {
        if (bookRoot.parentFile?.name == STATISTICS_HISTORY_DIRECTORY_NAME) return
        recoverRetiredBooks()
        val names = historyNames()
        if (names.isEmpty() || !bookRoot.isDirectory) return
        val syncId = sidecarDataSource.loadMetadata(bookRoot)?.let(::syncIdForMetadata) ?: return
        if (syncId !in names) return
        absorbStatisticsHistory(statisticsHistoryDirectory.resolve(syncId), bookRoot)
    }

    private val historyGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var historyNamesCache: Pair<Long, Set<String>>? = null

    /** Names of the history folders; listed again after any change this repository makes to them. */
    private suspend fun historyNames(): Set<String> {
        val generation = historyGeneration.get()
        historyNamesCache?.takeIf { it.first == generation }?.let { return it.second }
        val names = withContext(ioDispatcher) {
            statisticsHistoryDirectory.list().orEmpty().filter(::isUsableStatisticsHistoryName).toSet()
        }
        // Stored under the generation it was listed for: a change meanwhile makes it stale.
        historyNamesCache = generation to names
        return names
    }

    private fun invalidateHistoryNames() {
        historyGeneration.incrementAndGet()
    }

    /**
     * Copies a deleted book's statistics into its history folder, from the folder [retired] the
     * book was moved to. Reads without the book lock (the files are replaced atomically);
     * creating and writing the history happen under one lock.
     */
    private suspend fun keepStatisticsHistory(retired: File, syncId: String, title: String) {
        val reading = readStatisticsSidecar(retired, forWrite = true).legacyAttributed(retired)
        val contentType = bookContentType(retired)
        val mangaText = if (contentType == ContentType.Mokuro) {
            readMangaTextSidecar(retired, forWrite = true).legacyAttributed(retired)
        } else {
            emptyList()
        }
        if (reading.isEmpty() && mangaText.isEmpty()) return
        writeHistory(
            syncId = syncId,
            title = title.takeIf { it.isNotBlank() },
            contentType = contentType,
            seedExchangeState = retired.resolve(STATISTICS_SYNC_STATE_FILE_NAME),
            progress = knownReadingProgress(retired),
        ) { history ->
            if (reading.isNotEmpty()) {
                val kept = readStatisticsSidecar(history, forWrite = true)
                sidecarDataSource.saveStatistics(history, (reading + kept).deduplicateReadingStatistics())
            }
            if (mangaText.isNotEmpty()) {
                val kept = readMangaTextSidecar(history, forWrite = true)
                sidecarDataSource.saveMangaTextStatistics(history, (mangaText + kept).deduplicateMangaTextStatistics())
            }
        } ?: throw IOException("No history folder for $syncId")
    }

    /** The share of the book read, as the Statistics screens show it ([loadReadingProgress]); null when unknown. */
    private suspend fun knownReadingProgress(root: File): Double? {
        val total = loadBookInfo(root)?.characterCount?.takeIf { it > 0 } ?: return null
        val current = loadBookmark(root)?.characterCount ?: return null
        return (current.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
    }

    /** Names of folders a delete in this process is still moving aside or copying from. */
    private val retiring: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val retiredRecovery = kotlinx.coroutines.sync.Mutex()
    @Volatile private var retiredRecovered = false

    /**
     * A book whose deletion was interrupted (the app was stopped after the folder was moved
     * aside) still holds the only copy of its statistics: keep them, then finish the deletion.
     * Once per process, before anything lists or folds the reading history.
     */
    private suspend fun recoverRetiredBooks() {
        if (retiredRecovered) return
        retiredRecovery.withLock {
            if (retiredRecovered) return@withLock
            withContext(NonCancellable) {
                for (retired in fileDataSource.leftoverRetiredBooks()) {
                    if (retired.name in retiring) continue
                    try {
                        val metadata = sidecarDataSource.loadMetadata(retired)
                        val syncId = metadata?.let(::syncIdForMetadata)?.takeIf(::isUsableStatisticsHistoryName)
                        if (syncId != null) keepStatisticsHistory(retired, syncId, metadata.displayTitle)
                        fileDataSource.deleteRetired(retired)
                    } catch (_: Exception) {
                    }
                }
            }
            retiredRecovered = true
        }
    }

    /** The device new statistics entries of this install are attributed to, when known. */
    val statisticsDevice: DeviceIdentity? get() = deviceIdentity

    /**
     * Statistics written before devices were tracked carry no device. They are this device's
     * own history exactly when the file has never been touched by a device-aware build (no
     * entry names a device) and the book's statistics have never been exchanged over HTTP
     * sync — otherwise the same device-less days already sit on the other side under the
     * "unknown device" key, and claiming them here would count them twice after the next
     * sync. Anything that arrives without a device later (from an older client, through
     * sync) stays in that "unknown device" bucket, which is what the Statistics screens show.
     */
    private fun List<ReadingStatistics>.legacyAttributed(bookRoot: File): List<ReadingStatistics> {
        val device = deviceIdentity ?: return this
        if (!legacyAttributionApplies(bookRoot, any { it.deviceId != null })) return this
        return attributedTo(device)
    }

    @JvmName("legacyAttributedMangaText")
    private fun List<MangaTextStatistic>.legacyAttributed(bookRoot: File): List<MangaTextStatistic> {
        val device = deviceIdentity ?: return this
        if (!legacyAttributionApplies(bookRoot, any { it.deviceId != null })) return this
        return attributedTo(device)
    }

    private fun legacyAttributionApplies(bookRoot: File, anyEntryNamesADevice: Boolean): Boolean =
        !anyEntryNamesADevice && !bookRoot.resolve(STATISTICS_SYNC_STATE_FILE_NAME).isFile

    private val pendingStatisticsSaves = ConcurrentHashMap<String, MutableSet<Job>>()

    /**
     * Registers a statistics write a reader launched fire-and-forget (its dispose, ON_STOP and
     * toggle saves) so [awaitPendingStatisticsSaves] can wait for it. Call it right where the
     * coroutine is launched: the write takes the book lock only after its first IO hop, and a
     * reader opened on the same book in that gap (back, then the same cover again; the
     * sentence reader pushed over the EPUB reader; the activity recreated) would otherwise
     * read the sidecar before the previous session's final entry is in it, then overwrite that
     * entry with one built on the stale day.
     */
    fun trackStatisticsSave(bookRoot: File, save: Job) {
        val saves = pendingStatisticsSaves.computeIfAbsent(bookRoot.absolutePath) { ConcurrentHashMap.newKeySet() }
        saves += save
        save.invokeOnCompletion { saves -= save }
    }

    /** Waits for every tracked write of [bookRoot]'s statistics; readers call it before their initial load. */
    suspend fun awaitPendingStatisticsSaves(bookRoot: File) {
        pendingStatisticsSaves[bookRoot.absolutePath]?.toList()?.joinAll()
    }

    private val statisticsChangeCounter = MutableStateFlow(0L)

    /**
     * Bumped after every statistics sidecar write (reader sessions, manga page turns, sync
     * imports). Screens that aggregate statistics reload on each change, so they always show
     * what the files hold instead of a snapshot taken when they were first opened.
     */
    val statisticsChanges: StateFlow<Long> = statisticsChangeCounter

    suspend fun loadHighlights(bookRoot: File): List<ReaderHighlight> =
        sidecarDataSource.loadHighlights(bookRoot).orEmpty()

    suspend fun saveHighlights(bookRoot: File, highlights: List<ReaderHighlight>) {
        sidecarDataSource.saveHighlights(bookRoot, highlights)
    }

    suspend fun loadBookInfo(bookRoot: File): BookInfo? =
        sidecarDataSource.loadBookInfo(bookRoot)

    override suspend fun loadReaderBookInfo(bookRoot: File): BookInfo? =
        loadBookInfo(bookRoot)

    override suspend fun saveBookInfo(bookRoot: File, bookInfo: BookInfo) {
        sidecarDataSource.saveBookInfo(bookRoot, bookInfo)
    }

    override suspend fun loadSasayakiMatch(bookRoot: File): SasayakiMatchData? =
        sidecarDataSource.loadSasayakiMatch(bookRoot)

    override suspend fun saveSasayakiMatch(bookRoot: File, match: SasayakiMatchData) {
        sidecarDataSource.saveSasayakiMatch(bookRoot, match)
    }

    override suspend fun loadSasayakiPlayback(bookRoot: File): SasayakiPlaybackData? {
        SasayakiPlaybackWrites.await(SasayakiPlaybackWrites.bookKey(bookRoot))
        return sidecarDataSource.loadSasayakiPlayback(bookRoot)
    }

    override suspend fun saveSasayakiPlayback(bookRoot: File, playback: SasayakiPlaybackData) {
        coroutineScope { enqueueSasayakiPlaybackSave(bookRoot, playback, this).join() }
    }

    override fun enqueueSasayakiPlaybackSave(
        bookRoot: File,
        playback: SasayakiPlaybackData,
        scope: CoroutineScope,
    ): Job = SasayakiPlaybackWrites.enqueue(SasayakiPlaybackWrites.bookKey(bookRoot), scope) {
        sidecarDataSource.saveSasayakiPlayback(bookRoot, playback)
    }

    suspend fun loadReadingProgress(bookRoot: File): Double = loadReadingProgress(bookRoot, loadBookmark(bookRoot))

    internal suspend fun loadReadingProgress(bookRoot: File, bookmark: Bookmark?): Double {
        val total = loadBookInfo(bookRoot)?.characterCount ?: return 0.0
        if (total <= 0) return 0.0
        val current = bookmark?.characterCount ?: return 0.0
        return current.toDouble().div(total.toDouble()).coerceIn(0.0, 1.0)
    }

    override fun currentAppleReferenceDateSeconds(): Double = clock.currentAppleReferenceDateSeconds()

    suspend fun importBook(contentResolver: ContentResolver, uri: Uri): BookImport =
        importDataSource.importBook(contentResolver, uri)

    suspend fun importMokuroFolder(
        tree: DocumentFile,
        openInputStream: (Uri) -> java.io.InputStream?,
    ): BookImport = importDataSource.importMokuroFolder(tree, openInputStream)

    /**
     * Adds an EPUB the app itself wrote in [tempRoot] (a saved article) under [folderName], which
     * must be unique to it. It reaches the shelf complete, or not at all.
     *
     * Sync may have brought it from another device already, under a folder name of its own. That is
     * the same book then: a second one with its sync identity would share its position, and replace
     * its text on every device.
     */
    suspend fun installWrittenEpub(tempRoot: File, folderName: String, book: EpubBook): BookImport = LibraryPublication.withLock {
        val target = fileDataSource.newBookDirectory(folderName)
        val syncId = deriveSyncId(book.title, target.name)
        val installed = loadBookEntries().firstOrNull { syncId != null && syncIdForMetadata(it.metadata) == syncId && holdsBook(it.root) }
        if (installed != null) {
            saveMetadata(installed.root, installed.metadata.importedAgain())
            return@withLock BookImport(installed.root, alreadyInstalled = true)
        }
        check(target.list().isNullOrEmpty()) { "A book directory named $folderName already exists" }
        saveBookInfo(tempRoot, book.bookInfo)
        saveMetadata(tempRoot, BookMetadata(
            id = UUID.randomUUID().toString(),
            title = book.title,
            cover = metadataCoverPath(tempRoot, book.coverHref)?.inFolder(target.name),
            folder = target.name,
            lastAccess = currentAppleReferenceDateSeconds(),
            syncId = syncId,
            importedAt = Instant.now().toString(),
        ))
        withContext(ioDispatcher) {
            Files.move(tempRoot.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
        BookImport(target)
    }

    private suspend fun File.fallbackMetadata(): BookMetadata = withContext(ioDispatcher) {
        BookMetadata(
            id = name,
            title = null,
            cover = null,
            folder = name,
            lastAccess = (lastModified().toDouble() / 1000.0) - APPLE_REFERENCE_EPOCH_SECONDS,
        )
    }

    /** Null for a book deleted since the folders were listed; the others are still to be shown. */
    private suspend fun readBookRecord(root: File): LegacyBookMigration? = try {
        migrateLegacyBookForIosBackupCompatibility(root, loadMetadata(root))
    } catch (error: IOException) {
        if (root.isDirectory) throw error
        null
    }

    private suspend fun migrateLegacyBookForIosBackupCompatibility(
        root: File,
        storedMetadata: BookMetadata?,
    ): LegacyBookMigration {
        val stored = storedMetadata ?: try {
            // The caller found none, or none it could decode. It may have been written since, and a
            // record made up here must never replace one.
            sidecarDataSource.readMetadataStrictly(root)
        } catch (damaged: DamagedSidecarException) {
            if (!preserveUnreadable(damaged.file)) return root.fallbackMetadata().let { LegacyBookMigration(it.id, it) }
            null
        } catch (_: IOException) {
            return root.fallbackMetadata().let { LegacyBookMigration(it.id, it) }
        }
        val oldId = stored?.id ?: root.name
        val baseMetadata = stored ?: root.fallbackMetadata()
        val metadata = baseMetadata.withIosBackupCompatibleFields(root)
        if (metadata != stored) {
            saveMetadata(root, metadata)
        }
        return LegacyBookMigration(oldId = oldId, metadata = metadata)
    }

    // Legacy migration for Android builds that predate iOS-compatible Books backup.
    // Once supported users have upgraded through this path, remove this function and
    // the associated legacy migration tests; normal writes already produce this shape.
    private suspend fun BookMetadata.withIosBackupCompatibleFields(root: File): BookMetadata =
        copy(
            id = id.takeIf { it.isUuidString() } ?: UUID.randomUUID().toString(),
            folder = folder ?: root.name,
            cover = cover?.let { metadataCoverPath(root, it) ?: it },
        )

    private data class LegacyBookMigration(
        val oldId: String,
        val metadata: BookMetadata,
    )
}

interface ReaderRouteBookRepository {
    suspend fun loadBookEntry(bookId: String): BookEntry?
    suspend fun syncedCoverPath(bookRoot: File, coverHref: String?): String?
    suspend fun saveMetadata(bookRoot: File, metadata: BookMetadata)
    suspend fun loadBookmark(bookRoot: File): Bookmark?
    suspend fun saveBookmark(bookRoot: File, bookmark: Bookmark)
    suspend fun openReadingPosition(bookRoot: File): ReadingPositionSession? = null
    suspend fun recordReadingPosition(bookRoot: File, event: ReadingPositionEvent) {
        saveBookmark(bookRoot, event.position.bookmark(event.compatibilityAt))
    }
    suspend fun loadStatistics(bookRoot: File): List<ReadingStatistics>
    suspend fun saveStatistics(bookRoot: File, statistics: List<ReadingStatistics>)
    suspend fun loadReaderBookInfo(bookRoot: File): BookInfo?
    suspend fun saveBookInfo(bookRoot: File, bookInfo: BookInfo)
    fun currentAppleReferenceDateSeconds(): Double
}

interface SasayakiSidecarRepository {
    suspend fun loadSasayakiMatch(bookRoot: File): SasayakiMatchData?
    suspend fun saveSasayakiMatch(bookRoot: File, match: SasayakiMatchData)
    suspend fun loadSasayakiPlayback(bookRoot: File): SasayakiPlaybackData?
    suspend fun saveSasayakiPlayback(bookRoot: File, playback: SasayakiPlaybackData)

    fun enqueueSasayakiPlaybackSave(
        bookRoot: File,
        playback: SasayakiPlaybackData,
        scope: CoroutineScope,
    ): Job = SasayakiPlaybackWrites.enqueue(SasayakiPlaybackWrites.bookKey(bookRoot), scope) {
        saveSasayakiPlayback(bookRoot, playback)
    }
}

class BookFileDataSource(
    filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val booksDirectory: File = File(filesDir, "Books")

    val currentBookFile: File = File(booksDirectory, "current.epub")

    suspend fun loadAllBooks(): List<File> = withContext(ioDispatcher) {
        booksDirectory
            .listFiles()
            ?.filter { it.isDirectory && (!it.name.startsWith(".") || isLegacyDotBook(it)) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    suspend fun createBookDirectory(folder: String = UUID.randomUUID().toString()): File = withContext(ioDispatcher) {
        val root = newBookDirectory(folder)
        check(root.isDirectory || root.mkdirs()) { "Unable to create book directory: $folder" }
        root
    }

    /** The path of a book folder named [folder], which need not exist yet. */
    internal suspend fun newBookDirectory(folder: String): File = withContext(ioDispatcher) {
        booksDirectory.mkdirs()
        val root = booksDirectory.resolve(folder).canonicalFile
        val booksRoot = booksDirectory.canonicalFile
        require(root.path != booksRoot.path && root.path.startsWith(booksRoot.path + File.separator)) {
            "Unsafe book folder: $folder"
        }
        root
    }

    suspend fun createBookDirectoryForImportedTitle(title: String): File {
        val safeTitle = title.sanitizeImportedBookTitle()
        require(safeTitle.isNotBlank()) { "EPUB title is empty" }
        return createBookDirectory(safeTitle)
    }

    suspend fun coverFile(entry: BookEntry): File? = withContext(ioDispatcher) {
        val cover = entry.metadata.cover?.takeIf { it.isNotBlank() } ?: return@withContext null
        resolveCoverFile(entry.root, cover)
    }

    suspend fun metadataCoverPath(bookRoot: File, coverHref: String?): String? = withContext(ioDispatcher) {
        val cover = coverHref?.takeIf { it.isNotBlank() } ?: return@withContext null
        val source = resolveCoverFile(bookRoot, cover) ?: return@withContext null
        val root = bookRoot.canonicalFile
        val destination = root.resolve(source.name).canonicalFile
        if (destination.path != root.path && !destination.path.startsWith(root.path + File.separator)) {
            return@withContext null
        }
        if (source.canonicalFile != destination) {
            source.copyTo(destination, overwrite = true)
        }
        "Books/${root.name}/${destination.name}"
    }

    /**
     * Sync-install variant of [metadataCoverPath]. A root-level copy that arrived inside the
     * payload is origin content and is reused as-is; otherwise the cover is materialized under
     * the hash-excluded [GENERATED_COVER_FILENAME] so the receiver's payload content keeps
     * matching the origin's manifest. (The import-time [metadataCoverPath] copy is different:
     * it happens before upload, travels in the zip, and is therefore consistent everywhere.)
     */
    suspend fun syncedCoverPath(bookRoot: File, coverHref: String?): String? = withContext(ioDispatcher) {
        val cover = coverHref?.takeIf { it.isNotBlank() } ?: return@withContext null
        val source = resolveCoverFile(bookRoot, cover) ?: return@withContext null
        val root = bookRoot.canonicalFile
        val shipped = root.resolve(source.name).canonicalFile
        if (shipped.path == root.path || !shipped.path.startsWith(root.path + File.separator)) {
            return@withContext null
        }
        if (shipped.isFile) return@withContext "Books/${root.name}/${shipped.name}"
        val generated = root.resolve(GENERATED_COVER_FILENAME)
        if (!generated.isFile) {
            runCatching { source.copyTo(generated, overwrite = false) }.getOrNull()
                ?: return@withContext null
        }
        "Books/${root.name}/$GENERATED_COVER_FILENAME"
    }

    private fun resolveCoverFile(bookRoot: File, cover: String): File? {
        val root = bookRoot.canonicalFile
        val rootRelative = root.resolve(cover).canonicalFile
        if ((rootRelative.path == root.path || rootRelative.path.startsWith(root.path + File.separator)) && rootRelative.isFile) {
            return rootRelative
        }
        val appRoot = booksDirectory.parentFile?.canonicalFile ?: return null
        val appRelative = appRoot.resolve(cover).canonicalFile
        if ((appRelative.path == root.path || appRelative.path.startsWith(root.path + File.separator)) && appRelative.isFile) {
            return appRelative
        }
        return null
    }

    suspend fun deleteBook(bookRoot: File) = withContext(ioDispatcher) {
        val root = safeBookRoot(bookRoot)
        if (root.exists()) {
            root.deleteRecursively()
        }
    }

    /**
     * Moves a book's folder aside in one rename (`Books/.deleting-…`, hidden from the shelf), so
     * nothing can write into it or recreate it while it is being taken apart. Null when there is
     * no such folder; the folder itself when it cannot be moved.
     */
    suspend fun retireBook(bookRoot: File): File? = withContext(ioDispatcher) {
        val root = safeBookRoot(bookRoot)
        if (!root.exists()) return@withContext null
        val retired = booksDirectory.resolve("$RETIRED_PREFIX${UUID.randomUUID()}")
        if (root.renameTo(retired)) retired else root
    }

    /** Everything but the records of the reader: the statistics, and the metadata that names them. */
    suspend fun deleteRetiredContent(retired: File) = withContext(ioDispatcher) {
        retired.listFiles().orEmpty().filter { it.name !in PAYLOAD_EXCLUDED_FILES }.forEach { it.deleteRecursively() }
    }

    suspend fun deleteRetired(retired: File) = withContext(ioDispatcher) {
        if (!retired.exists()) return@withContext
        // Statistics first: a folder half deleted by a crash must never keep its days without
        // the exchange state that says whose device-less days they are.
        retired.resolve(STATISTICS_FILE_NAME).delete()
        retired.resolve(MANGA_STATISTICS_FILE_NAME).delete()
        retired.deleteRecursively()
    }

    /** Folders [retireBook] moved aside that a stopped app never finished deleting. */
    suspend fun leftoverRetiredBooks(): List<File> = withContext(ioDispatcher) {
        booksDirectory.listFiles().orEmpty().filter {
            it.isDirectory && it.name.startsWith(RETIRED_PREFIX) &&
                it.name.removePrefix(RETIRED_PREFIX).isUuidString() && !isLegacyDotBook(it)
        }
    }

    // Older imports used the title verbatim. A real retirement changed the directory name
    // but left the original folder in metadata. Never delete an import that still matches.
    private suspend fun isLegacyDotBook(root: File): Boolean {
        if (!root.resolve(METADATA_FILE_NAME).isFile) return false
        return BookSidecarDataSource(ioDispatcher).loadMetadata(root)?.folder == root.name
    }

    private fun safeBookRoot(bookRoot: File): File {
        val root = bookRoot.canonicalFile
        val booksRoot = booksDirectory.canonicalFile
        require(root.path != booksRoot.path && root.path.startsWith(booksRoot.path + File.separator)) {
            "Unsafe book directory: ${bookRoot.path}"
        }
        return root
    }

    private companion object {
        const val RETIRED_PREFIX = ".deleting-"
    }
}

class BookImportDataSource(
    private val filesDir: File,
    private val fileDataSource: BookFileDataSource,
    private val parser: EpubBookParser = EpubBookParser(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mokuroImporter: MokuroImporter = MokuroImporter(filesDir, ioDispatcher),
    private val sidecarDataSource: BookSidecarDataSource = BookSidecarDataSource(ioDispatcher),
    private val bookLocks: HttpSyncBookLocks = HttpSyncBookLocks(),
    private val clock: BookClock = SystemBookClock,
) {
    private val mokuroParser = MokuroBookParser()

    /**
     * Imports the picked file as a book. The picked file's display name selects the content
     * path: `.epub` is extracted and parsed, `.zip`/`.cbz` is treated as a mokuro manga bundle.
     * Either way the book reaches the shelf complete, with its metadata.
     */
    suspend fun importBook(contentResolver: ContentResolver, uri: Uri): BookImport = withContext(ioDispatcher) {
        val displayName = contentResolver.importDisplayName(uri)
        if (ImportFileType.Mokuro.matchesDisplayName(displayName)) {
            return@withContext importMokuro { assemble -> mokuroImporter.importFromBundle(contentResolver, uri, assemble) }
        }
        importEpub(contentResolver, uri)
    }

    /**
     * Imports a mokuro output folder picked via `ACTION_OPEN_DOCUMENT_TREE`. [tree] is the
     * picked document tree; [openInputStream] reads a SAF document's bytes.
     */
    suspend fun importMokuroFolder(
        tree: DocumentFile,
        openInputStream: (Uri) -> java.io.InputStream?,
    ): BookImport = importMokuro { assemble -> mokuroImporter.importFromTree(tree, openInputStream, assemble) }

    private suspend fun importMokuro(
        import: suspend (assemble: suspend (title: String) -> File) -> MokuroImportResult,
    ): BookImport = withImportDirectory { assembled ->
        installAssembledManga(assembled, import { assembled }.title)
    }

    /**
     * Adds a complete manga [assembled] out of sight. The same scans with the same text are the
     * book already installed, by an earlier import or by sync. Anything else becomes a volume of
     * its own: two volumes can share a title, or a generic `volume.mokuro` file name, and nothing
     * but an explicit delete may cost a book its pages, position or statistics.
     */
    internal suspend fun installAssembledManga(assembled: File, title: String): BookImport = withContext(ioDispatcher) {
        val book = mokuroParser.parse(assembled)
        val installed = installedBooks()
        val same = installed.firstOrNull { (root, metadata) ->
            metadata?.title == title && bookContentType(root) == ContentType.Mokuro && sameMokuroVolume(assembled, root)
        }
        same?.let { keepInstalled(it) }?.let { return@withContext it }
        val cover = fileDataSource.metadataCoverPath(assembled, book.coverImagePath)
        // Manga use page count as the denominator for bookshelf progress.
        val bookInfo = BookInfo(characterCount = book.pages.size, chapterInfo = emptyMap())
        BookImport(publish(assembled, title, title.sanitizeImportedBookTitle().ifBlank { "Manga" }, cover, bookInfo))
    }

    private suspend fun importEpub(contentResolver: ContentResolver, uri: Uri): BookImport {
        val displayName = contentResolver.validateImportFile(uri, ImportFileType.Epub)
        val fallbackTitle = displayName
            .substringBeforeLast('.', missingDelimiterValue = displayName)
            .takeIf { it.isNotBlank() }
        return withImportDirectory { tempRoot ->
            val job = kotlinx.coroutines.currentCoroutineContext()
            val budget = moe.antimony.hoshi.storage.ArchiveBudget.forDirectory(tempRoot) { job.ensureActive() }
            checkNotNull(contentResolver.openInputStream(uri)).use { input ->
                ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        budget.begin(entry)
                        val output = tempRoot.resolve(entry.name).canonicalFile
                        require(output.path.startsWith(tempRoot.path + File.separator)) { "Unsafe EPUB entry" }
                        if (entry.isDirectory) {
                            require(zip.read() == -1)
                            output.mkdirs()
                        } else {
                            output.parentFile?.mkdirs()
                            output.outputStream().use { budget.copy(zip, it) }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            val parsedBook = parser.parse(tempRoot, fallbackTitle = fallbackTitle)
            installImportedEpub(tempRoot, parsedBook.title, parsedBook.coverHref, parsedBook.bookInfo)
        }
    }

    /** A folder for one import that is never on the shelf, gone when [block] ends. */
    private suspend fun <T> withImportDirectory(block: suspend (File) -> T): T {
        val directory = File(filesDir, "ImportTemp/${UUID.randomUUID()}").canonicalFile
        val cleanupLease = moe.antimony.hoshi.features.storage.StorageCleanupWork.hold(directory)
        try {
            check(directory.mkdirs())
            return block(directory)
        } finally {
            directory.deleteRecursively()
            cleanupLease.close()
        }
    }

    private suspend fun installedBooks(): List<Pair<File, BookMetadata?>> =
        fileDataSource.loadAllBooks().map { it.canonicalFile to sidecarDataSource.loadMetadata(it) }

    /** The book the user imported under this title before, which importing the title again replaces. */
    private suspend fun importedEpub(safeTitle: String, title: String): File? {
        val books = fileDataSource.booksDirectory.canonicalFile
        // Up to 1.2.8 a folder had the whole title, however long.
        val names = Regex("(?:${Regex.escape(safeTitle)}|${Regex.escape(title.importedTitleName())})(?:-[1-9][0-9]*)?")
        val candidates = books.listFiles { _, name -> names.matches(name) }.orEmpty()
            .sortedWith(compareBy<File> { it.name.length }.thenBy { it.name })
        for (root in candidates) {
            if (root.canonicalFile != root || !root.isEpubDirectory()) continue
            // Old imports may have no sidecars. The package identifies them even after a
            // colliding book is removed and leaves a gap in the directory names.
            val packageTitle = try {
                parser.declaredTitle(root)
            } catch (_: uniffi.hoshiepub.EpubException) {
                continue
            }
            if ((packageTitle ?: sidecarDataSource.loadMetadata(root)?.title) == title) return root
        }
        return null
    }

    /**
     * Adds the unpacked EPUB in [tempRoot] to the library, complete with its sidecars.
     *
     * Sync installs a book under its own folder name, so the title's folder does not find it:
     * every EPUB of this title is compared, and the same content is the same book. Different
     * content replaces only a book the user imported under this title. Next to a copy sync
     * installed it becomes a book of its own, since replacing that one would replace it on every
     * device.
     *
     * One at a time for a title: a file opened twice at once is one book, which the second finds.
     */
    internal suspend fun installImportedEpub(
        tempRoot: File,
        title: String,
        coverHref: String? = null,
        bookInfo: BookInfo? = null,
    ): BookImport = bookLocks.withKeyLock("epub-import:$title") {
        val safeTitle = title.sanitizeImportedBookTitle()
        require(safeTitle.isNotBlank() && safeTitle !in setOf(".", ".."))
        val codec = HttpSyncPayloadCodec(ioDispatcher)
        val ownFiles = tempRoot.list().orEmpty().mapTo(mutableSetOf(), ::nfc)
        val contentSha = codec.computePayloadContentSha(tempRoot)
        val cover = fileDataSource.metadataCoverPath(tempRoot, coverHref)
        val imported = importedEpub(safeTitle, title)
        val same = installedBooks().firstOrNull { (root, metadata) ->
            !metadata?.title.isNullOrBlank() && (root == imported || metadata?.title == title) && root.isEpubDirectory() &&
                contentSha == codec.computePayloadContentSha(root, root.coverCopyBeside(ownFiles))
        }
        same?.let { keepInstalled(it) }
            ?: imported?.takeIf { it.isDirectory }?.let { BookImport(replaceImportedEpub(tempRoot, it, title, cover, bookInfo)) }
            ?: BookImport(publish(tempRoot, title, safeTitle, cover, bookInfo))
    }

    private fun File.isEpubDirectory(): Boolean =
        resolve("META-INF/container.xml").isFile && !resolve(MOKURO_SIDECAR_FILE).exists()

    /**
     * Importing puts a copy of the cover beside the book's own files, and it then travels with
     * the book. The file just unpacked has none, so that one file is left out of the comparison.
     */
    private fun File.coverCopyBeside(ownFiles: Set<String>): Set<String> = listFiles().orEmpty()
        .filter { it.isFile && it.name !in PAYLOAD_EXCLUDED_FILES && !it.isSidecarTemporaryFile() }
        .map { nfc(it.name) }.filter { it !in ownFiles }
        .singleOrNull()?.let(::setOf).orEmpty()

    private fun nfc(name: String): String = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)

    /** Null when sync deleted the book meanwhile: the copy just imported takes its place. */
    private suspend fun keepInstalled(book: Pair<File, BookMetadata?>): BookImport? = LibraryPublication.withLock {
        val (root, metadata) = book
        if (!root.isDirectory) return@withLock null
        // Choosing the file again also says the user wants the book, whatever another device
        // deleted before now.
        try {
            if (metadata != null) {
                val current = sidecarDataSource.loadMetadata(root)
                if (current == null || current.id != metadata.id) throw IOException("Book changed during import.")
                sidecarDataSource.saveMetadata(root, current.importedAgain())
            }
        } catch (error: IOException) {
            if (root.isDirectory) throw error
        }
        BookImport(root, alreadyInstalled = true).takeIf { root.isDirectory }
    }

    /** Completes [staged] with its sidecars and adds it to the shelf in one rename. */
    private suspend fun publish(
        staged: File,
        title: String,
        safeTitle: String,
        cover: String?,
        bookInfo: BookInfo?,
    ): File = LibraryPublication.withLock {
        val books = fileDataSource.booksDirectory.canonicalFile
        Files.createDirectories(books.toPath())
        val usedSyncIds = installedBooks().mapNotNullTo(mutableSetOf()) { (_, metadata) -> metadata?.let(::syncIdForMetadata) }
        val target = freeBookDirectory(books, title, safeTitle, usedSyncIds)
        bookInfo?.let { sidecarDataSource.saveBookInfo(staged, it) }
        sidecarDataSource.saveMetadata(staged, BookMetadata(
            id = UUID.randomUUID().toString(),
            title = title,
            cover = cover?.inFolder(target.name),
            folder = target.name,
            lastAccess = clock.currentAppleReferenceDateSeconds(),
            syncId = deriveSyncId(title, target.name),
            // A server-side deletion older than this can not wipe the fresh copy on the next sync.
            importedAt = Instant.now().toString(),
        ))
        // Until it is uploaded these are the user's own bytes, not a stale copy of the server's.
        HttpSyncPayloadCodec(ioDispatcher).markPayloadContentDirty(staged)
        Files.move(staged.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        target
    }

    /**
     * `title`, `title-1`, `title-2`, … A folder is also taken while its sync identity belongs to
     * another book: two books sharing one would share a reading position, and deleting either
     * would delete both on every device.
     */
    private fun freeBookDirectory(books: File, title: String, safeTitle: String, usedSyncIds: Set<String>): File =
        generateSequence(0) { it + 1 }
            .map { suffix -> File(books, if (suffix == 0) safeTitle else "$safeTitle-$suffix").canonicalFile }
            .first { candidate ->
                require(candidate.parentFile == books)
                !candidate.exists() && candidate.name != SHELVES_FILE_NAME && deriveSyncId(title, candidate.name) !in usedSyncIds
            }

    private suspend fun replaceImportedEpub(
        tempRoot: File,
        targetRoot: File,
        title: String,
        cover: String?,
        bookInfo: BookInfo?,
    ): File {
        // Re-importing the same title means replacing its immutable EPUB bytes while
        // retaining bookmark/metadata/statistics sidecars. Returning the old directory
        // here used to mark stale bytes as a new local payload and could upload them over
        // the server's newer copy.
        val codec = HttpSyncPayloadCodec(ioDispatcher)
        val existingMetadata = sidecarDataSource.loadMetadata(targetRoot)
        val syncId = existingMetadata?.let(::syncIdForMetadata)
            ?: deriveSyncId(title, targetRoot.name)
            ?: error("Unable to derive a sync identity for $title")
        bookInfo?.let { sidecarDataSource.saveBookInfo(tempRoot, it) }
        val contentSha = codec.computePayloadContentSha(tempRoot)
        val replaced = bookLocks.withBookLock(targetRoot) {
            HttpSyncActiveBooks.runIfInactive(syncId) {
                // Publish the dirty marker with the new bytes, even if the process dies
                // immediately after the directory swap.
                codec.markPayloadContentDirty(tempRoot)
                codec.installReplacement(targetRoot, tempRoot, contentSha)
                // A queued sync deletion must see the new stamp with the new bytes.
                val metadata = existingMetadata
                    ?: BookMetadata(id = UUID.randomUUID().toString(), lastAccess = clock.currentAppleReferenceDateSeconds())
                sidecarDataSource.saveMetadata(targetRoot, metadata.importedAgain().copy(
                    title = title,
                    cover = cover?.inFolder(targetRoot.name),
                    folder = targetRoot.name,
                    syncId = existingMetadata?.syncId ?: syncId,
                ))
            }
        }
        if (!replaced) {
            error("Cannot replace an EPUB while it is open in the reader.")
        }
        return targetRoot
    }
}

/** A cover path resolved in a folder that is about to be renamed to [folder]. */
internal fun String.inFolder(folder: String): String = "Books/$folder/${substringAfterLast('/')}"

class BookSidecarDataSource(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        prettyPrint = true
        prettyPrintIndent = "    "
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    suspend fun loadMetadata(bookRoot: File): BookMetadata? =
        loadJson(BookMetadata.serializer(), bookRoot.resolve(METADATA_FILE_NAME))

    /** Null only when there is no record. Throws [DamagedSidecarException] for one that cannot be decoded. */
    suspend fun readMetadataStrictly(bookRoot: File): BookMetadata? = readStrictly(BookMetadata.serializer(), bookRoot.resolve(METADATA_FILE_NAME))

    suspend fun saveMetadata(bookRoot: File, metadata: BookMetadata) = withContext(ioDispatcher) {
        val previous = loadMetadata(bookRoot)
        saveJson(bookRoot, METADATA_FILE_NAME, BookMetadata.serializer(), metadata)
        // A split or alias migration reuses the directory. Drop both cached lessons and
        // cached misses for the old identity, without flushing on ordinary last-access updates.
        if (previous != null && syncIdForMetadata(previous) != syncIdForMetadata(metadata)) {
            PretranslationStore.invalidate(bookRoot)
        }
    }

    suspend fun loadBookmark(bookRoot: File): Bookmark? =
        loadJson(Bookmark.serializer(), bookRoot.resolve(BOOKMARK_FILE_NAME))

    /**
     * Never creates [bookRoot]: the reading-position projection of a book deleted meanwhile
     * must fail (FileNotFoundException), not bring back a folder holding only a bookmark.
     */
    suspend fun saveBookmark(bookRoot: File, bookmark: Bookmark) {
        saveJson(bookRoot, BOOKMARK_FILE_NAME, Bookmark.serializer(), bookmark)
    }

    suspend fun loadStatistics(bookRoot: File): List<ReadingStatistics>? =
        loadJson(ListSerializer(ReadingStatistics.serializer()), bookRoot.resolve(STATISTICS_FILE_NAME))
            ?.deduplicateReadingStatistics()

    /** Never creates [bookRoot]: a statistics write for a deleted book must fail, not recreate it. */
    suspend fun saveStatistics(bookRoot: File, statistics: List<ReadingStatistics>) {
        saveJson(
            bookRoot,
            STATISTICS_FILE_NAME,
            ListSerializer(ReadingStatistics.serializer()),
            statistics.deduplicateReadingStatistics(),
        )
    }

    suspend fun loadMangaTextStatistics(bookRoot: File): List<MangaTextStatistic>? =
        loadJson(ListSerializer(MangaTextStatistic.serializer()), bookRoot.resolve(MANGA_STATISTICS_FILE_NAME))
            ?.deduplicateMangaTextStatistics()

    /**
     * [bookRoot]'s statistics; null when there is no file. Unlike [loadStatistics] it tells a
     * damaged file ([DamagedSidecarException]) from one that cannot be read now (IOException).
     */
    suspend fun readStatisticsStrictly(bookRoot: File): List<ReadingStatistics>? =
        readStrictly(ListSerializer(ReadingStatistics.serializer()), bookRoot.resolve(STATISTICS_FILE_NAME))
            ?.deduplicateReadingStatistics()

    suspend fun readMangaTextStatisticsStrictly(bookRoot: File): List<MangaTextStatistic>? =
        readStrictly(ListSerializer(MangaTextStatistic.serializer()), bookRoot.resolve(MANGA_STATISTICS_FILE_NAME))
            ?.deduplicateMangaTextStatistics()

    private suspend fun <T> readStrictly(serializer: KSerializer<T>, file: File): T? = withContext(ioDispatcher) {
        if (!file.isFile) return@withContext null
        val text = file.readText()
        try {
            json.decodeFromString(serializer, text)
        } catch (error: IllegalArgumentException) {
            // kotlinx.serialization's decoding failures (SerializationException) are these.
            throw DamagedSidecarException(file, error)
        }
    }

    suspend fun saveMangaTextStatistics(bookRoot: File, statistics: List<MangaTextStatistic>) {
        saveJson(
            bookRoot,
            MANGA_STATISTICS_FILE_NAME,
            ListSerializer(MangaTextStatistic.serializer()),
            statistics.deduplicateMangaTextStatistics(),
        )
    }

    suspend fun loadHighlights(bookRoot: File): List<ReaderHighlight>? =
        loadJson(ListSerializer(ReaderHighlight.serializer()), bookRoot.resolve(HIGHLIGHTS_FILE_NAME))

    suspend fun saveHighlights(bookRoot: File, highlights: List<ReaderHighlight>) {
        saveWhileInstalled(bookRoot, HIGHLIGHTS_FILE_NAME, ListSerializer(ReaderHighlight.serializer()), highlights)
    }

    suspend fun loadBookInfo(bookRoot: File): BookInfo? =
        loadJson(BookInfo.serializer(), bookRoot.resolve(BOOKINFO_FILE_NAME))

    suspend fun saveBookInfo(bookRoot: File, bookInfo: BookInfo) {
        saveJson(bookRoot, BOOKINFO_FILE_NAME, BookInfo.serializer(), bookInfo)
    }

    suspend fun loadSasayakiMatch(bookRoot: File): SasayakiMatchData? =
        loadJson(SasayakiMatchData.serializer(), bookRoot.resolve(SASAYAKI_MATCH_FILE_NAME))

    suspend fun saveSasayakiMatch(bookRoot: File, match: SasayakiMatchData) {
        saveWhileInstalled(bookRoot, SASAYAKI_MATCH_FILE_NAME, SasayakiMatchData.serializer(), match)
    }

    suspend fun loadSasayakiPlayback(bookRoot: File): SasayakiPlaybackData? =
        loadJson(SasayakiPlaybackData.serializer(), bookRoot.resolve(SASAYAKI_PLAYBACK_FILE_NAME))

    suspend fun saveSasayakiPlayback(bookRoot: File, playback: SasayakiPlaybackData) {
        saveWhileInstalled(bookRoot, SASAYAKI_PLAYBACK_FILE_NAME, SasayakiPlaybackData.serializer(), playback)
    }

    suspend fun loadShelves(booksRoot: File): List<BookShelf>? =
        loadJson(ListSerializer(BookShelf.serializer()), booksRoot.resolve(SHELVES_FILE_NAME))

    /** Null only when there are none. Throws [DamagedSidecarException] for a file that cannot be decoded. */
    suspend fun readShelvesStrictly(booksRoot: File): List<BookShelf>? =
        readStrictly(ListSerializer(BookShelf.serializer()), booksRoot.resolve(SHELVES_FILE_NAME))

    suspend fun saveShelves(booksRoot: File, shelves: List<BookShelf>) {
        saveJson(booksRoot, SHELVES_FILE_NAME, ListSerializer(BookShelf.serializer()), shelves, createDirectory = true)
    }

    suspend fun shelvesLastModifiedMillis(booksRoot: File): Long? = withContext(ioDispatcher) {
        booksRoot.resolve(SHELVES_FILE_NAME).takeIf { it.isFile }?.lastModified()
    }

    private suspend fun <T> loadJson(serializer: KSerializer<T>, file: File): T? = withContext(ioDispatcher) {
        if (!file.isFile) return@withContext null
        runCatching { json.decodeFromString(serializer, file.readText()) }.getOrNull()
    }

    /** For what a reader or player saves on its own: with the book gone nobody is left to tell. */
    private suspend fun <T> saveWhileInstalled(bookRoot: File, fileName: String, serializer: KSerializer<T>, value: T) {
        try {
            saveJson(bookRoot, fileName, serializer, value)
        } catch (error: IOException) {
            if (bookRoot.isDirectory) throw error
        }
    }

    private suspend fun <T> saveJson(
        bookRoot: File,
        fileName: String,
        serializer: KSerializer<T>,
        value: T,
        /**
         * Only for the library itself. A book deleted meanwhile must not come back as an untitled
         * folder: without this the write fails, or [saveWhileInstalled] drops it.
         */
        createDirectory: Boolean = false,
    ) = withContext(ioDispatcher) {
        if (createDirectory) bookRoot.mkdirs() else if (!bookRoot.isDirectory) throw java.io.FileNotFoundException(bookRoot.path)
        val target = bookRoot.resolve(fileName)
        val text = json.encodeToString(serializer, value)
        writeSidecarAtomically(target, text)
    }
}

/** Process-wide: several repositories can exist over one library. */
private val shelfEdits = Mutex()

/** A sidecar file whose content cannot be decoded (as opposed to one that cannot be read now). */
internal class DamagedSidecarException(val file: File, cause: Throwable) : IOException("Damaged ${file.path}", cause)

interface BookClock {
    fun currentAppleReferenceDateSeconds(): Double
}

object SystemBookClock : BookClock {
    override fun currentAppleReferenceDateSeconds(): Double {
        val now = Instant.now()
        return now.epochSecond.toDouble() + (now.nano.toDouble() / 1_000_000_000.0) - APPLE_REFERENCE_EPOCH_SECONDS
    }
}

private const val METADATA_FILE_NAME = "metadata.json"
private const val BOOKMARK_FILE_NAME = "bookmark.json"
private const val STATISTICS_FILE_NAME = "statistics.json"

/** HTTP sync's per-book statistics exchange state; its presence means the book's statistics were synced at least once. */
internal const val STATISTICS_SYNC_STATE_FILE_NAME = ".http_sync_statistics.json"
// Android-only per-day OCR character counts for manga; already in PAYLOAD_EXCLUDED_FILES.
private const val MANGA_STATISTICS_FILE_NAME = "manga_statistics.json"
private const val HIGHLIGHTS_FILE_NAME = "highlights.json"
internal const val BOOKINFO_FILE_NAME = "bookinfo.json"
private const val SHELVES_FILE_NAME = "shelves.json"
private const val SASAYAKI_MATCH_FILE_NAME = "sasayaki_match.json"
private const val SASAYAKI_PLAYBACK_FILE_NAME = "sasayaki_playback.json"
private const val APPLE_REFERENCE_EPOCH_SECONDS = 978_307_200.0

private fun String.sanitizeImportedBookTitle(): String = importedTitleName().shortenedToFileName()

/** The folder name [folder] stands for: the shortened one of a long [title] counts as the whole. */
internal fun wholeImportFolderName(title: String, folder: String): String {
    val whole = title.importedTitleName()
    val short = whole.shortenedToFileName()
    val suffix = folder.removePrefix(short)
    return if (short != whole && folder.startsWith(short) && suffix.matches(Regex("(?:-[1-9][0-9]*)?"))) whole + suffix else folder
}

/** A folder name from an iPhone, whose storage takes longer names than Android's 255 bytes. */
internal fun storableFolderName(name: String): String = if (name.toByteArray().size <= 255) name else name.shortenedToFileName()

private fun String.importedTitleName(): String =
    split(Regex("[\\\\/:*?\"<>|\\n\\r\\u0000-\\u001F]"))
        .joinToString("_")
        .trim()
        .let { name ->
            val dots = name.takeWhile { it == '.' }.length
            "_".repeat(dots) + name.drop(dots)
        }

/**
 * Android's storage takes names of 255 bytes, which are 85 Japanese characters. A hash of the whole
 * title keeps two long titles with the same beginning apart. The rest leaves room for `-12`.
 */
private fun String.shortenedToFileName(): String {
    if (toByteArray().size <= MAX_BOOK_FOLDER_BYTES) return this
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(toByteArray()).take(8)
        .joinToString("") { "%02x".format(it) }
    var end = 0
    var bytes = hash.length + 1
    while (end < length) {
        val next = offsetByCodePoints(end, 1)
        bytes += substring(end, next).toByteArray().size
        if (bytes > MAX_BOOK_FOLDER_BYTES) break
        end = next
    }
    return "${take(end).trimEnd()}_$hash"
}

private const val MAX_BOOK_FOLDER_BYTES = 200

internal fun String.isUuidString(): Boolean =
    runCatching { UUID.fromString(this) }.isSuccess
