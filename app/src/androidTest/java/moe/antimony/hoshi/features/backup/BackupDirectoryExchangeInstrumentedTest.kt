package moe.antimony.hoshi.features.backup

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
}
