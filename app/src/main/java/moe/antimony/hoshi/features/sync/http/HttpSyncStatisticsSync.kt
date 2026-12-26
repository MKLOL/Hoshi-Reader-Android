package moe.antimony.hoshi.features.sync.http

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.StatisticsMerge
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.statisticsContentType
import moe.antimony.hoshi.epub.STATISTICS_SYNC_STATE_FILE_NAME
import moe.antimony.hoshi.epub.dayDeviceKey
import moe.antimony.hoshi.epub.deduplicateReadingStatistics
import moe.antimony.hoshi.mokuro.deduplicateMangaTextStatistics
import moe.antimony.hoshi.storage.writeSidecarAtomically
import java.io.File
import moe.sui.booksync.StatisticsExchange
import moe.sui.booksync.StatisticsExchange.Companion.sha256

typealias HttpSyncStatisticsBlob = moe.sui.booksync.HttpSyncStatisticsBlob
typealias HttpSyncMangaStatisticsBlob = moe.sui.booksync.HttpSyncMangaStatisticsBlob
typealias StatisticsSyncKind = moe.sui.booksync.StatisticsSyncKind
typealias StatisticsRemoteListing = moe.sui.booksync.StatisticsRemoteListing
typealias StatisticsSyncOutcome = moe.sui.booksync.StatisticsSyncOutcome
internal typealias StatisticsSyncStateEntry = moe.sui.booksync.StatisticsSyncStateEntry
internal typealias StatisticsSyncState = moe.sui.booksync.StatisticsSyncState
internal typealias StatisticsDataException = moe.sui.booksync.StatisticsDataException
internal typealias StatisticsSkippedException = moe.sui.booksync.StatisticsSkippedException
internal const val MAX_STATISTICS_BLOB_BYTES = moe.sui.booksync.MAX_STATISTICS_BLOB_BYTES
internal fun statisticsKey(syncId: String) = moe.sui.booksync.statisticsKey(syncId)
internal fun mangaStatisticsKey(syncId: String) = moe.sui.booksync.mangaStatisticsKey(syncId)

/**
 * Per-book, per-device record of the last statistics exchange, so a converged book costs no
 * request on later syncs. Excluded from the payload like every other per-device sidecar.
 */
internal const val STATISTICS_SYNC_STATE_FILENAME: String = STATISTICS_SYNC_STATE_FILE_NAME

/** Why a book's statistics need an exchange (see [HttpSyncStatisticsSync.pendingExchange]). */
enum class StatisticsExchangeNeed {
    None,

    /** Only this device has days the server lacks; safe to batch while reading. */
    Local,

    /** The server holds a version this device has not merged. */
    Remote,
}

/** Coordinates the reader's local sidecars and locks with the shared two-way exchange. */
class HttpSyncStatisticsSync(
    private val bookRepository: BookRepository,
    private val bookLocks: HttpSyncBookLocks = HttpSyncBookLocks(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val exchange = StatisticsExchange(
        loadReading = { bookRepository.loadStatistics(it) },
        saveReading = { root, entries -> bookRepository.saveStatistics(root, entries) },
        loadManga = { bookRepository.loadMangaTextStatistics(it) },
        saveManga = { root, entries -> bookRepository.saveMangaTextStatistics(root, entries) },
        mergeReading = { entries, legacy -> StatisticsMerge.reading(entries, legacy) },
        mergeManga = { entries, legacy -> StatisticsMerge.mangaText(entries, legacy) },
        entryKey = ::dayDeviceKey,
        loadState = ::loadState,
        updateState = ::updateState,
    )

    private val validationCache = HttpSyncStatisticsValidationCache()

    /**
     * Local statistics are outside the book payload/map hash. A missed reader push must
     * still make a manual/background sync run the full exchange even if the server has not
     * changed. Compare the same canonical body as [sync], without making a network request.
     * Missing exchange state for a listed remote key and a missing sidecar with earlier
     * exchange state also need reconciliation: the full exchange can restore those days
     * from the server instead of calling an empty book synced.
     */
    suspend fun hasLocalChanges(
        bookRoot: File,
        syncId: String,
        remoteReadingPresent: Boolean = false,
        remoteMangaPresent: Boolean = false,
    ): Boolean {
        if (!bookRoot.isDirectory) return false
        val contentType = statisticsContentType(bookRoot)
        return validationCache.hasChanges(
            bookRoot, syncId, contentType, "present:$remoteReadingPresent", "present:$remoteMangaPresent",
        ) {
            val readingChanged = bookLocks.withKeyLock(statisticsKey(syncId)) {
                val entries = bookRepository.loadStatistics(bookRoot)
                    .deduplicateReadingStatistics().sortedBy { dayDeviceKey(it.dateKey, it.deviceId) }
                val previous = loadState(bookRoot).reading
                if (previous == null) entries.isNotEmpty() || remoteReadingPresent
                else (remoteReadingPresent && previous.remoteEtag == null) ||
                    previous.localSha256 != sha256(exchange.readingBody(syncId, entries))
            }
            if (readingChanged || contentType != ContentType.Mokuro) return@hasChanges readingChanged
            bookLocks.withKeyLock(mangaStatisticsKey(syncId)) {
                val entries = bookRepository.loadMangaTextStatistics(bookRoot)
                    .deduplicateMangaTextStatistics().sortedBy { dayDeviceKey(it.dateKey, it.deviceId) }
                val previous = loadState(bookRoot).mangaText
                if (previous == null) entries.isNotEmpty() || remoteMangaPresent
                else (remoteMangaPresent && previous.remoteEtag == null) ||
                    previous.localSha256 != sha256(exchange.mangaBody(syncId, entries))
            }
        }
    }

    /**
     * Whether [bookRoot]'s statistics need an exchange, judged per key against the listing: a
     * listed ETag other than the one this root last applied is [StatisticsExchangeNeed.Remote]
     * (another device wrote, or the root never exchanged that key), local days not yet sent are
     * [StatisticsExchangeNeed.Local]. Nothing is acknowledged globally, so a change can never be
     * marked seen without having been merged. [remoteReadingEtag] and [remoteMangaEtag] are the
     * listed ETags, null when the key is not on the server. No network request.
     */
    suspend fun pendingExchange(
        bookRoot: File,
        syncId: String,
        remoteReadingEtag: String?,
        remoteMangaEtag: String?,
    ): StatisticsExchangeNeed {
        if (!bookRoot.isDirectory) return StatisticsExchangeNeed.None
        val contentType = statisticsContentType(bookRoot)
        var need = StatisticsExchangeNeed.None
        validationCache.hasChanges(
            bookRoot, syncId, contentType, "etag:$remoteReadingEtag", "etag:$remoteMangaEtag",
        ) {
            val state = loadState(bookRoot)
            fun remoteDiffers(entry: StatisticsSyncStateEntry?, etag: String?) =
                etag != null && entry?.remoteEtag != etag
            need = when {
                remoteDiffers(state.reading, remoteReadingEtag) -> StatisticsExchangeNeed.Remote
                contentType == ContentType.Mokuro && remoteDiffers(state.mangaText, remoteMangaEtag) ->
                    StatisticsExchangeNeed.Remote
                localDiffers(bookRoot, syncId, contentType, state) -> StatisticsExchangeNeed.Local
                else -> StatisticsExchangeNeed.None
            }
            need != StatisticsExchangeNeed.None
        }
        return need
    }

    /**
     * Local days the last exchange did not carry, for either kind [contentType] keeps. Takes no
     * exchange lock, so a poll never waits for an exchange's network round trip; the files are
     * replaced atomically, and a read between an exchange's save and its state write only means
     * one more (idempotent) exchange.
     */
    private suspend fun localDiffers(
        bookRoot: File,
        syncId: String,
        contentType: ContentType,
        state: StatisticsSyncState,
    ): Boolean {
        val entries = bookRepository.loadStatistics(bookRoot)
            .deduplicateReadingStatistics().sortedBy { dayDeviceKey(it.dateKey, it.deviceId) }
        val reading = state.reading.let { previous ->
            if (previous == null) entries.isNotEmpty() else previous.localSha256 != sha256(exchange.readingBody(syncId, entries))
        }
        if (reading || contentType != ContentType.Mokuro) return reading
        val mangaText = bookRepository.loadMangaTextStatistics(bookRoot)
            .deduplicateMangaTextStatistics().sortedBy { dayDeviceKey(it.dateKey, it.deviceId) }
        val previous = state.mangaText
        return if (previous == null) mangaText.isNotEmpty() else previous.localSha256 != sha256(exchange.mangaBody(syncId, mangaText))
    }

    /** Whether the listed [etag] of [kind]'s key is one [bookRoot] has not merged. */
    fun remoteDiffers(bookRoot: File, kind: StatisticsSyncKind, etag: String): Boolean {
        val state = loadState(bookRoot)
        val entry = if (kind == StatisticsSyncKind.Reading) state.reading else state.mangaText
        return entry?.remoteEtag != etag
    }

    suspend fun sync(
        transport: HttpSyncKvTransport,
        bookRoot: File,
        syncId: String,
        kind: StatisticsSyncKind,
        remote: StatisticsRemoteListing,
    ): StatisticsSyncOutcome {
        if (!bookRoot.isDirectory) return StatisticsSyncOutcome.NONE
        if (kind == StatisticsSyncKind.MangaText && statisticsContentType(bookRoot) != ContentType.Mokuro) {
            return StatisticsSyncOutcome.NONE
        }
        val key = kind.key(syncId)
        return bookLocks.withKeyLock(key) {
            exchange.sync(transport, bookRoot, syncId, kind, remote)
        }
    }

    private fun loadState(bookRoot: File): StatisticsSyncState {
        val file = File(bookRoot, STATISTICS_SYNC_STATE_FILENAME)
        if (!file.isFile) return StatisticsSyncState()
        return runCatching { json.decodeFromString(StatisticsSyncState.serializer(), file.readText()) }
            .getOrDefault(StatisticsSyncState())
    }

    /** Reading and manga exchanges use different network locks but share this sidecar. */
    private suspend fun updateState(
        bookRoot: File,
        update: (StatisticsSyncState) -> StatisticsSyncState,
    ) = bookLocks.withKeyLock("statistics-state:${bookRoot.canonicalPath}") {
        if (!bookRoot.isDirectory) return@withKeyLock
        val previous = loadState(bookRoot)
        val updated = update(previous)
        val target = File(bookRoot, STATISTICS_SYNC_STATE_FILENAME)
        if (updated != previous || !target.isFile) {
            writeSidecarAtomically(target, json.encodeToString(StatisticsSyncState.serializer(), updated))
        }
    }
}
