package moe.antimony.hoshi.features.sync.v3

import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.features.sync.http.isMangaUpdateKey
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import java.io.File
import moe.antimony.hoshi.features.sync.http.AI_CHAT_SETTINGS_KEY
import moe.antimony.hoshi.features.sync.http.ALL_BOOKS_PREFIX
import moe.antimony.hoshi.features.sync.http.HttpSyncAiChatSettingsBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncBookmarkBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncMetadataBlob
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadManifest
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadKeys
import moe.antimony.hoshi.features.sync.http.HttpSyncContentType

/**
 * Step 2 of the v3 algorithm. Reads everything an immediate sync would need to know
 * about the remote KV server into a [V3RemoteSnapshot].
 *
 * Implementation guidance: see `docs/SYNC_V3_SPEC.md` § Step 2.
 *
 * Decoding errors on individual blobs are accumulated as `V3Error` entries in the
 * returned [V3RemoteSnapshotResult.errors] list — the engine surfaces them in the
 * final [V3SyncResult].
 */
class V3RemoteState(cacheDirectory: File? = null) {
    private val bodyCache = V3RemoteBodyCache(cacheDirectory)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun read(
        transport: HttpSyncKvTransport,
        /** False once bookmark maps carry positions: per-book bookmark bodies are not needed. */
        readBookmarks: Boolean = true,
        onProgress: suspend (V3Progress) -> Unit,
    ): V3RemoteSnapshotResult {
        val errors = mutableListOf<V3Error>()

        // ── Pass A: paginated `books/` LIST, collect per-key metadata only.
        data class RemoteKey(
            val syncId: String,
            val kind: BookKind,
            val key: String,
            val lastModified: String,
            /** Byte size from the listing; lets the planner skip an unchanged blob download. */
            val size: Int,
            val meta: HttpSyncKvKeyMeta,
        )
        val keys = mutableListOf<RemoteKey>()
        val updates = mutableListOf<HttpSyncKvKeyMeta>()
        var cursor: String? = null
        val seenCursors = mutableSetOf<String>()
        var pages = 0
        do {
            onProgress(
                V3Progress(
                    phase = V3Phase.ListingRemote,
                    message = "Listing remote state",
                    detail = if (pages == 0) {
                        "Asking the server for the current key set."
                    } else {
                        "Read $pages remote page(s) so far."
                    },
                ),
            )
            val page = transport.list(prefix = ALL_BOOKS_PREFIX, cursor = cursor)
            pages += 1
            for (meta in page.keys) {
                if (isMangaUpdateKey(meta.key)) {
                    updates += meta
                    continue
                }
                val parsed = parseBookKey(meta.key) ?: continue
                keys += RemoteKey(parsed.first, parsed.second, meta.key, meta.lastModified, meta.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), meta)
            }
            cursor = page.nextCursor
            if (page.truncated && (cursor == null || !seenCursors.add(cursor))) {
                throw HttpSyncException(moe.antimony.hoshi.R.string.http_sync_invalid_pagination)
            }
        } while (cursor != null && page.truncated)
        bodyCache.begin(transport.cacheIdentity, keys.mapTo(mutableSetOf()) { it.key })

        suspend fun readBody(key: RemoteKey) = bodyCache.get(key.meta)
            ?: transport.get(key.key).also { bodyCache.put(key.meta, it) }

        // ── Pass B: group by syncId, build V3RemoteBook by fetching needed blob bodies.
        val grouped: MutableMap<String, MutableList<RemoteKey>> = linkedMapOf()
        for (k in keys) grouped.getOrPut(k.syncId) { mutableListOf() } += k

        val books = linkedMapOf<String, V3RemoteBook>()
        val syncIdsSorted = grouped.keys.sorted()
        for ((index, syncId) in syncIdsSorted.withIndex()) {
            onProgress(
                V3Progress(
                    phase = V3Phase.ListingRemote,
                    message = "Reading remote book state",
                    detail = "Book ${index + 1} of ${syncIdsSorted.size}: $syncId",
                    completed = index,
                    total = syncIdsSorted.size,
                ),
            )
            var metadata: HttpSyncMetadataBlob? = null
            var metadataLastModified: String? = null
            var metadataEtag: String? = null
            var metadataMalformed = false
            var legacyManifestKey: RemoteKey? = null
            var epubManifestKey: RemoteKey? = null
            var payloadPartsKey: RemoteKey? = null
            var epubPartsKey: RemoteKey? = null
            var bookmark: HttpSyncBookmarkBlob? = null
            var bookmarkLastModified: String? = null
            var bookmarkMalformed = false
            val chatKeys = mutableSetOf<String>()
            var pretranslationsKey: String? = null
            var pretranslationsSize: Int? = null
            var pretranslationsEtag: String? = null
            var sentencesKey: String? = null
            var sentencesSize: Int? = null
            var sentencesEtag: String? = null
            var statisticsKey: String? = null
            var statisticsSize: Int? = null
            var statisticsLastModified: String? = null
            var statisticsEtag: String? = null
            var mangaStatisticsKey: String? = null
            var mangaStatisticsSize: Int? = null
            var mangaStatisticsLastModified: String? = null
            var mangaStatisticsEtag: String? = null
            for (k in grouped.getValue(syncId)) {
                when (k.kind) {
                    BookKind.Metadata -> {
                        try {
                            // A listed record that disappeared may have carried a deletion.
                            // Only genuinely unlisted metadata permits a legacy import.
                            val fetched = readBody(k) ?: throw HttpSyncException(
                                moe.antimony.hoshi.R.string.http_sync_book_changed_elsewhere,
                                "Metadata at ${k.key}: missing.",
                            )
                            metadata = json.decodeFromString(
                                HttpSyncMetadataBlob.serializer(),
                                fetched.body.toString(Charsets.UTF_8),
                            )
                            metadataLastModified = fetched.lastModified
                            metadataEtag = fetched.etag
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            metadataMalformed = true
                            errors += V3Error(
                                syncId = syncId,
                                action = "ReadRemoteMetadata",
                                message = "metadata ${syncId}: ${e.message ?: e.javaClass.simpleName}",
                                messageResource = (e as? HttpSyncException)?.messageResource,
                            )
                        }
                    }
                    BookKind.LegacyManifest -> legacyManifestKey = k
                    BookKind.EpubManifest -> epubManifestKey = k
                    BookKind.PayloadParts -> payloadPartsKey = k
                    BookKind.EpubParts -> epubPartsKey = k
                    BookKind.Bookmark -> if (readBookmarks) {
                        try {
                            val fetched = readBody(k)
                            if (fetched != null) {
                                bookmark = json.decodeFromString(
                                    HttpSyncBookmarkBlob.serializer(),
                                    fetched.body.toString(Charsets.UTF_8),
                                )
                                bookmarkLastModified = fetched.lastModified
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            bookmarkMalformed = true
                            errors += V3Error(
                                syncId = syncId,
                                action = "ReadRemoteBookmark",
                                message = "bookmark ${syncId}: ${e.message ?: e.javaClass.simpleName}",
                            )
                        }
                    }
                    BookKind.Chat -> chatKeys += k.key
                    BookKind.Pretranslations -> {
                        // Body is NOT fetched here: it is ~750 KB per book and only
                        // needed when the planner decides it actually changed.
                        pretranslationsKey = k.key
                        pretranslationsSize = k.size
                        pretranslationsEtag = k.meta.etag
                    }
                    BookKind.Sentences -> {
                        sentencesKey = k.key
                        sentencesSize = k.size
                        sentencesEtag = k.meta.etag
                    }
                    BookKind.Statistics -> {
                        statisticsKey = k.key
                        statisticsSize = k.size
                        statisticsLastModified = k.lastModified
                        statisticsEtag = k.meta.etag
                    }
                    BookKind.MangaStatistics -> {
                        mangaStatisticsKey = k.key
                        mangaStatisticsSize = k.size
                        mangaStatisticsLastModified = k.lastModified
                        mangaStatisticsEtag = k.meta.etag
                    }
                    BookKind.PayloadZip, BookKind.EpubZip -> Unit // body not fetched here
                }
            }
            data class ManifestCandidate(
                val remoteKey: RemoteKey,
                val keys: HttpSyncPayloadKeys,
                val expectedFormat: HttpSyncContentType?,
            )
            fun epub(key: RemoteKey?) = key?.let {
                ManifestCandidate(it, HttpSyncPayloadKeys.forFormat(HttpSyncContentType.Epub, syncId), HttpSyncContentType.Epub)
            }
            fun parts(key: RemoteKey?, format: HttpSyncContentType) = key?.let {
                ManifestCandidate(it, HttpSyncPayloadKeys.split(format, syncId), format)
            }
            fun payload(key: RemoteKey?, expectedFormat: HttpSyncContentType?) = key?.let {
                ManifestCandidate(it, HttpSyncPayloadKeys.legacy(syncId), expectedFormat)
            }
            // Two manifests of one book name two archives, and nothing says which one is current:
            // installing either could undo the other device's edition, so neither is used.
            val candidates = when (metadata?.contentType) {
                HttpSyncContentType.Epub -> listOfNotNull(epub(epubManifestKey), parts(epubPartsKey, HttpSyncContentType.Epub))
                    // Android 0.11 stored EPUBs under the manga keys.
                    .ifEmpty { listOfNotNull(payload(legacyManifestKey, HttpSyncContentType.Epub)) }
                HttpSyncContentType.Mokuro -> listOfNotNull(
                    payload(legacyManifestKey, HttpSyncContentType.Mokuro), parts(payloadPartsKey, HttpSyncContentType.Mokuro),
                )
                null -> listOfNotNull(
                    epub(epubManifestKey), parts(epubPartsKey, HttpSyncContentType.Epub),
                    payload(legacyManifestKey, null), parts(payloadPartsKey, HttpSyncContentType.Mokuro),
                )
            }
            val candidate = candidates.singleOrNull()
            val selectionError = if (candidates.size < 2) null else {
                "Conflicting archive versions on the server: " + candidates.joinToString { it.keys.manifest.substringAfterLast('/') }
            }
            if (selectionError != null) {
                errors += V3Error(syncId, "SelectRemoteManifest", selectionError)
            }
            var manifest: HttpSyncPayloadManifest? = null
            var manifestLastModified: String? = null
            var payloadKeys: HttpSyncPayloadKeys? = null
            var manifestMalformed = selectionError != null
            if (candidate != null) {
                try {
                    val fetched = readBody(candidate.remoteKey)
                    if (fetched != null) {
                        val decoded = json.decodeFromString(
                            HttpSyncPayloadManifest.serializer(),
                            fetched.body.toString(Charsets.UTF_8),
                        )
                        if (candidate.expectedFormat != null && decoded.format != candidate.expectedFormat) {
                            throw IllegalArgumentException(
                                "${candidate.remoteKey.kind} declares ${decoded.format}, expected ${candidate.expectedFormat}",
                            )
                        }
                        manifest = decoded
                        manifestLastModified = fetched.lastModified
                        payloadKeys = candidate.keys
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    manifestMalformed = true
                    errors += V3Error(
                        syncId = syncId,
                        action = "ReadRemoteManifest",
                        message = "manifest ${syncId}: ${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
            books[syncId] = V3RemoteBook(
                syncId = syncId,
                metadata = metadata,
                metadataLastModified = metadataLastModified,
                metadataEtag = metadataEtag,
                manifest = manifest,
                manifestLastModified = manifestLastModified,
                payloadKeys = payloadKeys,
                bookmark = bookmark,
                bookmarkLastModified = bookmarkLastModified,
                chatKeys = chatKeys,
                pretranslationsKey = pretranslationsKey,
                pretranslationsSize = pretranslationsSize,
                pretranslationsEtag = pretranslationsEtag,
                sentencesKey = sentencesKey,
                sentencesSize = sentencesSize,
                sentencesEtag = sentencesEtag,
                statisticsKey = statisticsKey,
                statisticsSize = statisticsSize,
                statisticsLastModified = statisticsLastModified,
                statisticsEtag = statisticsEtag,
                mangaStatisticsKey = mangaStatisticsKey,
                mangaStatisticsSize = mangaStatisticsSize,
                mangaStatisticsLastModified = mangaStatisticsLastModified,
                mangaStatisticsEtag = mangaStatisticsEtag,
                metadataMalformed = metadataMalformed,
                manifestMalformed = manifestMalformed,
                bookmarkMalformed = bookmarkMalformed,
            )
        }

        // ── Pass C: app/ai_chat_settings (single tiny blob).
        onProgress(V3Progress(V3Phase.ListingRemote, "Reading remote app settings"))
        var aiSettings: HttpSyncAiChatSettingsBlob? = null
        var aiSettingsLastModified: String? = null
        var aiSettingsMalformed = false
        try {
            val fetched = transport.get(AI_CHAT_SETTINGS_KEY)
            if (fetched != null) {
                aiSettings = json.decodeFromString(
                    HttpSyncAiChatSettingsBlob.serializer(),
                    fetched.body.toString(Charsets.UTF_8),
                )
                aiSettingsLastModified = fetched.lastModified
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Bug 5: same as the per-book fields — surface AND mark as malformed so the
            // planner doesn't push our local AI settings over the corrupt remote.
            aiSettingsMalformed = true
            errors += V3Error(
                syncId = null,
                action = "ReadRemoteAiSettings",
                message = "ai_chat_settings: ${e.message ?: e.javaClass.simpleName}",
            )
        }

        bodyCache.save()
        return V3RemoteSnapshotResult(
            updates = updates,
            snapshot = V3RemoteSnapshot(
                books = books,
                aiSettings = aiSettings,
                aiSettingsLastModified = aiSettingsLastModified,
                aiSettingsMalformed = aiSettingsMalformed,
            ),
            errors = errors,
        )
    }

    private enum class BookKind {
        Metadata,
        LegacyManifest,
        EpubManifest,
        PayloadParts,
        EpubParts,
        Bookmark,
        Chat,
        PayloadZip,
        EpubZip,
        Pretranslations,
        Sentences,
        Statistics,
        MangaStatistics,
    }

    /**
     * Parses a `books/{syncId}/{...}` key into `(syncId, kind)`. Returns null for keys
     * we don't recognize — forward-compat with future kinds the server may add.
     */
    private fun parseBookKey(key: String): Pair<String, BookKind>? {
        if (!key.startsWith(ALL_BOOKS_PREFIX)) return null
        val rest = key.removePrefix(ALL_BOOKS_PREFIX)
        val firstSlash = rest.indexOf('/')
        if (firstSlash <= 0) return null
        val syncId = rest.substring(0, firstSlash)
        val suffix = rest.substring(firstSlash + 1)
        val kind = when {
            suffix == "bookmark" -> BookKind.Bookmark
            suffix == "pretranslations" -> BookKind.Pretranslations
            suffix == "metadata" -> BookKind.Metadata
            suffix == "payload.manifest" -> BookKind.LegacyManifest
            suffix == "payload.zip" -> BookKind.PayloadZip
            suffix == "epub.manifest" -> BookKind.EpubManifest
            suffix == "epub.zip" -> BookKind.EpubZip
            suffix == "payload.parts.v1" -> BookKind.PayloadParts
            suffix == "epub.parts.v1" -> BookKind.EpubParts
            suffix == "sentences" -> BookKind.Sentences
            suffix == "statistics" -> BookKind.Statistics
            suffix == "manga_statistics" -> BookKind.MangaStatistics
            suffix.startsWith("chat/") && suffix.length > 5 -> BookKind.Chat
            else -> return null
        }
        return syncId to kind
    }
}

/** Pair of snapshot + per-key errors. See [V3RemoteState.read]. */
data class V3RemoteSnapshotResult(
    val snapshot: V3RemoteSnapshot,
    val updates: List<HttpSyncKvKeyMeta> = emptyList(),
    val errors: List<V3Error>,
)
