package moe.antimony.hoshi.features.video

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Each private movie folder has a single atomic pointer to its current sidecars and progress. */
internal class VideoRepository(
    private val root: File,
    private val resolver: ContentResolver? = null,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "videos"), context.contentResolver)

    private companion object {
        val lock = Mutex()
        val idPattern = Regex("[0-9a-f]{64}")
        val json = Json { ignoreUnknownKeys = true }
        const val INDEX = "movie.json"
    }

    @Serializable
    private data class Entry(
        val title: String,
        val media: String,
        val source: String? = null,
        val translation: String? = null,
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val delayMs: Long = 0,
        val added: Long,
    ) {
        fun movie(directory: File): VideoMovie {
            fun child(name: String): File {
                require(name != "." && name != ".." && name.isNotEmpty() && File(name).name == name)
                return File(directory, name)
            }
            require(VideoFormats.isVideo(media))
            require(source == null || VideoFormats.isSubtitle(source))
            require(translation == null || translation.endsWith(".srt"))
            return VideoMovie(
                directory.name, title, child(media), source?.let(::child), translation?.let(::child),
                positionMs, durationMs, delayMs,
            )
        }
    }

    private suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) {
        try {
            lock.withLock {
                if (!root.isDirectory && !root.mkdirs()) throw VideoException(VideoProblem.STORAGE)
                block()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VideoException) {
            throw e
        } catch (e: Exception) {
            throw VideoException(VideoProblem.STORAGE, e)
        }
    }

    private fun directory(id: String): File {
        require(idPattern.matches(id))
        return File(root, id)
    }

    private fun read(dir: File): Entry {
        val entry = json.decodeFromString<Entry>(File(dir, INDEX).readText())
        entry.movie(dir) // Validate persisted path components before any filesystem use.
        return entry
    }

    private fun write(dir: File, entry: Entry) {
        val temp = File(dir, "$INDEX.tmp")
        try {
            temp.outputStream().use {
                it.write(json.encodeToString(entry).toByteArray())
                it.fd.sync()
            }
            Files.move(temp.toPath(), File(dir, INDEX).toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    suspend fun list(): List<VideoMovie> = io {
        val folders = root.listFiles() ?: throw VideoException(VideoProblem.STORAGE)
        // The shared mutex excludes active imports. Only leftovers from an interrupted
        // import or removal use these names, never a published movie.
        folders.filter { it.name.startsWith(".staging-") }.forEach { it.deleteRecursively() }
        folders.filter { it.isDirectory && idPattern.matches(it.name) }
            .mapNotNull { dir ->
                // Keep a damaged folder untouched, without hiding the remaining library.
                runCatching { read(dir).let { it.added to it.movie(dir) } }.getOrNull()
            }.sortedByDescending { it.first }.map { it.second }
    }

    private suspend fun <T> staged(block: suspend (File) -> T): T {
        val stage = Files.createTempDirectory(root.toPath(), ".staging-").toFile()
        return try {
            block(stage)
        } finally {
            stage.deleteRecursively()
        }
    }

    private suspend fun copy(uri: Uri, dir: File, problem: VideoProblem): Pair<File, String> {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || resolver == null) throw VideoException(problem)
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        var expected: Long? = null
        val name = resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val size = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (size >= 0 && !cursor.isNull(size)) expected = cursor.getLong(size).takeIf { it > 0 }
            val label = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (label >= 0) cursor.getString(label) else null
        } ?: uri.lastPathSegment.orEmpty()
        val ext = name.substringAfterLast('.', "").lowercase()
        val supported = when (problem) {
            VideoProblem.VIDEO -> VideoFormats.isVideo(name)
            VideoProblem.SOURCE -> VideoFormats.isSubtitle(name) && !VideoFormats.isTranslation(name)
            VideoProblem.TRANSLATION -> ext == "srt"
            else -> false
        }
        if (!supported) throw VideoException(problem)
        val file = File(dir, "${UUID.randomUUID()}.$ext")
        val input = resolver.openInputStream(uri) ?: throw VideoException(problem)
        input.use {
            file.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var size = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    if (problem != VideoProblem.VIDEO && size > VideoSubtitles.MAX_BYTES) throw VideoException(problem)
                    out.write(buffer, 0, count)
                }
                if (size == 0L || (expected != null && expected != size)) throw VideoException(problem)
                out.fd.sync()
            }
        }
        return file to name.substringBeforeLast('.').filterNot(Char::isISOControl).trim().ifBlank { ext }
    }

    suspend fun add(video: Uri, source: Uri?, translation: Uri?): VideoMovie = io {
        staged { stage ->
            val sub = source?.let { copy(it, stage, VideoProblem.SOURCE).first }
            val tr = translation?.let { copy(it, stage, VideoProblem.TRANSLATION).first }
            if (sub != null) VideoSubtitles.read(sub, tr)
            val (media, title) = copy(video, stage, VideoProblem.VIDEO)
            val dir = directory(VideoFormats.movieId(media))
            if (dir.exists()) {
                val old = read(dir)
                if (sub == null && tr == null) old.movie(dir) else replace(dir, old, sub, tr)
            } else {
                if (sub == null && tr != null) throw VideoException(VideoProblem.SOURCE)
                publish(stage, dir, Entry(title, media.name, sub?.name, tr?.name, added = System.currentTimeMillis()))
            }
        }
    }

    private suspend fun publish(stage: File, dir: File, entry: Entry): VideoMovie {
        val movie = entry.movie(dir)
        write(stage, entry)
        currentCoroutineContext().ensureActive()
        if (dir.exists()) throw VideoException(VideoProblem.DUPLICATE)
        Files.move(stage.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return movie
    }

    /** Consumes the verified transfer's private staging files. Never replaces a local copy. */
    suspend fun adopt(title: String, file: File, source: File, translation: File): VideoMovie = io {
        val dir = directory(VideoFormats.movieId(file))
        if (dir.exists()) throw VideoException(VideoProblem.DUPLICATE)
        if (!VideoFormats.isVideo(file.name)) throw VideoException(VideoProblem.VIDEO)
        if (!source.extension.equals("srt", true)) throw VideoException(VideoProblem.SOURCE)
        VideoSubtitles.read(source, translation)
        staged { stage ->
            val media = "movie.${file.extension.lowercase()}"
            for ((from, name) in listOf(source to "source.srt", translation to "translation.srt", file to media)) {
                // Both cache and the library use internal app storage. Require a rename
                // so even a multi-gigabyte transfer never creates a second full copy.
                Files.move(from.toPath(), File(stage, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            publish(stage, dir, Entry(title, media, "source.srt", "translation.srt", added = System.currentTimeMillis()))
        }
    }

    suspend fun attach(id: String, source: Uri?, translation: Uri?): VideoMovie = io {
        val dir = directory(id)
        val entry = read(dir)
        staged { stage ->
            val sub = source?.let { copy(it, stage, VideoProblem.SOURCE).first }
            val tr = translation?.let { copy(it, stage, VideoProblem.TRANSLATION).first }
            replace(dir, entry, sub, tr)
        }
    }

    private fun sameTrack(current: File?, selected: File): Boolean {
        if (current?.isFile != true || current.extension != selected.extension ||
            current.length() != selected.length()
        ) return false
        fun hash(file: File): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest()
        }
        return hash(current).contentEquals(hash(selected))
    }

    private suspend fun replace(dir: File, entry: Entry, sub: File?, tr: File?): VideoMovie {
        val old = entry.movie(dir)
        val source = sub ?: old.source ?: throw VideoException(VideoProblem.SOURCE)
        // A different source must never inherit translations simply because its
        // timestamps happen to fit. Partial imports for the same source are additive.
        val same = sub == null || sameTrack(old.source, sub)
        if (same && tr != null && old.translation?.isFile == true) {
            val merged = VideoSubtitles.mergeTranslation(source, old.translation, tr)
            tr.writeBytes(merged)
        } else {
            VideoSubtitles.read(source, tr)
        }
        val updated = entry.copy(
            source = if (same) entry.source else source.name,
            translation = tr?.name ?: entry.translation?.takeIf { same },
        )
        val moved = mutableListOf<File>()
        try {
            for (input in listOfNotNull(sub?.takeUnless { same }, tr)) {
                val target = File(dir, input.name)
                Files.move(input.toPath(), target.toPath())
                moved.add(target)
            }
            currentCoroutineContext().ensureActive()
            write(dir, updated)
        } catch (e: Exception) {
            moved.forEach { it.delete() }
            throw e
        }
        val movie = updated.movie(dir)
        if (old.source != movie.source) old.source?.delete()
        if (old.translation != movie.translation) old.translation?.delete()
        return movie
    }

    suspend fun remove(id: String) = io {
        val dir = directory(id)
        val trash = File(root, ".staging-${UUID.randomUUID()}")
        if (dir.exists()) {
            Files.move(dir.toPath(), trash.toPath(), StandardCopyOption.ATOMIC_MOVE)
            if (!trash.deleteRecursively()) throw IOException()
        }
    }

    suspend fun save(id: String, positionMs: Long, durationMs: Long, delayMs: Long) = io {
        val dir = directory(id)
        if (!dir.exists()) return@io
        val previous = read(dir)
        val duration = durationMs.takeIf { it > 0 } ?: previous.durationMs
        val position = positionMs.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val updated = previous.copy(positionMs = position, durationMs = duration, delayMs = delayMs)
        if (previous != updated) write(dir, updated)
    }
}
