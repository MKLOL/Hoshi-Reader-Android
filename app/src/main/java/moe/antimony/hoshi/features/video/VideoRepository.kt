package moe.antimony.hoshi.features.video

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
import moe.antimony.hoshi.storage.writeSidecarAtomically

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
        const val RECORDS = ".progress-records.json"
        const val RESUME_LIMIT = 32 * 1024L
    }

    // Only timing survives removal. Neither the title nor either subtitle is kept here.
    @Serializable
    private data class Resume(
        val positionMs: Long,
        val durationMs: Long,
        val delayMs: Long,
        val stamp: VideoProgressStamp? = null,
    ) {
        fun progress() = stamp?.let { VideoProgress(positionMs, durationMs, it.at) }

        // Changing accounts must neither publish the old account's unsent position
        // to the new one nor discard it when the other account has a remote save.
        fun stampFor(owner: String?, at: Long, pending: Boolean, comparedUntil: Long? = null): VideoProgressStamp {
            val waiting = stamp?.otherPending.orEmpty().toMutableMap()
            val sent = stamp?.otherSent.orEmpty().toMutableMap()
            if (stamp?.account != null && stamp.account != owner) {
                (if (stamp.pending) waiting else sent)[stamp.account] = checkNotNull(progress())
            }
            if (owner != null) {
                waiting.remove(owner)
                sent.remove(owner)
            }
            val unchecked = stamp?.comparedUntil.orEmpty().toMutableMap()
            if (owner != null) {
                if (comparedUntil == null) unchecked.remove(owner) else unchecked[owner] = comparedUntil
            }
            return VideoProgressStamp(at, owner, pending, waiting, unchecked, sent)
        }
    }

    private fun resumeFile(dir: File) = File(root, ".resume-${dir.name}.json")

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
        val show: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val stamp: VideoProgressStamp? = null,
    ) {
        fun resume() = Resume(positionMs, durationMs, delayMs, stamp)

        fun withResume(saved: Resume) = copy(
            positionMs = saved.positionMs.coerceIn(0L, saved.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE),
            durationMs = saved.durationMs.coerceAtLeast(0L),
            delayMs = saved.delayMs.coerceIn(-600_000L, 600_000L),
            stamp = saved.stamp,
        )

        fun movie(directory: File, account: String? = null): VideoMovie {
            fun child(name: String): File {
                require(name != "." && name != ".." && name.isNotEmpty() && File(name).name == name)
                return File(directory, name)
            }
            require(VideoFormats.isVideo(media))
            require(source == null || VideoFormats.isSubtitle(source))
            require(translation == null || translation.endsWith(".srt"))
            // An empty or offline library must not start playing from another
            // account's position. Keep that revision on disk until actual motion.
            val otherAccount = account != null && stamp?.account != null && account != stamp.account
            val waiting = if (otherAccount) stamp?.of(account) else null
            return VideoMovie(
                directory.name, title, child(media), source?.let(::child), translation?.let(::child),
                if (otherAccount) waiting?.positionMs ?: 0L else positionMs,
                waiting?.durationMs?.takeIf { it > 0 } ?: durationMs, delayMs,
                videoSeries(title, show, season, episode),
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

    suspend fun list(account: String? = null): List<VideoMovie> = io {
        val folders = root.listFiles() ?: throw VideoException(VideoProblem.STORAGE)
        // The shared mutex excludes active imports. Only leftovers from an interrupted
        // import or removal use these names, never a published movie.
        folders.filter { it.name.startsWith(".staging-") }.forEach { it.deleteRecursively() }
        folders.filter { it.isDirectory && idPattern.matches(it.name) }
            .mapNotNull { dir ->
                // Keep a damaged folder untouched, without hiding the remaining library.
                runCatching { read(dir).let {
                    it.added to it.movie(dir, account).copy(playable = !missingMedia(dir, it))
                } }.getOrNull()
            }.sortedByDescending { it.first }.map { it.second }
    }

    // Only a confirmed missing file is repairable. Unreadable or corrupt indexes
    // must never grant permission to replace a potentially healthy local copy.
    private fun missingMedia(dir: File, entry: Entry) = Files.notExists(entry.movie(dir).file.toPath())

    suspend fun availableDownloads(entries: List<CloudVideo>): List<CloudVideo> = io {
        val installed = root.list()?.toHashSet() ?: throw VideoException(VideoProblem.STORAGE)
        entries.filter { item ->
            item.id !in installed || runCatching {
                val dir = directory(item.id)
                missingMedia(dir, read(dir))
            }.getOrDefault(false)
        }
    }

    // Recheck a potentially stale catalogue before fetching any bytes. Do not hold the
    // library lock during network I/O. adopt() makes the final check under the same lock.
    suspend fun checkDownload(id: String) = io {
        val dir = directory(id)
        if (dir.exists() && !missingMedia(dir, read(dir))) throw VideoException(VideoProblem.DUPLICATE)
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
                when {
                    missingMedia(dir, old) -> replace(dir, old, sub, tr, media)
                    sub != null || tr != null -> replace(dir, old, sub, tr)
                    else -> old.movie(dir)
                }
            } else {
                if (sub == null && tr != null) throw VideoException(VideoProblem.SOURCE)
                publish(stage, dir, Entry(title, media.name, sub?.name, tr?.name, added = System.currentTimeMillis()))
            }
        }
    }

    private suspend fun publish(stage: File, dir: File, entry: Entry): VideoMovie {
        val bookmark = resumeFile(dir)
        // A damaged optional bookmark cannot prevent a valid import. Consume it only
        // after the movie is safely published, whether imported locally or downloaded.
        val saved = if (bookmark.isFile && bookmark.length() <= RESUME_LIMIT) {
            runCatching { json.decodeFromString<Resume>(bookmark.readText()) }.getOrNull()
        } else null
        val restored = saved?.let(entry::withResume) ?: entry
        val movie = restored.movie(dir)
        write(stage, restored)
        currentCoroutineContext().ensureActive()
        if (dir.exists()) throw VideoException(VideoProblem.DUPLICATE)
        Files.move(stage.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        if (bookmark.isFile) bookmark.delete()
        return movie
    }

    private fun Entry.organized(series: VideoSeries?): Entry {
        require(series == null || series.isValid())
        return copy(show = series?.show ?: "", season = series?.season, episode = series?.episode)
    }

    suspend fun organize(id: String, series: VideoSeries?) = io {
        val dir = directory(id)
        val prior = read(dir)
        val updated = prior.organized(series)
        if (prior != updated) write(dir, updated)
    }

    /** Consumes the verified transfer's private staging files. Never replaces a local copy. */
    suspend fun adopt(
        title: String, file: File, source: File, translation: File,
        series: VideoSeries? = videoSeries(title),
    ): VideoMovie = io {
        val dir = directory(VideoFormats.movieId(file))
        val prior = if (dir.exists()) read(dir) else null
        if (prior != null && !missingMedia(dir, prior)) throw VideoException(VideoProblem.DUPLICATE)
        if (!VideoFormats.isVideo(file.name)) throw VideoException(VideoProblem.VIDEO)
        if (!source.extension.equals("srt", true)) throw VideoException(VideoProblem.SOURCE)
        VideoSubtitles.read(source, translation)
        if (prior != null) {
            // Prefer any local notes to an older cloud copy. Only add a missing
            // translation to an existing track if the Japanese cues match.
            val old = prior.movie(dir)
            val keep = old.source?.isFile == true
            val useTranslation = !keep || (old.translation?.isFile != true && sameTrack(old.source, source))
            return@io replace(dir, prior.organized(series), source.takeIf { useTranslation }, translation.takeIf { useTranslation }, file)
        }
        staged { stage ->
            val media = "movie.${file.extension.lowercase()}"
            for ((from, name) in listOf(source to "source.srt", translation to "translation.srt", file to media)) {
                // Both cache and the library use internal app storage. Require a rename
                // so even a multi-gigabyte transfer never creates a second full copy.
                Files.move(from.toPath(), File(stage, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            publish(stage, dir, Entry(title, media, "source.srt", "translation.srt", added = System.currentTimeMillis()).organized(series))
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

    // Match decoded cues including Japanese text, timing and ruby. A UTF-8 BOM
    // or different line endings must not discard translations and study notes.
    internal fun sameTrack(current: File?, selected: File): Boolean {
        if (current?.isFile != true) return false
        val original = try {
            VideoSubtitles.read(current)
        } catch (_: VideoException) {
            return false
        }
        return original == VideoSubtitles.read(selected)
    }

    private suspend fun replace(dir: File, entry: Entry, sub: File?, tr: File?, media: File? = null): VideoMovie {
        val old = entry.movie(dir)
        val same = sub == null || sameTrack(old.source, sub)
        if (sub != null || tr != null) {
            val source = sub ?: old.source ?: throw VideoException(VideoProblem.SOURCE)
            if (same && tr != null && old.translation?.isFile == true) {
                tr.writeBytes(VideoSubtitles.mergeTranslation(source, old.translation, tr, checkNotNull(old.source)))
            } else if (same && tr != null && sub != null) {
                // Equivalent tracks can list overlapping cues in a different order.
                val selected = VideoSubtitles.read(sub, tr)
                tr.writeBytes(VideoSubtitles.export(selected, translated = true))
                VideoSubtitles.read(checkNotNull(old.source), tr)
            } else {
                VideoSubtitles.read(source, tr)
            }
        }
        // Downloads use fixed names in their private staging directory. Generate
        // fresh destinations so the previous index remains intact until commit.
        val incoming = listOfNotNull(media, sub?.takeUnless { same }, tr).associateWith { input ->
            File(dir, "${UUID.randomUUID()}.${input.extension.lowercase()}")
        }
        val updated = entry.copy(
            media = media?.let { incoming.getValue(it).name } ?: entry.media,
            source = if (same) entry.source else incoming.getValue(checkNotNull(sub)).name,
            translation = tr?.let { incoming.getValue(it).name } ?: entry.translation?.takeIf { same },
        )
        val moved = mutableListOf<File>()
        try {
            for ((input, target) in incoming) {
                Files.move(input.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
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
            val old = read(dir)
            val bookmark = resumeFile(dir)
            if (old.positionMs != 0L || old.durationMs != 0L || old.delayMs != 0L || old.stamp != null) {
                writeSidecarAtomically(bookmark, json.encodeToString(old.resume()))
            } else if (bookmark.isFile) {
                bookmark.delete()
            }
            Files.move(dir.toPath(), trash.toPath(), StandardCopyOption.ATOMIC_MOVE)
            if (!trash.deleteRecursively()) throw IOException()
        }
    }

    suspend fun movie(id: String, account: String? = null): VideoMovie? = io {
        val dir = directory(id)
        if (dir.isDirectory) read(dir).movie(dir, account) else null
    }

    suspend fun save(
        id: String, positionMs: Long, durationMs: Long, delayMs: Long,
        account: String? = null, changedAtMs: Long? = System.currentTimeMillis(), unchecked: Boolean = false,
    ): VideoMovie? = io {
        val dir = directory(id)
        if (!dir.exists()) return@io null
        val previous = read(dir)
        val duration = durationMs.takeIf { it > 0 } ?: previous.durationMs
        val position = positionMs.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val prior = previous.stamp
        // A paused or failed session may still save subtitle timing. It cannot rewrite a
        // newer bookmark from a different device, even if this session started elsewhere.
        val owner = account ?: prior?.account
        val moved = changedAtMs != null && (position != previous.positionMs || prior?.account != owner)
        // A phone may be behind the tablet's clock, including when rewinding in the
        // same millisecond. Explicit motion follows the last observed revision.
        val stamp = if (changedAtMs != null && moved) {
            val priorTime = if (prior?.account == owner) prior?.at else owner?.let { prior?.of(it) }?.updatedAtMs
            val last = priorTime?.takeIf { it in 1..(changedAtMs + 86_400_000L) } ?: 0L
            previous.resume().stampFor(owner, maxOf(changedAtMs, last + 1), true,
                if (unchecked) prior?.comparedUntil?.get(owner) ?: last else null)
        } else prior
        val updated = previous.copy(
            positionMs = if (moved) position else previous.positionMs,
            durationMs = if (moved || prior == null && previous.positionMs == 0L) duration else previous.durationMs,
            delayMs = delayMs,
            stamp = stamp,
        )
        if (previous != updated) write(dir, updated)
        updated.movie(dir)
    }

    // A reinstall is a new writer, even on a device with the same Android ID.
    suspend fun progressWriter(): String = io {
        val file = File(root, ".progress-writer")
        val saved = if (file.isFile && file.length() == 32L) file.readText() else null
        saved?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
            ?: UUID.randomUUID().toString().replace("-", "").also { writeSidecarAtomically(file, it) }
    }

    suspend fun progressIds(): Set<String> = io {
        root.listFiles().orEmpty().mapNotNullTo(mutableSetOf()) {
            val name = if (it.isDirectory) it.name else it.name.removePrefix(".resume-").removeSuffix(".json")
            name.takeIf(idPattern::matches)
        }
    }

    /** Other devices' records as last read. Only ever saves requests, so any damage means none. */
    suspend fun progressRecords(): VideoProgressRecords = io {
        runCatching { json.decodeFromString<VideoProgressRecords>(File(root, RECORDS).readText()) }.getOrDefault(emptyMap())
    }

    suspend fun saveProgressRecords(records: VideoProgressRecords) = io {
        writeSidecarAtomically(File(root, RECORDS), json.encodeToString(records))
    }

    // Survives local-copy removal. Subtitles, their delay and player settings never
    // leave the device as part of progress sync. Ignore damaged local records.
    private suspend fun <T> editResume(
        id: String, missing: T, empty: Resume? = null, block: (Resume) -> Pair<Resume, T>,
    ): T = io {
        val dir = directory(id)
        val file = resumeFile(dir)
        val entry = if (dir.exists()) runCatching { read(dir) }.getOrNull() ?: return@io missing else null
        val before = entry?.resume() ?: if (file.isFile && file.length() <= RESUME_LIMIT) {
            runCatching { json.decodeFromString<Resume>(file.readText()) }.getOrNull() ?: return@io missing
        } else empty ?: return@io missing
        val (after, result) = block(before)
        if (before != after) {
            if (entry != null) write(dir, entry.withResume(after))
            else writeSidecarAtomically(file, json.encodeToString(after))
        }
        result
    }

    /** [create] keeps a remote position for a video that is about to be installed. */
    suspend fun mergeProgress(id: String, owner: String, remote: VideoProgress?, now: Long, create: Boolean = false) =
        editResume(id, VideoMerge(), Resume(0, 0, 0).takeIf { create }) { before ->
            val stamp = before.stamp
            val waiting = stamp?.of(owner)?.takeIf { it.valid(now) }
            val local = waiting ?: before.progress()?.takeIf { (stamp?.account == null || stamp.account == owner) && it.valid(now) }
            when {
                remote != null && (local == null || local.yieldsTo(remote, stamp?.comparedUntil?.get(owner))) -> {
                    // Another device may save before it knows the length. Keep the one known here.
                    val duration = remote.durationMs.takeIf { it > 0 } ?: before.durationMs.takeIf { it >= remote.positionMs } ?: 0L
                    val after = before.copy(
                        positionMs = remote.positionMs, durationMs = duration,
                        stamp = before.stampFor(owner, remote.updatedAtMs, false),
                    )
                    after to VideoMerge(changed = before != after)
                }
                waiting != null -> (owner in stamp?.otherPending.orEmpty()).let { unsent ->
                    before.copy(
                        positionMs = waiting.positionMs, durationMs = waiting.durationMs,
                        stamp = before.stampFor(owner, waiting.updatedAtMs, unsent),
                    ) to VideoMerge(changed = true, pending = unsent)
                }
                // Pre-sync versions have no timestamp. Seed only an empty account, at the
                // oldest possible instant, so real progress on other devices always wins.
                stamp == null && before.positionMs > 0L && VideoProgress(before.positionMs, before.durationMs, 1L).valid(now) ->
                    before.copy(stamp = VideoProgressStamp(1L, owner, true)) to VideoMerge(pending = true)
                local != null && stamp?.pending == true ->
                    before.copy(stamp = stamp.copy(account = owner, comparedUntil = stamp.comparedUntil - owner)) to VideoMerge(pending = true)
                else -> before to VideoMerge()
            }
        }

    suspend fun savedProgress(id: String, owner: String): VideoProgress? = editResume(id, null) { saved ->
        val point = saved.stamp?.of(owner)
            ?: saved.progress()?.takeIf { saved.stamp?.account == null || saved.stamp.account == owner }
        saved to point?.takeUnless { owner in saved.stamp?.comparedUntil.orEmpty() }
    }

    /** Whether this position must be compared with the server's before it may be sent. */
    suspend fun isUnchecked(id: String, owner: String): Boolean = editResume(id, false) { saved ->
        saved to (owner in saved.stamp?.comparedUntil.orEmpty())
    }

    suspend fun pending(id: String, owner: String): VideoProgress? = editResume(id, null) { before ->
        before to before.progress()?.takeIf { before.stamp?.pending == true && before.stamp.account == owner }
    }

    suspend fun acknowledge(id: String, owner: String, sent: VideoProgress) = editResume(id, Unit) { before ->
        val stamp = before.stamp
        if (stamp != null && stamp.account == owner && before.progress() == sent) {
            before.copy(stamp = stamp.copy(pending = false)) to Unit
        } else before to Unit
    }
}
