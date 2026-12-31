package moe.antimony.hoshi.features.video

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Pair by the shared core's language and stem rules, never by the order of a provider's cursor. */
internal fun <T> videoFolderSelections(items: List<T>, name: (T) -> String): List<VideoSelection<T>> {
    val movies = items.filter { VideoFormats.isVideo(name(it)) }
    val subs = items.filter { VideoFormats.isSubtitle(name(it)) }
    val matches = VideoNames.automaticSubtitles(movies.map { name(it).substringBeforeLast('.') }, subs.map(name))
    return movies.mapIndexed { index, movie ->
        val match = matches.getOrNull(index)
        VideoSelection(movie, match?.japanese?.let(subs::getOrNull), match?.translation?.let(subs::getOrNull),
            ambiguous = index in matches.indices && match == null)
    }
}

/** As on iOS, scan the selected directory only. Avoid a query per document on USB drives. */
internal suspend fun videoFolderDocuments(resolver: ContentResolver, tree: Uri) = videoProviderCall { signal ->
    val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val files = mutableListOf<VideoDocument>()
    resolver.query(uri, projection, null, null, null, signal)?.use { cursor ->
        while (cursor.moveToNext()) {
            signal.throwIfCanceled()
            val id = cursor.getString(0) ?: continue
            val name = cursor.getString(1) ?: continue
            if (name.startsWith('.') || cursor.getString(2) == Document.MIME_TYPE_DIR) continue
            if (VideoFormats.isVideo(name) || VideoFormats.isSubtitle(name)) {
                files += VideoDocument(DocumentsContract.buildDocumentUriUsingTree(tree, id), name)
            }
        }
    } ?: throw VideoException(VideoProblem.STORAGE)
    files
}

internal class VideoDriveUnavailable(val changed: Boolean = false) : Exception()

internal suspend fun <T> videoProviderCall(read: (CancellationSignal) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        Dispatchers.IO.asExecutor().execute {
            continuation.resumeWith(runCatching { read(signal) })
        }
    }

/**
 * Persist only read access to the selected movie, or one tree grant for a whole season.
 * Permission belongs to the app. Track only grants acquired here, never revoke one that was
 * already held by another feature, and retain a tree until the last linked episode is removed.
 */
internal class VideoDrive(private val app: Context, private val repository: VideoRepository) {
    private companion object { val changes = Mutex() }
    private val resolver get() = app.contentResolver
    private val grants get() = app.getSharedPreferences("video-drive-grants", Context.MODE_PRIVATE)

    private fun persist(uri: Uri) {
        try {
            if (resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) return
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            grants.edit().putBoolean(uri.toString(), true).apply()
        } catch (_: SecurityException) {
            throw VideoDriveUnavailable()
        }
    }

    private suspend fun releaseUnused() {
        val owned = grants.all.keys
        if (owned.isEmpty()) return
        val movies = repository.list()
        // A missing index may still own the only grant to an entire season.
        if (movies.any { !it.playable && it.title.isBlank() }) return
        val active = movies.mapNotNull { movie ->
            val uri = movie.externalUri?.let(Uri::parse) ?: return@mapNotNull null
            if (DocumentsContract.isTreeUri(uri))
                DocumentsContract.buildTreeDocumentUri(requireNotNull(uri.authority), DocumentsContract.getTreeDocumentId(uri)).toString()
            else uri.toString()
        }.toSet()
        for (grant in owned - active) {
            try {
                resolver.releasePersistableUriPermission(Uri.parse(grant), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // The provider already revoked this grant.
            }
            grants.edit().remove(grant).apply()
        }
    }

    suspend fun <T> changing(grant: Uri? = null, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        changes.withLock {
            if (grant != null) persist(grant)
            try {
                block()
            } finally {
                withContext(NonCancellable) {
                    // A transient storage failure can wait until the next edit to reap unused permissions.
                    try { releaseUnused() } catch (_: Exception) { }
                }
            }
        }
    }

    /** A re-mounted drive can serve a different episode at the old path. Check the sampled ID first. */
    suspend fun verify(movie: VideoMovie): Boolean = withContext(Dispatchers.IO) {
        val external = movie.externalUri ?: return@withContext true
        try {
            videoProviderCall { ContentPick(resolver, Uri.parse(external)).movieId(it) } == movie.id
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    suspend fun link(
        uri: Uri, source: VideoPick? = null, translation: VideoPick? = null, reconnectId: String? = null,
        persistDocument: Boolean = false,
    ): VideoMovie {
        if (persistDocument) persist(uri)
        val pick = ContentPick(resolver, uri)
        val (name, id) = try {
            videoProviderCall { signal ->
                val name = pick.describe(signal)?.first?.takeIf(VideoFormats::isVideo) ?: throw VideoDriveUnavailable()
                name to (pick.movieId(signal) ?: throw VideoDriveUnavailable())
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw VideoDriveUnavailable()
        }
        if (reconnectId != null && reconnectId != id) throw VideoDriveUnavailable(changed = true)
        currentCoroutineContext().ensureActive()
        return repository.link(uri.toString(), id, name, source, translation, reconnectId)
    }
}
