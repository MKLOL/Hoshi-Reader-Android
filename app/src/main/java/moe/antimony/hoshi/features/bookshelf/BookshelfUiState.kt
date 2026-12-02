package moe.antimony.hoshi.features.bookshelf

import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.ui.UiText

data class OpenReaderRequest(
    val bookId: String,
    val contentType: ContentType,
)

data class BookshelfUiState(
    val bookEntries: List<BookEntry> = emptyList(),
    val remoteActivity: Map<String, Double> = emptyMap(),
    val bookProgressById: Map<String, Double> = emptyMap(),
    val coverSourcesById: Map<String, BookCoverSource> = emptyMap(),
    val pretranslatedBookIds: Set<String> = emptySet(),
    val shelves: List<BookShelf> = emptyList(),
    val sections: List<BookshelfSectionModel> = emptyList(),
    val sortOption: BookSortOption = BookSortOption.Recent,
    val showReading: Boolean = false,
    val isSelecting: Boolean = false,
    val selectedBookIds: Set<String> = emptySet(),
    val shelfExpansionState: Map<String, Boolean> = emptyMap(),
    val sasayakiEnabled: Boolean = false,
    val hasLoadedBooks: Boolean = false,
    val isLoading: Boolean = false,
    val blockingProgressMessage: UiText? = null,
    val statusMessage: UiText? = null,
    val errorMessage: UiText? = null,
    val openReaderRequest: OpenReaderRequest? = null,
)

data class BookCoverSource(
    val path: String,
    val cacheKey: String,
)

data class BookshelfLoadResult(
    val entries: List<BookEntry>,
    val progressById: Map<String, Double>,
    val coverSourcesById: Map<String, BookCoverSource>,
    val shelves: List<BookShelf>,
    val settings: BookshelfSettings,
)
