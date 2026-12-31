package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.features.ai.PRETRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.isValidSyncId
import moe.antimony.hoshi.features.sync.http.listReaderKeys
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.storage.writeSidecarAtomically

internal suspend fun File.subtitleHash(): String {
    require(length() in 1..VideoSubtitles.MAX_BYTES)
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = stream.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return hash.digest().toHexString()
}

/**
 * Video notes live beside the subtitle pair. Manga notes and the shared content-addressed
 * library live in noBackupFilesDir outside the synced book, always scoped to one account.
 * Only writers take updateLock, so a network request cannot block an offline lesson.
 */
internal class VideoGrammarRepository(
    private val directory: File,
    private val connection: suspend () -> HttpSyncKvTransport?,
) {
    @Volatile private var loaded: Pair<File, VideoLessonLibrary>? = null
    private val updateLock = Mutex()
    private val recovery = Mutex()
    private var lastRecovery: Pair<String, Long>? = null
    private class Inventory(val account: String, val fetched: Long, val etags: Map<String, String>)
    private val inventories = mutableMapOf<String, Inventory>()

    private suspend fun client(owner: String): HttpSyncKvTransport =
        checkNotNull(connection()?.takeIf { it.cacheIdentity == owner })

    /** Never send a server a private local track digest or volume ID to see if it knows it. */
    private suspend fun published(owner: String, prefix: String): Map<String, String> {
        val now = System.nanoTime()
        inventories[prefix]?.takeIf { it.account == owner && now - it.fetched < 600_000_000_000L }?.let { return it.etags }
        val etags = client(owner).listReaderKeys(prefix)
            .filter { it.size in 1..VIDEO_NOTES_LIMIT.toLong() }
            .associate { it.key to it.etag }
        inventories[prefix] = Inventory(owner, now, etags)
        return etags
    }

    private fun cachedLibrary(account: File, hash: String): VideoLessonLibrary? {
        val file = account.resolve("$hash.json")
        loaded?.takeIf { it.first == file && file.isFile }?.let { return it.second }
        return optional {
            require(file.length() in 1..VIDEO_LESSONS_LIMIT.toLong())
            VideoLessonLibrary(hash, file.readBytes()).also { loaded = file to it }
        }
    }

    /** Called under updateLock. All readers can use the last complete on-disk library concurrently. */
    private suspend fun library(owner: String, account: File, hash: String): VideoLessonLibrary? {
        cachedLibrary(account, hash)?.let { return it }
        val key = "study/grammar/libraries/v1/$hash/lessons.json"
        val body = client(owner).getBounded(key, VIDEO_LESSONS_LIMIT)?.body ?: return null
        val parsed = VideoLessonLibrary(hash, body)
        currentCoroutineContext().ensureActive()
        client(owner)
        account.mkdirs()
        val file = account.resolve("$hash.json")
        writeSidecarAtomically(file, body.decodeToString(throwOnInvalidSequence = true))
        loaded = file to parsed
        return parsed
    }

    fun notes(owner: String, movie: VideoMovie, downloaded: CloudVideo? = null, watching: Boolean = false) = notesFlow(watching) {
        val source = movie.source ?: return@notesFlow
        val translation = movie.translation ?: return@notesFlow
        val local = source.subtitleHash()
        val translated = translation.subtitleHash()
        val japanese = movie.subtitlePin?.takeIf {
            it.account == owner && it.local == local && it.translated == translated
        }?.japanese ?: local
        if (downloaded != null && (downloaded.id != movie.id || downloaded.account != owner || downloaded.japanese != japanese ||
                downloaded.translated != translated)) return@notesFlow
        val account = grammarDigest(owner.encodeToByteArray())
        val file = File(translation.parentFile, ".grammar-$account-$translated.json")
        resolve(owner, directory.resolve(account), file, VIDEO_GRAMMAR_PREFIX, translated,
            scope = "${file.path}:$japanese", downloaded = downloaded != null,
            stillPresent = { translation.isFile && source.isFile }) { VideoGrammarIndex(it, japanese, translated) }
    }

    /**
     * Reuse the authenticated map listing, including on a no-change sync. Never ask the
     * server about a private title. Check at most once per ten minutes on automatic polls,
     * outside the sync lock, and stop each flow at the first usable (usually local) result.
     */
    suspend fun backfillManga(
        owner: String, listing: List<HttpSyncKvKeyMeta>, entries: List<BookEntry>, manual: Boolean,
    ) {
        // Never queue a new copy of the entire library every five seconds behind a slow GET.
        if (!manual && recovery.isLocked) return
        recovery.withLock {
            val now = System.nanoTime()
            if (!manual && lastRecovery?.let { it.first == owner && now - it.second < 600_000_000_000L } == true) return
            lastRecovery = owner to now
            val etags = listing.asSequence()
                .filter { it.key.startsWith(MANGA_GRAMMAR_PREFIX) && it.size in 1..VIDEO_NOTES_LIMIT.toLong() }
                .associate { it.key to it.etag }
            updateLock.withLock { inventories[MANGA_GRAMMAR_PREFIX] = Inventory(owner, now, etags) }
            if (etags.isEmpty()) return
            val account = directory.resolve(grammarDigest(owner.encodeToByteArray()))
            for (entry in entries) {
                val id = syncIdForMetadata(entry.metadata) ?: continue
                if ("$MANGA_GRAMMAR_PREFIX$id/notes.json" !in etags) continue
                // Automatic polls only need a stat. A manual sync checks the shared library too.
                if (!manual && mangaFile(account, id).isFile) continue
                if (entry.root.resolve(PRETRANSLATIONS_FILENAME).isFile) manga(owner, id).firstOrNull()
            }
        }
    }

    private fun mangaFile(account: File, id: String) = account.resolve("manga-${grammarDigest(id.encodeToByteArray())}.json")

    fun manga(owner: String, syncId: String, watching: Boolean = false) = notesFlow(watching) {
        if (!isValidSyncId(syncId)) return@notesFlow
        val account = directory.resolve(grammarDigest(owner.encodeToByteArray()))
        val file = mangaFile(account, syncId)
        resolve(owner, account, file, MANGA_GRAMMAR_PREFIX, syncId, scope = file.path) {
            VideoGrammarIndex.manga(it, syncId)
        }
    }

    private suspend fun FlowCollector<VideoGrammar>.resolve(
        owner: String, account: File, file: File, prefix: String, id: String, scope: String,
        downloaded: Boolean = false, stillPresent: () -> Boolean = { true },
        decode: (ByteArray) -> VideoGrammarIndex,
    ) {
        val key = "$prefix$id/notes.json"
        fun readCache() = optional {
            require(file.length() in 1..VIDEO_NOTES_LIMIT.toLong())
            val bytes = file.readBytes()
            val index = decode(bytes)
            val local = checkNotNull(cachedLibrary(account, index.library))
            "sha256:" + grammarDigest(bytes) to index.bind(local, scope)
        }
        val cached = readCache()
        if (cached != null) emit(cached.second)
        val next = updateLock.withLock {
            // A prefetch may have installed the pair since our first read, even if we went
            // offline while waiting. Use it without issuing another request.
            if (cached == null) readCache()?.let { return@withLock it.second }
            val listed = if (downloaded) null else published(owner, prefix)[key] ?: return
            if (cached != null && (listed == null || cached.first == listed)) return
            val response = client(owner).getBounded(key, VIDEO_NOTES_LIMIT) ?: return
            val bytes = response.body
            val etag = "sha256:" + grammarDigest(bytes)
            if (response.etag.startsWith("sha256:")) require(response.etag == etag)
            else if (listed?.startsWith("sha256:") == true) require(listed == etag)
            if (etag == cached?.first) return
            val index = decode(bytes)
            val articles = library(owner, account, index.library) ?: return
            val resolved = index.bind(articles, scope)
            currentCoroutineContext().ensureActive()
            client(owner)
            if (!stillPresent()) return
            writeSidecarAtomically(file, bytes.decodeToString(throwOnInvalidSequence = true))
            resolved
        }
        emit(next)
    }

    private fun notesFlow(watching: Boolean, load: suspend FlowCollector<VideoGrammar>.() -> Unit): Flow<VideoGrammar> =
        flow(load).retryWhen { error, attempt ->
            // Downloads are one-shot. A reader opened offline can recover in place.
            val disconnected = error is IOException || error is HttpSyncException && error.connectionLost
            if (!watching || !disconnected || attempt >= 3) return@retryWhen false
            delay(3000L shl attempt.toInt())
            true
        }.catch { failure ->
            if (failure !is Exception || failure is CancellationException) throw failure
            // Optional and private. A missing, malformed or unreachable file must not disturb Study.
        }.flowOn(Dispatchers.IO)

    private inline fun <T> optional(read: () -> T): T? = try {
        read()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}
