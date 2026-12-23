package moe.antimony.hoshi.features.sync.http

import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Small files next to the library that decide what sync does with it. */
class HttpSyncLocalRecordsTest {
    @get:Rule val temp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun deletion(day: Int) = HttpSyncDeletedBookRecord("Book", HttpSyncContentType.Epub, "2026-12-0${day}T00:00:00Z")

    @Test
    fun aDeletionThatCannotBeSavedKeepsTheEarlierOnes() {
        val books = temp.newFolder("Books")
        val store = HttpSyncDeletedBookStateStore(json)
        store.recordDeletedBook(books, "account", "first", deletion(1))
        assumeTrue(books.setWritable(false))
        try {
            assertThrows(IOException::class.java) { store.recordDeletedBook(books, "account", "second", deletion(2)) }
        } finally {
            books.setWritable(true)
        }
        assertEquals(mapOf("first" to deletion(1)), HttpSyncDeletedBookStateStore(json).load(books, "account"))
        assertEquals("no partial file is left", listOf(".http_sync_deleted_books.json"), books.list()!!.toList())
    }

    @Test
    fun droppingAnOldDeletionKeepsOneMadeSince() {
        val books = temp.newFolder("Books")
        val store = HttpSyncDeletedBookStateStore(json)
        store.recordDeletedBook(books, "account", "book", deletion(1))
        store.recordDeletedBook(books, "account", "book", deletion(3))
        store.removeDeletedBook(books, "account", "book", judged = deletion(1))
        assertEquals(mapOf("book" to deletion(3)), store.load(books, "account"))
        store.removeDeletedBook(books, "account", "book", judged = deletion(3))
        assertEquals(emptyMap<String, HttpSyncDeletedBookRecord>(), store.load(books, "account"))
    }

    @Test
    fun theLargestRevisionDoesNotTurnTheNextEditIntoTheOldest() {
        val books = temp.newFolder("Books")
        val store = HttpSyncRevisionStore(json)
        store.noteRemote(books, "books/a/metadata", Int.MAX_VALUE, appliedLocally = true)
        assertEquals(Int.MAX_VALUE, store.bumpForLocalEdit(books, "books/a/metadata"))
        assertTrue(store.current(books, "books/a/metadata").localRev > 0)
        assertEquals(1, store.bumpForLocalEdit(books, "books/b/metadata"))
    }
}
