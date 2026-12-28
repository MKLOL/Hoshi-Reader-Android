package moe.antimony.hoshi.features.video

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.EOFException
import java.io.IOException

/** A re-mounted volume may serve different bytes from the same content URI. Validate the
 * descriptor actually used for playback or clipping, including later opens after seeking. */
internal fun Context.checkedVideoStream(uri: Uri, id: String): ParcelFileDescriptor.AutoCloseInputStream {
    val fd = contentResolver.openFileDescriptor(uri, "r") ?: throw IOException()
    val input = ParcelFileDescriptor.AutoCloseInputStream(fd)
    try {
        if (fd.statSize <= 0L || VideoFormats.movieId(input.channel) != id) throw IOException()
        return input
    } catch (error: Exception) {
        input.close()
        throw IOException(error)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun videoDriveSource(context: Context, id: String): DefaultMediaSourceFactory =
    DefaultMediaSourceFactory(DataSource.Factory { DriveData(context.applicationContext, id) })

@androidx.annotation.OptIn(UnstableApi::class)
private class DriveData(private val context: Context, private val id: String) : BaseDataSource(false) {
    private var input: ParcelFileDescriptor.AutoCloseInputStream? = null
    private var current: Uri? = null
    private var left = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val source = context.checkedVideoStream(dataSpec.uri, id)
        try {
            val size = source.channel.size()
            if (dataSpec.position > size) throw EOFException()
            source.channel.position(dataSpec.position)
            left = size - dataSpec.position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) left = minOf(left, dataSpec.length)
        } catch (failure: Exception) {
            source.close()
            throw failure
        }
        input = source
        current = dataSpec.uri
        transferStarted(dataSpec)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val count = checkNotNull(input).read(buffer, offset, minOf(length.toLong(), left).toInt())
        if (count < 0) throw EOFException()
        left -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = current

    override fun close() {
        val stream = input ?: return
        input = null
        current = null
        try { stream.close() } finally { transferEnded() }
    }
}
