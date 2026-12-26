package moe.antimony.hoshi.features.mangareader

import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.MangaForecast
import moe.antimony.hoshi.epub.MangaPriorBook
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.features.reader.BookReadingSummary
import moe.antimony.hoshi.epub.mangaAveragePageSeconds
import moe.antimony.hoshi.epub.mangaProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MangaStatisticsSheetTest {
    @Test
    fun pageIndexMapsToOneBasedStatisticsPosition() {
        assertEquals(1, mangaStatisticsPosition(0))
        assertEquals(12, mangaStatisticsPosition(11))
    }

    @Test
    fun statisticsCounterCountsForwardPagesWithoutSubtractingBackwardNavigation() {
        val afterForward = mangaStatisticsCounterAfterPageChange(
            currentCounter = 0,
            fromPageIndex = 2,
            toPageIndex = 5,
        )
        val afterBackward = mangaStatisticsCounterAfterPageChange(
            currentCounter = afterForward,
            fromPageIndex = 5,
            toPageIndex = 4,
        )
        val afterForwardAgain = mangaStatisticsCounterAfterPageChange(
            currentCounter = afterBackward,
            fromPageIndex = 4,
            toPageIndex = 5,
        )

        assertEquals(3, afterForward)
        assertEquals(3, afterBackward)
        assertEquals(4, afterForwardAgain)
    }

    private val book = ReadingStatistics(
        title = "Volume",
        dateKey = "2026-12-24",
        charactersRead = 50,
        readingTime = 1734.0,
        // A complete histogram. Dropping five pages at either end would leave 856 seconds on 40 pages.
        mangaPageSeconds = mapOf(1 to 5, 21 to 24, 22 to 16, 150 to 3, 210 to 1, 213 to 1),
    )

    @Test
    fun rereadsAndSlowPagesCannotInflateTheRateOrShortenTheEstimate() {
        val progress = book.mangaProgress(mangaStatisticsPosition(42), 221)
        assertEquals(43, progress.pages)
        assertEquals(178, progress.remainingPages)
        assertEquals(89.27336, 3600 / progress.secondsPerPage!!, 0.0001)
        assertEquals(1734.0 / 43 * 178, progress.remainingSeconds!!, 0.0)
        assertEquals(50, book.charactersRead)
        assertEquals(1734.0 / 50, book.mangaAveragePageSeconds()!!, 0.0)
        assertEquals(progress, book.copy(mangaPageSeconds = emptyMap()).mangaProgress(43, 221))
        assertEquals(progress, book.copy(mangaPageSeconds = mapOf(1 to Int.MAX_VALUE)).mangaProgress(43, 221))
    }

    @Test
    fun forecastSeparatesProgressFromReadingTimeOnTextHeavyPages() {
        val pages = List(221) { 100 }
        val raw = book.copy(mangaPageSeconds = mapOf(1 to 34, 105 to 16))
        val alone = raw.mangaProgress(43, 221, MangaForecast(pages))
        assertEquals(34, alone.quickTurns)
        assertEquals(43, alone.pages)
        assertEquals(1734.0 / 43, alone.secondsPerPage!!, 0.0)
        assertEquals(1700.0 / 16 * 178, alone.remainingSeconds!!, 0.0)
        val estimate = raw.mangaProgress(43, 221, MangaForecast(pages, listOf(MangaPriorBook(100, 10000, 5000.0))))
        assertEquals(1, estimate.historyBooks)
        assertEquals(alone.secondsPerPage, estimate.secondsPerPage)
        assertEquals(2300.0 / 26 * 178, estimate.remainingSeconds!!, 0.0001)
        val denser = raw.mangaProgress(43, 221, MangaForecast(List(221) { if (it < 42) 100 else 160 }))
        assertEquals(alone.remainingSeconds * 1.5, denser.remainingSeconds!!, 0.0001)
    }

    @Test
    fun flippingThirtyPagesCannotInflateTheNextHundredPagesOfReading() {
        val totals = book.copy(charactersRead = 33, readingTime = 150.0, mangaPageSeconds = mapOf(2 to 30, 30 to 3))
        val progress = totals.mangaProgress(34, 134, MangaForecast(List(134) { 100 }))
        assertEquals(30, progress.quickTurns)
        assertEquals(150.0 / 33, progress.secondsPerPage!!, 0.0)
        assertEquals(3000.0, progress.remainingSeconds!!, 0.0)
    }

    @Test
    fun jumpingToTheCoverRetainsMeasuredTimeWithoutExtrapolatingFromOnePage() {
        val totals = book.copy(charactersRead = 50, readingTime = 2000.0, mangaPageSeconds = mapOf(40 to 50))
        for (cover in listOf(0, 100, 300)) {
            val forecast = MangaForecast(listOf(cover) + List(150) { 100 })
            assertEquals(6000.0, totals.mangaProgress(1, 151, forecast).remainingSeconds!!, 0.0)
            assertEquals(5960.0, totals.mangaProgress(2, 151, forecast).remainingSeconds!!, 0.0)
        }
    }

    @Test
    fun historyBlendsTypicalBooksAndBoundsOutliersWithoutChangingProgress() {
        val history = listOf(3000.0, 4000.0, 9000.0).map { MangaPriorBook(100, 10_000, it) }
        val totals = book.copy(charactersRead = 20, readingTime = 800.0, mangaPageSeconds = emptyMap())
        val progress = totals.mangaProgress(21, 31, MangaForecast(List(31) { 100 }, history))
        // Adjusted book rates of 36, 48, 108 seconds per page become 36, 48, 72 before averaging.
        assertEquals(490.0, progress.remainingSeconds!!, 1e-8)
        assertEquals(3, progress.historyBooks)
        assertEquals(40.0, progress.secondsPerPage!!, 0.0)
        assertEquals(progress, totals.mangaProgress(21, 31, MangaForecast(List(31) { 100 }, history.reversed())))
    }

    @Test
    fun wordlessPagesTakeLessTimeAndCreditSpikesAreBounded() {
        val totals = book.copy(charactersRead = 3, readingTime = 120.0, mangaPageSeconds = emptyMap())
        fun remaining(short: Int, long: Int): Double {
            val counts = listOf(100, 100, 100, short, 100, long, 0)
            return totals.mangaProgress(4, 7, MangaForecast(counts)).remainingSeconds!!
        }
        assertEquals(40.0 * (5 + 116 + 270) / 116, remaining(0, 300), 1e-8)
        assertEquals(remaining(0, 300), remaining(0, Int.MAX_VALUE), 0.0)
        assertEquals(40.0 * (44 + 116 + 270) / 116, remaining(20, 300), 1e-8)
    }

    @Test
    fun extremeTextAtTheEndIsDiscountedButTheSameStoryPageStillCounts() {
        val totals = book.copy(charactersRead = 50, readingTime = 2000.0, mangaPageSeconds = emptyMap())
        fun remaining(denseIndex: Int): Double {
            val counts = List(100) { if (it == denseIndex) 600 else 100 }
            return totals.mangaProgress(51, 100, MangaForecast(counts)).remainingSeconds!!
        }
        // The last page is the finish line, so only 49 pages take time.
        assertEquals(40.0 * (48 + 270.0 / 116), remaining(94), 1e-8)
        assertEquals(40.0 * (48 + 20.0 / 116), remaining(95), 1e-8)
        assertEquals(40.0 * 49, remaining(99), 1e-8)
    }

    @Test
    fun currentBookDuplicatesAndIncompleteOrNonMangaHistoryAreExcluded() {
        val prior = BookReadingSummary(
            bookId = "other", title = "Prior", contentType = ContentType.Mokuro,
            totalSeconds = 5000.0, charactersRead = 10000, pagesRead = 100,
            startedDateKey = null, lastReadDateKey = null, progress = 0.9,
            finished = false, coverSource = null, days = emptyList(), onDevice = false,
        )
        val books = listOf(
            prior, prior, prior.copy(bookId = "current"),
            prior.copy(bookId = "novel", contentType = ContentType.Epub),
            prior.copy(bookId = "partial", charactersRead = 0),
            prior.copy(bookId = "invalid", totalSeconds = Double.NaN),
        )
        assertEquals(listOf(MangaPriorBook(100, 10000, 5000.0)), books.mangaPriorBooks("current", null))
    }

    @Test
    fun priorBooksExcludeOtherCopiesOfTheCurrentVolumeAndCountEachSyncIdOnce() {
        val prior = BookReadingSummary(
            bookId = "installed", syncId = "prior", title = "Same title", contentType = ContentType.Mokuro,
            totalSeconds = 5000.0, charactersRead = 10000, pagesRead = 100,
            startedDateKey = null, lastReadDateKey = null, progress = 0.9,
            finished = false, coverSource = null, days = emptyList(),
        )
        val books = listOf(
            // A new reader has no statistics of its own, but a second copy might.
            prior.copy(bookId = "old-copy", syncId = "current-sync"),
            prior.copy(bookId = "incomplete", charactersRead = 0),
            prior.copy(bookId = "old-partial", pagesRead = 20, totalSeconds = 5100.0),
            prior,
            prior.copy(bookId = "another-copy"),
            prior.copy(bookId = "history:other", syncId = "other", onDevice = false, totalSeconds = 4000.0),
            prior.copy(bookId = "local-1", syncId = null, totalSeconds = 3000.0),
            prior.copy(bookId = "local-2", syncId = null, totalSeconds = 2000.0),
        )
        val history = books.mangaPriorBooks("current", "current-sync")
        val result = ReadingStatistics("Current", "2026-12-25").mangaProgress(1, 11, MangaForecast(List(11) { 100 }, history))
        assertEquals(4, result.historyBooks)
        // The four distinct volumes contribute 60, 48, 36 and 24 seconds per page.
        assertEquals(420.0, result.remainingSeconds!!, 1e-8)
    }

    @Test
    fun quickFlipsAloneWaitForEvidenceAndTheEndHasNoTimeLeft() {
        val fast = book.copy(readingTime = 50.0, mangaPageSeconds = mapOf(1 to 50))
        val blank = MangaForecast(List(221) { 0 })
        assertNull(fast.mangaProgress(43, 221, blank).remainingSeconds)
        assertEquals(0.0, fast.mangaProgress(221, 221, blank).remainingSeconds!!, 0.0)
    }

    @Test
    fun goingToALaterPageDoesNotTurnSkippedPagesIntoReading() {
        val jump = book.mangaProgress(200, 221)
        assertEquals(50, jump.pages)
        assertEquals(21, jump.remainingPages)
        assertEquals(1734.0 / 50, jump.secondsPerPage!!, 0.0)
        assertEquals(1734.0 / 50 * 21, jump.remainingSeconds!!, 0.0)
        assertNull(book.copy(charactersRead = 0).mangaProgress(200, 221).remainingSeconds)
    }

    @Test
    fun fullReadingTimeIsUsedEvenWhenEverySampleIsPresent() {
        val totals = book.copy(
            charactersRead = 20, readingTime = 1691.0,
            mangaPageSeconds = mapOf(1000 to 1, 40 to 14, 1 to 1, 10 to 3, 100 to 1),
        )
        assertEquals(84.55, totals.mangaProgress(20, 30).secondsPerPage!!, 0.0)
        assertEquals(845.5, totals.mangaProgress(20, 30).remainingSeconds!!, 0.0)
    }

    @Test
    fun incompleteHistoryAndEarlierVolumeBothUseActualProgress() {
        val older = book.copy(charactersRead = 150, readingTime = 6164.0)
        for (samples in listOf(mapOf(15 to 40, 16 to 40), emptyMap(), mapOf(15 to 75, 16 to 75))) {
            val progress = older.copy(mangaPageSeconds = samples).mangaProgress(130, 233)
            assertEquals(103, progress.remainingPages)
            assertEquals(6164.0 / 130, progress.secondsPerPage!!, 0.0)
            assertEquals(6164.0 / 130 * 103, progress.remainingSeconds!!, 0.0)
        }
    }

    @Test
    fun androidPaceBitsSurviveTheCoreBridge() {
        val totals = book.copy(charactersRead = 753_983_455, readingTime = 17_187.030244680296)
        val progress = totals.mangaProgress(753_983_455, Int.MAX_VALUE)
        assertEquals(0x3ef7e6fa694a7977L, progress.secondsPerPage!!.toRawBits())
    }

    @Test
    fun pageProgressAndRemainingPagesClampToVolumeBounds() {
        assertEquals(0.25f, mangaPageProgress(pageIndex = 0, pageCount = 4), 0f)
        assertEquals(1.0f, mangaPageProgress(pageIndex = 9, pageCount = 4), 0f)
        assertEquals(0f, mangaPageProgress(pageIndex = 0, pageCount = 0), 0f)
        assertEquals(3, book.mangaProgress(mangaStatisticsPosition(0), 4).remainingPages)
        assertEquals(0, book.mangaProgress(mangaStatisticsPosition(Int.MAX_VALUE), 4).remainingPages)
        assertNull(book.mangaProgress(0, 4).secondsPerPage)
    }

    @Test
    fun missingTimeCannotInventAPaceAndFinishedAlwaysShowsZeroRemaining() {
        for (seconds in listOf(0.0, -30.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MIN_VALUE)) {
            val invalid = book.copy(readingTime = seconds)
            assertNull(invalid.mangaAveragePageSeconds())
            assertNull(invalid.mangaProgress(43, 221).secondsPerPage)
            assertNull(invalid.mangaProgress(43, 221).remainingSeconds)
            assertEquals(0.0, invalid.mangaProgress(221, 221).remainingSeconds!!, 0.0)
        }
        assertNull(book.copy(charactersRead = 1, readingTime = Double.MAX_VALUE).mangaProgress(1, 3).remainingSeconds)
        assertEquals(0.0, book.copy(charactersRead = 0).mangaProgress(0, 0).remainingSeconds!!, 0.0)
    }

    @Test
    fun pageChangesCountAsReadOnlyWhileTrackingAndOnlyForRealTurns() {
        assertEquals(true, mangaPageChangeCountsAsRead(isTracking = true, countAsRead = true))
        assertEquals(false, mangaPageChangeCountsAsRead(isTracking = false, countAsRead = true))
        assertEquals(false, mangaPageChangeCountsAsRead(isTracking = true, countAsRead = false))
        assertEquals(false, mangaPageChangeCountsAsRead(isTracking = false, countAsRead = false))
    }
}
