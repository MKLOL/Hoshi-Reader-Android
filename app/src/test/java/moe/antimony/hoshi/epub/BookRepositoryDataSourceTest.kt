package moe.antimony.hoshi.epub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class BookRepositoryDataSourceTest {
    @Test
    fun importingAndReimportingAnEpubPreservesTheMangaAndAnUnrelatedNumberedEpub() = runBlocking {
        val files = Files.createTempDirectory("mixed-format-import").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk)
            val manga = disk.createBookDirectory("Shared")
            manga.resolve(MOKURO_SIDECAR_FILE).writeText("{}")
            manga.resolve("page.jpg").writeText("image")
            val unrelated = disk.createBookDirectory("Shared-1")
            SyncCorpus.writeEpub(unrelated, "Shared-1", "Other novel")
            unrelated.resolve("bookmark.json").writeText("Other bookmark")

            suspend fun install(text: String): File {
                val staged = files.resolve("staged")
                SyncCorpus.writeEpub(staged, "Shared", text)
                return source.installImportedEpub(staged, "Shared").root
            }

            val epub = install("First edition")
            assertEquals("Shared-2", epub.name)
            epub.resolve("bookmark.json").writeText("My bookmark")
            assertEquals(epub, install("Second edition"))
            assertTrue(epub.resolve("OEBPS/chapter.xhtml").readText().contains("Second edition"))
            assertEquals("My bookmark", epub.resolve("bookmark.json").readText())
            assertTrue(unrelated.resolve("OEBPS/chapter.xhtml").readText().contains("Other novel"))
            assertEquals("Other bookmark", unrelated.resolve("bookmark.json").readText())
            assertEquals("image", manga.resolve("page.jpg").readText())
            assertEquals("{}", manga.resolve(MOKURO_SIDECAR_FILE).readText())

            // The same book still owns its bookmark after the lower-numbered slot is freed.
            manga.deleteRecursively()
            assertEquals(epub, install("Third edition"))
            assertEquals("My bookmark", epub.resolve("bookmark.json").readText())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun titlesWithTheSameSanitizedNameAndAnUnreadableEpubRemainSeparate() = runBlocking {
        val files = Files.createTempDirectory("epub-name-collision").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk)
            val unknown = disk.createBookDirectory("A_B").apply { resolve("META-INF").mkdirs() }
            unknown.resolve("META-INF/container.xml").writeText("unreadable")
            val staged = files.resolve("staged")
            SyncCorpus.writeEpub(staged, "A/B", "First book")
            val first = source.installImportedEpub(staged, "A/B").root
            SyncCorpus.writeEpub(staged, "A:B", "Second book")
            val second = source.installImportedEpub(staged, "A:B").root
            assertEquals("A_B-1", first.name)
            assertEquals("A_B-2", second.name)
            assertTrue(first.resolve("OEBPS/chapter.xhtml").readText().contains("First book"))
            assertTrue(second.resolve("OEBPS/chapter.xhtml").readText().contains("Second book"))
            assertEquals("unreadable", unknown.resolve("META-INF/container.xml").readText())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun aTitleLongerThanAFileNameIsImportedReplacedAndKeepsItsSyncIdentity() = runBlocking {
        val files = Files.createTempDirectory("epub-long-title").toFile()
        try {
            val source = BookImportDataSource(files, BookFileDataSource(files))
            suspend fun install(title: String, text: String): java.io.File {
                val staged = files.resolve("staged")
                SyncCorpus.writeEpub(staged, title, text)
                return source.installImportedEpub(staged, title).root
            }
            for (start in listOf("転生したら" + "漢".repeat(110), "Vol 1: " + "𠮷".repeat(70))) {
                val first = install(start + "上", "First edition")
                assertTrue(first.name, first.name.toByteArray().size <= 200)
                assertTrue(start.startsWith(first.name.substringBeforeLast('_').replace("Vol 1_", "Vol 1:")))
                assertEquals("the same title replaces its book", first, install(start + "上", "Second edition"))
                val other = install(start + "下", "Another book")
                assertTrue("another title does not", other != first)
                for ((book, title) in listOf(first to start + "上", other to start + "下")) {
                    // An iPhone names the folder after the whole title.
                    val iphone = moe.antimony.hoshi.features.sync.http.deriveSyncId(title, title.replace(':', '_'))
                    val metadata = requireNotNull(BookSidecarDataSource().loadMetadata(book))
                    assertEquals(title, metadata.title)
                    assertEquals(iphone, metadata.syncId)
                    assertEquals(iphone, moe.antimony.hoshi.features.sync.http.deriveSyncId(title, book.name))
                    assertTrue(iphone != moe.antimony.hoshi.features.sync.http.deriveSyncId(title, "${book.name}-1"))
                }
            }
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun aBookWhoseFolderStillHasTheWholeLongTitleIsReplacedToo() = runBlocking {
        val files = Files.createTempDirectory("epub-long-folder").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk)
            // 240 bytes: too long for a folder made now, and installed under its whole name before.
            val title = "転".repeat(80)
            val installed = disk.createBookDirectory(title)
            SyncCorpus.writeEpub(installed, title, "First edition")
            val sidecars = BookSidecarDataSource()
            val metadata = BookMetadata("book-id", title, null, title, 0.0)
            sidecars.saveMetadata(installed, metadata)
            val staged = files.resolve("staged")
            SyncCorpus.writeEpub(staged, title, "Second edition")

            assertEquals(installed, source.installImportedEpub(staged, title).root)
            assertEquals("book-id", sidecars.loadMetadata(installed)?.id)
            assertEquals(listOf(title), files.resolve("Books").list().orEmpty().filterNot { it.startsWith(".") })
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun titlelessEpubUsesItsStoredImportTitleEvenAfterTheUserRenamesIt() = runBlocking {
        val files = Files.createTempDirectory("titleless-reimport").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk)
            val root = disk.createBookDirectory("Novel-1")
            SyncCorpus.writeEpub(root, "", "First edition")
            val sidecars = BookSidecarDataSource()
            val metadata = BookMetadata("book-id", "Novel", null, root.name, 0.0, renamedTitle = "My shelf title")
            sidecars.saveMetadata(root, metadata)
            val staged = files.resolve("staged")
            SyncCorpus.writeEpub(staged, "", "Second edition")

            assertEquals(root, source.installImportedEpub(staged, "Novel").root)
            val saved = sidecars.loadMetadata(root)!!
            // Everything else about the book stays; its date says that the user chose it again.
            assertEquals(metadata, saved.copy(importedAt = null, syncId = null))
            assertNotNull(saved.importedAt)
            assertTrue(root.resolve("OEBPS/chapter.xhtml").readText().contains("Second edition"))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun theSameFileIsOneBookAndAFolderWhoseIdentityIsTakenIsSkipped() = runBlocking {
        val files = Files.createTempDirectory("epub-identity").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk)
            val sidecars = BookSidecarDataSource()
            // Installed by sync from a device that published the title as "Novel".
            val synced = disk.createBookDirectory("http-sync-1")
            SyncCorpus.writeEpub(synced, "Novel", "First edition")
            sidecars.saveMetadata(synced, BookMetadata("id", "Novel", null, synced.name, 0.0, syncId = "novel"))
            synced.resolve("bookmark.json").writeText("My bookmark")

            suspend fun install(text: String): BookImport {
                val staged = files.resolve("staged").apply { deleteRecursively() }
                SyncCorpus.writeEpub(staged, "Novel", text)
                return source.installImportedEpub(staged, "Novel", coverHref = "OEBPS/images/cover.jpg")
            }

            assertEquals(BookImport(synced.canonicalFile, alreadyInstalled = true), install("First edition"))
            val second = install("Second edition")
            assertFalse(second.alreadyInstalled)
            // "Novel" is free as a folder, but its identity is the synced book's.
            assertEquals("Novel-1", second.root.name)
            val metadata = sidecars.loadMetadata(second.root)!!
            assertEquals("Novel-1", metadata.folder)
            assertEquals("Books/Novel-1/cover.jpg", metadata.cover)
            assertTrue(second.root.resolve("cover.jpg").isFile)
            assertTrue(syncIdForMetadata(metadata) != "novel")
            // The copied cover is ours, so the same file is still recognized, by either copy.
            assertEquals(second.copy(alreadyInstalled = true), install("Second edition"))
            assertEquals(BookImport(synced.canonicalFile, alreadyInstalled = true), install("First edition"))
            assertEquals("My bookmark", synced.resolve("bookmark.json").readText())
            assertEquals(2, disk.loadAllBooks().size)
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun theSameMangaIsOneBookAndOtherScansOrTextAreAnotherVolume() = runBlocking {
        val files = Files.createTempDirectory("manga-identity").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk)
            suspend fun install(page: String, line: String): BookImport {
                val assembled = files.resolve("ImportTemp/one").apply { deleteRecursively() }
                assembled.resolve("images").mkdirs()
                assembled.resolve("images/1.jpg").writeText(page)
                assembled.resolve(MOKURO_SIDECAR_FILE).writeText(
                    """{"volume":"Volume","pages":[{"img_path":"images/1.jpg","img_width":10,"img_height":10,"blocks":[{"box":[0,0,5,5],"font_size":4,"lines":["$line"]}]}]}""",
                )
                return source.installAssembledManga(assembled, "Volume")
            }
            val first = install("scan", "text")
            first.root.resolve("bookmark.json").writeText("My bookmark")
            assertEquals(first.copy(alreadyInstalled = true), install("scan", "text"))
            val otherScans = install("SCAN", "text")
            val otherText = install("scan", "TEXT")
            assertEquals(listOf("Volume", "Volume-1", "Volume-2"), listOf(first, otherScans, otherText).map { it.root.name })
            assertEquals("My bookmark", first.root.resolve("bookmark.json").readText())
            val sidecars = BookSidecarDataSource()
            assertEquals(3, disk.loadAllBooks().mapNotNull { sidecars.loadMetadata(it)?.syncId }.toSet().size)
            assertEquals("Books/Volume-1/1.jpg", sidecars.loadMetadata(otherScans.root)!!.cover)
            assertEquals(1, sidecars.loadBookInfo(otherScans.root)!!.characterCount)
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun severalImportsOfOneFileAtTheSameTimeGiveOneBook() = runBlocking {
        val files = Files.createTempDirectory("import-twice").toFile()
        try {
            val source = BookImportDataSource(files, BookFileDataSource(files))
            val books = (0 until 4).map {
                val staged = files.resolve("ImportTemp/$it")
                SyncCorpus.writeEpub(staged, "Plain Title", "text")
                async(Dispatchers.IO) { source.installImportedEpub(staged, "Plain Title") }
            }.awaitAll()
            assertEquals(setOf("Plain Title"), books.map { it.root.name }.toSet())
            assertEquals(1, books.count { !it.alreadyInstalled })
        } finally {
            files.deleteRecursively()
        }
    }

    /** Sync applies another device's deletion while the user imports the same file again. */
    @Test
    fun aBookDeletedAtAnyPointOfItsReimportIsThereAfterwards() = runBlocking {
        for (step in 1..12) {
            val files = Files.createTempDirectory("deleted-reimport").toFile()
            try {
                val disk = BookFileDataSource(files)
                fun staged() = files.resolve("ImportTemp/$step").also { SyncCorpus.writeEpub(it, "Novel", "Text") }
                val first = BookImportDataSource(files, disk).installImportedEpub(staged(), "Novel").root
                var steps = 0
                val deleting = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        if (++steps == step) check(first.renameTo(files.resolve("deleted")))
                        block.run()
                    }
                }
                val source = BookImportDataSource(files, disk, sidecarDataSource = BookSidecarDataSource(deleting))
                val again = source.installImportedEpub(staged(), "Novel")
                if (steps < step) break // Every step before this one was tried.
                assertTrue("step $step", again.root.resolve("OEBPS/chapter.xhtml").isFile)
                assertEquals("step $step", "Novel", BookSidecarDataSource().loadMetadata(again.root)!!.title)
                assertEquals("step $step", listOf(again.root), disk.loadAllBooks().map { it.canonicalFile })
            } finally {
                files.deleteRecursively()
            }
        }
    }

    /** A shelf that read the new folder before its record took the book for an untitled one. */
    @Test
    fun aReplacedBookIsNeverSeenWithoutItsRecord() = runBlocking {
        val files = Files.createTempDirectory("replaced-record").toFile()
        try {
            val codec = moe.antimony.hoshi.features.sync.http.HttpSyncPayloadCodec()
            val books = List(150) { index ->
                files.resolve("Books/$index").also {
                    SyncCorpus.writeEpub(it, "Novel $index", "Old")
                    it.resolve("metadata.json").writeText("record")
                }
            }
            val current = java.util.concurrent.atomic.AtomicReference(books.first())
            val withoutRecord = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val shelf = launch(Dispatchers.IO) {
                while (isActive) {
                    val root = current.get()
                    val names = root.list().orEmpty()
                    if ("new.txt" in names && "metadata.json" !in names) withoutRecord += root.name
                }
            }
            withContext(Dispatchers.IO) {
                for (book in books) {
                    current.set(book)
                    val staged = files.resolve("staged").also { SyncCorpus.writeEpub(it, "Novel", "New") }
                    staged.resolve("new.txt").writeText("new")
                    codec.installReplacement(book, staged, codec.computePayloadContentSha(staged))
                    assertEquals("record", book.resolve("metadata.json").readText())
                }
            }
            shelf.cancelAndJoin()
            assertEquals(emptySet<String>(), withoutRecord.toSet())
        } finally {
            files.deleteRecursively()
        }
    }

    /** Whatever stops an import, the shelf never shows a book without its record. */
    @Test
    fun anImportStoppedBeforeItsRecordIsWrittenLeavesNothingOnTheShelf() = runBlocking {
        val files = Files.createTempDirectory("stopped-import").toFile()
        try {
            val disk = BookFileDataSource(files)
            val source = BookImportDataSource(files, disk, clock = object : BookClock {
                override fun currentAppleReferenceDateSeconds(): Double = error("stopped")
            })
            val staged = files.resolve("ImportTemp/one")
            SyncCorpus.writeEpub(staged, "Novel", "Text")
            assertTrue(runCatching { source.installImportedEpub(staged, "Novel") }.isFailure)
            assertEquals(emptyList<File>(), disk.loadAllBooks())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun aDamagedRecordIsSetAsideAndOneThatCannotBeReadIsNeverReplaced() = runBlocking {
        val files = Files.createTempDirectory("damaged-record").toFile()
        try {
            val repository = BookRepository(files)
            val damaged = repository.createBookDirectory("Damaged")
            SyncCorpus.writeEpub(damaged, "Damaged", "Text")
            damaged.resolve("metadata.json").writeText("""{"id":"x","syncId":"kept_""")
            val locked = repository.createBookDirectory("Locked")
            val record = locked.resolve("metadata.json").apply { writeText("""{"id":"y"}""") }
            check(record.setReadable(false))

            assertEquals(setOf("Damaged", "Locked"), repository.loadBookEntries().map { it.root.name }.toSet())

            val aside = repository.booksDirectory.resolve(".unreadable").listFiles()!!.single()
            assertEquals("""{"id":"x","syncId":"kept_""", aside.readText())
            assertNotNull(repository.loadMetadata(damaged))
            record.setReadable(true)
            assertEquals("""{"id":"y"}""", record.readText())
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
