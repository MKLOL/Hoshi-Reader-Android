package moe.antimony.hoshi.features.video

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.RandomAccessFile

/**
 * When the last picture or sound of a whole file ends. The stated length can be longer, for example
 * when an embedded subtitle stays on afterwards. Null if the file is cut off or cannot tell.
 */
internal fun videoContentEnd(file: File): Long? {
    if (!isWholeFile(file)) return null
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.absolutePath)
        var length = 0L
        var picture = false
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            val type = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (!type.startsWith("video/") && !type.startsWith("audio/")) continue
            picture = picture || type.startsWith("video/")
            if (format.containsKey(MediaFormat.KEY_DURATION)) length = maxOf(length, format.getLong(MediaFormat.KEY_DURATION))
            extractor.selectTrack(index)
        }
        if (!picture || length <= 0L) return null
        extractor.seekTo(length, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var end = -1L
        var samples = 0
        while (extractor.sampleTime >= 0L) {
            // It did not get near the end.
            if (samples++ > 20_000) return null
            end = maxOf(end, extractor.sampleTime)
            extractor.advance()
        }
        if (end > 0L) end / 1000 else null
    } catch (_: Exception) {
        null // The players support files that the platform cannot read.
    } finally {
        extractor.release()
    }
}

/** Whether a Matroska or MP4 file is as long as it says. False for a cut file and for other formats. */
internal fun isWholeFile(file: File): Boolean = runCatching {
    RandomAccessFile(file, "r").use { input ->
        if (input.readInt() == 0x1A45DFA3) {
            val header = input.readElementSize() ?: return@use false
            input.seek(input.filePointer + header)
            if (input.readInt() != 0x18538067) return@use false
            val segment = input.readElementSize() ?: return@use false
            return@use input.filePointer + segment <= input.length()
        }
        var offset = 0L
        while (offset < input.length()) {
            input.seek(offset)
            val short = input.readInt().toLong() and 0xffffffffL
            val type = input.readInt()
            if (offset == 0L && type != 0x66747970) return@use false // ftyp
            val size = when (short) {
                0L -> input.length() - offset
                1L -> input.readLong()
                else -> short
            }
            if (size < 8L) return@use false
            offset += size
        }
        offset == input.length()
    }
}.getOrDefault(false)

/** A Matroska size. Null if the writer did not know it. */
private fun RandomAccessFile.readElementSize(): Long? {
    val first = readUnsignedByte()
    val more = Integer.numberOfLeadingZeros(first) - 24
    if (more > 7) return null
    var value = (first and (0x7f shr more)).toLong()
    repeat(more) { value = value shl 8 or readUnsignedByte().toLong() }
    return value.takeIf { it != (1L shl 7 * (more + 1)) - 1 }
}
