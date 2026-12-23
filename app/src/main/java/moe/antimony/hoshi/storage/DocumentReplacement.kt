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

/** The provider kept the end of the longer file that was there before. */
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
 * Makes [write]'s output the whole content of the document. Returns whether that could be seen.
 *
 * Since Android 10 plain writing may leave the end of a longer old file in place. A ZIP keeps its
 * index at the end, so a smaller backup saved over a larger one listed the old books. The document
 * is emptied when it is opened, so check everything that can be checked beforehand.
 *
 * Only that old end is an error. Cloud storage may upload after the stream is closed, show the
 * version before for minutes, or not know the length. None of that says the file is not good.
 */
internal suspend fun UserDocument.replaceContent(write: suspend (OutputStream) -> Unit): Boolean {
    val file = openEmpty() ?: throw FileNotFoundException("The document cannot be opened for writing.")
    val output = WrittenTail(file)
    output.use { write(it) }
    // Some providers finish storing the bytes just after the stream is closed.
    repeat(CHECKS - 1) {
        when (stored(output)) {
            Stored.Whole -> return true
            Stored.Unseen -> return false
            Stored.Other, Stored.WithOldEnd -> delay(CHECK_PAUSE_MILLIS)
        }
    }
    return when (stored(output)) {
        Stored.Whole -> true
        Stored.Unseen, Stored.Other -> false
        Stored.WithOldEnd -> throw IncompleteDocumentException()
    }
}

private enum class Stored { Whole, WithOldEnd, Other, Unseen }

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

/** Compares the document's length, and the bytes where [written] ended. */
private fun UserDocument.stored(written: WrittenTail): Stored {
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
    } ?: return Stored.Unseen
    return input.use {
        if (!it.channel.isFile()) return Stored.Unseen
        val length = it.channel.size()
        if (length < written.count) return Stored.Other
        val tail = written.tail()
        it.channel.position(written.count - tail.size)
        val stored = ByteArray(tail.size)
        var read = 0
        while (read < stored.size) {
            val count = it.read(stored, read, stored.size - read)
            if (count < 0) return Stored.Other
            read += count
        }
        when {
            !stored.contentEquals(tail) -> Stored.Other
            length == written.count -> Stored.Whole
            else -> Stored.WithOldEnd
        }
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
