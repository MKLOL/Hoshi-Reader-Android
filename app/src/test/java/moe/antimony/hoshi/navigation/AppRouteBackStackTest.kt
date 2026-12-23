package moe.antimony.hoshi.navigation

import androidx.navigation3.runtime.NavKey
import moe.antimony.hoshi.epub.ContentType
import org.junit.Assert.assertEquals
import org.junit.Test

class AppRouteBackStackTest {
    @Test
    fun restoringLegacyWebStackAddsExtraOnceAndPreservesTheOpenArticle() {
        val article = AppRoute.ReaderRoute("article")
        val backStack = mutableListOf<NavKey>(AppRoute.WebRoute, article)

        backStack.restoreExtraParent()
        assertEquals(listOf(AppRoute.ExtraRoute, AppRoute.WebRoute, article), backStack)
        backStack.restoreExtraParent()
        backStack.popAppRoute()
        assertEquals(listOf(AppRoute.ExtraRoute, AppRoute.WebRoute), backStack)
        backStack.popAppRoute()
        assertEquals(listOf(AppRoute.ExtraRoute), backStack)
    }

    @Test
    fun savedVideoScreensFallBackToBooksInTheEditionWithoutVideo() {
        val player = AppRoute.VideoPlayerRoute("movie")
        val settings = AppRoute.SettingsRoute
        for ((saved, expected) in listOf(
            listOf(AppRoute.VideosRoute) to listOf(AppRoute.BooksRoute),
            listOf(AppRoute.VideosRoute, player) to listOf(AppRoute.BooksRoute),
            listOf(settings) to listOf(settings),
        )) assertEquals(expected, saved.toMutableList<NavKey>().apply { dropVideoRoutes() })
    }

    @Test
    fun restoringBooksStackDoesNotAddExtra() {
        val reader = AppRoute.ReaderRoute("book")
        val backStack = mutableListOf<NavKey>(AppRoute.BooksRoute, reader)

        backStack.restoreExtraParent()

        assertEquals(listOf(AppRoute.BooksRoute, reader), backStack)
    }

    @Test
    fun extraDestinationsReturnToExtraEvenWhenOpenedDirectly() {
        val backStack = mutableListOf<NavKey>(AppRoute.BooksRoute)
        for (route in listOf(AppRoute.NewsRoute, AppRoute.PodcastsRoute, AppRoute.DictionaryRoute, AppRoute.WebRoute)) {
            backStack.selectTopLevelRoute(route)
            assertEquals(listOf(AppRoute.ExtraRoute, route), backStack)
            backStack.popAppRoute()
            assertEquals(listOf(AppRoute.ExtraRoute), backStack)
        }
    }

    @Test
    fun selectingExtraOrAnotherTabClearsTheChildStack() {
        val backStack = mutableListOf<NavKey>(AppRoute.ExtraRoute)
        backStack.selectTopLevelRoute(AppRoute.PodcastsRoute)
        backStack.openPodcastTranscriptRoute("episode")
        backStack.popAppRoute()
        assertEquals(listOf(AppRoute.ExtraRoute, AppRoute.PodcastsRoute), backStack)

        backStack.selectTopLevelRoute(AppRoute.ExtraRoute)
        assertEquals(listOf(AppRoute.ExtraRoute), backStack)
        backStack.selectTopLevelRoute(AppRoute.WebRoute)
        backStack.selectTopLevelRoute(AppRoute.VideosRoute)
        assertEquals(listOf(AppRoute.VideosRoute), backStack)
    }

    @Test
    fun externalBookImportReturnsToBooksBeforeTheBookshelfConsumesTheUri() {
        val backStack = mutableListOf<NavKey>(
            AppRoute.BooksRoute,
            AppRoute.ReaderRoute("book-a"),
        )

        backStack.routeExternalBookImport()

        assertEquals(listOf(AppRoute.BooksRoute), backStack)
    }

    @Test
    fun readerOpenKeepsBooksAsTheSingleReturnDestination() {
        val backStack = mutableListOf<NavKey>(
            AppRoute.SettingsRoute,
            AppRoute.SettingsDetailRoute(SettingsDetailSection.Appearance),
        )

        backStack.openReaderRoute("book-a")

        assertEquals(
            listOf(AppRoute.BooksRoute, AppRoute.ReaderRoute("book-a")),
            backStack,
        )
    }

    @Test
    fun bookOpenRoutesEpubAndMokuroToTheirMatchingReaders() {
        val epubBackStack = mutableListOf<NavKey>(AppRoute.SettingsRoute)
        val mangaBackStack = mutableListOf<NavKey>(AppRoute.DictionaryRoute)

        epubBackStack.openBookRoute("epub-a", ContentType.Epub)
        mangaBackStack.openBookRoute("manga-a", ContentType.Mokuro)

        assertEquals(
            listOf(AppRoute.BooksRoute, AppRoute.ReaderRoute("epub-a")),
            epubBackStack,
        )
        assertEquals(
            listOf(AppRoute.BooksRoute, AppRoute.MangaReaderRoute("manga-a")),
            mangaBackStack,
        )
    }

    @Test
    fun mediaSessionReturnDoesNotNeedAnAppRouteMutation() {
        val backStack = mutableListOf<NavKey>(
            AppRoute.BooksRoute,
            AppRoute.ReaderRoute("book-a"),
        )

        backStack.returnFromMediaSession()

        assertEquals(
            listOf(AppRoute.BooksRoute, AppRoute.ReaderRoute("book-a")),
            backStack,
        )
    }

    @Test
    fun statisticsRoutesPushOnTopOfTheCurrentTabSoBackReturnsThere() {
        val backStack = mutableListOf<NavKey>(AppRoute.SettingsRoute)

        backStack.openStatisticsRoute()
        backStack.openBookStatisticsRoute("book-1")

        assertEquals(
            listOf<NavKey>(AppRoute.SettingsRoute, AppRoute.StatisticsRoute, AppRoute.StatisticsBookRoute("book-1")),
            backStack,
        )
    }
}
