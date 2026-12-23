package moe.antimony.hoshi.features.backup

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupDirectoryExchangeInstrumentedTest {
    @Test
    fun exportedCollectionReplacesAnOccupiedDirectoryOnAndroid() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val files = File(cache, "backup-exchange-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val repository = HoshiBackupRepository(files)
            val books = files.resolve("Books").apply { mkdirs() }
            val page = books.resolve("Manga/page.jpg").apply {
                parentFile!!.mkdirs()
                writeText("archived page")
            }
            books.resolve("Manga/metadata.json").writeText(
                """{"id":"manga","title":"Manga","folder":"Manga","lastAccess":1.0}""",
            )
            val bytes = ByteArrayOutputStream()
            repository.exportBooks(bytes)
            page.writeText("current page")
            val other = books.resolve("Other").apply { mkdirs(); resolve("chapter").writeText("new") }
            repository.restoreBooks(bytes.toByteArray().inputStream())
            assertEquals("archived page", page.readText())
            assertFalse(other.exists())
            assertEquals(listOf("Books"), files.listFiles().orEmpty().map { it.name })
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun aSmallBackupSavedOverALargeDocumentRestoresThroughAndroidsResolver() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = File(context.cacheDir, "backup-document-${UUID.randomUUID()}").apply { mkdirs() }
        // A folder the app's own provider serves; the user's documents come through the same calls.
        val document = File(context.cacheDir, "diagnostics-exports/backup-${UUID.randomUUID()}.hoshi").apply { parentFile!!.mkdirs() }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", document)
        fun library(name: String, size: Int): HoshiBackupRepository {
            val root = files.resolve(name)
            val book = root.resolve("Books/$name").apply { mkdirs() }
            book.resolve("metadata.json").writeText("""{"id":"$name","title":"$name","folder":"$name","lastAccess":1.0}""")
            book.resolve("META-INF").mkdirs()
            book.resolve("META-INF/container.xml").writeText("<container/>")
            book.resolve("page.bin").writeBytes(ByteArray(size).also(java.util.Random(1)::nextBytes))
            return HoshiBackupRepository(root)
        }
        try {
            library("Large", 500_000).exportBooks(context.contentResolver, uri)
            library("Small", 1_000).exportBooks(context.contentResolver, uri)
            val target = files.resolve("target").apply { mkdirs() }
            HoshiBackupRepository(target).restoreBooks(context.contentResolver, uri)
            assertEquals(listOf("Small"), target.resolve("Books").listFiles().orEmpty().filter { it.isDirectory }.map { it.name })
        } finally {
            files.deleteRecursively()
            document.delete()
        }
    }
}
