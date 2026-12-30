package moe.antimony.hoshi.features.video

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.listReaderKeys
import moe.antimony.hoshi.storage.writeSidecarAtomically

/**
 * The optional notes live beside the private subtitle pair and disappear when the movie does.
 * Only the content-addressed lesson library is shared between episodes, within one account.
 * Reader jobs never hold the movie repository lock or delay a download, playback or Study.
 */
internal class VideoGrammarRepository(
    private val directory: File,
    private val connection: suspend () -> HttpSyncKvTransport?,
) {
    private val libraryLock = Mutex()
    private var loaded: Pair<File, VideoLessonLibrary>? = null
    private val updateLock = Mutex()
    private class Inventory(val account: String, val fetched: Long, val etags: Map<String, String>)
    private var inventory: Inventory? = null

    private suspend fun client(owner: String): HttpSyncKvTransport =
        checkNotNull(connection()?.takeIf { it.cacheIdentity == owner })

    private suspend fun File.subtitleHash(): String {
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

    /** Never send a server the hashes of private local tracks to find out whether it knows them. */
    private suspend fun published(owner: String): Map<String, String> {
        val now = System.nanoTime()
        inventory?.takeIf { it.account == owner && now - it.fetched < 600_000_000_000L }?.let { return it.etags }
        val etags = client(owner).listReaderKeys(VIDEO_GRAMMAR_PREFIX)
            .filter { it.size in 1..VIDEO_NOTES_LIMIT.toLong() }
            .associate { it.key to it.etag }
        inventory = Inventory(owner, now, etags)
        return etags
    }

    private suspend fun library(owner: String, account: String, hash: String, online: Boolean): VideoLessonLibrary? =
        libraryLock.withLock {
            val file = directory.resolve(account).resolve("$hash.json")
            loaded?.takeIf { it.first == file }?.let { return it.second }
            val local = optional {
                require(file.length() in 1..VIDEO_LESSONS_LIMIT.toLong())
                VideoLessonLibrary(hash, file.readBytes())
            }
            val articles = local ?: if (online) {
                val key = "study/grammar/libraries/v1/$hash/lessons.json"
                val body = client(owner).getBounded(key, VIDEO_LESSONS_LIMIT)?.body ?: return null
                val parsed = VideoLessonLibrary(hash, body)
                currentCoroutineContext().ensureActive()
                client(owner)
                file.parentFile?.mkdirs()
                writeSidecarAtomically(file, body.decodeToString(throwOnInvalidSequence = true))
                parsed
            } else return null
            loaded = file to articles
            articles
        }

    /**
     * Emit the offline copy first. A fresh download already identified its exact private key.
     * Older installations consult only the published inventory and refresh changed notes by ETag.
     */
    fun notes(owner: String, movie: VideoMovie, downloaded: CloudVideo? = null): Flow<VideoGrammar> = flow {
        val source = movie.source ?: return@flow
        val translation = movie.translation ?: return@flow
        val japanese = source.subtitleHash()
        val translated = translation.subtitleHash()
        if (downloaded != null && (downloaded.account != owner || downloaded.japanese != japanese ||
                downloaded.translated != translated)) return@flow
        val account = grammarDigest(owner.encodeToByteArray())
        val file = File(translation.parentFile, ".grammar-$account-$translated.json")
        val key = "$VIDEO_GRAMMAR_PREFIX$translated/notes.json"
        val cached = optional {
            require(file.length() in 1..VIDEO_NOTES_LIMIT.toLong())
            val bytes = file.readBytes()
            val index = VideoGrammarIndex(bytes, japanese, translated)
            val local = checkNotNull(library(owner, account, index.library, online = false))
            "sha256:" + grammarDigest(bytes) to index.bind(local)
        }
        if (cached != null) emit(cached.second)
        val next = updateLock.withLock {
            val listed = if (downloaded != null) null else published(owner)[key] ?: return@flow
            if (cached != null && (listed == null || cached.first == listed)) return@flow
            val response = client(owner).getBounded(key, VIDEO_NOTES_LIMIT) ?: return@flow
            val bytes = response.body
            val etag = "sha256:" + grammarDigest(bytes)
            if (response.etag.startsWith("sha256:")) require(response.etag == etag)
            else if (listed?.startsWith("sha256:") == true) require(listed == etag)
            if (etag == cached?.first) return@flow
            val index = VideoGrammarIndex(bytes, japanese, translated)
            val articles = library(owner, account, index.library, online = true) ?: return@flow
            val resolved = index.bind(articles)
            currentCoroutineContext().ensureActive()
            client(owner)
            // Do not recreate a movie directory after its removal during a request.
            if (!translation.isFile || !source.isFile) return@flow
            writeSidecarAtomically(file, bytes.decodeToString(throwOnInvalidSequence = true))
            resolved
        }
        emit(next)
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
