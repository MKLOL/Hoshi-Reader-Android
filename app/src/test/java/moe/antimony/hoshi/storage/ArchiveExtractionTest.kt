package moe.antimony.hoshi.storage

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    /** Ending the caller too would end the five-second poll for as long as the app runs. */
    @Test
    fun aRestoreEndsAnExchangeWithTheServerAndOnlyTheExchange() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val poll = async(start = CoroutineStart.UNDISPATCHED) {
            val failure = runCatching {
                BookCollectionAccess.useUntilRestore {
                    waiting.complete(Unit)
                    awaitCancellation()
                }
            }.exceptionOrNull()
            assertTrue("$failure", failure is LibraryBeingReplacedException)
            // The next poll waits its turn and then runs with the restored library.
            BookCollectionAccess.useUntilRestore { order.add("next poll") }
        }
        waiting.await()
        withTimeout(10_000) {
            BookCollectionAccess.restore { order.add("restore") }
            poll.await()
        }
        assertEquals(listOf("restore", "next poll"), order)

        // Its own end is still a cancellation, and an own failure stays what it is.
        val stopped = launch(start = CoroutineStart.UNDISPATCHED) { BookCollectionAccess.useUntilRestore { awaitCancellation() } }
        stopped.cancelAndJoin()
        assertTrue(runCatching { BookCollectionAccess.useUntilRestore { error("offline") } }.exceptionOrNull() is IllegalStateException)
        withTimeout(10_000) { BookCollectionAccess.restore { order.add("again") } }
        assertEquals("again", order.last())
    }

    @Test
    fun aRestoreCancelledWhileItWaitsLetsTheOthersInAgain() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val import = async(start = CoroutineStart.UNDISPATCHED) { BookCollectionAccess.use { finish.await() } }
        val restore = launch(start = CoroutineStart.UNDISPATCHED) { BookCollectionAccess.restore { error("must not begin") } }
        assertTrue(restore.isActive)
        restore.cancelAndJoin()
        withTimeout(10_000) { BookCollectionAccess.use { finish.complete(Unit) } }
        import.await()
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
