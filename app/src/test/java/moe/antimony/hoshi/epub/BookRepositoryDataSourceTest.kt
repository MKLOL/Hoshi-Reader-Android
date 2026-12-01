package moe.antimony.hoshi.epub

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class BookRepositoryDataSourceTest {
    @Test
    fun sameTitleEpubKeepsMangaAndUsesSameEpubOnReimport() = runBlocking {
        val files = Files.createTempDirectory("mixed-format-import").toFile()
        try {
            val source = BookImportDataSource(files, BookFileDataSource(files))
            val manga = source.reserveBookDirectory("Shared", replaceEpub = false)
            manga.resolve(MOKURO_SIDECAR_FILE).writeText("{}")
            manga.resolve("page.jpg").writeText("image")
            val staged = files.resolve("staged").apply { resolve("META-INF").mkdirs() }
            staged.resolve("META-INF/container.xml").writeText("package")
            val epub = source.installImportedEpub(staged, "Shared")
            assertEquals("Shared-1", epub.name)
            assertEquals("package", epub.resolve("META-INF/container.xml").readText())
            assertEquals("image", manga.resolve("page.jpg").readText())
            assertEquals("{}", manga.resolve(MOKURO_SIDECAR_FILE).readText())
            assertEquals(epub, source.reserveBookDirectory("Shared", replaceEpub = true))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun fileDataSourceRejectsPathTraversalBookFolders() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-book-files").toFile()
        val dataSource = BookFileDataSource(filesDir)

        val result = runCatching { dataSource.createBookDirectory("../escaped") }

        assertTrue(result.exceptionOrNull() is IllegalArgumentException)

        assertFalse(filesDir.parentFile!!.resolve("escaped").exists())
    }

    @Test
    fun bookDirectoryCannotBeTheEntireLibraryOrAnExistingFile() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-book-invalid-folder").toFile()
        val dataSource = BookFileDataSource(filesDir)
        val keep = dataSource.createBookDirectory("keep").resolve("chapter.xhtml")
        keep.writeText("Keep this book")
        val existing = dataSource.booksDirectory.resolve("file").apply { writeText("Keep this file") }

        for (folder in listOf("", ".", "keep/..", "../Books")) {
            assertTrue("$folder must not resolve to Books", runCatching {
                dataSource.createBookDirectory(folder)
            }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { dataSource.createBookDirectory("file") }.isFailure)
        assertEquals("Keep this book", keep.readText())
        assertEquals("Keep this file", existing.readText())
    }

    @Test
    fun repositoryPreservesSidecarNamesAndProgressCalculation() = runBlocking {
        val repository = BookRepository(Files.createTempDirectory("hoshi-book-repository").toFile())
        val bookRoot = repository.createBookDirectory("book-a")
        val metadata = BookMetadata(
            id = "book-a",
            title = "Book A",
            cover = null,
            folder = "book-a",
            lastAccess = 1.0,
        )
        val bookmark = Bookmark(
            chapterIndex = 1,
            progress = 0.5,
            characterCount = 25,
        )
        val bookInfo = BookInfo(characterCount = 100, chapterInfo = emptyMap())

        repository.saveMetadata(bookRoot, metadata)
        repository.saveBookmark(bookRoot, bookmark)
        repository.saveBookInfo(bookRoot, bookInfo)

        assertTrue(bookRoot.resolve("metadata.json").isFile)
        assertTrue(bookRoot.resolve("bookmark.json").isFile)
        assertTrue(bookRoot.resolve("bookinfo.json").isFile)
        assertEquals(metadata, repository.loadMetadata(bookRoot))
        assertEquals(bookmark, repository.loadBookmark(bookRoot))
        assertEquals(bookInfo, repository.loadBookInfo(bookRoot))
        assertEquals(0.25, repository.loadReadingProgress(bookRoot), 0.0)
    }

    @Test
    fun fileDataSourceHidesDotPrefixedBookFolders() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-book-hidden").toFile()
        val dataSource = BookFileDataSource(filesDir)
        val visible = dataSource.createBookDirectory("visible")
        dataSource.createBookDirectory(".hidden")

        assertEquals(listOf(visible.canonicalFile), dataSource.loadAllBooks().map { it.canonicalFile })
    }

    @Test
    fun deletingBookRemovesItFromAllShelves() = runBlocking {
        val repository = BookRepository(Files.createTempDirectory("hoshi-book-shelves-delete").toFile())
        val keep = repository.createBookDirectory("keep")
        val remove = repository.createBookDirectory("remove")
        repository.saveMetadata(
            keep,
            BookMetadata(id = "keep-id", title = "Keep", cover = null, folder = "keep", lastAccess = 1.0),
        )
        repository.saveMetadata(
            remove,
            BookMetadata(id = "remove-id", title = "Remove", cover = null, folder = "remove", lastAccess = 2.0),
        )
        repository.saveShelves(
            listOf(
                BookShelf(name = "Shelf A", bookIds = listOf("remove-id", "keep-id")),
                BookShelf(name = "Shelf B", bookIds = listOf("remove-id")),
            ),
        )

        repository.deleteBook(remove)

        assertEquals(
            listOf(
                BookShelf(name = "Shelf A", bookIds = listOf("keep-id")),
                BookShelf(name = "Shelf B", bookIds = emptyList()),
            ),
            repository.loadShelves(),
        )
    }

    @Test
    fun deletingBookReleasesPersistedSasayakiAudioUriBeforeRemovingBookDirectory() = runBlocking {
        val repository = BookRepository(Files.createTempDirectory("hoshi-book-audio-uri-delete").toFile())
        val remove = repository.createBookDirectory("remove-audio-uri")
        remove.resolve("sasayaki_playback.json").writeText(
            """{"lastPosition":0.0,"audioUri":"content://media/external/audio/media/1"}""",
        )
        val released = mutableListOf<String>()

        repository.deleteBook(remove) { released += it }

        assertEquals(listOf("content://media/external/audio/media/1"), released)
        assertFalse(remove.exists())
    }
}
