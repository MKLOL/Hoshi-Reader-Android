package moe.antimony.hoshi.navigation

import androidx.navigation3.runtime.NavKey
import moe.antimony.hoshi.epub.ContentType

internal fun MutableList<NavKey>.popAppRoute() {
    if (size > 1) {
        removeAt(lastIndex)
    }
}

private fun NavKey.isExtraDestination(): Boolean = when (this) {
    AppRoute.NewsRoute, AppRoute.PodcastsRoute, AppRoute.DictionaryRoute, AppRoute.WebRoute -> true
    else -> false
}

/** Older saved stacks can start directly at a section, with a reader or transcript above it. */
internal fun MutableList<NavKey>.restoreExtraParent() {
    if (firstOrNull()?.isExtraDestination() == true) add(0, AppRoute.ExtraRoute)
}

/** The edition without video opens Books where a saved stack only led to Video. */
internal fun MutableList<NavKey>.dropVideoRoutes() {
    removeAll { it == AppRoute.VideosRoute || it is AppRoute.VideoPlayerRoute }
    if (isEmpty()) add(AppRoute.BooksRoute)
}

internal fun MutableList<NavKey>.selectTopLevelRoute(route: AppRoute) {
    // Deep links and the default Dictionary launch need the same parent as a tap in Extra.
    val root = if (route.isExtraDestination()) AppRoute.ExtraRoute else route
    if (firstOrNull() != root) {
        clear()
        add(root)
    }
    if (size == 2 && last() == route && root != route) return
    while (size > 1) removeAt(lastIndex)
    if (root != route) add(route)
}

internal fun MutableList<NavKey>.openReaderRoute(bookId: String) {
    selectTopLevelRoute(AppRoute.BooksRoute)
    add(AppRoute.ReaderRoute(bookId))
}

internal fun MutableList<NavKey>.openMangaReaderRoute(bookId: String) {
    selectTopLevelRoute(AppRoute.BooksRoute)
    add(AppRoute.MangaReaderRoute(bookId))
}

internal fun MutableList<NavKey>.openBookRoute(bookId: String, contentType: ContentType) {
    when (contentType) {
        ContentType.Epub -> openReaderRoute(bookId)
        ContentType.Mokuro -> openMangaReaderRoute(bookId)
    }
}

/** Pushed on top of the reader, so Back returns to the page the user came from. */
internal fun MutableList<NavKey>.openSentenceReaderRoute(bookId: String) {
    add(AppRoute.SentenceReaderRoute(bookId))
}

/** Pushed on top of Podcasts, so Back returns to the episode list. */
internal fun MutableList<NavKey>.openPodcastTranscriptRoute(episodeId: String) {
    add(AppRoute.PodcastTranscriptRoute(episodeId))
}

/** Pushed on top of whatever the user is looking at, so Back returns there. */
internal fun MutableList<NavKey>.openStatisticsRoute() {
    add(AppRoute.StatisticsRoute)
}

internal fun MutableList<NavKey>.openBookStatisticsRoute(bookId: String) {
    add(AppRoute.StatisticsBookRoute(bookId))
}

internal fun MutableList<NavKey>.openSasayakiMatchRoute(bookId: String) {
    selectTopLevelRoute(AppRoute.BooksRoute)
    add(AppRoute.SasayakiMatchRoute(bookId))
}

internal fun MutableList<NavKey>.routeExternalBookImport() {
    selectTopLevelRoute(AppRoute.BooksRoute)
}

internal fun MutableList<NavKey>.returnFromMediaSession() = Unit
