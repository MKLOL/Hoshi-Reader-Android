package moe.antimony.hoshi.features.sync.http

import java.io.File
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.storage.writeSidecarAtomically

/**
 * Archives the server cannot take as they are. Finding that out takes zipping, and mostly also
 * sending, the whole book, so the answer is kept with what was tried: every sync reports it at
 * once, and only other content or another copy on the server brings a new attempt. A size limit
 * is the server owner's to change, so that one is also tried again after a day.
 *
 * One file for the library, not one per book: a new file name inside a book folder would travel
 * in the archives that iOS and older versions make of it.
 */
internal class HttpSyncRefusedUploads(private val booksRoot: File, private val now: () -> Instant = Instant::now) {
    enum class Reason {
        /** The archive is larger than the server, or a proxy before it, accepts. */
        TooLarge,

        /** Replacing the server's copy would move it between one archive and numbered parts. */
        StorageFormat,
    }

    @Serializable
    private data class Record(
        val account: String,
        val syncId: String,
        val contentSha256: String,
        /** The archive the server held, when it held one. */
        val serverSha256: String?,
        val reason: String,
        val refusedAt: String,
    )

    fun find(account: String?, syncId: String, contentSha256: String, serverSha256: String?): Reason? = synchronized(lock) {
        val record = load().firstOrNull { it.account == account.orEmpty() && it.syncId == syncId }
            ?.takeIf { it.contentSha256 == contentSha256 && it.serverSha256 == serverSha256 } ?: return null
        val reason = Reason.entries.firstOrNull { it.name == record.reason } ?: return null
        // A clock that was set back must not make the wait longer.
        val waited = runCatching { Duration.between(Instant.parse(record.refusedAt), now()).abs() }.getOrNull() ?: return null
        reason.takeIf { it == Reason.StorageFormat || waited < TOO_LARGE_RETRY }
    }

    fun record(account: String?, syncId: String, contentSha256: String, serverSha256: String?, reason: Reason) = synchronized(lock) {
        val kept = load().filterNot { it.account == account.orEmpty() && it.syncId == syncId }
        val record = Record(account.orEmpty(), syncId, contentSha256, serverSha256, reason.name, now().toString())
        writeSidecarAtomically(file, json.encodeToString(serializer, (kept + record).takeLast(MAX_RECORDS)))
    }

    private val file get() = booksRoot.resolve(FILE_NAME)

    private fun load(): List<Record> = runCatching { json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())

    companion object {
        const val FILE_NAME = ".http_sync_refused_uploads.json"
        private val TOO_LARGE_RETRY: Duration = Duration.ofDays(1)
        private const val MAX_RECORDS = 200
        private val lock = Any()
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val serializer = ListSerializer(Record.serializer())

        fun Reason.toException(): HttpSyncException = when (this) {
            Reason.TooLarge -> HttpSyncException(
                R.string.http_sync_archive_too_large,
                "The sync server does not accept a file this large.",
                httpCode = 413,
            )
            Reason.StorageFormat -> HttpSyncException(
                R.string.http_sync_storage_format_changed,
                "This replacement changes the book's storage format. Import it with a different title.",
            )
        }
    }
}
