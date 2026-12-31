package moe.antimony.hoshi.features.anki

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat

/** HTTP 200 and the filename can both lie. Check for a real audio sample without playing it. */
internal fun hasAudioSample(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(object : MediaDataSource() {
            override fun getSize() = bytes.size.toLong()
            override fun close() = Unit
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position < 0 || position >= bytes.size) return -1
                val start = position.toInt()
                val count = minOf(bytes.size - start, size)
                bytes.copyInto(buffer, offset, start, start + count)
                return count
            }
        })
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return false
        extractor.selectTrack(track)
        extractor.sampleSize > 0
    } catch (_: Exception) {
        false
    } finally {
        extractor.release()
    }
}
