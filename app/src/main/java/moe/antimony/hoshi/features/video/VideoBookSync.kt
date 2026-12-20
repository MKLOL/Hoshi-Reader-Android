package moe.antimony.hoshi.features.video

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.text.Collator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncTooLargeException
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.http.listReaderKeys

private const val INDEX = "videos/v1/index/"
private const val INDEX_LIMIT = 16 * 1024
private const val PART_SIZE = 32L * 1024 * 1024
private const val SRT_LIMIT = VideoSubtitles.MAX_BYTES
private val digestPattern = Regex("[0-9a-f]{64}")
private val indexKey = Regex("${INDEX}[0-9a-f]{64}/entry\\.json")
private val invalidTitle = Regex("[\\p{Cc}\\p{Cf}]")
private val catalogueJson = Json { ignoreUnknownKeys = true }

// A killed process cannot run staged's finally block. Sweep once per cache before
// the first transfer, while other store instances are still waiting to create theirs.
private object VideoTransferCache {
    private val swept = mutableSetOf<File>()
    private val directory = Regex("video-transfer-[0-9]{1,20}")
    private val sidecars = setOf("source.ja.srt", "translation.translated.srt", "segment")

    @Synchronized
    fun create(cache: File): File {
        if (!Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS)) throw IOException()
        val root = cache.canonicalFile
        if (swept.add(root)) {
            root.listFiles()?.forEach { if (directory.matches(it.name)) clean(it) }
        }
        return Files.createTempDirectory(root.toPath(), "video-transfer-").toFile()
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
) {
    val key get() = "$INDEX$id/entry.json"
    private val folder get() = "videos/v1/files/$id/"
    val partPrefix get() = "$folder$digest/"
    fun partKey(number: Int) = "$partPrefix$number.part"
    val sourceKey get() = "$folder$japanese/source.ja.srt"
    val translationKey get() = "$folder$translated/translation.translated.srt"

    fun isValid() = bytes > 0 &&
        listOf(id, digest, japanese, translated).all(digestPattern::matches) &&
        title.isNotEmpty() && title.encodeToByteArray().size <= 1024 && !invalidTitle.containsMatchIn(title) &&
        container.matches(Regex("[a-z0-9]{1,12}")) && VideoFormats.isVideo("video.$container")
}

internal class VideoSyncNotConfigured : Exception()

/** Transfers are initiated only by the user. The existing client checks the account on every request. */
internal class VideoBookSync(context: Context) {
    private val app = context.applicationContext

    private suspend fun client(): VideoBookSyncStore {
        val repository = app.httpSyncSettingsRepository()
        val settings = repository.settings.first()
        if (!settings.isConfigured) throw VideoSyncNotConfigured()
        return VideoBookSyncStore(repository.transportFor(settings), app.cacheDir)
    }

    suspend fun list(): List<CloudVideo> = withContext(Dispatchers.IO) { client().list() }

    suspend fun upload(movie: VideoMovie, progress: (Float) -> Unit): Unit = withContext(Dispatchers.IO) {
        client().upload(movie, transferProgress(progress))
    }

    suspend fun download(
        item: CloudVideo,
        repository: VideoRepository,
        progress: (Float) -> Unit,
    ): VideoMovie = withContext(Dispatchers.IO) {
        client().download(item, transferProgress(progress)) { file, source, translation ->
            // Decoding and verification may take time after the last account-checked GET.
            if (client().account != item.account) throw VideoSyncNotConfigured()
            repository.adopt(item.title, file, source, translation)
        }
    }
}

internal class VideoBookSyncStore(private val transport: HttpSyncKvTransport, private val cache: File) {
    val account get() = transport.cacheIdentity

    suspend fun list(): List<CloudVideo> {
        val keys = transport.listReaderKeys(INDEX).asSequence()
            .filter { it.size in 1L..INDEX_LIMIT.toLong() && indexKey.matches(it.key) }
            .map { it.key }.distinct()
        val items = mutableListOf<CloudVideo>()
        for (key in keys) {
            currentCoroutineContext().ensureActive()
            // A broken or deleted item should not hide the rest of the library.
            val entry = try {
                val bytes = transport.getBounded(key, INDEX_LIMIT)?.body ?: continue
                catalogueJson.decodeFromString(CloudVideo.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
            } catch (_: HttpSyncTooLargeException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: CharacterCodingException) {
                continue
            }
            if (entry.key == key && entry.isValid()) items += entry.copy(account = account)
        }
        val order = Collator.getInstance()
        return items.sortedWith { a, b -> order.compare(a.title, b.title) }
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

    suspend fun upload(movie: VideoMovie, progress: (Float) -> Unit) = staged { dir ->
        currentCoroutineContext().ensureActive()
        val source = movie.source ?: throw VideoException(VideoProblem.SOURCE)
        val translation = movie.translation ?: throw VideoException(VideoProblem.TRANSLATION)
        if (source.length() !in 1L..SRT_LIMIT) throw VideoException(VideoProblem.SOURCE)
        if (translation.length() !in 1L..SRT_LIMIT) throw VideoException(VideoProblem.TRANSLATION)
        val japanese = File(dir, "source.ja.srt")
        val translated = File(dir, "translation.translated.srt")
        val cues = VideoSubtitles.read(source, translation)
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
        val size = video.length()
        val modified = video.lastModified()
        verify(size > 0 && movie.id == VideoFormats.movieId(video))
        if (dir.usableSpace < minOf(size, PART_SIZE)) throw VideoException(VideoProblem.STORAGE)
        val hashes = mutableListOf<String>()
        val whole = sha256()
        video.inputStream().use { input ->
            var remaining = size
            while (remaining > 0) {
                val n = minOf(remaining, PART_SIZE)
                hashes.add(input.hashPiece(n, whole))
                remaining -= n
                progress(0.1f * (size - remaining) / size)
            }
        }
        val entry = CloudVideo(
            movie.id, movie.title, size, video.extension.lowercase(),
            whole.digest().toHexString(), japanese.hash(), translated.hash(),
        )
        verify(entry.isValid())
        currentCoroutineContext().ensureActive()
        val existing = transport.listReaderKeys(entry.partPrefix).associateBy { it.key }
        val part = File(dir, "segment")
        video.inputStream().use { input ->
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
        verify(size == video.length() && modified == video.lastModified())
        send(entry.sourceKey, japanese, entry.japanese, "application/x-subrip")
        send(entry.translationKey, translated, entry.translated, "application/x-subrip")
        currentCoroutineContext().ensureActive()
        // The only mutable key is published last. Interrupted uploads keep the old entry playable.
        val body = catalogueJson.encodeToString(CloudVideo.serializer(), entry).encodeToByteArray()
        val result = transport.put(entry.key, "application/json", body)
        verify(result.key == entry.key && result.size == body.size.toLong() &&
            result.etag == "sha256:" + sha256().digest(body).toHexString())
        progress(1f)
    }

    private suspend fun receive(key: String, target: File, limit: Long, onProgress: (Long) -> Unit = {}) {
        currentCoroutineContext().ensureActive()
        val response = transport.downloadToFile(key, target) { bytes, total ->
            verify(bytes <= limit && total <= limit)
            onProgress(bytes)
        }
        verify(response != null && target.length() in 1L..limit)
    }

    suspend fun <T> download(
        item: CloudVideo,
        progress: (Float) -> Unit,
        install: suspend (File, File, File) -> T,
    ): T = staged { dir ->
        verify(item.isValid() && item.account == account)
        val source = File(dir, "source.ja.srt")
        val translated = File(dir, "translation.translated.srt")
        receive(item.sourceKey, source, SRT_LIMIT)
        verify(source.hash() == item.japanese)
        receive(item.translationKey, translated, SRT_LIMIT)
        verify(translated.hash() == item.translated)
        VideoSubtitles.read(source, translated)
        if (dir.usableSpace - minOf(item.bytes, PART_SIZE) < item.bytes) throw VideoException(VideoProblem.STORAGE)
        val video = File(dir, "episode.${item.container}")
        val whole = sha256()
        val part = File(dir, "segment")
        video.outputStream().use { output ->
            var received = 0L
            var index = 0
            while (received < item.bytes) {
                val n = minOf(PART_SIZE, item.bytes - received)
                receive(item.partKey(index++), part, n) { done ->
                    progress(0.98f * (received + done) / item.bytes)
                }
                verify(part.length() == n)
                part.inputStream().use { it.streamPiece(n, whole, copy = output) }
                part.delete()
                received += n
            }
            output.fd.sync()
        }
        verify(whole.digest().toHexString() == item.digest && VideoFormats.movieId(video) == item.id)
        currentCoroutineContext().ensureActive()
        install(video, source, translated).also { progress(1f) }
    }

    private fun sha256() = MessageDigest.getInstance("SHA-256")

    private fun verify(valid: Boolean) {
        if (!valid) throw IOException()
    }
}
