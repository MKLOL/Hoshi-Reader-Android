package moe.antimony.hoshi.features.video

import android.content.Context
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.CancellationException
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.interfaces.IMedia

/** Read a never-opened episode without creating a player, requesting audio focus or logging a session. */
internal suspend fun videoLibraryDuration(context: Context, movie: VideoMovie): Long? = videoProviderCall { signal ->
    val uri = movie.playbackUri()
    val platform = try {
        val reader = MediaMetadataRetriever()
        try {
            if (movie.externalUri == null) reader.setDataSource(movie.file.absolutePath)
            else {
                val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
                    ?: return@videoProviderCall null
                descriptor.use {
                    if (it.declaredLength < 0) reader.setDataSource(it.fileDescriptor)
                    else reader.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
                }
            }
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } finally {
            reader.release()
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
    if (platform != null && platform > 0L) return@videoProviderCall platform

    // Some containers are supported only by the software player. Keep the drive descriptor
    // open through parsing and prevent libVLC from fetching network metadata.
    signal.throwIfCanceled()
    try {
        val vlc = LibVLC(context, mutableListOf("--no-metadata-network-access", "--no-sub-autodetect-file"))
        try {
            fun duration(media: Media): Long? = try {
                if (media.parse(IMedia.Parse.ParseLocal)) media.duration.takeIf { it > 0L } else null
            } finally {
                media.release()
            }
            if (movie.externalUri == null) duration(Media(vlc, uri))
            else context.contentResolver.openFileDescriptor(uri, "r", signal)?.use { duration(Media(vlc, it.fileDescriptor)) }
        } finally {
            vlc.release()
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
