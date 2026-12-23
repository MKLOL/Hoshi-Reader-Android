package moe.antimony.hoshi.epub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The user and a running sync change `shelves.json` at the same time. */
class ShelfEditTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun changesMadeAtTheSameTimeAreAllKept() = runBlocking {
        val files = temp.newFolder()
        // The app and a background worker each have their own repository.
        val repositories = List(2) { BookRepository(files) }
        (0 until 60).map { number ->
            async(Dispatchers.IO) {
                repositories[number % 2].updateShelves { it.placing(setOf("book$number"), "Shelf ${number % 3}") }
            }
        }.awaitAll()
        val shelves = repositories[0].loadShelves()
        assertEquals(3, shelves.size)
        assertEquals((0 until 60).map { "book$it" }.toSet(), shelves.flatMap { it.bookIds }.toSet())
        assertEquals(60, shelves.sumOf { it.bookIds.size })
    }

    /** The iOS app's `testShelfEditsKeepPlacementsSyncMadeMeanwhile`: every edit starts from the file. */
    @Test
    fun everyShelfEditKeepsThePlacementSyncMadeBeforeIt() = runBlocking {
        val repository = BookRepository(temp.newFolder())
        suspend fun syncPlaces(name: String) = repository.updateShelves { it.placing(setOf("synced"), name) }
        suspend fun placement() = repository.loadShelves().single { "synced" in it.bookIds }.name

        syncPlaces("One")
        repository.updateShelves { it + BookShelf("Mine", emptyList()) }
        assertEquals("One", placement())
        syncPlaces("Two")
        repository.updateShelves { it.placing(setOf("mine"), "Mine") }
        assertEquals("Two", placement())
        syncPlaces("Three")
        val root = repository.createBookDirectory("mine")
        repository.saveMetadata(root, BookMetadata("mine", "Mine", null, "mine", 0.0))
        repository.deleteBook(root)
        assertEquals("Three", placement())
        assertEquals(listOf("One", "Mine", "Two", "Three"), repository.loadShelves().map { it.name })
        assertEquals(emptyList<String>(), repository.loadShelves().single { it.name == "Mine" }.bookIds)
    }

    @Test
    fun placingABookTakesItOffEveryOtherShelf() {
        val shelves = listOf(BookShelf("A", listOf("1", "2")), BookShelf("B", listOf("3")))
        assertEquals(listOf(BookShelf("A", listOf("2")), BookShelf("B", listOf("3", "1"))), shelves.placing(setOf("1"), " B "))
        assertEquals(listOf(BookShelf("A", listOf("2")), BookShelf("B", listOf("3")), BookShelf("C", listOf("1"))), shelves.placing(setOf("1"), "C"))
        assertEquals(listOf(BookShelf("A", listOf("2")), BookShelf("B", listOf("3"))), shelves.placing(setOf("1"), null))
        assertEquals(shelves, shelves.placing(emptySet(), ""))
    }

    @Test
    fun aDamagedShelvesFileIsSetAsideBeforeTheFirstEditReplacesIt() = runBlocking {
        val repository = BookRepository(temp.newFolder())
        repository.booksDirectory.mkdirs()
        val file = repository.booksDirectory.resolve("shelves.json").apply { writeText("""[{"name":"Kept","bookIds":["a""") }
        assertFalse("nothing to change", repository.updateShelves { it.placing(setOf("b"), null) })
        assertTrue(repository.updateShelves { it.placing(setOf("b"), "New") })
        val aside = repository.booksDirectory.resolve(".unreadable").listFiles()!!.single()
        assertEquals("""[{"name":"Kept","bookIds":["a""", aside.readText())
        assertTrue(file.isFile)
        assertEquals(listOf(BookShelf("New", listOf("b"))), repository.loadShelves())
    }
}
