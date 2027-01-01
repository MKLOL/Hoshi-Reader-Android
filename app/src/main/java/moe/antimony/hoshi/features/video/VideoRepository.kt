package moe.antimony.hoshi.features.video

import android.content.Context
import android.os.CancellationSignal
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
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
    private val saveBookmark: (File, String) -> Unit = { file, text -> writeSidecarAtomically(file, text) },
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "videos"))

    private companion object {
        val lock = Mutex()
        val idPattern = Regex("[0-9a-f]{64}")
        val json = Json { ignoreUnknownKeys = true }
        // Staging folders of running imports. After a restart it is empty, so leftovers are swept.
        val staging: MutableSet<File> = ConcurrentHashMap.newKeySet()
        const val INDEX = "movie.json"
        const val RECORDS = ".progress-records.json"
        const val KEPT = "kept.json"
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
        fun stampFor(
            owner: String?, at: Long, pending: Boolean, comparedUntil: Long? = null, position: Long = 0L,
        ): VideoProgressStamp {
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
            val reached = stamp?.reached.orEmpty().toMutableMap()
            if (owner != null) {
                if (comparedUntil == null) {
                    unchecked.remove(owner)
                    reached.remove(owner)
                } else {
                    unchecked[owner] = comparedUntil
                    reached[owner] = maxOf(position, reached[owner] ?: 0L)
                }
            }
            return VideoProgressStamp(at, owner, pending, waiting, unchecked, sent, reached)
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
        val externalUri: String? = null,
        val subtitlePin: VideoSubtitlePin? = null,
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
            require(externalUri == null || externalUri.startsWith("content://"))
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
                videoSeries(title, show, season, episode), standalone = show == "",
                externalUri = externalUri,
                subtitlePin = subtitlePin, installedAtMs = added,
                watchedAtMs = if (otherAccount) waiting?.updatedAtMs ?: 0L else stamp?.at ?: 0L,
            )
        }
    }

    private suspend fun <T> io(block: suspend () -> T) = files { lock.withLock { block() } }

    private suspend fun <T> files(block: suspend () -> T) = withContext(Dispatchers.IO) {
        try {
            if (!root.isDirectory && !root.mkdirs()) throw VideoException(VideoProblem.STORAGE)
            block()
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

    /** Null only when the index is damaged or gone. A read that merely failed must not look like that. */
    private fun readable(dir: File): Entry? = try {
        if (Files.notExists(File(dir, INDEX).toPath())) null else read(dir)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun write(dir: File, entry: Entry) = write(dir, INDEX, json.encodeToString(entry))

    private fun write(dir: File, name: String, text: String) {
        val temp = File(dir, "$name.tmp")
        try {
            temp.outputStream().use {
                it.write(text.toByteArray())
                it.fd.sync()
            }
            Files.move(temp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    /**
     * Subtitles that were replaced while they had a translation. They stay in the movie's folder
     * until the movie is removed, and return with their Japanese track. The list has its own file
     * because an older version drops fields it does not know when it rewrites the index.
     */
    @Serializable
    private data class Track(val source: String?, val translation: String?)

    private fun kept(dir: File): List<Track> =
        runCatching { json.decodeFromString<List<Track>>(File(dir, KEPT).readText()) }.getOrDefault(emptyList())
            .filter { (source, translation) ->
                listOf(source, translation).all { it != null && File(it).name == it && VideoFormats.isSubtitle(it) } &&
                    File(dir, checkNotNull(translation)).isFile
            }

    private fun Track.notes(dir: File) = translation?.let { File(dir, it) }?.takeIf { it.isFile }

    /** The track these Japanese subtitles belong to: the current one, or one that was replaced. */
    private fun matching(dir: File, entry: Entry, sub: File): Track? {
        val earlier = kept(dir).filter { it.source != entry.source }.asReversed()
        val same = (listOf(Track(entry.source, entry.translation)) + earlier).asSequence()
            .filter { track -> sameTrack(track.source?.let { File(dir, it) }, sub) }
        return same.firstOrNull { it.notes(dir) != null } ?: same.firstOrNull()
    }

    suspend fun list(account: String? = null): List<VideoMovie> = io {
        val folders = root.listFiles() ?: throw VideoException(VideoProblem.STORAGE)
        // Imports copy outside the lock and list their folder while they run. Anything else with
        // this name was left by an interrupted import or removal, never by a published movie.
        folders.filter { it.name.startsWith(".staging-") && it !in staging }.forEach { it.deleteRecursively() }
        folders.filter { it.isDirectory && idPattern.matches(it.name) }
            .map { dir ->
                // Keep a damaged folder untouched, without hiding the remaining library. Its title
                // is lost, but it can still be removed, downloaded or added again.
                runCatching { read(dir).let {
                    Listed(it.added, it.movie(dir, account).copy(playable = !missingMedia(dir, it)), it.show)
                } }.getOrElse { Listed(dir.lastModified(), VideoMovie(dir.name, "", File(dir, INDEX), playable = false), "") }
            }.sortedByDescending { it.added }.let { found ->
                val names = VideoNames.neighbours(found, { it.movie.title }, Listed::show)
                found.map { if (it.show == null) it.movie.copy(series = names[it.movie.title]) else it.movie }
            }
    }

    private class Listed(val added: Long, val movie: VideoMovie, val show: String?)

    // Drive availability is checked on open. Never spin up every drive while listing the library.
    private fun missingMedia(dir: File, entry: Entry) =
        entry.externalUri == null && Files.notExists(entry.movie(dir).file.toPath())

    // Only a confirmed missing file or a damaged index is repairable. An index that could not
    // be read this time must never grant permission to replace a healthy local copy.
    private fun needsMedia(dir: File) = !dir.exists() || readable(dir)?.let { missingMedia(dir, it) } ?: true

    suspend fun availableDownloads(entries: List<CloudVideo>): List<CloudVideo> = io {
        val installed = root.list()?.toHashSet() ?: throw VideoException(VideoProblem.STORAGE)
        entries.filter { item ->
            item.id !in installed || runCatching { needsMedia(directory(item.id)) }.getOrDefault(false)
        }
    }

    // Recheck a potentially stale catalogue before fetching any bytes. Do not hold the
    // library lock during network I/O. adopt() makes the final check under the same lock.
    suspend fun checkDownload(id: String) = io {
        if (!needsMedia(directory(id))) throw VideoException(VideoProblem.DUPLICATE)
    }

    private suspend fun <T> staged(block: suspend (File) -> T): T {
        val stage = File(root, ".staging-${UUID.randomUUID()}")
        staging.add(stage)
        return try {
            Files.createDirectory(stage.toPath())
            block(stage)
        } finally {
            stage.deleteRecursively()
            staging.remove(stage)
        }
    }

    // A cloud provider can block until it has fetched the whole file, and may ignore the signal.
    // Cancel therefore abandons the thread. It stops at the next chunk, writing only to a file
    // that is already unlinked.
    private suspend fun copy(pick: VideoPick, dir: File, problem: VideoProblem): Pair<File, String> =
        suspendCancellableCoroutine { waiting ->
            val signal = CancellationSignal()
            waiting.invokeOnCancellation { signal.cancel() }
            Dispatchers.IO.asExecutor().execute {
                waiting.resumeWith(runCatching { copy(pick, dir, problem, signal) { waiting.isActive } })
            }
        }

    private fun copy(
        pick: VideoPick, dir: File, problem: VideoProblem, signal: CancellationSignal, active: () -> Boolean,
    ): Pair<File, String> {
        val (name, expected) = pick.describe(signal) ?: throw VideoException(problem)
        val ext = name.substringAfterLast('.', "").lowercase()
        val supported = when (problem) {
            VideoProblem.VIDEO -> VideoFormats.isVideo(name)
            VideoProblem.SOURCE -> VideoFormats.isSubtitle(name) && (ext == "srt" || !VideoFormats.isTranslation(name))
            VideoProblem.TRANSLATION -> ext == "srt"
            else -> false
        }
        if (!supported) throw VideoException(problem)
        val file = File(dir, "${UUID.randomUUID()}.$ext")
        val input = pick.open(signal) ?: throw VideoException(problem)
        input.use {
            file.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var size = 0L
                while (true) {
                    if (!active()) throw CancellationException()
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
        return file to name
    }

    /** The Japanese file and the translation. A file named as a translation is one, also when it was chosen as Japanese. */
    private suspend fun subtitles(source: VideoPick?, translation: VideoPick?, dir: File): Pair<File?, File?> {
        val first = source?.let { copy(it, dir, VideoProblem.SOURCE) }
        val second = translation?.let { copy(it, dir, VideoProblem.TRANSLATION) }
        if (first == null || !VideoFormats.isTranslation(first.second)) return first?.first to second?.first
        if (second != null && VideoFormats.isTranslation(second.second)) throw VideoException(VideoProblem.SOURCE)
        return second?.first to first.first
    }

    /**
     * The library's own copy of [pick], found by the same size and samples that name every movie, never
     * by its title. Copying it once more only to find that out took minutes and the space of a second
     * copy. A new file is not opened for this, because nothing here has its size. Null whenever the
     * answer is not certain; the file is then copied and compared as before.
     */
    private suspend fun installed(pick: VideoPick): String? = suspendCancellableCoroutine { waiting ->
        val signal = CancellationSignal()
        waiting.invokeOnCancellation { signal.cancel() }
        Dispatchers.IO.asExecutor().execute {
            waiting.resumeWith(Result.success(runCatching {
                val size = pick.describe(signal)?.second
                val known = size != null && root.listFiles().orEmpty().any { dir ->
                    idPattern.matches(dir.name) && dir.listFiles().orEmpty().any { VideoFormats.isVideo(it.name) && it.length() == size }
                }
                if (known) pick.movieId(signal)?.takeIf { File(directory(it), INDEX).isFile } else null
            }.getOrNull()))
        }
    }

    suspend fun add(video: VideoPick, source: VideoPick?, translation: VideoPick?): VideoMovie = files {
        staged { stage ->
            val (sub, tr) = subtitles(source, translation, stage)
            if (sub != null) VideoSubtitles.read(sub, tr, imported = true)
            installed(video)?.let { id ->
                lock.withLock {
                    val dir = directory(id)
                    // Removed or damaged in the meantime: import the file as usual.
                    readable(dir)?.takeIf { it.externalUri == null && !missingMedia(dir, it) }?.let { old ->
                        return@staged if (sub != null || tr != null) replace(dir, old, sub, tr) else old.movie(dir)
                    }
                }
            }
            val (media, name) = copy(video, stage, VideoProblem.VIDEO)
            val title = name.substringBeforeLast('.').filterNot(Char::isISOControl).trim().ifBlank { media.extension }
            val dir = directory(VideoFormats.movieId(media))
            val entry = Entry(title, media.name, sub?.name, tr?.name, added = System.currentTimeMillis())
            lock.withLock {
                val old = if (dir.exists()) readable(dir) else null
                when {
                    !dir.exists() -> {
                        if (sub == null && tr != null) throw VideoException(VideoProblem.SOURCE)
                        publish(stage, dir, entry)
                    }
                    old == null -> repair(dir, entry) { replace(dir, it, sub, tr, media) }
                    old.externalUri != null || missingMedia(dir, old) -> replace(dir, old, sub, tr, media)
                    sub != null || tr != null -> replace(dir, old, sub, tr)
                    else -> old.movie(dir)
                }
            }
        }
    }

    /** Store a verified, seekable document in place. Only its subtitles and bookmark live here. */
    suspend fun link(
        uri: String, id: String, name: String, source: VideoPick?, translation: VideoPick?,
        reconnectId: String? = null,
    ): VideoMovie = files {
        if (!uri.startsWith("content://") || !VideoFormats.isVideo(name) ||
            (reconnectId != null && id != reconnectId)) throw VideoException(VideoProblem.VIDEO)
        val media = "linked." + name.substringAfterLast('.').lowercase()
        val title = name.substringBeforeLast('.').filterNot(Char::isISOControl).trim().ifBlank { media }
        staged { stage ->
            val (sub, tr) = subtitles(source, translation, stage)
            if (sub != null) VideoSubtitles.read(sub, tr, imported = true)
            val dir = directory(id)
            lock.withLock {
                val old = if (dir.exists()) read(dir) else null
                when {
                    reconnectId != null && old?.externalUri == null -> throw VideoException(VideoProblem.VIDEO)
                    old == null -> {
                        if (sub == null && tr != null) throw VideoException(VideoProblem.SOURCE)
                        publish(stage, dir, Entry(title, media, sub?.name, tr?.name,
                            added = System.currentTimeMillis(), externalUri = uri))
                    }
                    old.externalUri != null || missingMedia(dir, old) ->
                        replace(dir, old.copy(externalUri = uri, media = media), sub, tr)
                    // Keep the local copy even if its original is later disconnected.
                    sub != null || tr != null -> replace(dir, old, sub, tr)
                    else -> old.movie(dir)
                }
            }
        }
    }

    /**
     * Rebuilds a folder whose index is damaged from a verified copy of the same movie. Its subtitles
     * are listed as kept, so the Japanese track finds its notes again. The old media goes last.
     */
    private suspend fun repair(dir: File, entry: Entry, install: suspend (Entry) -> VideoMovie): VideoMovie {
        val known = kept(dir)
        val named = known.flatMap { listOf(it.source, it.translation) }.toSet()
        val loose = dir.listFiles().orEmpty().filter { VideoFormats.isSubtitle(it.name) && it.name !in named }
        val pairs = loose.flatMap { source ->
            loose.filter { it != source && it.extension == "srt" && fits(source, it) }.map { Track(source.name, it.name) }
        }
        if (pairs.isNotEmpty()) write(dir, KEPT, json.encodeToString(known + pairs))
        val movie = install(entry.copy(source = null, translation = null))
        dir.listFiles().orEmpty().filter { VideoFormats.isVideo(it.name) && it != movie.file }.forEach { it.delete() }
        return movie
    }

    private fun fits(source: File, translation: File) = try {
        VideoSubtitles.read(source, translation)
        true
    } catch (_: VideoException) {
        false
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
        val prior = readable(dir) ?: return@io
        val updated = prior.organized(series)
        if (prior != updated) write(dir, updated)
    }

    /**
     * Consumes the verified transfer's private staging files. Never replaces a local copy. An entry that is
     * not [named] only has its title, so without a [series] nobody has said that the video stands alone.
     */
    suspend fun adopt(
        title: String, file: File, source: File, translation: File,
        series: VideoSeries? = videoSeries(title), named: Boolean = true, verified: CloudVideo? = null,
    ): VideoMovie = io {
        fun Entry.labelled() = if (named || series != null) organized(series) else this
        val dir = directory(VideoFormats.movieId(file))
        if (!needsMedia(dir)) throw VideoException(VideoProblem.DUPLICATE)
        if (!VideoFormats.isVideo(file.name)) throw VideoException(VideoProblem.VIDEO)
        if (!source.extension.equals("srt", true)) throw VideoException(VideoProblem.SOURCE)
        VideoSubtitles.read(source, translation)
        if (dir.exists()) {
            // Prefer any local notes to an older cloud copy. Only add a missing
            // translation to an existing track if the Japanese cues match.
            suspend fun restore(prior: Entry): VideoMovie {
                val old = prior.movie(dir).source
                val useSource = old?.isFile != true || sameTrack(old, source)
                val useTranslation = useSource && matching(dir, prior, source)?.notes(dir) == null
                return replace(dir, prior.labelled(), source.takeIf { useSource },
                    translation.takeIf { useTranslation }, file, imported = false, verified = verified)
            }
            return@io readable(dir)?.let { restore(it) }
                ?: repair(dir, Entry(title, file.name, added = System.currentTimeMillis()), ::restore)
        }
        staged { stage ->
            val media = "movie.${file.extension.lowercase()}"
            for ((from, name) in listOf(source to "source.srt", translation to "translation.srt", file to media)) {
                // Both cache and the library use internal app storage. Require a rename
                // so even a multi-gigabyte transfer never creates a second full copy.
                Files.move(from.toPath(), File(stage, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            publish(stage, dir, Entry(title, media, "source.srt", "translation.srt", added = System.currentTimeMillis()).labelled())
        }
    }

    suspend fun attach(id: String, source: VideoPick?, translation: VideoPick?): VideoMovie = files {
        val dir = directory(id)
        staged { stage ->
            val (sub, tr) = subtitles(source, translation, stage)
            lock.withLock { replace(dir, read(dir), sub, tr) }
        }
    }

    /** What became of subtitles that came without a video. The videos in [failed] are as they were. */
    class NamedSubtitles(val attached: List<VideoMovie>, val failed: List<Pair<VideoMovie, VideoException>>)

    /**
     * Subtitles that came without a video go to the videos they are named after. Nobody chose those videos,
     * so this only adds what is missing. Replacing subtitles or notes takes the video's own menu.
     */
    suspend fun attachByName(picks: List<Pair<String, VideoPick>>): NamedSubtitles = files {
        val movies = list()
        val matches = movies.zip(VideoNames.automaticSubtitles(movies.map { it.title }, picks.map { it.first }))
        val found = matches.filter { (_, match) -> match == null || match.japanese != null || match.translation != null }
        if (found.isEmpty()) {
            throw VideoException(if (matches.any { it.second?.other != null }) VideoProblem.LANGUAGE else VideoProblem.UNMATCHED)
        }
        val failed = mutableListOf<Pair<VideoMovie, VideoException>>()
        val attached = found.mapNotNull { (movie, match) ->
            val dir = directory(movie.id)
            try {
                if (match == null) throw VideoException(VideoProblem.AMBIGUOUS)
                staged { stage ->
                    val (sub, tr) = subtitles(match.japanese?.let { picks[it].second }, match.translation?.let { picks[it].second }, stage)
                    lock.withLock {
                        val entry = read(dir)
                        val (source, notes) = additions(entry.movie(dir), sub, tr) ?: throw VideoException(VideoProblem.KEPT)
                        if (source == null && notes == null) entry.movie(dir) else replace(dir, entry, source, notes)
                    }
                }
            } catch (problem: VideoException) {
                failed += movie to problem
                null
            } catch (problem: IOException) {
                // One file that cannot be read must not keep the other videos from getting theirs.
                failed += movie to VideoException(VideoProblem.STORAGE, problem)
                null
            }
        }
        NamedSubtitles(attached, failed)
    }

    /** A folder import discovered sidecars by name. Never overwrite an existing track or translation. */
    suspend fun attachDiscovered(id: String, source: VideoPick?, translation: VideoPick?) = files {
        staged { stage ->
            val (sub, tr) = subtitles(source, translation, stage)
            val dir = directory(id)
            lock.withLock {
                val entry = read(dir)
                val (track, notes) = additions(entry.movie(dir), sub, tr) ?: throw VideoException(VideoProblem.KEPT)
                if (track != null || notes != null) replace(dir, entry, track, notes)
            }
        }
    }

    /** The files that add something to what the video shows now. Null when one of them would replace a line. */
    private fun additions(movie: VideoMovie, sub: File?, tr: File?): Pair<File?, File?>? {
        val current = movie.source?.takeIf { it.isFile } ?: return sub to tr
        if (sub != null && !sameTrack(current, sub)) return null
        val notes = movie.translation?.takeIf { it.isFile }
        // The same track can bring back notes that were kept when it was replaced.
        if (tr == null) return sub.takeIf { notes == null } to null
        if (notes == null) return null to tr
        val lines = VideoSubtitles.read(current, notes).zip(VideoSubtitles.read(current, tr, imported = true))
            .map { (old, new) -> old.translation to new.translation }
        if (lines.any { (old, new) -> old != null && new != null && old != new }) return null
        return null to tr.takeIf { lines.any { (old, new) -> old == null && new != null } }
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

    // A downloaded translation uses the app's own numbering. One the user picked may not.
    private suspend fun replace(
        dir: File, entry: Entry, sub: File?, tr: File?, media: File? = null, imported: Boolean = true,
        verified: CloudVideo? = null,
    ): VideoMovie {
        val old = entry.movie(dir)
        val track = if (sub == null) Track(entry.source, entry.translation) else matching(dir, entry, sub)
        val current = track?.source?.let { File(dir, it) }
        val notes = track?.notes(dir)
        if (sub != null || tr != null) {
            val source = sub ?: current ?: throw VideoException(VideoProblem.SOURCE)
            if (tr != null && notes != null) {
                tr.writeBytes(VideoSubtitles.mergeTranslation(source, notes, tr, checkNotNull(current)))
            } else if (tr != null && sub != null && current != null) {
                // Equivalent tracks can list overlapping cues in a different order.
                val selected = VideoSubtitles.read(sub, tr, imported)
                tr.writeBytes(VideoSubtitles.export(selected, translated = true))
                VideoSubtitles.read(current, tr)
            } else {
                VideoSubtitles.read(source, tr, imported)
            }
        }
        // Downloads use fixed names in their private staging directory. Generate
        // fresh destinations so the previous index remains intact until commit.
        val incoming = listOfNotNull(media, sub?.takeIf { track == null }, tr).associateWith { input ->
            File(dir, "${UUID.randomUUID()}.${input.extension.lowercase()}")
        }
        // Only matching() can choose an existing track for a verified source. Bind the
        // equivalence atomically to this movie, account and both subtitle revisions.
        val pin = if (sub != null && current != null && verified?.account != null && verified.id == dir.name) {
            val local = current.subtitleHash()
            if (local != verified.japanese && sub.subtitleHash() == verified.japanese)
                VideoSubtitlePin(verified.account, local, verified.japanese, verified.translated)
            else null
        } else entry.subtitlePin?.takeIf { track?.source == entry.source }
        val updated = entry.copy(
            subtitlePin = pin,
            media = media?.let { incoming.getValue(it).name } ?: entry.media,
            externalUri = if (media == null) entry.externalUri else null,
            source = if (track != null) track.source else incoming.getValue(checkNotNull(sub)).name,
            translation = tr?.let { incoming.getValue(it).name } ?: track?.translation,
        )
        val switched = updated.source != entry.source
        val keep = switched && old.translation?.isFile == true
        val moved = mutableListOf<File>()
        try {
            for ((input, target) in incoming) {
                Files.move(input.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                moved.add(target)
            }
            currentCoroutineContext().ensureActive()
            // List the notes before the index stops naming them. While both do, the index counts.
            if (keep) Track(entry.source, entry.translation).let { replaced ->
                write(dir, KEPT, json.encodeToString(kept(dir) - replaced + replaced))
            }
            write(dir, updated)
        } catch (e: Exception) {
            moved.forEach { it.delete() }
            throw e
        }
        if (switched && !keep) old.source?.delete()
        if (tr != null) notes?.delete() // Merged into the new file.
        return updated.movie(dir)
    }

    suspend fun remove(id: String) = io {
        val dir = directory(id)
        val trash = File(root, ".staging-${UUID.randomUUID()}")
        if (dir.exists()) {
            val old = readable(dir)
            val bookmark = resumeFile(dir)
            if (old != null && (old.positionMs != 0L || old.durationMs != 0L || old.delayMs != 0L || old.stamp != null)) {
                val text = json.encodeToString(old.resume())
                try {
                    saveBookmark(bookmark, text)
                } catch (e: IOException) {
                    // Full storage must not block the removal that frees it. The index still
                    // holds the position if this attempt fails too.
                    if (!old.movie(dir).file.delete()) throw e
                    saveBookmark(bookmark, text)
                }
            } else if (old != null && bookmark.isFile) {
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
        expected: VideoMovie? = null,
    ): VideoMovie? = io {
        val dir = directory(id)
        if (!dir.exists()) return@io null
        val previous = read(dir)
        if (expected != null) {
            // Opening a drive for metadata can outlive a sync, a seek or even a reimport.
            // Series is inferred from neighbouring files by list(), not part of the checkpoint.
            val current = previous.movie(dir, account)
            if (current.copy(series = expected.series) != expected || missingMedia(dir, previous)) return@io null
        }
        val duration = durationMs.takeIf { it > 0 } ?: previous.durationMs
        val position = positionMs.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val prior = previous.stamp
        // A paused or failed session may still save subtitle timing. It cannot rewrite a
        // newer bookmark from a different device, even if this session started elsewhere.
        val owner = account ?: prior?.account
        val moved = changedAtMs != null && (position != previous.positionMs || prior?.account != owner ||
            expected != null && duration != previous.durationMs)
        // A phone may be behind the tablet's clock, including when rewinding in the
        // same millisecond. Explicit motion follows the last observed revision.
        val stamp = if (changedAtMs != null && moved) {
            val priorTime = if (prior?.account == owner) prior?.at else owner?.let { prior?.of(it) }?.updatedAtMs
            val last = priorTime?.takeIf { it in 1..(changedAtMs + 86_400_000L) } ?: 0L
            previous.resume().stampFor(owner, maxOf(changedAtMs, last + 1), true,
                if (unchecked) prior?.comparedUntil?.get(owner) ?: last else null, position)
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
            // Another device may save before it knows the length. Keep the one known here.
            val there = remote?.let { if (it.durationMs > 0 || before.durationMs < it.positionMs) it else it.copy(durationMs = before.durationMs) }
            when {
                there != null && (local == null ||
                    local.yieldsTo(there, stamp?.comparedUntil?.get(owner), stamp?.reached?.get(owner))) -> {
                    val after = before.copy(
                        positionMs = there.positionMs, durationMs = there.durationMs,
                        stamp = before.stampFor(owner, there.updatedAtMs, false),
                    )
                    after to VideoMerge(changed = before != after, startMs = there.startMs)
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
                    before.copy(stamp = stamp.copy(account = owner, comparedUntil = stamp.comparedUntil - owner,
                        reached = stamp.reached - owner)) to VideoMerge(pending = true)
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
