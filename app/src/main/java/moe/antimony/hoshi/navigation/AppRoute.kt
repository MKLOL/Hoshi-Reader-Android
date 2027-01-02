package moe.antimony.hoshi.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface AppRoute : NavKey {
    @Serializable
    data object MainRoute : AppRoute

    @Serializable
    data object BooksRoute : AppRoute

    @Serializable
    data object ExtraRoute : AppRoute

    @Serializable
    data object DictionaryRoute : AppRoute

    /** Easy-Japanese news listings; saved articles become ordinary EPUB books. */
    @Serializable
    data object NewsRoute : AppRoute

    @Serializable
    data object PodcastsRoute : AppRoute

    @Serializable
    data object VideosRoute : AppRoute

    @Serializable
    data object WebRoute : AppRoute

    @Serializable
    data class VideoPlayerRoute(val movieId: String) : AppRoute

    @Serializable
    data object SettingsRoute : AppRoute

    @Serializable
    data class SettingsDetailRoute @JvmOverloads constructor(
        val section: SettingsDetailSection,
        val videoPreview: Boolean = false,
    ) : AppRoute

    /** Reading statistics: streak, heatmap and every book's time; pushed from Books or Settings. */
    @Serializable
    data object StatisticsRoute : AppRoute

    @Serializable
    data object StudyRoute : AppRoute

    @Serializable
    data class StatisticsBookRoute(
        val bookId: String,
    ) : AppRoute

    @Serializable
    data class ReaderRoute(
        val bookId: String,
    ) : AppRoute

    @Serializable
    data class MangaReaderRoute(
        val bookId: String,
    ) : AppRoute

    /** Experimental one-sentence-at-a-time view of an EPUB, opened from the reader's menu. */
    @Serializable
    data class SentenceReaderRoute(
        val bookId: String,
    ) : AppRoute

    /** An episode's original recording with its timed transcript, pushed from Podcasts. */
    @Serializable
    data class PodcastTranscriptRoute(
        val episodeId: String,
    ) : AppRoute

    @Serializable
    data class SasayakiMatchRoute(
        val bookId: String,
    ) : AppRoute
}

@Serializable
enum class SettingsDetailSection {
    Dictionaries,
    Anki,
    ChatGpt,
    // Preserve these names so saved Navigation3 routes from older builds still restore.
    Appearance,
    Behavior,
    PopupCards,
    Advanced,
    Diagnostics,
    About,
    Manga,
    Epub,
    AppAndReading,
    Sasayaki,
    HttpSync,
}
