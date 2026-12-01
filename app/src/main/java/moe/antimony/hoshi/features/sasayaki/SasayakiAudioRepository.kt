package moe.antimony.hoshi.features.sasayaki

import java.util.UUID
import java.nio.file.AtomicMoveNotSupportedException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import moe.antimony.hoshi.epub.SasayakiPlaybackWrites
import moe.antimony.hoshi.epub.SasayakiPlaybackData

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.validateImportFile
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class SasayakiAudioRepository(private val bookRoot: File) {
    fun importedPlayback(
        playback: SasayakiPlaybackData,
        audioUri: Uri,
        copiedAudioFileName: String? = null,
    ): SasayakiPlaybackData =
        playback.copy(
            audioUri = if (copiedAudioFileName == null) audioUri.toString() else null,
            audioFileName = copiedAudioFileName,
        )

    fun playbackSource(playback: SasayakiPlaybackData): SasayakiPlaybackSource? {
        playback.audioUri?.let { return SasayakiPlaybackSource.ExternalUri(Uri.parse(it)) }
        return audioFile(playback)?.let { SasayakiPlaybackSource.PrivateFile(it) }
    }

    suspend fun clearAudioSource(playback: SasayakiPlaybackData, contentResolver: ContentResolver) {
        deleteAudio(playback)
        playback.audioUri?.takeIf { uri -> !hasLinkedAudiobook(bookRoot.parentFile, uri) }?.let { uriString ->
            runCatching {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(uriString),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    fun storageSummary(playback: SasayakiPlaybackData): String =
        when {
            playback.audioFileName != null -> "Copied to app storage. The original audiobook file can be deleted."
            playback.audioUri != null -> "Linked to the external audiobook file. Keep the original file available."
            else -> "Select an .mp3 or .m4b audiobook"
        }

    fun audioFile(playback: SasayakiPlaybackData): File? {
        val fileName = playback.audioFileName ?: return null
        val audioRoot = audioDirectory().canonicalFile
        val file = audioRoot.resolve(fileName).canonicalFile
        if (file.path != audioRoot.path && !file.path.startsWith(audioRoot.path + File.separator)) return null
        return file.takeIf { it.isFile }
    }

    fun deleteAudio(playback: SasayakiPlaybackData): Boolean =
        audioFile(playback)?.delete() == true

    fun importAudio(contentResolver: ContentResolver, uri: Uri, checkActive: () -> Unit = {}): String {
        contentResolver.validateImportFile(uri, ImportFileType.SasayakiAudiobook)
        val displayName = contentResolver.displayName(uri)
        val extension = displayName.substringAfterLast('.', missingDelimiterValue = "")
            .lowercase()
            .takeIf { it == "mp3" || it == "m4b" }
            ?: "m4b"
        return contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Unable to open selected audio file." }
            copyAudio(input, extension, checkActive)
        }
    }

    internal fun copyAudio(input: InputStream, extension: String, checkActive: () -> Unit = {}): String {
        val directory = audioDirectory()
        val targetName = "sasayaki_audio_${UUID.randomUUID()}.$extension"
        val target = directory.resolve(targetName)
        val staging = File.createTempFile("sasayaki_audio-", ".tmp", directory)
        val cleanupLease = moe.antimony.hoshi.features.storage.StorageCleanupWork.hold(staging, target)
        try {
            staging.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
            }
            checkActive()
            try {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            staging.delete()
            cleanupLease.close()
        }
        return targetName
    }

    private fun audioDirectory(): File =
        bookRoot.resolve("Sasayaki").also { it.mkdirs() }
}

private fun ContentResolver.displayName(uri: Uri): String =
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            cursor.getString(0)
        } else {
            null
        }
    } ?: uri.lastPathSegment.orEmpty()

/** A persisted SAF grant belongs to the whole app; another book may still be using it. */
internal suspend fun hasLinkedAudiobook(library: File?, uri: String, excluding: File? = null): Boolean {
    val roots = library?.listFiles() ?: return true
    for (root in roots) {
        if (root == excluding || !root.isDirectory) continue
        SasayakiPlaybackWrites.await(SasayakiPlaybackWrites.bookKey(root))
        val sidecar = File(root, "sasayaki_playback.json")
        if (!sidecar.isFile) continue
        val references = runCatching {
            if (sidecar.length() > 64 * 1024) return true
            val data = Json.parseToJsonElement(sidecar.readText()) as JsonObject
            (data["audioUri"] as? JsonPrimitive)?.content == uri
        }
        if (references.getOrDefault(true)) return true
    }
    return false
}
