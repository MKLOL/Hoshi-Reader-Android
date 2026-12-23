package moe.antimony.hoshi.features.bookshelf

import androidx.annotation.StringRes
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookShelf
import moe.antimony.hoshi.epub.BookSortOption
import moe.antimony.hoshi.epub.recordedOpen
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata

enum class MainTab(@param:StringRes val labelRes: Int) {
    Books(R.string.main_tab_books),
    News(R.string.main_tab_news),
    Podcasts(R.string.main_tab_podcasts),
    Dictionary(R.string.main_tab_dictionary),
    Video(R.string.main_tab_video),
    Web(R.string.main_tab_web),
    Extra(R.string.main_tab_extra),
    Settings(R.string.main_tab_settings),
}

enum class MainShellNavigationLayout {
    BottomBar,
    NavigationRail,
}

enum class MainShellTextStyle {
    BodyLarge,
    TitleMedium,
    TitleLarge,
}

enum class MainShellFontWeight {
    Normal,
    Medium,
    SemiBold,
}

data class MainShellLayoutSpec(
    val navigationLayout: MainShellNavigationLayout,
    val pageHorizontalPaddingDp: Int,
    val contentMaxWidthDp: Int,
    val bookGridMinCellWidthDp: Int,
    val bookGridMaxColumns: Int,
    val bookGridSpacingDp: Int,
    val compactNavigationHeightDp: Int,
    val shelfTitleTextStyle: MainShellTextStyle,
    val shelfTitleFontWeight: MainShellFontWeight,
    val shelfCountTextStyle: MainShellTextStyle,
    val shelfHeaderVerticalPaddingDp: Int,
    val bookGridTopPaddingDp: Int,
    val bookGridVerticalSpacingDp: Int,
    val bookGridBottomPaddingDp: Int,
    val bookTitleTextStyle: MainShellTextStyle,
    val bookTitleFontWeight: MainShellFontWeight,
) {
    fun constrainedContentWidthDp(windowWidthDp: Int): Int =
        windowWidthDp.coerceAtMost(contentMaxWidthDp)

    fun bookGridColumns(contentWidthDp: Int): Int {
        val available = (contentWidthDp - pageHorizontalPaddingDp * 2).coerceAtLeast(bookGridMinCellWidthDp)
        val columns = (available + bookGridSpacingDp) / (bookGridMinCellWidthDp + bookGridSpacingDp)
        return columns.coerceIn(1, bookGridMaxColumns)
    }

    fun collapsedShelfPreviewColumns(contentWidthDp: Int): Int {
        val available = (contentWidthDp - pageHorizontalPaddingDp * 2).coerceAtLeast(CollapsedShelfCoverTargetWidthDp)
        val adaptiveColumns =
            ((available + CollapsedShelfCoverSpacingDp) / (CollapsedShelfCoverTargetWidthDp + CollapsedShelfCoverSpacingDp))
                .coerceAtLeast(1)
        val minimumPreviewColumns = (bookGridColumns(contentWidthDp) + 2).coerceAtLeast(4)
        return maxOf(adaptiveColumns, minimumPreviewColumns)
    }

    fun collapsedShelfPreviewCoverWidthDp(contentWidthDp: Int): Int {
        val available = (contentWidthDp - pageHorizontalPaddingDp * 2).coerceAtLeast(CollapsedShelfCoverTargetWidthDp)
        val columns = collapsedShelfPreviewColumns(contentWidthDp)
        return ((available - CollapsedShelfCoverSpacingDp * (columns - 1)) / columns).coerceAtLeast(1)
    }

    companion object {
        fun forWidthDp(widthDp: Int): MainShellLayoutSpec = when {
            widthDp < MediumWidthBreakpointDp -> MainShellLayoutSpec(
                navigationLayout = MainShellNavigationLayout.BottomBar,
                pageHorizontalPaddingDp = 16,
                contentMaxWidthDp = widthDp,
                bookGridMinCellWidthDp = 148,
                bookGridMaxColumns = 2,
                bookGridSpacingDp = 16,
                compactNavigationHeightDp = 64,
                shelfTitleTextStyle = MainShellTextStyle.TitleLarge,
                shelfTitleFontWeight = MainShellFontWeight.SemiBold,
                shelfCountTextStyle = MainShellTextStyle.TitleMedium,
                shelfHeaderVerticalPaddingDp = 0,
                bookGridTopPaddingDp = 0,
                bookGridVerticalSpacingDp = 12,
                bookGridBottomPaddingDp = 0,
                bookTitleTextStyle = MainShellTextStyle.BodyLarge,
                bookTitleFontWeight = MainShellFontWeight.Normal,
            )
            widthDp < ExpandedWidthBreakpointDp -> MainShellLayoutSpec(
                navigationLayout = MainShellNavigationLayout.NavigationRail,
                pageHorizontalPaddingDp = 24,
                contentMaxWidthDp = 640,
                bookGridMinCellWidthDp = 176,
                bookGridMaxColumns = 3,
                bookGridSpacingDp = 20,
                compactNavigationHeightDp = 64,
                shelfTitleTextStyle = MainShellTextStyle.TitleLarge,
                shelfTitleFontWeight = MainShellFontWeight.SemiBold,
                shelfCountTextStyle = MainShellTextStyle.TitleMedium,
                shelfHeaderVerticalPaddingDp = 0,
                bookGridTopPaddingDp = 0,
                bookGridVerticalSpacingDp = 12,
                bookGridBottomPaddingDp = 0,
                bookTitleTextStyle = MainShellTextStyle.BodyLarge,
                bookTitleFontWeight = MainShellFontWeight.Normal,
            )
            else -> MainShellLayoutSpec(
                navigationLayout = MainShellNavigationLayout.NavigationRail,
                pageHorizontalPaddingDp = 32,
                contentMaxWidthDp = 1040,
                bookGridMinCellWidthDp = 176,
                bookGridMaxColumns = 5,
                bookGridSpacingDp = 24,
                compactNavigationHeightDp = 64,
                shelfTitleTextStyle = MainShellTextStyle.TitleLarge,
                shelfTitleFontWeight = MainShellFontWeight.SemiBold,
                shelfCountTextStyle = MainShellTextStyle.TitleMedium,
                shelfHeaderVerticalPaddingDp = 0,
                bookGridTopPaddingDp = 0,
                bookGridVerticalSpacingDp = 12,
                bookGridBottomPaddingDp = 0,
                bookTitleTextStyle = MainShellTextStyle.BodyLarge,
                bookTitleFontWeight = MainShellFontWeight.Normal,
            )
        }
    }
}

private const val MediumWidthBreakpointDp = 600
private const val ExpandedWidthBreakpointDp = 840
internal const val CollapsedShelfCoverTargetWidthDp = 80
internal const val CollapsedShelfCoverSpacingDp = 12
private const val CompletedProgressThreshold = 0.999

enum class SettingsDestination {
    Dictionaries,
    Anki,
    ChatGpt,
    Manga,
    Epub,
    AppAndReading,
    PopupCards,
    Statistics,
    Advanced,
    ReportIssue,
    Diagnostics,
    About,
}

data class SettingsRowModel(
    @param:StringRes val labelRes: Int,
    val destination: SettingsDestination,
)

data class BookshelfSectionModel(
    val title: String,
    val books: List<BookEntry>,
    @param:StringRes val titleRes: Int? = null,
    val shelfName: String? = null,
    val isReading: Boolean = false,
    val isCollapsible: Boolean = false,
) {
    val layoutKey: String
        get() = when {
            isReading -> "__reading__"
            shelfName != null -> "shelf:$shelfName"
            else -> "unshelved"
        }

    val collapseKey: String?
        get() = when {
            isCollapsible -> layoutKey
            else -> null
        }
}

fun settingsGroups(): List<List<SettingsRowModel>> = listOf(
    listOf(
        SettingsRowModel(R.string.settings_manga, SettingsDestination.Manga),
        SettingsRowModel(R.string.settings_epub, SettingsDestination.Epub),
        SettingsRowModel(R.string.settings_app_and_reading, SettingsDestination.AppAndReading),
        SettingsRowModel(R.string.settings_popup_cards, SettingsDestination.PopupCards),
    ),
    listOf(
        SettingsRowModel(R.string.settings_dictionaries, SettingsDestination.Dictionaries),
        SettingsRowModel(R.string.settings_anki, SettingsDestination.Anki),
        SettingsRowModel(R.string.settings_chatgpt, SettingsDestination.ChatGpt),
        SettingsRowModel(R.string.settings_statistics, SettingsDestination.Statistics),
        SettingsRowModel(R.string.settings_advanced, SettingsDestination.Advanced),
    ),
    listOf(
        SettingsRowModel(R.string.settings_report_issue, SettingsDestination.ReportIssue),
        SettingsRowModel(R.string.settings_diagnostics, SettingsDestination.Diagnostics),
        SettingsRowModel(R.string.settings_about, SettingsDestination.About),
    ),
)

fun bookshelfSections(
    entries: List<BookEntry>,
    shelves: List<BookShelf> = emptyList(),
    progressById: Map<String, Double> = emptyMap(),
    showReading: Boolean = false,
    sortOption: BookSortOption = BookSortOption.Recent,
    remoteActivity: Map<String, Double> = emptyMap(),
): List<BookshelfSectionModel> {
    if (entries.isEmpty()) return emptyList()

    val entriesById = entries.associateBy { it.metadata.id }
    val sections = mutableListOf<BookshelfSectionModel>()
    val byTitle = compareBy<BookEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.displayTitle }
        .thenBy { syncIdForMetadata(it.metadata) }
    val shelfOrder = when (sortOption) {
        BookSortOption.Title -> byTitle
        BookSortOption.Recent -> {
            val activity = entries.associate { entry ->
                val metadata = entry.metadata
                metadata.id to maxOf(
                    metadata.recordedOpen() ?: 0.0,
                    entry.bookmarkTime ?: 0.0,
                    remoteActivity[syncIdForMetadata(metadata)] ?: 0.0,
                )
            }
            compareByDescending<BookEntry> { activity.getValue(it.metadata.id) }
                .thenByDescending { if (it.metadata.importedAt == null) it.metadata.lastAccess else 0.0 }
                .then(byTitle)
        }
    }

    if (showReading) {
        val reading = entries
            .filter { entry ->
                val progress = progressById[entry.metadata.id] ?: 0.0
                progress > 0.0 && progress < 0.999
            }
            .sortedWith(shelfOrder)
        if (reading.isNotEmpty()) {
            sections += BookshelfSectionModel(
                title = "Reading",
                books = reading,
                titleRes = R.string.bookshelf_section_reading,
                isReading = true,
                isCollapsible = true,
            )
        }
    }

    shelves.forEach { shelf ->
        sections += BookshelfSectionModel(
            title = shelf.name,
            books = shelf.bookIds.mapNotNull(entriesById::get).sortedWith(shelfOrder),
            shelfName = shelf.name,
            isCollapsible = true,
        )
    }

    val shelvedIds = shelves.flatMapTo(mutableSetOf()) { it.bookIds }
    val unshelved = entries
        .filterNot { it.metadata.id in shelvedIds }
        .sortedWith(shelfOrder)
    if (unshelved.isNotEmpty()) {
        sections += BookshelfSectionModel("Unshelved", unshelved, titleRes = R.string.bookshelf_section_unshelved)
    }
    return sections
}

fun isBookCompleted(progress: Double): Boolean =
    progress >= CompletedProgressThreshold

fun bookshelfProgressText(progress: Double): String {
    val percentage = if (isBookCompleted(progress)) {
        100.0
    } else {
        progress.coerceIn(0.0, 1.0) * 100.0
    }
    return String.format(java.util.Locale.US, "%.1f%%", percentage)
}

private val mainDestinations = listOf(MainTab.Books, MainTab.Video, MainTab.Extra, MainTab.Settings)
private val extraDestinations = listOf(MainTab.News, MainTab.Podcasts, MainTab.Dictionary, MainTab.Web)

internal fun visibleMainTabs(videoPlayer: Boolean = BuildConfig.VIDEO_PLAYER): List<MainTab> =
    if (videoPlayer) mainDestinations else mainDestinations - MainTab.Video

internal fun extraTabs(): List<MainTab> = extraDestinations
