package moe.antimony.hoshi.features.sync.http

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.recordedOpen
import moe.antimony.hoshi.storage.writeSidecarAtomically

private const val PREFIX = "sync/maps/opens/"
private const val MAX_BYTES = 2 * 1024 * 1024

/** Each device owns one sparse map. Opening a book never changes its saved page. */
internal class HttpSyncShelfRecents(booksRoot: File) {
    private val file = booksRoot.resolve(".shelf-recents.json")
    private val revision = MutableStateFlow(0L)
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Shard(val etag: String, val opens: Map<String, Double>, val readable: Boolean = true)

    @Serializable
    private data class Cache(
        val account: String?,
        val shards: Map<String, Shard> = emptyMap(),
        val activity: Map<String, Double> = emptyMap(),
    )

    private fun read(account: String?): Cache =
        if (file.isFile) runCatching { json.decodeFromString<Cache>(file.readText()) }.getOrNull()
            ?.takeIf { it.account == account } ?: Cache(account) else Cache(account)

    fun observe(account: String?) = revision.map { read(account).activity }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** Called under the map exchange mutex with its existing listing and library snapshot. */
    suspend fun exchange(
        transport: HttpSyncKvTransport,
        listing: List<HttpSyncKvKeyMeta>,
        device: String,
        entries: List<BookEntry>,
        bookmarks: Map<String, HttpSyncBookmarkMapEntry>,
    ) {
        val previous = read(transport.cacheIdentity)
        val ownKey = "$PREFIX$device.json"
        val shards = mutableMapOf<String, Shard>()
        for (meta in listing) {
            if (!meta.key.startsWith(PREFIX) || !meta.key.endsWith(".json")) continue
            val cached = previous.shards[meta.key]
            if (cached != null && cached.etag == meta.etag) {
                shards[meta.key] = cached
                continue
            }
            val fallback = Shard(meta.etag, cached?.opens.orEmpty(), readable = false)
            shards[meta.key] = if (meta.size !in 0..MAX_BYTES.toLong()) fallback else try {
                val fetched = transport.getBounded(meta.key, MAX_BYTES) ?: continue
                val opens = json.decodeFromString<Map<String, Double>>(fetched.body.decodeToString())
                    .filter { (id, stamp) -> isValidSyncId(id) && stamp.isFinite() && stamp > 0 }
                Shard(acknowledgedEtag(meta.etag, fetched), opens)
            } catch (_: SerializationException) {
                fallback
            } catch (_: HttpSyncTooLargeException) {
                fallback
            }
        }
        val own = shards[ownKey]?.opens.orEmpty()
        val updated = own.toMutableMap()
        for (entry in entries) {
            val stamp = entry.metadata.recordedOpen() ?: continue
            val id = syncIdForMetadata(entry.metadata) ?: continue
            if (stamp > (updated[id] ?: 0.0)) updated[id] = stamp
        }
        if (updated != own && shards[ownKey]?.readable != false) {
            val body = json.encodeToString<Map<String, Double>>(updated.toSortedMap()).encodeToByteArray()
            val result = transport.put(ownKey, "application/json", body)
            shards[ownKey] = Shard(result.etag, updated)
        }
        val times = mutableMapOf<String, Double>()
        for ((id, bookmark) in bookmarks) {
            val stamp = bookmark.value?.lastModified?.let(::rfc3339ToAppleSeconds) ?: continue
            if (stamp > 0) times[id] = stamp
        }
        for (shard in shards.values) for ((id, time) in shard.opens) {
            if (time > (times[id] ?: 0.0)) times[id] = time
        }
        val next = Cache(transport.cacheIdentity, shards, times)
        if (next != previous) {
            writeSidecarAtomically(file, json.encodeToString(next))
            revision.update { it + 1 }
        }
    }
}
