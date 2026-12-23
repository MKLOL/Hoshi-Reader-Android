package moe.antimony.hoshi.features.web

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.storage.UserDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    /** What storage providers do since Android 10: only a mode with "t" empties the document. */
    private class Document(val file: File) : UserDocument {
        override fun openForWriting(mode: String): FileOutputStream {
            val access = RandomAccessFile(file, "rw")
            if ('t' in mode) access.setLength(0)
            return FileOutputStream(access.fd)
        }
        override fun openForReading() = FileInputStream(file)
    }

    @Test fun savingOverALongerArchiveLeavesNothingOfTheOldPage() = runBlocking {
        val document = Document(temp.newFile("page.mht"))
        for (page in listOf("old page with private text", "new page")) {
            val staged = temp.newFile().apply { writeText(page) }
            finishWebArchive(staged, document)
            assertEquals(page, document.file.readText())
            assertFalse(staged.exists())
        }
    }

    @Test fun anEmptyCaptureLeavesTheChosenFileAlone() = runBlocking {
        val document = Document(temp.newFile("page.mht").apply { writeText("old page") })
        assertTrue(runCatching { finishWebArchive(temp.newFile(), document) }.isFailure)
        assertEquals("old page", document.file.readText())
    }
}
