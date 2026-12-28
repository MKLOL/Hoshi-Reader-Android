package moe.antimony.hoshi.features.bookshelf

import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookInfo
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.importing.ImportFileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MainShellUiTest {
    @Test
    fun mainNavigationKeepsExtraNextToSettings() {
        val tabs = visibleMainTabs(videoPlayer = true)
        assertEquals(listOf(MainTab.Books, MainTab.Video, MainTab.Extra, MainTab.Settings), tabs)
        assertEquals(
            listOf(R.string.main_tab_books, R.string.main_tab_video, R.string.main_tab_extra, R.string.main_tab_settings),
            tabs.map { it.labelRes },
        )
    }

    @Test
    fun theEditionWithoutVideoHasNoVideoTab() {
        val tabs = visibleMainTabs(videoPlayer = false)
        assertEquals(listOf(MainTab.Books, MainTab.Extra, MainTab.Settings), tabs)
        assertEquals(listOf(R.string.main_tab_books, R.string.main_tab_extra, R.string.main_tab_settings),
            tabs.map { it.labelRes })
    }

    @Test
    fun defaultTabsFollowTheInstalledEdition() {
        assertEquals(visibleMainTabs(videoPlayer = BuildConfig.VIDEO_PLAYER), visibleMainTabs())
    }

    @Test
    fun extraListsTheRemainingDestinationsInOrder() {
        assertEquals(listOf(MainTab.News, MainTab.Podcasts, MainTab.Dictionary, MainTab.Web), extraTabs())
        assertEquals(
            listOf(R.string.main_tab_news, R.string.main_tab_podcasts, R.string.main_tab_dictionary, R.string.main_tab_web),
            extraTabs().map { it.labelRes },
        )
        assertEquals(MainTab.entries.toSet(), (visibleMainTabs(videoPlayer = true) + extraTabs()).toSet())
        assertEquals(MainTab.entries.toSet() - MainTab.Video, (visibleMainTabs(videoPlayer = false) + extraTabs()).toSet())
    }

    @Test
    fun settingsGroupsExposeDualFormatTopLevelEntries() {
        val groups = settingsGroups()

        assertEquals(
            listOf(
                R.string.settings_manga,
                R.string.settings_epub,
                R.string.settings_app_and_reading,
                R.string.settings_popup_cards,
            ),
            groups.first().map { it.labelRes },
        )
        assertEquals(
            listOf(
                SettingsDestination.Manga,
                SettingsDestination.Epub,
                SettingsDestination.AppAndReading,
                SettingsDestination.PopupCards,
            ),
            groups.first().map { it.destination },
        )
        assertEquals(
            listOf(
                R.string.settings_dictionaries,
                R.string.settings_anki,
                R.string.settings_chatgpt,
                R.string.settings_statistics,
                R.string.settings_advanced,
            ),
            groups[1].map { it.labelRes },
        )
        assertEquals(
            listOf(R.string.settings_report_issue, R.string.settings_diagnostics, R.string.settings_about),
            groups.last().map { it.labelRes },
        )
        assertEquals(SettingsDestination.entries.toSet(), groups.flatten().map { it.destination }.toSet())
        assertEquals(SettingsDestination.entries.size, groups.flatten().size)
    }

    @Test
    fun bookshelfFilePickerAcceptsEpubAndMokuroArchives() {
        val mimeTypes = bookshelfFileImportMimeTypes().toSet()

        assertTrue(ImportFileType.Epub.mimeTypes.all { it in mimeTypes })
        assertTrue(ImportFileType.Mokuro.mimeTypes.all { it in mimeTypes })
        assertEquals(mimeTypes.size, bookshelfFileImportMimeTypes().size)
    }

    @Test
    fun importedBooksAreDisplayedInUnshelvedSection() {
        val entries = listOf(
            BookEntry(
                root = File("book-a"),
                metadata = BookMetadata(
                    id = "a",
                    title = "屍人荘の殺人",
                    cover = null,
                    folder = "book-a",
                    lastAccess = 1.0,
                ),
            ),
        )

        val sections = bookshelfSections(entries)

        assertEquals(1, sections.size)
        assertEquals("Unshelved", sections.single().title)
        assertEquals(entries, sections.single().books)
    }

    @Test
    fun bookshelfSectionsMatchIosShelvesReadingAndUnshelvedOrder() {
        val unread = bookEntry(id = "unread", title = "Unread", lastAccess = 3.0)
        val reading = bookEntry(id = "reading", title = "Reading", lastAccess = 2.0)
        val shelved = bookEntry(id = "shelved", title = "Shelved", lastAccess = 1.0)
        val entries = listOf(unread, reading, shelved)

        val sections = bookshelfSections(
            entries = entries,
            shelves = listOf(
                BookShelf(name = "Manga", bookIds = listOf("shelved", "missing")),
            ),
            progressById = mapOf(
                "unread" to 0.0,
                "reading" to 0.5,
                "shelved" to 1.0,
            ),
            showReading = true,
            sortOption = BookSortOption.Recent,
        )

        assertEquals(listOf("Reading", "Manga", "Unshelved"), sections.map { it.title })
        assertEquals(true, sections[0].isReading)
        assertTrue(sections[0].isCollapsible)
        assertEquals(listOf("reading"), sections[0].books.map { it.metadata.id })
        assertEquals(listOf("shelved"), sections[1].books.map { it.metadata.id })
        assertEquals(listOf("unread", "reading"), sections[2].books.map { it.metadata.id })
    }

    @Test
    fun virtualReadingShelfAndUserReadingShelfHaveDistinctLayoutKeys() {
        val reading = bookEntry(id = "reading", title = "Reading", lastAccess = 2.0)
        val shelved = bookEntry(id = "shelved", title = "Shelved", lastAccess = 1.0)

        val sections = bookshelfSections(
            entries = listOf(reading, shelved),
            shelves = listOf(BookShelf(name = "Reading", bookIds = listOf("shelved"))),
            progressById = mapOf("reading" to 0.5),
            showReading = true,
            sortOption = BookSortOption.Recent,
        )

        assertEquals(listOf("Reading", "Reading", "Unshelved"), sections.map { it.title })
        assertEquals(sections.size, sections.map { it.layoutKey }.toSet().size)
        assertEquals("__reading__", sections[0].layoutKey)
        assertEquals("shelf:Reading", sections[1].layoutKey)
        assertEquals("unshelved", sections[2].layoutKey)
    }

    @Test
    fun bookshelfSectionsSortEachSectionByTitleWhenRequested() {
        val z = bookEntry(id = "z", title = "Zeta", lastAccess = 2.0)
        val a = bookEntry(id = "a", title = "Alpha", lastAccess = 1.0)

        val sections = bookshelfSections(
            entries = listOf(z, a),
            shelves = emptyList(),
            progressById = emptyMap(),
            showReading = false,
            sortOption = BookSortOption.Title,
        )

        assertEquals(listOf("a", "z"), sections.single().books.map { it.metadata.id })
    }

    @Test
    fun bookshelfSectionsSortEachSectionByRenamedDisplayTitleWhenRequested() {
        val originalA = bookEntry(id = "original-a", title = "Alpha", lastAccess = 1.0)
        val renamedToZ = bookEntry(id = "renamed", title = "Beta", lastAccess = 2.0, renamedTitle = "Zeta")

        val sections = bookshelfSections(
            entries = listOf(renamedToZ, originalA),
            shelves = emptyList(),
            progressById = emptyMap(),
            showReading = false,
            sortOption = BookSortOption.Title,
        )

        assertEquals(listOf("original-a", "renamed"), sections.single().books.map { it.metadata.id })
    }

    @Test
    fun compactWindowsUseBottomNavigationAndTwoBookColumns() {
        val spec = MainShellLayoutSpec.forWidthDp(360)

        assertEquals(MainShellNavigationLayout.BottomBar, spec.navigationLayout)
        assertEquals(64, spec.compactNavigationHeightDp)
        assertEquals(16, spec.pageHorizontalPaddingDp)
        assertEquals(2, spec.bookGridColumns(contentWidthDp = 360))
        assertEquals(4, spec.collapsedShelfPreviewColumns(contentWidthDp = 360))
        assertTrue(spec.collapsedShelfPreviewCoverWidthDp(contentWidthDp = 360) > 64)
        assertTrue(spec.collapsedShelfPreviewColumns(contentWidthDp = 360) > spec.bookGridColumns(contentWidthDp = 360))
    }

    @Test
    fun landscapeWindowsShowMoreCollapsedShelfPreviews() {
        val spec = MainShellLayoutSpec.forWidthDp(800)
        val contentWidth = spec.constrainedContentWidthDp(800)

        assertEquals(MainShellNavigationLayout.NavigationRail, spec.navigationLayout)
        assertTrue(spec.collapsedShelfPreviewColumns(contentWidth) > 4)
        assertTrue(spec.collapsedShelfPreviewCoverWidthDp(contentWidth) >= CollapsedShelfCoverTargetWidthDp)
    }

    @Test
    fun bookshelfHeaderUsesCompactMaterialTypography() {
        val spec = MainShellLayoutSpec.forWidthDp(360)

        assertEquals(MainShellTextStyle.TitleLarge, spec.shelfTitleTextStyle)
        assertEquals(MainShellFontWeight.SemiBold, spec.shelfTitleFontWeight)
        assertEquals(MainShellTextStyle.TitleMedium, spec.shelfCountTextStyle)
        assertEquals(0, spec.shelfHeaderVerticalPaddingDp)
        assertEquals(0, spec.bookGridTopPaddingDp)
        assertEquals(12, spec.bookGridVerticalSpacingDp)
        assertEquals(0, spec.bookGridBottomPaddingDp)
        assertEquals(MainShellTextStyle.BodyLarge, spec.bookTitleTextStyle)
        assertEquals(MainShellFontWeight.Normal, spec.bookTitleFontWeight)
    }

    @Test
    fun mediumWindowsUseNavigationRailAndConstrainedBookGrid() {
        val spec = MainShellLayoutSpec.forWidthDp(700)

        assertEquals(MainShellNavigationLayout.NavigationRail, spec.navigationLayout)
        assertEquals(640, spec.contentMaxWidthDp)
        assertEquals(3, spec.bookGridColumns(contentWidthDp = 640))
    }

    @Test
    fun expandedWindowsUseNavigationRailAndCapBookGridColumns() {
        val spec = MainShellLayoutSpec.forWidthDp(1200)

        assertEquals(MainShellNavigationLayout.NavigationRail, spec.navigationLayout)
        assertEquals(1040, spec.contentMaxWidthDp)
        assertEquals(5, spec.bookGridColumns(contentWidthDp = 1040))
    }

    @Test
    fun coverDecodeSampleSizeKeepsCoversNearTargetSize() {
        assertEquals(1, coverDecodeSampleSize(width = 600, height = 800, maxDimensionPx = 768))
        assertEquals(2, coverDecodeSampleSize(width = 1200, height = 1800, maxDimensionPx = 768))
        assertEquals(4, coverDecodeSampleSize(width = 2400, height = 3600, maxDimensionPx = 768))
    }

    @Test
    fun coverThumbnailSizeScalesLongestEdgeToTargetWithoutUpscaling() {
        assertEquals(CoverThumbnailSize(width = 576, height = 768), coverThumbnailSize(600, 800, 768))
        assertEquals(CoverThumbnailSize(width = 512, height = 768), coverThumbnailSize(1200, 1800, 768))
        assertEquals(CoverThumbnailSize(width = 300, height = 400), coverThumbnailSize(300, 400, 768))
    }

    @Test
    fun bookProgressIsLoadedOnceForShelfEntries() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-bookshelf-progress").toFile()
        try {
            val repository = BookRepository(filesDir)
            val root = File(filesDir, "Books/book-a").also { it.mkdirs() }
            repository.saveBookInfo(root, BookInfo(characterCount = 200, chapterInfo = emptyMap()))
            repository.saveBookmark(
                root,
                Bookmark(
                    chapterIndex = 0,
                    progress = 0.0,
                    characterCount = 50,
                ),
            )
            val id = java.util.UUID.randomUUID().toString()
            repository.saveMetadata(root, BookMetadata(id, "Book A", cover = null, folder = root.name, lastAccess = 1.0))
            val shelf = loadBookshelfResult(repository, BookSortOption.Recent, BookshelfSettings())
            assertEquals(0.25, shelf.progressById.getValue(id), 0.0001)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun bookshelfProgressShowsCompletedBooksAsRead() {
        assertFalse(isBookCompleted(progress = 0.998))
        assertTrue(isBookCompleted(progress = 0.999))
        assertTrue(isBookCompleted(progress = 1.0))
        assertEquals("99.8%", bookshelfProgressText(progress = 0.998))
        assertEquals("100.0%", bookshelfProgressText(progress = 0.999))
        assertEquals("100.0%", bookshelfProgressText(progress = 1.0))
    }

    private fun bookEntry(
        id: String,
        title: String,
        lastAccess: Double,
        renamedTitle: String? = null,
    ): BookEntry =
        BookEntry(
            root = File(id),
            metadata = BookMetadata(
                id = id,
                title = title,
                renamedTitle = renamedTitle,
                cover = null,
                folder = id,
                lastAccess = lastAccess,
            ),
        )
}
