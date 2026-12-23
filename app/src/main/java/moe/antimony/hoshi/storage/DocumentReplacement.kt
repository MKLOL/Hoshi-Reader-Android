package moe.antimony.hoshi.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.delay

/** The provider did not store what was written, or kept part of the file that was there before. */
internal class IncompleteDocumentException : IOException("The saved file does not hold what was written to it.")

/** What the app uses of a document the user picked. Storage providers differ here, so tests play them. */
internal interface UserDocument {
    /** Null when there is no such document; providers may throw for a [mode] they do not offer. */
    fun openForWriting(mode: String): FileOutputStream?
    fun openForReading(): FileInputStream?
}

internal class PickedDocument(private val resolver: ContentResolver, private val uri: Uri) : UserDocument {
    override fun openForWriting(mode: String): FileOutputStream? =
        resolver.openFileDescriptor(uri, mode)?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }

    override fun openForReading(): FileInputStream? =
        resolver.openFileDescriptor(uri, "r")?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
}

/**
 * Makes [write]'s output the whole content of the document, and returns only once that is so.
 *
 * Since Android 10 plain writing may leave the end of a longer old file in place. A ZIP keeps its
 * index at the end, so a smaller backup saved over a larger one listed the old books. The document
 * is emptied when it is opened, so check everything that can be checked beforehand.
 */
internal suspend fun UserDocument.replaceContent(write: suspend (OutputStream) -> Unit) {
    val file = openEmpty() ?: throw FileNotFoundException("The document cannot be opened for writing.")
    val output = WrittenTail(file)
    output.use { write(it) }
    // Some providers finish storing the bytes just after the stream is closed.
    repeat(CHECKS) { check ->
        when (holds(output)) {
            true, null -> return
            false -> if (check < CHECKS - 1) delay(CHECK_PAUSE_MILLIS)
        }
    }
    throw IncompleteDocumentException()
}

private fun UserDocument.openEmpty(): FileOutputStream? {
    try {
        return openForWriting("wt")
    } catch (_: FileNotFoundException) {
        // Not every provider knows the mode, and they say so in different ways. A document that
        // really is gone fails again below.
    } catch (_: IllegalArgumentException) {
    } catch (_: UnsupportedOperationException) {
    }
    val file = openForWriting("w") ?: return null
    try {
        // A stream into the provider replaces the document as a whole; only a file has an old end.
        if (file.channel.isFile()) file.channel.truncate(0)
        return file
    } catch (error: Exception) {
        file.close()
        throw error
    }
}

/** Whether the document is exactly as long as [written] and ends like it; null when that cannot be seen. */
private fun UserDocument.holds(written: WrittenTail): Boolean? {
    val input = try {
        openForReading()
    } catch (_: SecurityException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    } ?: return null
    return input.use {
        if (!it.channel.isFile()) return null
        if (it.channel.size() != written.count) return false
        val tail = written.tail()
        it.channel.position(written.count - tail.size)
        val stored = ByteArray(tail.size)
        var read = 0
        while (read < stored.size) {
            val count = it.read(stored, read, stored.size - read)
            if (count < 0) return false
            read += count
        }
        stored.contentEquals(tail)
    }
}

/** Pipes and sockets have no position. */
private fun java.nio.channels.FileChannel.isFile(): Boolean = try {
    position()
    true
} catch (_: IOException) {
    false
}

/** Remembers how much was written and its last bytes, which hold a ZIP's index and entry count. */
private class WrittenTail(private val output: OutputStream) : OutputStream() {
    var count = 0L
        private set
    private var last = ByteArray(0)

    fun tail(): ByteArray = last

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        output.write(bytes, offset, length)
        count += length
        last = if (length >= TAIL_BYTES) bytes.copyOfRange(offset + length - TAIL_BYTES, offset + length)
        else (last + bytes.copyOfRange(offset, offset + length)).let { it.copyOfRange(maxOf(0, it.size - TAIL_BYTES), it.size) }
    }

    override fun flush() = output.flush()

    override fun close() = output.close()
}

private const val TAIL_BYTES = 4 * 1024
private const val CHECKS = 4
private const val CHECK_PAUSE_MILLIS = 500L
