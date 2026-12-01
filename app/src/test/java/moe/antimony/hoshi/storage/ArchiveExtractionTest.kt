package moe.antimony.hoshi.storage

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class ArchiveExtractionTest {
    @Test
    fun sharedBudgetRejectsUndeclaredBytesBeforeWritingAndCountsEveryEntry() {
        val budget = ArchiveBudget(maxEntries = 2, maxEntryBytes = 4, maxBytes = 5)
        val written = ByteArrayOutputStream()
        budget.begin(ZipEntry("first"))
        assertEquals(4L, budget.copy("tiny".byteInputStream(), written))
        budget.begin(ZipEntry("second"))
        assertThrows(IllegalArgumentException::class.java) { budget.copy("go".byteInputStream(), written) }
        assertEquals("tiny", written.toString())
        assertThrows(IllegalArgumentException::class.java) { budget.begin(ZipEntry("third")) }
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveBudget(10, 1, 10).begin(ZipEntry("large").apply { size = 2 })
        }
    }

    @Test
    fun restoreWaitsForActiveWritesAndOrdersTheNextImportAfterPublication() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val writer = async(start = CoroutineStart.UNDISPATCHED) {
            BookCollectionAccess.use {
                finish.await()
                // An in-flight operation can still perform nested work while restore waits.
                BookCollectionAccess.use { order.add("writing") }
            }
        }
        val restore = async(start = CoroutineStart.UNDISPATCHED) { BookCollectionAccess.restore { order.add("restore") } }
        val next = async(start = CoroutineStart.UNDISPATCHED) { BookCollectionAccess.use { order.add("import") } }
        assertFalse(restore.isCompleted)
        assertFalse(next.isCompleted)
        finish.complete(Unit)
        writer.await()
        restore.await()
        next.await()
        assertEquals(listOf("writing", "restore", "import"), order)
    }
}
