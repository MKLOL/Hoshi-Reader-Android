package moe.antimony.hoshi.features.bookshelf

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotSame
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import moe.antimony.hoshi.features.sync.StatisticsSyncMode
import moe.antimony.hoshi.features.sync.SyncDirection
import moe.antimony.hoshi.features.sync.SyncResult
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.ui.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BookshelfViewModelTest {
    @Test
    fun rebuildingTheDictionaryFromTheShelfRunsOffTheUiThread() = runBlocking {
        val caller = Thread.currentThread()
        val worker = CompletableDeferred<Thread>()
        val repository = object : BookshelfRepository by FakeBookshelfRepository() {
            override suspend fun rebuildLookupQuery() {
                worker.complete(Thread.currentThread())
            }
        }
        BookshelfViewModel(repository, this).rebuildLookupQuery()
        assertNotSame(caller, withTimeout(5_000) { worker.await() })
    }

    @Test
    fun refreshedTranslationAvailabilityReplacesBadgesInUiState() {
        val repository = FakeBookshelfRepository(entries = listOf(bookEntry("book-a"), bookEntry("book-b")))
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()
        assertTrue(viewModel.uiState.value.pretranslatedBookIds.isEmpty())

        repository.pretranslatedBookIds = setOf("book-a")
        viewModel.reloadBookEntries()
        assertEquals(setOf("book-a"), viewModel.uiState.value.pretranslatedBookIds)
        repository.pretranslatedBookIds = setOf("book-b")
        viewModel.reloadBookEntries()
        assertEquals(setOf("book-b"), viewModel.uiState.value.pretranslatedBookIds)
    }

    @Test
    fun aShelfThatCannotLoadAtStartSaysSoAndLaterKeepsWhatItShowed() {
        val books = FakeBookshelfRepository(entries = listOf(bookEntry("book-a")))
        var full = true
        val repository = object : BookshelfRepository by books {
            override suspend fun loadBooks(sortOption: BookSortOption): BookshelfLoadResult =
                if (full) throw java.io.IOException("No space left on device") else books.loadBooks(sortOption)
        }
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.reloadBookEntries()
        assertEquals(UiText.Resource(R.string.bookshelf_load_failed), viewModel.uiState.value.errorMessage)
        viewModel.consumeErrorMessage()

        full = false
        viewModel.reloadBookEntries()
        full = true
        viewModel.reloadBookEntries()
        assertNull(viewModel.uiState.value.errorMessage)
        assertEquals(listOf("book-a"), viewModel.uiState.value.bookEntries.map { it.metadata.id })
    }

    @Test
    fun theShelfAppearsBeforeTranslationSidecarsFinishLoading() {
        val gate = CompletableDeferred<Unit>()
        val entries = listOf(bookEntry("book-a"), bookEntry("book-b"))
        val repository = FakeBookshelfRepository(
            entries = entries,
            pretranslatedBookIds = setOf("book-a"),
            pretranslationGate = gate,
        )
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.reloadBookEntries()
        assertTrue(viewModel.uiState.value.hasLoadedBooks)
        assertEquals(entries, viewModel.uiState.value.bookEntries)
        assertTrue(viewModel.uiState.value.pretranslatedBookIds.isEmpty())

        gate.complete(Unit)
        assertEquals(setOf("book-a"), viewModel.uiState.value.pretranslatedBookIds)
    }

    @Test
    fun badgesFromAnOlderShelfNeverReplaceANewerOne() {
        val slow = CompletableDeferred<Unit>()
        val repository = FakeBookshelfRepository(
            entries = listOf(bookEntry("book-a"), bookEntry("book-b")),
            pretranslatedBookIds = setOf("book-a", "book-b"),
            pretranslationGate = slow,
        )
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()

        // book-b is deleted before the first badge scan finishes.
        repository.entries = listOf(bookEntry("book-a"))
        repository.pretranslatedBookIds = setOf("book-a")
        repository.pretranslationGate = null
        viewModel.reloadBookEntries()
        assertEquals(setOf("book-a"), viewModel.uiState.value.pretranslatedBookIds)

        slow.complete(Unit)
        assertEquals(setOf("book-a"), viewModel.uiState.value.pretranslatedBookIds)
        assertEquals(listOf("book-a"), viewModel.uiState.value.bookEntries.map { it.metadata.id })
    }

    @Test
    fun aBookThatStaysOnTheShelfKeepsItsBadgeWhileTheShelfReloads() {
        val repository = FakeBookshelfRepository(
            entries = listOf(bookEntry("book-a")),
            pretranslatedBookIds = setOf("book-a"),
        )
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()
        assertEquals(setOf("book-a"), viewModel.uiState.value.pretranslatedBookIds)

        repository.pretranslationGate = CompletableDeferred()
        viewModel.reloadBookEntries()
        assertEquals(setOf("book-a"), viewModel.uiState.value.pretranslatedBookIds)
    }

    @Test
    fun initialStateWaitsForFirstShelfLoadBeforeShowingEmptyBooks() {
        val viewModel = BookshelfViewModel(FakeBookshelfRepository(), testScope())

        assertFalse(viewModel.uiState.value.hasLoadedBooks)
    }

    @Test
    fun reloadBooksPublishesEntriesProgressAndSasayakiState() {
        val entry = bookEntry("book-a")
        val coverSource = BookCoverSource(
            path = "/tmp/book-a/cover.jpg",
            cacheKey = "/tmp/book-a/cover.jpg:10:20",
        )
        val repository = FakeBookshelfRepository(
            entries = listOf(entry),
            progressById = mapOf("book-a" to 0.25),
            coverSourcesById = mapOf("book-a" to coverSource),
            shelves = listOf(BookShelf("Manga", listOf("book-a"))),
            settings = BookshelfSettings(sortOption = BookSortOption.Title, showReading = true),
        )
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.reloadBookEntries()
        viewModel.setSasayakiEnabled(true)

        assertEquals(listOf(entry), viewModel.uiState.value.bookEntries)
        assertEquals(mapOf("book-a" to 0.25), viewModel.uiState.value.bookProgressById)
        assertEquals(mapOf("book-a" to coverSource), viewModel.uiState.value.coverSourcesById)
        assertEquals(listOf(BookShelf("Manga", listOf("book-a"))), viewModel.uiState.value.shelves)
        assertEquals(BookSortOption.Title, viewModel.uiState.value.sortOption)
        assertTrue(viewModel.uiState.value.showReading)
        assertTrue(viewModel.uiState.value.hasLoadedBooks)
        assertTrue(viewModel.uiState.value.sasayakiEnabled)
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.errorMessage.testString())
    }

    @Test
    fun changingSortOptionReloadsBooksWithThatOption() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.changeSort(BookSortOption.Title)

        assertEquals(BookSortOption.Title, viewModel.uiState.value.sortOption)
        assertEquals(listOf(BookSortOption.Title), repository.loadRequests)
    }

    @Test
    fun changingReadingShelfVisibilityPersistsAndRebuildsSections() {
        val repository = FakeBookshelfRepository(
            entries = listOf(bookEntry("book-a")),
            progressById = mapOf("book-a" to 0.5),
        )
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()

        viewModel.changeShowReading(true)

        assertEquals(listOf(true), repository.showReadingUpdates)
        assertTrue(viewModel.uiState.value.showReading)
        assertEquals(listOf("Reading", "Unshelved"), viewModel.uiState.value.sections.map { it.title })
    }

    @Test
    fun openingBookEmitsOpenReaderEventWithoutRefreshingShelf() {
        val entry = bookEntry("book-a")
        val repository = FakeBookshelfRepository(entries = listOf(entry), openBookId = "book-a")
        val viewModel = BookshelfViewModel(repository, testScope(), ioDispatcher = Dispatchers.Unconfined)

        viewModel.openBook(entry)

        assertEquals(
            OpenReaderRequest("book-a", ContentType.Epub),
            viewModel.uiState.value.openReaderRequest,
        )
        assertEquals(emptyList<BookEntry>(), viewModel.uiState.value.bookEntries)
        assertEquals(emptyList<BookSortOption>(), repository.loadRequests)
        assertFalse(viewModel.uiState.value.isLoading)

        viewModel.consumeOpenReaderEvent()

        assertNull(viewModel.uiState.value.openReaderRequest)
    }

    @Test
    fun openingMokuroBookCarriesContentTypeWithoutNavigationRediscovery() {
        val root = Files.createTempDirectory("hoshi-bookshelf-open-mokuro").toFile()
        root.resolve(MOKURO_SIDECAR_FILE).writeText("{}")
        val entry = bookEntry("manga-a", root)
        val viewModel = BookshelfViewModel(
            FakeBookshelfRepository(entries = listOf(entry), openBookId = "manga-a"),
            testScope(), ioDispatcher = Dispatchers.Unconfined,
        )

        viewModel.openBook(entry)

        assertEquals(
            OpenReaderRequest("manga-a", ContentType.Mokuro),
            viewModel.uiState.value.openReaderRequest,
        )
    }

    @Test
    fun importingBookRefreshesShelfWithoutOpeningReaderOnSuccess() {
        val repository = FakeBookshelfRepository(importBookId = "imported-book")
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            repository.importBookId
        }

        assertNull(viewModel.uiState.value.openReaderRequest)
        assertEquals(listOf(BookSortOption.Recent), repository.loadRequests)
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
        assertNull(viewModel.uiState.value.errorMessage.testString())
    }

    @Test
    fun importingBookShowsAndClearsBlockingProgressMessage() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())
        val continueImport = CompletableDeferred<Unit>()

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            continueImport.await()
            "imported-book"
        }

        assertEquals("Importing import.epub...", viewModel.uiState.value.blockingProgressMessage.testString())

        continueImport.complete(Unit)

        assertNull(viewModel.uiState.value.openReaderRequest)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
        assertFalse(viewModel.uiState.value.isLoading)
    }

    @Test
    fun importingBookReportsErrorAndAllowsRetryOnFailure() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            error("bad epub")
        }

        assertEquals("bad epub", viewModel.uiState.value.errorMessage.testString())
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            "retry-book"
        }

        assertNull(viewModel.uiState.value.openReaderRequest)
        assertNull(viewModel.uiState.value.errorMessage.testString())
    }

    @Test
    fun importingUnsupportedFileKeepsResourceBackedLocalizedError() {
        val viewModel = BookshelfViewModel(FakeBookshelfRepository(), testScope())

        viewModel.importBook(
            importKey = "content://books/not-a-book.pdf",
            displayName = "not-a-book.pdf",
        ) {
            throw ImportFileType.Epub.unsupportedFileError("not-a-book.pdf")
        }

        assertEquals(
            UiText.Resource(R.string.import_select_epub_book),
            viewModel.uiState.value.errorMessage,
        )
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage)
    }

    @Test
    fun duplicatePendingImportDoesNotLeaveBlockingProgressMessage() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())
        val continueImport = CompletableDeferred<Unit>()
        var importCount = 0

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            importCount += 1
            continueImport.await()
            "imported-book"
        }

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            importCount += 1
            "duplicate-book"
        }

        assertEquals(1, importCount)
        assertEquals("Importing import.epub...", viewModel.uiState.value.blockingProgressMessage.testString())

        continueImport.complete(Unit)

        assertNull(viewModel.uiState.value.openReaderRequest)
        assertEquals(1, importCount)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
    }

    @Test
    fun importingBooksProcessesEachItemWithCountProgressAndDoesNotOpenReader() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())
        val firstImport = CompletableDeferred<Unit>()
        val secondImport = CompletableDeferred<Unit>()
        val importedKeys = mutableListOf<String>()

        viewModel.importBooks(
            listOf(
                PendingBookImport(
                    importKey = "content://books/first.epub",
                    displayName = "first.epub",
                ) {
                    importedKeys += "content://books/first.epub"
                    firstImport.await()
                    "first-book"
                },
                PendingBookImport(
                    importKey = "content://books/second.epub",
                    displayName = "second.epub",
                ) {
                    importedKeys += "content://books/second.epub"
                    secondImport.await()
                    "second-book"
                },
            ),
        )

        assertEquals("Importing 1 / 2...", viewModel.uiState.value.blockingProgressMessage.testString())
        assertEquals(listOf("content://books/first.epub"), importedKeys)

        firstImport.complete(Unit)

        assertEquals("Importing 2 / 2...", viewModel.uiState.value.blockingProgressMessage.testString())
        assertEquals(
            listOf("content://books/first.epub", "content://books/second.epub"),
            importedKeys,
        )

        secondImport.complete(Unit)

        assertNull(viewModel.uiState.value.openReaderRequest)
        assertEquals(listOf(BookSortOption.Recent), repository.loadRequests)
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
        assertNull(viewModel.uiState.value.errorMessage.testString())
    }

    @Test
    fun importingBooksContinuesAfterItemFailureAndReportsFailedNames() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())
        val importedKeys = mutableListOf<String>()

        viewModel.importBooks(
            listOf(
                PendingBookImport(
                    importKey = "content://books/bad.epub",
                    displayName = "bad.epub",
                ) {
                    importedKeys += "bad"
                    error("bad epub")
                },
                PendingBookImport(
                    importKey = "content://books/good.epub",
                    displayName = "good.epub",
                ) {
                    importedKeys += "good"
                    "good-book"
                },
            ),
        )

        assertEquals(listOf("bad", "good"), importedKeys)
        assertEquals("Failed to import:\nbad.epub", viewModel.uiState.value.errorMessage.testString())
        assertNull(viewModel.uiState.value.openReaderRequest)
        assertEquals(listOf(BookSortOption.Recent), repository.loadRequests)
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
    }

    @Test
    fun importingBookFolderReportsErrorWhenNoEpubFilesAreFound() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.importBookFolder {
            emptyList()
        }

        assertEquals("No EPUB files found.", viewModel.uiState.value.errorMessage.testString())
        assertEquals(emptyList<BookSortOption>(), repository.loadRequests)
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
    }

    @Test
    fun importingSingleBookFolderKeepsBlockingProgressUntilImportCompletes() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())
        val importStarted = CompletableDeferred<Unit>()
        val continueImport = CompletableDeferred<Unit>()

        viewModel.importBookFolder {
            listOf(
                PendingBookImport(
                    importKey = "content://books/folder/only.epub",
                    displayName = "Series/only.epub",
                ) {
                    importStarted.complete(Unit)
                    continueImport.await()
                    "only-book"
                },
            )
        }

        assertTrue(importStarted.isCompleted)
        assertTrue(viewModel.uiState.value.isLoading)
        assertEquals(
            "Importing Series/only.epub...",
            viewModel.uiState.value.blockingProgressMessage.testString(),
        )

        continueImport.complete(Unit)

        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage)
        assertEquals(listOf(BookSortOption.Recent), repository.loadRequests)
    }

    @Test
    fun importingBookFolderScansThenUsesBatchImportFlow() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())
        val importedKeys = mutableListOf<String>()

        viewModel.importBookFolder {
            listOf(
                PendingBookImport(
                    importKey = "content://books/folder/first.epub",
                    displayName = "Series/first.epub",
                ) {
                    importedKeys += "first"
                    "first-book"
                },
                PendingBookImport(
                    importKey = "content://books/folder/second.epub",
                    displayName = "Series/second.epub",
                ) {
                    importedKeys += "second"
                    "second-book"
                },
            )
        }

        assertEquals(listOf("first", "second"), importedKeys)
        assertEquals(listOf(BookSortOption.Recent), repository.loadRequests)
        assertFalse(viewModel.uiState.value.isLoading)
        assertNull(viewModel.uiState.value.blockingProgressMessage.testString())
        assertNull(viewModel.uiState.value.errorMessage.testString())
    }

    @Test
    fun deleteBookReloadsBooksAfterRepositoryDeletion() {
        val entry = bookEntry("book-a")
        val repository = FakeBookshelfRepository(entries = emptyList())
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.deleteBook(entry)

        assertEquals(listOf(entry), repository.deletedEntries)
        assertEquals(emptyList<BookEntry>(), viewModel.uiState.value.bookEntries)
    }

    @Test
    fun bulkDeletePassesTheOriginalEntriesForVerificationAfterARefresh() {
        val first = bookEntry("first")
        val second = bookEntry("second")
        val repository = FakeBookshelfRepository(entries = listOf(first, second, bookEntry("other")))
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()
        viewModel.startSelecting()
        viewModel.toggleSelectedBook(first)
        viewModel.toggleSelectedBook(second)
        val candidates = viewModel.selectedBooksForDeletion()

        val replacement = first.copy(metadata = first.metadata.copy(importedAt = "2026-01-02T00:00:00Z"))
        repository.entries = listOf(replacement, second)
        viewModel.reloadBookEntries()
        assertEquals(replacement, viewModel.uiState.value.bookEntries.first())
        viewModel.deleteSelectedBooks(candidates)

        // The repository compares these stamps with the installed copies before removal.
        assertEquals(listOf(first, second), repository.deletedEntries)
    }

    @Test
    fun reopeningBulkDeleteUsesTheLatestCopiesOfTheSelectedBooks() {
        val first = bookEntry("first")
        val repository = FakeBookshelfRepository(entries = listOf(first))
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()
        viewModel.startSelecting()
        viewModel.toggleSelectedBook(first)
        assertEquals(listOf(first), viewModel.selectedBooksForDeletion())

        val replacement = first.copy(metadata = first.metadata.copy(importedAt = "2026-01-02T00:00:00Z"))
        repository.entries = listOf(replacement)
        viewModel.reloadBookEntries()
        viewModel.deleteSelectedBooks(viewModel.selectedBooksForDeletion())

        assertEquals(listOf(replacement), repository.deletedEntries)
        assertFalse(viewModel.uiState.value.isSelecting)
    }

    @Test
    fun selectionModeTogglesBooksAndBatchMovesSelectionToShelf() {
        val first = bookEntry("book-a")
        val second = bookEntry("book-b")
        val repository = FakeBookshelfRepository(entries = listOf(first, second))
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()

        viewModel.startSelecting()
        viewModel.toggleSelectedBook(first)
        viewModel.toggleSelectedBook(second)
        viewModel.moveSelectedBooks("Manga")

        assertEquals(listOf(setOf("book-a", "book-b") to "Manga"), repository.movedBooks)
        assertFalse(viewModel.uiState.value.isSelecting)
        assertEquals(emptySet<String>(), viewModel.uiState.value.selectedBookIds)
    }

    @Test
    fun createDeleteAndMoveShelfDelegateToRepositoryAndReload() {
        val repository = FakeBookshelfRepository()
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.createShelf("Manga")
        viewModel.deleteShelf("Manga")
        viewModel.moveShelf(fromIndex = 1, toIndex = 0)

        assertEquals(listOf("Manga"), repository.createdShelves)
        assertEquals(listOf("Manga"), repository.deletedShelves)
        assertEquals(listOf(1 to 0), repository.movedShelves)
        assertEquals(listOf(BookSortOption.Recent, BookSortOption.Recent, BookSortOption.Recent), repository.loadRequests)
    }

    @Test
    fun markReadWritesCompletedBookmarkThroughRepository() {
        val entry = bookEntry("book-a")
        val repository = FakeBookshelfRepository(entries = listOf(entry))
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.markRead(entry)

        assertEquals(listOf(entry), repository.markedReadEntries)
    }

    @Test
    fun renameBookTrimsTitlePersistsItAndReloadsShelf() {
        val entry = bookEntry("book-a")
        val repository = FakeBookshelfRepository(entries = listOf(entry))
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.renameBook(entry, "  Custom Title  ")

        assertEquals(listOf(entry to "Custom Title"), repository.renamedBooks)
        assertEquals(listOf(BookSortOption.Recent), repository.loadRequests)
    }

    @Test
    fun renameBookClearsCustomTitleWhenBlank() {
        val entry = bookEntry("book-a")
        val repository = FakeBookshelfRepository(entries = listOf(entry))
        val viewModel = BookshelfViewModel(repository, testScope())

        viewModel.renameBook(entry, "   ")

        assertEquals(listOf(entry to null), repository.renamedBooks)
    }

    @Test
    fun sasayakiEnabledCanBeDrivenByObservedSettingsState() {
        val viewModel = BookshelfViewModel(FakeBookshelfRepository(), testScope())

        viewModel.setSasayakiEnabled(true)

        assertTrue(viewModel.uiState.value.sasayakiEnabled)
    }

    @Test
    fun syncBookPublishesDismissibleSuccessFeedback() {
        val entry = bookEntry("book-a")
        val viewModel = BookshelfViewModel(
            FakeBookshelfRepository(entries = listOf(entry)),
            testScope(),
        )

        viewModel.syncBook(
            entry = entry,
            direction = SyncDirection.ExportToTtu,
            syncStats = false,
            statsSyncMode = StatisticsSyncMode.Merge,
            syncAudioBook = false,
        )

        assertEquals("book-a is already synced", viewModel.uiState.value.statusMessage.testString())

        viewModel.consumeStatusMessage()

        assertNull(viewModel.uiState.value.statusMessage.testString())
    }

    @Test
    fun errorFeedbackCanBeDismissedAfterFailure() {
        val viewModel = BookshelfViewModel(FakeBookshelfRepository(), testScope())

        viewModel.importBook(
            importKey = "content://books/import.epub",
            displayName = "import.epub",
        ) {
            error("bad epub")
        }

        assertEquals("bad epub", viewModel.uiState.value.errorMessage.testString())

        viewModel.consumeErrorMessage()

        assertNull(viewModel.uiState.value.errorMessage.testString())
    }

    @Test
    fun shelfExpansionStateStaysInMemoryAcrossReloads() {
        val viewModel = BookshelfViewModel(FakeBookshelfRepository(), testScope())

        viewModel.setShelfExpanded("__reading__", false)
        viewModel.setShelfExpanded("shelf:Manga", true)
        viewModel.reloadBookEntries()

        assertEquals(
            mapOf("__reading__" to false, "shelf:Manga" to true),
            viewModel.uiState.value.shelfExpansionState,
        )
    }

    @Test
    fun aShelfChangeThatCannotBeSavedSaysSoAndLeavesTheShelfUsable() {
        val entry = bookEntry("a")
        val repository = FakeBookshelfRepository(entries = listOf(entry))
        // An uncaught exception in this scope would end the app.
        val crashes = mutableListOf<Throwable>()
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.CoroutineExceptionHandler { _, error -> crashes += error })
        val viewModel = BookshelfViewModel(repository, scope)
        viewModel.reloadBookEntries()
        repository.fullDisk = true
        val changes = listOf<BookshelfViewModel.() -> Unit>(
            { deleteBook(entry) },
            { startSelecting(); toggleSelectedBook(entry); deleteSelectedBooks(selectedBooksForDeletion()) },
            { moveBook(entry, "Shelf") }, { moveSelectedBooks("Shelf") }, { createShelf("Shelf") }, { deleteShelf("Shelf") },
            { moveShelf(0, 1) }, { markRead(entry) }, { renameBook(entry, "New") }, { changeSort(BookSortOption.Title) },
            { changeShowReading(true) },
        )
        for ((index, change) in changes.withIndex()) {
            viewModel.consumeErrorMessage()
            viewModel.change()
            assertEquals("$index", "resource:${R.string.bookshelf_change_failed}:", viewModel.uiState.value.errorMessage.testString())
            assertEquals("$index", listOf(entry), viewModel.uiState.value.bookEntries)
        }
        assertEquals("the selection waits for another try", setOf("a"), viewModel.uiState.value.selectedBookIds)
        assertEquals(emptyList<Throwable>(), crashes)

        repository.fullDisk = false
        viewModel.deleteSelectedBooks(viewModel.selectedBooksForDeletion())
        assertNull(viewModel.uiState.value.errorMessage)
        assertEquals(listOf(entry), repository.deletedEntries)
    }

    /** Automatic sync adds and removes books while the shelf is only being looked at. */
    @Test
    fun theShelfOnScreenFollowsTheLibraryAndDisturbsNothingElse() = runBlocking {
        val repository = FakeBookshelfRepository(entries = listOf(bookEntry("a"), bookEntry("b"), bookEntry("c")))
        val viewModel = BookshelfViewModel(repository, testScope(), librarySettleMillis = 0)
        viewModel.reloadBookEntries()
        val following = launch(Dispatchers.Default) { viewModel.followLibrary() }
        viewModel.startSelecting()
        viewModel.toggleSelectedBook(bookEntry("a"))
        viewModel.toggleSelectedBook(bookEntry("b"))
        viewModel.setShelfExpanded("shelf", false)
        repository.fullDisk = true
        viewModel.createShelf("x") // leaves a message open

        repository.entries = listOf(bookEntry("new"), bookEntry("b"), bookEntry("c"))
        repository.libraryVersion.value += 1

        val shown = withTimeout(5_000) { viewModel.uiState.first { state -> state.bookEntries.any { it.metadata.id == "new" } } }
        following.cancel()
        assertEquals(listOf("new", "b", "c"), shown.bookEntries.map { it.metadata.id })
        assertTrue(shown.isSelecting)
        assertEquals("only the book that left is deselected", setOf("b"), shown.selectedBookIds)
        assertEquals(mapOf("shelf" to false), shown.shelfExpansionState)
        assertEquals("an open message stays", "resource:${R.string.bookshelf_change_failed}:", shown.errorMessage.testString())
        assertFalse(shown.isLoading)
    }

    /** An E-ink screen redraws for every new state, so a sync that changed nothing shown makes none. */
    @Test
    fun aLibrarySignalThatChangesNothingShownIsNotDrawn() = runBlocking {
        val repository = FakeBookshelfRepository(entries = listOf(bookEntry("a")), pretranslatedBookIds = setOf("a"))
        val viewModel = BookshelfViewModel(repository, testScope(), librarySettleMillis = 0)
        viewModel.reloadBookEntries()
        val states = java.util.concurrent.CopyOnWriteArrayList<BookshelfUiState>()
        val watching = launch(Dispatchers.Unconfined) { viewModel.uiState.collect(states::add) }
        val following = launch(Dispatchers.Default) { viewModel.followLibrary() }
        delay(100)
        assertEquals("the load the shelf starts with is not repeated", 1, repository.loadRequests.size)

        repository.entries = listOf(bookEntry("a")) // Read again, equal.
        repository.libraryVersion.value += 1
        withTimeout(5_000) { while (repository.loadRequests.size < 2) delay(10) }
        delay(100)
        assertEquals(1, states.size)

        // A change made on the shelf loads once itself; the signal it causes adds nothing.
        repository.onDelete = { repository.libraryVersion.value += 1 }
        viewModel.deleteBook(bookEntry("a"))
        delay(200)
        assertEquals(3, repository.loadRequests.size)
        following.cancel()
        watching.cancel()
    }

    @Test
    fun tappingABookThatHasGoneSaysSoAndTakesItOffTheShelf() {
        val repository = FakeBookshelfRepository(entries = listOf(bookEntry("gone"), bookEntry("here")))
        val viewModel = BookshelfViewModel(repository, testScope())
        viewModel.reloadBookEntries()
        repository.entries = listOf(bookEntry("here"))
        repository.openError = moe.antimony.hoshi.epub.BookUnavailableException()

        viewModel.openBook(bookEntry("gone"))

        val state = viewModel.uiState.value
        assertNull("no reader opens", state.openReaderRequest)
        assertEquals("resource:${R.string.bookshelf_book_unavailable}:", state.errorMessage.testString())
        assertEquals(listOf("here"), state.bookEntries.map { it.metadata.id })
    }

    private fun testScope(): CoroutineScope = CoroutineScope(Dispatchers.Unconfined)

    private fun bookEntry(id: String, root: File = File(id)): BookEntry =
        BookEntry(
            root = root,
            metadata = BookMetadata(
                id = id,
                title = id,
                cover = null,
                folder = id,
                lastAccess = 0.0,
            ),
        )

    internal class FakeBookshelfRepository(
        var entries: List<BookEntry> = emptyList(),
        var progressById: Map<String, Double> = emptyMap(),
        var openBookId: String = "book-a",
        var importBookId: String = "imported-book",
        var shelves: List<BookShelf> = emptyList(),
        var coverSourcesById: Map<String, BookCoverSource> = emptyMap(),
        var settings: BookshelfSettings = BookshelfSettings(),
        var pretranslatedBookIds: Set<String> = emptySet(),
        var pretranslationGate: CompletableDeferred<Unit>? = null,
    ) : BookshelfRepository {
        override val libraryVersion = MutableStateFlow(0L)
        val loadRequests = mutableListOf<BookSortOption>()
        val deletedEntries = mutableListOf<BookEntry>()
        val movedBooks = mutableListOf<Pair<Set<String>, String?>>()
        val createdShelves = mutableListOf<String>()
        val deletedShelves = mutableListOf<String>()
        val movedShelves = mutableListOf<Pair<Int, Int>>()
        val markedReadEntries = mutableListOf<BookEntry>()
        val showReadingUpdates = mutableListOf<Boolean>()
        val renamedBooks = mutableListOf<Pair<BookEntry, String?>>()

        /** Every change fails as on a full disk. */
        var fullDisk = false
        private fun write() {
            if (fullDisk) throw java.io.IOException("write failed: ENOSPC")
        }

        override suspend fun loadBooks(sortOption: BookSortOption): BookshelfLoadResult {
            loadRequests += sortOption
            return BookshelfLoadResult(entries, progressById, coverSourcesById, shelves, settings)
        }

        override suspend fun loadPretranslatedBookIds(entries: List<BookEntry>): Set<String> {
            // Answer from the files as they were when the scan started, as the real scan does.
            val ids = pretranslatedBookIds
            pretranslationGate?.await()
            return ids
        }

        var openError: Exception? = null
        var onDelete: () -> Unit = {}

        override suspend fun openBook(entry: BookEntry): String = openError?.let { throw it } ?: openBookId

        override suspend fun importBook(uri: android.net.Uri): String = importBookId

        override suspend fun importExtractedEpubDirectory(tempRoot: java.io.File, folderName: String): String = error("unused")

        override suspend fun importMokuroFolder(treeUri: android.net.Uri): String = importBookId

        override suspend fun deleteBook(entry: BookEntry) {
            write()
            deletedEntries += entry
            onDelete()
        }

        override suspend fun deleteBooks(entries: Collection<BookEntry>) {
            write()
            deletedEntries += entries
        }

        override suspend fun moveBooks(bookIds: Set<String>, shelfName: String?) {
            write()
            movedBooks += bookIds to shelfName
        }

        override suspend fun createShelf(name: String) {
            write()
            createdShelves += name
        }

        override suspend fun deleteShelf(name: String) {
            write()
            deletedShelves += name
        }

        override suspend fun moveShelf(fromIndex: Int, toIndex: Int) {
            write()
            movedShelves += fromIndex to toIndex
        }

        override suspend fun markRead(entry: BookEntry) {
            write()
            markedReadEntries += entry
        }

        override suspend fun renameBook(entry: BookEntry, title: String?) {
            write()
            renamedBooks += entry to title
        }

        override suspend fun changeSort(sortOption: BookSortOption) {
            write()
            settings = settings.copy(sortOption = sortOption)
        }

        override suspend fun changeShowReading(showReading: Boolean) {
            write()
            settings = settings.copy(showReading = showReading)
            showReadingUpdates += showReading
        }

        override suspend fun rebuildLookupQuery() = Unit

        override suspend fun syncBook(
            entry: BookEntry,
            direction: SyncDirection?,
            syncStats: Boolean,
            statsSyncMode: StatisticsSyncMode,
            syncAudioBook: Boolean,
        ): SyncResult = SyncResult.Synced(entry.metadata.title.orEmpty())
    }
}

private fun UiText?.testString(): String? =
    when (this) {
        null -> null
        is UiText.Literal -> value
        is UiText.Resource -> when (id) {
            R.string.bookshelf_importing_named_format -> "Importing ${args[0]}..."
            R.string.bookshelf_importing_progress_format -> "Importing ${args[0]} / ${args[1]}..."
            R.string.bookshelf_import_failed_list_format -> "Failed to import:\n${args[0]}"
            R.string.bookshelf_scanning_folder -> "Scanning folder..."
            R.string.bookshelf_no_epub_files_found -> "No EPUB files found."
            R.string.bookshelf_already_synced_format -> "${args[0]} is already synced"
            else -> "resource:$id:${args.joinToString()}"
        }
        is UiText.Plural -> "plural:$id:$quantity:${args.joinToString()}"
    }
