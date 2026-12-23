package moe.antimony.hoshi.features.backup

import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Random
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import moe.antimony.hoshi.storage.IncompleteDocumentException
import moe.antimony.hoshi.storage.UserDocument
import moe.antimony.hoshi.storage.replaceContent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Saving a backup over an older, larger one, with storage providers as they behave since Android 10. */
class BackupDocumentTest {
    @get:Rule val temp = TemporaryFolder()

    /** A provider that keeps the old end of the file unless [truncates] says otherwise for a mode. */
    private open class Provider(val file: File, private val truncates: (String) -> Boolean) : UserDocument {
        override fun openForWriting(mode: String): FileOutputStream? {
            val access = RandomAccessFile(file, "rw")
            if (truncates(mode)) access.setLength(0)
            return FileOutputStream(access.fd)
        }

        override fun openForReading(): FileInputStream? = FileInputStream(file)
    }

    private fun library(name: String, size: Int): File {
        val files = temp.newFolder()
        val book = files.resolve("Books/$name")
        SyncCorpus.writeEpub(book, name, name)
        book.resolve("metadata.json").writeText("""{"id":"$name","title":"$name","folder":"$name","lastAccess":1.0}""")
        book.resolve("picture.bin").writeBytes(ByteArray(size).also(Random(7)::nextBytes))
        return files
    }

    private suspend fun titlesAfterRestoring(document: File): List<String> {
        val files = temp.newFolder()
        assertEquals(BackupRestoreReport(), document.inputStream().use { HoshiBackupRepository(files).restoreBooks(it) })
        return files.resolve("Books").listFiles()!!.filter { it.isDirectory }.map { it.name }
    }

    @Test
    fun aSmallBackupSavedOverALargeOneRestoresWhateverModesTheProviderKnows() = runBlocking {
        val refusals = listOf(null, FileNotFoundException("mode"), IllegalArgumentException("mode"), UnsupportedOperationException("mode"))
        for (refusal in refusals) {
            val document = object : Provider(temp.newFile(), truncates = { "t" in it }) {
                override fun openForWriting(mode: String): FileOutputStream? {
                    if (mode == "wt" && refusal != null) throw refusal
                    return super.openForWriting(mode)
                }
            }
            HoshiBackupRepository(library("Large", 500_000)).exportBooks(document)
            val large = document.file.length()
            HoshiBackupRepository(library("Small", 1_000)).exportBooks(document)
            assertTrue("$refusal", document.file.length() < large / 10)
            assertEquals("$refusal", listOf("Small"), titlesAfterRestoring(document.file))
        }
    }

    @Test
    fun aProviderThatKeepsTheOldEndAnywayIsReportedInsteadOfASuccess() = runBlocking {
        val document = Provider(temp.newFile(), truncates = { false })
        HoshiBackupRepository(library("Large", 500_000)).exportBooks(document)
        val failure = runCatching { HoshiBackupRepository(library("Small", 1_000)).exportBooks(document) }.exceptionOrNull()
        assertTrue("$failure", failure is IncompleteDocumentException)
        // This is why: the index at the end is still the old one.
        assertTrue(runCatching { ZipFile(document.file).use { zip -> zip.getEntry("Small/metadata.json") } }.getOrNull() == null)
    }

    /** Cloud storage uploads after the file is closed, and goes on showing the version before. */
    @Test
    fun aGoodBackupIsNeverReportedAsFailedWhenTheProviderStillShowsAnotherVersion() = runBlocking {
        val large = temp.newFile().also { file -> file.outputStream().use { HoshiBackupRepository(library("Large", 500_000)).exportBooks(it) } }
        val small = temp.newFile().also { file -> file.outputStream().use { HoshiBackupRepository(library("Tiny", 10)).exportBooks(it) } }
        for (shown in listOf(large, small, temp.newFile())) {
            val cloud = object : Provider(temp.newFile(), truncates = { true }) {
                override fun openForReading(): FileInputStream? = FileInputStream(shown)
            }
            assertFalse("saved, but not checked", HoshiBackupRepository(library("Good", 1_000)).exportBooks(cloud))
            assertEquals(listOf("Good"), titlesAfterRestoring(cloud.file))
        }
        assertTrue(HoshiBackupRepository(library("Good", 1_000)).exportBooks(Provider(temp.newFile(), truncates = { true })))
    }

    @Test
    fun aBackupThatCannotStartLeavesTheOldOneAlone() = runBlocking {
        val document = Provider(temp.newFile(), truncates = { "t" in it })
        HoshiBackupRepository(library("Kept", 10_000)).exportBooks(document)
        val before = document.file.readBytes()
        val empty = temp.newFolder().apply { resolve("Books").mkdirs() }
        assertTrue(runCatching { HoshiBackupRepository(empty).exportBooks(document) }.isFailure)
        assertArrayEquals(before, document.file.readBytes())
        assertEquals(listOf("Kept"), titlesAfterRestoring(document.file))
    }

    @Test
    fun aProviderThatOnlyWritesOrStoresLateStillWorks() = runBlocking {
        val writeOnly = object : Provider(temp.newFile(), truncates = { true }) {
            override fun openForReading(): FileInputStream? = throw SecurityException("write only")
        }
        assertFalse("it could not be checked", writeOnly.replaceContent { it.write("report".toByteArray()) })
        assertEquals("report", writeOnly.file.readText())

        val shown = temp.newFile()
        var reads = 0
        val late = object : Provider(temp.newFile(), truncates = { true }) {
            override fun openForReading(): FileInputStream? = FileInputStream(if (reads++ == 0) shown else file)
        }
        assertTrue(late.replaceContent { it.write("report".toByteArray()) })
        assertEquals(2, reads)

        // Nothing written, one byte at a time, and more than the compared end.
        val plain = Provider(temp.newFile(), truncates = { true })
        for (size in listOf(0, 1, 4_096, 10_000)) {
            val bytes = ByteArray(size) { it.toByte() }
            plain.replaceContent { output -> bytes.forEach { output.write(it.toInt()) } }
            assertArrayEquals(bytes, plain.file.readBytes())
        }
        assertFalse(plain.file.length() == 0L)
    }
}
