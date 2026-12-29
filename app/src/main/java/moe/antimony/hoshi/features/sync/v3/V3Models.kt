package moe.antimony.hoshi.features.sync.v3

import moe.antimony.hoshi.features.sync.http.MangaPackChanges
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.ai.AiChatSettings
import moe.antimony.hoshi.features.sync.http.StatisticsSyncKind
import moe.antimony.hoshi.features.sync.http.HttpSyncAiChatSettingsBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncBookmarkBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncContentType
import moe.antimony.hoshi.features.sync.http.HttpSyncDeletedBookRecord
import moe.antimony.hoshi.features.sync.http.HttpSyncMetadataBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadManifest
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadKeys
import java.io.File
import java.time.Instant

/**
 * Data types used by the v3 sync engine. See `docs/SYNC_V3_SPEC.md` for the full design.
 *
 * v3 deliberately reuses the v2 wire-blob types from
 * [moe.antimony.hoshi.features.sync.http]; the only NEW types live here.
 */

// ─── Snapshots ───────────────────────────────────────────────────────────────────

/**
 * Local-state snapshot captured at the start of a sync pass. Captured all at once
 * so concurrent local edits during sync don't poison the planner's inputs.
 */
data class V3LocalSnapshot(
    val books: List<V3LocalBook>,
    val aiSettings: AiChatSettings?,
    val readAt: Instant,
    /**
     * Non-null when remote-only manga go to the cloud catalogue instead of being downloaded:
     * the syncIds the user tapped, mapped to their request stamps. Only those are downloaded.
     * Null keeps the original behavior of downloading every remote-only book.
     */
    val cloudDownloadRequests: Map<String, String>? = null,
)

/**
 * One local book's state as visible to the planner.
 */
data class V3LocalBook(
    val bookId: String,
    val syncId: String,
    val title: String,
    val root: File,
    val contentType: ContentType,
    val shelfName: String?,
    /** RFC 3339 UTC from `.http_sync_shelf_state.json`; null if no per-book shelf record exists. */
    val shelfUpdatedAt: String?,
    val bookmark: Bookmark?,
    /** Empty for non-Mokuro books. */
    val chatEntries: List<AiChatEntry>,
    /** Set when a local delete is staged but not yet pushed. */
    val pendingDeletion: HttpSyncDeletedBookRecord?,
    /**
     * RFC 3339 UTC stamp read from `BookMetadata.importedAt`. The planner compares this
     * against any remote tombstone (`metadata.deletedAt`): if local is strictly newer the
     * user re-imported AFTER the deletion was published, so the tombstone is overwritten
     * instead of wiping the local book. Optional — legacy books written before the field
     * existed leave this null, and the planner falls back to the conservative "tombstone
     * wins" path.
     */
    val importedAt: String? = null,
    /**
     * Edit-depth revision of the local bookmark / metadata keys, read from
     * `.http_sync_revisions.json` ([moe.antimony.hoshi.features.sync.http.HttpSyncRevisionStore]).
     * The planner compares event timestamps first and uses `rev` to break exact ties
     * (`compareRevisioned`) so a stale device can't clobber
     * a deeper remote edit chain. 0 when the key was never revisioned (legacy state).
     */
    val bookmarkLocalRev: Int = 0,
    val metadataLocalRev: Int = 0,
    /** Cached cross-platform static-content SHA; null before the one-time upgrade computation. */
    val payloadSha: String? = null,
    /** A user import changed immutable bytes and must win over the existing remote payload. */
    val payloadDirty: Boolean = false,
    /** Content hashes of installed translation sidecars, matching the KV server ETag format. */
    val pretranslationsEtag: String? = null,
    val sentencesEtag: String? = null,
    /** False for a record without its files: never uploaded, but filled from the server's archive. */
    val hasContent: Boolean = true,
)

/**
 * Remote-state snapshot built from a paginated `list` + per-key body fetches.
 *
 * Bodies for metadata, manifest, bookmark, and ai_chat_settings ARE fetched here
 * because the planner needs them to decide. Chat entry bodies and payload zip
 * bodies are NOT fetched here — only their key presence is recorded.
 */
data class V3RemoteSnapshot(
    val books: Map<String, V3RemoteBook>,
    val aiSettings: HttpSyncAiChatSettingsBlob? = null,
    val aiSettingsLastModified: String? = null,
    /** Bug 5: see [V3RemoteBook.metadataMalformed]. Same idea for `app/ai_chat_settings`. */
    val aiSettingsMalformed: Boolean = false,
)

data class V3RemoteBook(
    val syncId: String,
    val metadata: HttpSyncMetadataBlob? = null,
    val metadataLastModified: String? = null,
    val metadataEtag: String? = null,
    val manifest: HttpSyncPayloadManifest? = null,
    val manifestLastModified: String? = null,
    /** Exact remote key pair backing [manifest], including legacy Android EPUB payload.*. */
    val payloadKeys: HttpSyncPayloadKeys? = null,
    val bookmark: HttpSyncBookmarkBlob? = null,
    val bookmarkLastModified: String? = null,
    /** All `books/{syncId}/chat/...` keys observed on the server. */
    val chatKeys: Set<String> = emptySet(),
    /** `books/{syncId}/pretranslations`, when the server has offline translations for this book. */
    val pretranslationsKey: String? = null,
    /** Its size, used to skip re-downloading an unchanged blob. */
    val pretranslationsSize: Int? = null,
    val pretranslationsEtag: String? = null,
    /** `books/{syncId}/sentences`, when the server has EPUB sentence translations. */
    val sentencesKey: String? = null,
    val sentencesSize: Int? = null,
    val sentencesEtag: String? = null,
    /** `books/{syncId}/statistics` and `books/{syncId}/manga_statistics`, with their listed sizes. */
    val statisticsKey: String? = null,
    val statisticsSize: Int? = null,
    val statisticsLastModified: String? = null,
    val statisticsEtag: String? = null,
    val mangaStatisticsKey: String? = null,
    val mangaStatisticsSize: Int? = null,
    val mangaStatisticsLastModified: String? = null,
    val mangaStatisticsEtag: String? = null,
    /**
     * Bug 5: per-field "remote returned bytes but they didn't decode" markers. The
     * decoded field (e.g. [metadata]) is left null on decode failure, but the planner
     * needs to distinguish "absent" from "present-but-corrupt" — otherwise it would
     * happily push local-over-malformed-remote and destroy the only copy of the
     * corrupt bytes the user might still want to recover. When any of these are true,
     * the planner skips push for that field and surfaces a structured V3Error.
     */
    val metadataMalformed: Boolean = false,
    val manifestMalformed: Boolean = false,
    val bookmarkMalformed: Boolean = false,
)

// ─── Plan and actions ────────────────────────────────────────────────────────────

sealed interface V3Action {
    val syncId: String?

    data class DeleteLocalBook(
        val root: File, override val syncId: String, val bookId: String, val importedAt: String?,
    ) : V3Action

    /**
     * Bug 2: when a remote-only book carries shelf placement in its metadata blob, the
     * planner used to emit a separate [ApplyRemoteMetadata] (with `root = null`) ordered
     * BEFORE this import — so the executor's shelf branch silently skipped (no root yet).
     * Carrying shelf info inline here lets the executor apply it in the same step the
     * directory is created, with no cross-action root threading required.
     */
    data class ImportRemoteBook(
        override val syncId: String,
        val manifest: HttpSyncPayloadManifest,
        val payloadKeys: HttpSyncPayloadKeys = HttpSyncPayloadKeys.forFormat(manifest.format, syncId),
        val shelfName: String? = null,
        val shelfUpdatedAt: String? = null,
        val importedAt: String? = null,
    ) : V3Action
    data class ReplaceRemotePayload(
        val root: File,
        override val syncId: String,
        val manifest: HttpSyncPayloadManifest,
        val payloadKeys: HttpSyncPayloadKeys,
    ) : V3Action
    data class ApplyRemoteBookmark(val root: File, override val syncId: String, val blob: HttpSyncBookmarkBlob) : V3Action
    data class ApplyRemoteMetadata(val root: File?, override val syncId: String, val blob: HttpSyncMetadataBlob) : V3Action
    data class ImportChat(val root: File, override val syncId: String, val key: String) : V3Action

    /**
     * Download this book's pre-computed offline translations into `pretranslations.json`.
     *
     * Download-only: the desktop pipeline is the sole writer, so there is no push side and the
     * server copy always wins.
     */
    data class ImportPretranslations(
        val root: File,
        override val syncId: String,
        val key: String,
        val etag: String? = null,
        val size: Int? = null,
    ) : V3Action
    data class ImportSentences(
        val root: File,
        override val syncId: String,
        val key: String,
    ) : V3Action
    data class PushBookmark(val root: File, override val syncId: String, val bookmark: Bookmark) : V3Action
    /**
     * [expectedRemote] is the metadata blob the planner saw on the server (null when the
     * key was absent). The executor skips the PUT when the upload's content equals it
     * ignoring `rev` — pushing identical bytes would only inflate the revision counter —
     * while still fast-forwarding the local revision store. Mirrors the v2 reconciler's
     * content-equality skip.
     */
    data class PushMetadata(
        override val syncId: String,
        val title: String,
        val blob: HttpSyncMetadataBlob,
        val expectedRemote: HttpSyncMetadataBlob? = null,
        val expectedEtag: String? = null,
    ) : V3Action
    data class PushChat(val root: File, override val syncId: String, val entry: AiChatEntry, val key: String) : V3Action
    /**
     * Two-way, per-day merge of one statistics sidecar with the server; [remoteKey] and
     * [remoteSize] are what the listing showed (null when the key is absent).
     */
    data class SyncStatistics(
        val root: File,
        override val syncId: String,
        val kind: StatisticsSyncKind,
        val remoteKey: String?,
        val remoteSize: Int?,
        val remoteLastModified: String? = null,
        val remoteEtag: String? = null,
    ) : V3Action
    data class PushPayload(val root: File, override val syncId: String, val title: String, val format: HttpSyncContentType) : V3Action
    data class PushTombstone(override val syncId: String, val record: HttpSyncDeletedBookRecord) : V3Action
    data class PushAiSettings(val local: AiChatSettings) : V3Action {
        override val syncId: String? = null
    }
    data class ApplyAiSettings(val remote: HttpSyncAiChatSettingsBlob) : V3Action {
        override val syncId: String? = null
    }
}

data class V3Plan(
    val actions: List<V3Action>,
    /** Books that exist on the server but cannot be imported yet (e.g. manifest missing). */
    val pendingRemoteOnlyBooks: Set<String> = emptySet(),
    /** Those of them that are books, and not only reading history a deleted one left behind. */
    val unavailableBooks: Set<String> = emptySet(),
    /** Staged deletions that must not be published any more; the executor drops them. */
    val outdatedDeletions: Map<String, HttpSyncDeletedBookRecord> = emptyMap(),
    /**
     * Planner-level conflicts/errors discovered while building the plan (for example, a
     * syncId collision where local and remote disagree on content type). The engine
     * surfaces these alongside remote-listing and executor errors in [V3SyncResult.errors].
     */
    val errors: List<V3Error> = emptyList(),
    /**
     * Every remote-only manga, requested or not, when the snapshot enabled the cloud catalogue
     * ([V3LocalSnapshot.cloudDownloadRequests]); null otherwise. The executor makes the
     * catalogue match this list.
     */
    val cloudBooks: List<V3CloudBook>? = null,
    /** Equal translation hashes still need checking against the final EPUB after payload updates. */
    val checkInstalledSentences: List<V3LocalBook> = emptyList(),
    val updates: List<HttpSyncKvKeyMeta> = emptyList(),
)

/** A remote-only manga kept in the cloud catalogue until the user downloads it. */
data class V3CloudBook(
    val syncId: String,
    val title: String,
    val manifest: HttpSyncPayloadManifest,
    val payloadKeys: HttpSyncPayloadKeys,
    val shelfName: String?,
    /** The request stamp when the user asked for this book; it is imported in the same plan. */
    val requestedAt: String?,
)

// ─── Result ──────────────────────────────────────────────────────────────────────

data class V3SyncResult(
    val applied: V3AppliedCounts,
    val pushed: V3PushedCounts,
    val errors: List<V3Error>,
    /** Manga this pass added to the cloud catalogue. */
    val newCloudBooks: Int = 0,
    /** Live books that are neither installed here nor downloadable (yet). */
    val unavailableBooks: Set<String> = emptySet(),
) {
    val totalActions: Int
        get() = applied.total + pushed.total
}

data class V3AppliedCounts(
    val bookmarks: Int = 0,
    val statistics: Int = 0,
    val chatEntries: Int = 0,
    val payloads: Int = 0,
    val sentenceTranslations: Int = 0,
    val metadataDeletes: Int = 0,
    val shelfPlacements: Int = 0,
    val aiSettings: Int = 0,
    val mangaPacks: MangaPackChanges = MangaPackChanges(),
) {
    val total: Int get() = mangaPacks.translations.size + mangaPacks.mokuro.size +
        bookmarks + statistics + chatEntries + payloads + sentenceTranslations + metadataDeletes + shelfPlacements + aiSettings
}

data class V3PushedCounts(
    val bookmarks: Int = 0,
    val statistics: Int = 0,
    val chatEntries: Int = 0,
    val metadata: Int = 0,
    val payloads: Int = 0,
    val tombstones: Int = 0,
    val aiSettings: Int = 0,
) {
    val total: Int get() = bookmarks + statistics + chatEntries + metadata + payloads + tombstones + aiSettings
}

data class V3Error(
    val syncId: String?,
    /** For logs and tests only: R8 renames the action classes in a release build. */
    val action: String,
    val message: String,
    /** The book's title, which a user-facing error names instead of its sync id. */
    val title: String? = null,
    /** [message] in the app's language, where the app has a text for it. */
    @param:androidx.annotation.StringRes val messageResource: Int? = null,
)

// ─── Progress ────────────────────────────────────────────────────────────────────

data class V3Progress(
    val phase: V3Phase,
    val message: String,
    val detail: String? = null,
    val completed: Int? = null,
    val total: Int? = null,
    val transfer: moe.antimony.hoshi.features.sync.http.HttpSyncTransferProgress? = null,
    /** Localized status shown instead of [message], which then only serves logs and tests. */
    @param:androidx.annotation.StringRes val messageResource: Int? = null,
)

enum class V3Phase {
    ReadingLocal,
    ListingRemote,
    Planning,
    PushingTombstones,
    ApplyingMetadata,
    DeletingBooks,
    ImportingPayloads,
    ApplyingRemoteState,
    PushingLocalState,
    SyncingAppSettings,
    Done,
}

/** Outcome of [V3PushOps.pushBookmarkConditional]. */
sealed interface PushBookmarkOutcome {
    /** Server didn't have a bookmark, or local was strictly newer; we PUT local. */
    data object Pushed : PushBookmarkOutcome

    /** Remote was strictly newer; we applied it locally instead of pushing. */
    data object AppliedRemote : PushBookmarkOutcome

    /** Tie / no-op. */
    data object NoOp : PushBookmarkOutcome
}

/** Outcome of [V3PushOps.pushMetadata]. */
sealed interface PushMetadataOutcome {
    /** The blob was PUT to the server. */
    data class Pushed(
        val response: moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse,
    ) : PushMetadataOutcome

    /**
     * PUT skipped: the upload's content equals the planner-seen remote blob ignoring
     * `rev` (pushing identical bytes would only inflate the revision counter). The
     * revision store was still fast-forwarded.
     */
    data object SkippedIdentical : PushMetadataOutcome

    /**
     * PUT skipped: the revision store's localRev or baseRev for the key now exceeds the
     * plan-time `blob.rev` — a deliberate local edit (shelf move / delete hook) or an
     * observed deeper remote write superseded this plan entry mid-sync. PUTting the
     * stale blob would clobber the newer state on the content-blind server.
     */
    data object SkippedStale : PushMetadataOutcome
}
