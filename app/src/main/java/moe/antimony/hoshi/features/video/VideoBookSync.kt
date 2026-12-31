package moe.antimony.hoshi.features.video

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncTooLargeException
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.http.listReaderKeys
import moe.sui.booksync.HttpSyncKvStorage
import moe.sui.booksync.listBookSyncInventory

private const val INDEX = "videos/v1/index/"
private const val BUNDLE = "${INDEX}catalogue.json"
private const val BUNDLE_LIMIT = 2 * 1024 * 1024
private const val INDEX_LIMIT = 16 * 1024
private const val PART_SIZE = 32L * 1024 * 1024
private const val SRT_LIMIT = VideoSubtitles.MAX_BYTES
private val digestPattern = Regex("[0-9a-f]{64}")
private val indexKey = Regex("${INDEX}[0-9a-f]{64}/entry\\.json")
private val invalidTitle = Regex("[\\p{Cc}\\p{Cf}]")
private val catalogueJson = Json { ignoreUnknownKeys = true }

// A killed process cannot run staged's finally block. Sweep once per cache before
// the first transfer, while other store instances are still waiting to create theirs.
internal object VideoTransferCache {
    private val swept = mutableSetOf<File>()
    private val directory = Regex("video-transfer-[0-9]{1,20}")
    private val sidecars = setOf("source.ja.srt", "translation.translated.srt", "segment")

    @Synchronized
    fun create(cache: File): File = Files.createTempDirectory(sweep(cache).toPath(), "video-transfer-").toFile()

    @Synchronized
    fun sweep(cache: File): File {
        if (!Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS)) throw IOException()
        val root = cache.canonicalFile
        if (swept.add(root)) {
            root.listFiles()?.forEach { if (directory.matches(it.name)) clean(it) }
        }
        return root
    }

    fun clean(dir: File) {
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return
        dir.listFiles()?.forEach { file ->
            val name = file.name
            val owned = name.removeSuffix(".resume") in sidecars ||
                (name.substringBeforeLast('.') == "episode" && VideoFormats.isVideo(name))
            if (owned && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) file.delete()
        }
        dir.delete() // Only succeeds for an empty directory. Never recurse into unknown entries.
    }
}

/** Parallel transfers share one disk. Each must leave room for what the others have yet to write. */
internal class VideoTransferSpace(private val free: (File) -> Long = File::getUsableSpace) {
    private val pending = mutableMapOf<File, Long>()

    @Synchronized fun reserve(dir: File, bytes: Long) {
        if (free(dir) - pending.values.sum() < bytes) throw VideoException(VideoProblem.STORAGE)
        pending[dir] = bytes
    }

    @Synchronized fun written(dir: File, remaining: Long) { pending[dir] = remaining }
    @Synchronized fun release(dir: File) { pending.remove(dir) }
    /** [received] was written since the last count, by a part that is not finished. */
    @Synchronized fun isFull(dir: File, received: Long) = pending[dir]?.let { free(dir) < it - received } == true

    companion object { val shared = VideoTransferSpace() }
}

// The transport reports every 64 KiB. A large movie should not queue tens of thousands of UI updates.
private fun transferProgress(report: (Float) -> Unit): (Float) -> Unit {
    var last = -1f
    return { value ->
        if (value - last >= 0.001f || value == 1f) {
            last = value
            report(value)
        }
    }
}

/** The same v1 catalogue record as iOS. Never use the title in a path or request. */
@Serializable
internal data class CloudVideo(
    val id: String,
    val title: String,
    val bytes: Long,
    val container: String,
    val digest: String,
    val japanese: String,
    val translated: String,
    @Transient val account: String? = null,
    val show: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    @Transient val positionMs: Long = 0L,
    @Transient val durationMs: Long = 0L,
    @Transient val updatedAtMs: Long = 0L,
    @Transient val historyKnown: Boolean = true,
    /** What the other names in the catalogue say about an entry that has only its title. */
    @Transient val neighbours: VideoSeries? = null,
) {
    val series get() = neighbours.takeIf { show == null } ?: videoSeries(title, show, season, episode)
    val key get() = "$INDEX$id/entry.json"
    val folder get() = "videos/v1/files/$id/"
    val partPrefix get() = "$folder$digest/"
    fun partKey(number: Int) = "$partPrefix$number.part"
    val sourceKey get() = "$folder$japanese/source.ja.srt"
    val translationKey get() = "$folder$translated/translation.translated.srt"

    fun isValid() = bytes > 0 &&
        (if (show.isNullOrEmpty()) season == null && episode == null else series != null) &&
        listOf(id, digest, japanese, translated).all(digestPattern::matches) &&
        title.isNotEmpty() && title.encodeToByteArray().size <= 1024 && !invalidTitle.containsMatchIn(title) &&
        container.matches(Regex("[a-z0-9]{1,12}")) && VideoFormats.isVideo("video.$container")
}

internal class VideoSyncNotConfigured : Exception()

/** Rejected locally. Unlike a server 507, this attempt has not sent any files. */
internal class VideoUploadQuotaExceeded : IOException()

/** The server's copy is missing or does not match its catalogue entry. Trying again cannot help. */
internal class VideoTransferRejected : IOException()

/** A part does not match the hash its server gives for it. [part] identifies the part and that hash. */
internal class VideoPartDamaged(val part: String) : IOException()

/** Transfers are initiated only by the user. The existing client checks the account on every request. */
internal class VideoBookSync(private val client: suspend () -> VideoBookSyncStore) {
    constructor(app: Context, metadata: VideoCatalogueCache = VideoCatalogueCache()) : this({
        val repository = app.httpSyncSettingsRepository()
        val settings = repository.settings.first()
        if (!settings.isConfigured) throw VideoSyncNotConfigured()
        VideoBookSyncStore(repository.transportFor(settings), app.cacheDir, metadata, openExternal = { uri ->
            val descriptor = app.contentResolver.openFileDescriptor(Uri.parse(uri), "r")
                ?: throw VideoException(VideoProblem.VIDEO)
            ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        })
    })

    suspend fun list(): List<CloudVideo> = withContext(Dispatchers.IO) { client().list() }

    suspend fun fetch(id: String, owner: String): CloudVideo = withContext(Dispatchers.IO) {
        val current = client()
        if (current.account != owner) throw VideoSyncNotConfigured()
        current.current(id)
    }

    suspend fun upload(owner: String, movie: VideoMovie, decided: Boolean, progress: (Float) -> Unit): Unit = withContext(Dispatchers.IO) {
        val current = client()
        if (current.account != owner) throw VideoSyncNotConfigured()
        current.upload(movie, decided, transferProgress(progress))
    }

    /** Finished parts stay in [partial], so an interrupted download continues from them. */
    suspend fun download(
        item: CloudVideo,
        repository: VideoRepository,
        partial: File,
        progress: (Float) -> Unit,
    ): VideoMovie = withContext(Dispatchers.IO) {
        client().download(item, transferProgress(progress), partial) { file, source, translation ->
            // Decoding and verification may take time after the last account-checked GET.
            if (client().account != item.account) throw VideoSyncNotConfigured()
            repository.adopt(item.title, file, source, translation, item.series, named = item.show != null, verified = item)
        }
    }
}

// Only catalogue metadata is cached. A changed ETag or library always requires a fresh read.
internal class VideoCatalogueCache {
    private val entries = java.util.concurrent.ConcurrentHashMap<String, Pair<String, CloudVideo>>()

    fun get(key: String, etag: String, account: String?): CloudVideo? {
        if (etag.isBlank() || account == null) return null
        val (version, movie) = entries[key] ?: return null
        return movie.takeIf { version == etag && movie.account == account }
    }

    fun put(key: String, etag: String, movie: CloudVideo) {
        if (etag.isNotBlank() && movie.account != null) entries[key] = etag to movie
    }
}

internal class VideoBookSyncStore(
    private val transport: HttpSyncKvTransport, private val cache: File,
    private val metadata: VideoCatalogueCache = VideoCatalogueCache(),
    private val space: VideoTransferSpace = VideoTransferSpace.shared,
    private val openExternal: ((String) -> FileInputStream)? = null,
) {
    val account get() = transport.cacheIdentity

    suspend fun fetch(id: String): CloudVideo? {
        if (!digestPattern.matches(id)) return null
        val key = "$INDEX$id/entry.json"
        return try {
            val bytes = transport.getBounded(key, INDEX_LIMIT)?.body ?: return null
            decode(key, bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: HttpSyncTooLargeException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** The entry to download. Something other than an entry may come from a network's sign-in page. */
    suspend fun current(id: String): CloudVideo {
        val key = "$INDEX$id/entry.json"
        val body = (transport.getBounded(key, INDEX_LIMIT) ?: throw VideoTransferRejected()).body
        return decode(key, body.decodeToString()) ?: throw IOException()
    }

    private fun decode(key: String, text: String): CloudVideo? = try {
        val entry = catalogueJson.decodeFromString(CloudVideo.serializer(), text)
        entry.takeIf { it.key == key && it.isValid() }?.copy(account = account)
    } catch (_: IllegalArgumentException) {
        null
    }

    // An optional bulk index saves hundreds of round trips on a fresh device. Individual
    // entry keys remain authoritative, including deletions and changes from older apps.
    private suspend fun bundle(): Map<String, String> = try {
        val bytes = transport.getBounded(BUNDLE, BUNDLE_LIMIT)?.body
        if (bytes == null) emptyMap() else catalogueJson.decodeFromString<Map<String, String>>(
            bytes.decodeToString(throwOnInvalidSequence = true),
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        emptyMap()
    }

    suspend fun list(): List<CloudVideo> = coroutineScope {
        val listing = transport.listReaderKeys(INDEX)
        val keys = listing.filter { it.size in 1L..INDEX_LIMIT.toLong() && indexKey.matches(it.key) }
            .distinctBy { it.key }
        val available = listing.any { it.key == BUNDLE && it.size in 1L..BUNDLE_LIMIT.toLong() }
        val packed = if (available && keys.count { metadata.get(it.key, it.etag, account) == null } > 1)
            bundle() else emptyMap()
        val items = keys.chunked(6).flatMap { batch ->
            batch.map { meta ->
                async {
                    metadata.get(meta.key, meta.etag, account)?.let { return@async it }
                    val id = meta.key.removePrefix(INDEX).substringBefore('/')
                    val verified = packed[id]?.takeIf {
                        val bytes = it.encodeToByteArray()
                        bytes.size.toLong() == meta.size && "sha256:" + sha256().digest(bytes).toHexString() == meta.etag
                    }
                    val entry = if (verified != null) decode(meta.key, verified) else fetch(id)
                    entry?.also { metadata.put(meta.key, meta.etag, it) }
                }
            }.awaitAll().filterNotNull()
        }
        val names = VideoNames.neighbours(items, CloudVideo::title, CloudVideo::show)
        items.map { if (it.show == null) it.copy(neighbours = names[it.title]) else it }.sortedWith(videoTitleOrder(CloudVideo::title))
    }

    private suspend fun <T> staged(block: suspend (File) -> T): T {
        val dir = VideoTransferCache.create(cache)
        return try {
            block(dir)
        } finally {
            VideoTransferCache.clean(dir)
        }
    }

    /** Stream one fixed-size piece with bounded memory. A short read never advances to the next part. */
    private suspend fun FileInputStream.streamPiece(
        count: Long,
        digest: MessageDigest,
        whole: MessageDigest? = null,
        copy: OutputStream? = null,
    ) {
        val buffer = ByteArray(128 * 1024)
        var remaining = count
        while (remaining > 0) {
            currentCoroutineContext().ensureActive()
            val n = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            verify(n > 0)
            digest.update(buffer, 0, n)
            whole?.update(buffer, 0, n)
            copy?.write(buffer, 0, n)
            remaining -= n
        }
    }

    private suspend fun FileInputStream.hashPiece(
        count: Long,
        whole: MessageDigest? = null,
        copy: OutputStream? = null,
    ): String {
        val digest = sha256()
        streamPiece(count, digest, whole, copy)
        return digest.digest().toHexString()
    }

    private suspend fun File.hash(): String = inputStream().use { it.hashPiece(length()) }

    private suspend fun send(key: String, file: File, digest: String, type: String, progress: ((Long, Long) -> Unit)? = null) {
        currentCoroutineContext().ensureActive()
        val result = transport.putFile(key, type, file, progress)
        verify(result.key == key && result.size == file.length() && result.etag == "sha256:$digest")
    }

    /** Match the server's peak usage in PUT order. A smaller index cannot free space until publication. */
    private fun HttpSyncKvStorage.checkUpload(
        entry: CloudVideo, existing: Map<String, HttpSyncKvKeyMeta>, japanese: File, translated: File, index: ByteArray,
    ) {
        // An inconsistent listing must never give more replacement credit than the account owns.
        var unlisted = usedBytes - (entryBytes ?: 0L)
        verify(existing.size.toLong() <= usedFiles - (if (entryBytes == null) 0L else 1L))
        for (asset in existing.values) {
            verify(asset.size in 0L..unlisted)
            unlisted -= asset.size
        }
        var used = usedBytes
        var files = usedFiles
        fun account(previous: Long?, bytes: Long) {
            if (previous == null) {
                if (files >= limitFiles) throw VideoUploadQuotaExceeded()
                files++
            } else {
                used -= previous
            }
            // Subtract before adding so even extreme account totals cannot wrap into free space.
            if (bytes > limitBytes - used || files > limitFiles) throw VideoUploadQuotaExceeded()
            used += bytes
        }
        var remaining = entry.bytes
        var part = 0
        while (remaining > 0) {
            val bytes = minOf(PART_SIZE, remaining)
            account(existing[entry.partKey(part++)]?.size, bytes)
            remaining -= bytes
        }
        account(existing[entry.sourceKey]?.size, japanese.length())
        account(existing[entry.translationKey]?.size, translated.length())
        account(entryBytes, index.size.toLong())
    }

    /** Not [decided] when nobody said whether the video belongs to a show. The entry then leaves that open. */
    suspend fun upload(movie: VideoMovie, decided: Boolean = true, progress: (Float) -> Unit) = staged { dir ->
        currentCoroutineContext().ensureActive()
        val source = movie.source ?: throw VideoException(VideoProblem.SOURCE)
        val translation = movie.translation ?: throw VideoException(VideoProblem.TRANSLATION)
        if (source.length() !in 1L..SRT_LIMIT) throw VideoException(VideoProblem.SOURCE)
        if (translation.length() !in 1L..SRT_LIMIT) throw VideoException(VideoProblem.TRANSLATION)
        val japanese = File(dir, "source.ja.srt")
        val translated = File(dir, "translation.translated.srt")
        val cues = VideoSubtitles.forUpload(source, translation)
        if (cues.none { !it.translation.isNullOrBlank() }) throw VideoException(VideoProblem.TRANSLATION)
        // Preserve source encoding and annotations for SRT. Normalize other formats to the iOS wire format.
        if (source.extension.equals("srt", true)) source.copyTo(japanese)
        else japanese.writeBytes(VideoSubtitles.export(cues, translated = false))
        translated.writeBytes(VideoSubtitles.export(cues, translated = true))
        verify(japanese.length() in 1L..SRT_LIMIT && translated.length() in 1L..SRT_LIMIT)
        currentCoroutineContext().ensureActive()
        verify(VideoSubtitles.read(japanese, translated) == cues)

        currentCoroutineContext().ensureActive()
        val video = movie.file
        fun openVideo(expected: Long? = null) = movie.externalUri?.let { uri ->
            val stream = openExternal?.invoke(uri) ?: throw VideoException(VideoProblem.VIDEO)
            try {
                verify(expected == null || stream.channel.size() == expected)
                verify(movie.id == VideoFormats.movieId(stream.channel))
                stream
            } catch (error: Throwable) {
                stream.close()
                throw error
            }
        }
            ?: video.inputStream()
        fun checkedSize() = openVideo().use {
            if (movie.externalUri == null) verify(movie.id == VideoFormats.movieId(it.channel))
            it.channel.size()
        }
        val size = checkedSize()
        val modified = video.lastModified()
        if (dir.usableSpace < minOf(size, PART_SIZE)) throw VideoException(VideoProblem.STORAGE)
        val hashes = mutableListOf<String>()
        val whole = sha256()
        openVideo(size).use { input ->
            var remaining = size
            while (remaining > 0) {
                val n = minOf(remaining, PART_SIZE)
                hashes.add(input.hashPiece(n, whole))
                remaining -= n
                progress(0.1f * (size - remaining) / size)
            }
        }
        val entry = CloudVideo(
            // File names may hold joined emoji or invisible marks, which entries do not allow.
            movie.id, movie.title.replace(invalidTitle, "").trim().ifEmpty { video.extension }, size, video.extension.lowercase(),
            whole.digest().toHexString(), japanese.hash(), translated.hash(),
            // An empty name takes other devices' copies out of the show they are in now.
            show = movie.series?.show ?: if (decided) "" else null,
            season = movie.series?.season, episode = movie.series?.episode,
        )
        verify(entry.isValid())
        currentCoroutineContext().ensureActive()
        val body = catalogueJson.encodeToString(CloudVideo.serializer(), entry).encodeToByteArray()
        val inventory = listBookSyncInventory(transport, entry.folder) {
            HttpSyncException(R.string.http_sync_invalid_pagination)
        }
        val existing = inventory.keys.associateBy { it.key }
        // Older servers and unlimited accounts omit storage. Never borrow another account's totals.
        inventory.storage?.checkUpload(entry, existing, japanese, translated, body)
        val part = File(dir, "segment")
        openVideo(size).use { input ->
            var sent = 0L
            for ((index, expected) in hashes.withIndex()) {
                currentCoroutineContext().ensureActive()
                val n = minOf(PART_SIZE, size - sent)
                val key = entry.partKey(index)
                val remote = existing[key]
                if (remote?.etag == "sha256:$expected" && remote.size == n) {
                    input.channel.position(sent + n)
                } else {
                    // Pin the part before PUT. A concurrent source edit must never overwrite a
                    // previously published part with different bytes at the same address.
                    val actual = part.outputStream().use { input.hashPiece(n, copy = it) }
                    verify(actual == expected)
                    send(key, part, expected, "application/octet-stream") { done, _ ->
                        progress(0.1f + 0.85f * (sent + done) / size)
                    }
                }
                sent += n
                progress(0.1f + 0.85f * sent / size)
            }
        }
        if (movie.externalUri != null) verify(size == checkedSize())
        else verify(size == video.length() && modified == video.lastModified())
        suspend fun sendSubtitle(key: String, file: File, hash: String) {
            val remote = existing[key]
            if (remote?.etag != "sha256:$hash" || remote.size != file.length()) {
                send(key, file, hash, "application/x-subrip")
            }
        }
        sendSubtitle(entry.sourceKey, japanese, entry.japanese)
        sendSubtitle(entry.translationKey, translated, entry.translated)
        currentCoroutineContext().ensureActive()
        // The only mutable key is published last. Interrupted uploads keep the old entry playable.
        val result = transport.put(entry.key, "application/json", body)
        verify(result.key == entry.key && result.size == body.size.toLong() &&
            result.etag == "sha256:" + sha256().digest(body).toHexString())
        progress(1f)
    }

    private suspend fun receive(key: String, target: File, limit: Long, onProgress: (Long, Long) -> Unit = { _, _ -> }): String {
        currentCoroutineContext().ensureActive()
        val response = transport.downloadToFile(key, target) { bytes, total ->
            verify(bytes <= limit && total <= limit)
            onProgress(bytes, total)
        } ?: throw VideoTransferRejected()
        verify(target.length() in 1L..limit)
        return response.etag
    }

    private suspend fun receiveText(key: String, target: File, digest: String) {
        if (target.length() in 1L..SRT_LIMIT && target.hash() == digest) return
        receive(key, target, SRT_LIMIT)
        if (target.hash() == digest) return
        target.delete()
        throw VideoTransferRejected()
    }

    /** With [partial], what was received stays there until [install] consumes it. [progress] reports 1 only after that. */
    suspend fun <T> download(
        item: CloudVideo,
        progress: (Float) -> Unit,
        partial: File? = null,
        install: suspend (File, File, File) -> T,
    ): T {
        verify(item.isValid() && item.account == account)
        if (partial == null) return staged { reserved(item, it, progress, install) }
        // The digest names the folder, so a new upload of the same video never continues an old one.
        val dir = File(partial, item.digest)
        partial.listFiles()?.forEach { if (it != dir) it.deleteRecursively() }
        if (!dir.isDirectory && !dir.mkdirs()) throw VideoException(VideoProblem.STORAGE)
        return reserved(item, dir, progress, install)
    }

    private suspend fun <T> reserved(
        item: CloudVideo, dir: File, progress: (Float) -> Unit, install: suspend (File, File, File) -> T,
    ): T = try {
        receive(item, dir, progress, install)
    } catch (error: Exception) {
        val part = File(dir, "segment")
        if (error is CancellationException || error is VideoException || !space.isFull(dir, part.length())) throw error
        // Whole parts stay. The unfinished one makes room, or the app could not even save its own small files.
        part.delete()
        File(dir, "segment.resume").delete()
        throw VideoException(VideoProblem.STORAGE, error)
    } finally {
        space.release(dir)
    }

    private suspend fun <T> receive(
        item: CloudVideo, dir: File, progress: (Float) -> Unit, install: suspend (File, File, File) -> T,
    ): T {
        val source = File(dir, "source.ja.srt")
        val translated = File(dir, "translation.translated.srt")
        receiveText(item.sourceKey, source, item.japanese)
        receiveText(item.translationKey, translated, item.translated)
        VideoSubtitles.read(source, translated)
        val video = File(dir, "episode.${item.container}")
        val part = File(dir, "segment")
        // Only whole parts count. The last append may have been cut short.
        var received = if (video.length() == item.bytes) item.bytes
            else minOf(video.length(), item.bytes).let { it - it % PART_SIZE }
        // Room for what is still missing and for the part being received. What is already here takes no more.
        fun needed() = (item.bytes - received).let { it + minOf(it, PART_SIZE) } - part.length()
        space.reserve(dir, needed())
        val whole = sha256()
        FileOutputStream(video, true).use { output ->
            output.channel.truncate(received)
            if (received > 0) video.inputStream().use { it.streamPiece(received, whole) }
            progress(0.98f * received / item.bytes)
            while (received < item.bytes) {
                val n = minOf(PART_SIZE, item.bytes - received)
                val key = item.partKey((received / PART_SIZE).toInt())
                var announced = -1L
                val etag = receive(key, part, n) { done, total ->
                    announced = total
                    progress(0.98f * (received + done) / item.bytes)
                }
                // Check each part where the server sends its hash. One bad part must not cost the rest.
                val length = part.length()
                val digest = if (length == n) part.inputStream().use { it.hashPiece(n, whole, copy = output) } else null
                part.delete()
                if (digest == null || etag.startsWith("sha256:") && etag != "sha256:$digest") {
                    output.channel.truncate(received)
                    // Too short counts only when nothing was lost on the way.
                    throw if (etag.startsWith("sha256:") && (digest != null || length == announced)) VideoPartDamaged("$key $etag")
                        else IOException()
                }
                output.fd.sync()
                received += n
                space.written(dir, needed())
            }
        }
        if (whole.digest().toHexString() != item.digest || VideoFormats.movieId(video) != item.id) {
            video.delete()
            throw VideoTransferRejected()
        }
        currentCoroutineContext().ensureActive()
        // From here on a cancel comes too late. It must not hide that the video is in the library.
        return withContext(NonCancellable) { install(video, source, translated).also { progress(1f) } }
    }

    private fun sha256() = MessageDigest.getInstance("SHA-256")

    private fun verify(valid: Boolean) {
        if (!valid) throw IOException()
    }
}
