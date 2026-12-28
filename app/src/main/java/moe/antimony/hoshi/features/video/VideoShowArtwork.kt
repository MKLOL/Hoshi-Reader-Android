package moe.antimony.hoshi.features.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.httpSyncSettingsRepository
import moe.antimony.hoshi.features.sync.http.listReaderKeys

private const val ARTWORK = "videos/v1/artwork/"
private const val JPEG_LIMIT = 2 * 1024 * 1024
private const val PICK_LIMIT = 32 * 1024 * 1024

private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/** Identical to iOS VideoShowArtwork.key. Show names never form paths. */
internal fun videoArtworkKey(show: String) = ARTWORK + digest(VideoSeries(show).key.encodeToByteArray()) + "/cover.jpg"

internal data class VideoArtworkState(
    val account: String? = null,
    val published: Map<String, String> = emptyMap(),
    val revision: Long = 0,
)

/** A private choice takes precedence over the current account's replaceable offline cache. */
internal class VideoShowArtwork(
    private val app: Context,
    private val connection: suspend () -> HttpSyncKvTransport? = { app.httpSyncSettingsRepository().currentTransport() },
) {
    private val mutable = MutableStateFlow(VideoArtworkState())
    val state = mutable.asStateFlow()

    private fun file(key: String, owner: String? = null): File {
        val directory = if (owner == null) File(app.noBackupFilesDir, "video-artwork")
            else File(app.cacheDir, "video-artwork/" + digest(owner.encodeToByteArray()))
        return File(directory, key.removePrefix(ARTWORK).substringBefore('/') + ".jpg")
    }

    private suspend fun client(owner: String) = connection()
        ?.takeIf { it.cacheIdentity == owner && state.value.account == owner } ?: throw VideoSyncNotConfigured()

    fun switchAccount(owner: String?) {
        mutable.update { if (it.account == owner) it else VideoArtworkState(account = owner) }
    }

    // Only ask for published keys. Do not send a server even the hashes of private show names.
    suspend fun refresh() = withContext(Dispatchers.IO) {
        val before = state.value
        val owner = before.account ?: return@withContext
        try {
            val published = client(owner).listReaderKeys(ARTWORK)
                .filter { it.size in 1L..JPEG_LIMIT.toLong() }
                .associate { it.key to it.etag }
            currentCoroutineContext().ensureActive()
            mutable.compareAndSet(before, before.copy(published = published))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Optional images cannot make the catalogue unavailable.
        }
    }

    suspend fun hasLocal(show: String) = withContext(Dispatchers.IO) { file(videoArtworkKey(show)).isFile }

    suspend fun choose(show: String, uri: Uri) = withContext(Dispatchers.IO) {
        val temp = File.createTempFile("poster", ".image", app.cacheDir)
        try {
            // Stream to a bounded file. Never allocate the full original or trust the provider's size.
            requireNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var count = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        count += read
                        require(count <= PICK_LIMIT)
                        output.write(buffer, 0, read)
                    }
                }
            }
            val image = decode(ImageDecoder.createSource(temp), 768)
            val encoded = ByteArrayOutputStream()
            // Encode only the oriented pixels, stripping location and other metadata.
            check(image.compress(Bitmap.CompressFormat.JPEG, 84, encoded))
            currentCoroutineContext().ensureActive()
            write(file(videoArtworkKey(show)), encoded.toByteArray())
            mutable.update { it.copy(revision = it.revision + 1) }
        } finally {
            temp.delete()
        }
    }

    suspend fun remove(show: String) = withContext(Dispatchers.IO) {
        val local = file(videoArtworkKey(show))
        check(!local.exists() || local.delete())
        mutable.update { it.copy(revision = it.revision + 1) }
    }

    suspend fun upload(show: String, owner: String) = withContext(Dispatchers.IO) {
        val key = videoArtworkKey(show)
        val bytes = file(key).readBytes()
        require(bytes.size in 1..JPEG_LIMIT)
        val result = client(owner).put(key, "image/jpeg", bytes)
        check(result.key == key && result.size == bytes.size.toLong() && result.etag == "sha256:" + digest(bytes))
        if (state.value.account != owner) throw VideoSyncNotConfigured()
        write(file(key, owner), bytes)
        mutable.update { if (it.account == owner) it.copy(published = it.published + (key to result.etag)) else it }
    }

    /** Reads only visible posters and paints an offline copy before refreshing a changed edition. */
    fun cover(show: String, snapshot: VideoArtworkState) = flow {
        val key = videoArtworkKey(show)
        val local = file(key)
        if (local.isFile) {
            emit(decode(ImageDecoder.createSource(local), 256))
            return@flow
        }
        val owner = snapshot.account ?: return@flow
        val cached = file(key, owner)
        val etag = snapshot.published[key]
        if (cached.length() in 1L..JPEG_LIMIT.toLong()) {
            val bytes = cached.readBytes()
            val image = runCatching { decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), 256) }.getOrNull()
            if (image != null) {
                emit(image)
                if (etag == "sha256:" + digest(bytes)) return@flow
            }
        }
        if (etag == null) return@flow
        val bytes = client(owner).getBounded(key, JPEG_LIMIT)?.body ?: return@flow
        if (etag != "sha256:" + digest(bytes)) return@flow
        val image = decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), 256)
        currentCoroutineContext().ensureActive()
        if (state.value != snapshot) return@flow
        write(cached, bytes)
        emit(image)
    }.flowOn(Dispatchers.IO)

    private fun decode(source: ImageDecoder.Source, edge: Int) = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val width = info.size.width
        val height = info.size.height
        require(width in 1..16384 && height in 1..16384 && width * height <= 64_000_000)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(width, height)
        if (longest > edge) decoder.setTargetSize(maxOf(1, width * edge / longest), maxOf(1, height * edge / longest))
    }

    private fun write(file: File, bytes: ByteArray) {
        require(bytes.size in 1..JPEG_LIMIT)
        val directory = requireNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val temp = File.createTempFile("poster", ".tmp", directory)
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }
}
