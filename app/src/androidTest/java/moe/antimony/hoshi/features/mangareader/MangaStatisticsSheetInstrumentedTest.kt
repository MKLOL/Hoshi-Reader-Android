package moe.antimony.hoshi.features.mangareader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.antimony.hoshi.epub.MangaForecast
import moe.antimony.hoshi.epub.MangaPriorBook
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.features.reader.ReaderStatisticsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MangaStatisticsSheetInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun slowPagesAndRereadsUseTheDisplayedProgressAndAllReadingTime() {
        var toggleClicks = 0
        composeRule.setContent {
            MaterialTheme {
                MangaStatisticsSheet(
                    state = ReaderStatisticsState(
                        isTracking = false,
                        session = ReadingStatistics(
                            title = "Volume",
                            dateKey = "2026-05-19",
                            charactersRead = 4,
                            readingTime = 466.8,
                            lastReadingSpeed = 18,
                        ),
                        today = ReadingStatistics(
                            title = "Volume",
                            dateKey = "2026-05-19",
                            charactersRead = 11,
                            readingTime = 600.0,
                            lastReadingSpeed = 18,
                        ),
                        allTime = ReadingStatistics(
                            title = "Volume",
                            dateKey = "2026-05-19",
                            charactersRead = 50,
                            readingTime = 1734.0,
                            lastReadingSpeed = 87,
                            mangaPageSeconds = mapOf(1 to 5, 21 to 24, 22 to 16, 150 to 3, 210 to 1, 213 to 1),
                        ),
                    ),
                    textState = MangaTextReadState(sessionCharacters = 543, todayCharacters = 654, allTimeCharacters = 5526),
                    pageIndex = 42,
                    pageCount = 221,
                    onToggleTracking = { toggleClicks += 1 },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Manga Statistics").assertIsDisplayed()
        composeRule.onNodeWithText("Page 43 of 221").assertIsDisplayed()
        composeRule.onAllNodesWithText("Page Turns")[0].assertIsDisplayed()
        composeRule.onNodeWithText("All Time").assertIsDisplayed()
        composeRule.onNodeWithText("50").assertIsDisplayed()
        composeRule.onNodeWithText("Pages Used for Pace").assertIsDisplayed()
        composeRule.onNodeWithText("43").assertIsDisplayed()
        composeRule.onAllNodesWithText("Average Pace")[0].assertIsDisplayed()
        composeRule.onNodeWithText("89.3 pages / h").assertIsDisplayed()
        composeRule.onNodeWithText("28m 54s").assertIsDisplayed()
        composeRule.onNodeWithText("178").assertIsDisplayed()
        composeRule.onNodeWithText("1h 59m 37s").assertIsDisplayed()
        composeRule.onAllNodesWithText("Characters Read")[0].assertIsDisplayed()
        composeRule.onNodeWithText("5,526").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Start statistics").performClick()
        composeRule.runOnIdle {
            assertEquals(1, toggleClicks)
        }

        val list = composeRule.onNode(hasScrollAction())
        for (rate in listOf("30.8 pages / h", "66.0 pages / h")) {
            list.performScrollToNode(hasText(rate))
            composeRule.onNodeWithText(rate).assertIsDisplayed()
        }
    }

    @Test
    fun forecastExcludesQuickTurnsWithoutChangingMeasuredPaceOrReadingTime() {
        val current = ReadingStatistics("Volume", "2026-05-19")
        val allTime = current.copy(
            charactersRead = 50,
            readingTime = 1734.0,
            mangaPageSeconds = mapOf(1 to 34, 105 to 16),
        )
        val forecast = mutableStateOf<MangaForecast?>(null)
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.width(320.dp)) {
                    MangaStatisticsSheet(
                        state = ReaderStatisticsState(false, current, current, allTime),
                        textState = MangaTextReadState(0, 0, 5526),
                        pageIndex = 42,
                        pageCount = 221,
                        forecast = forecast.value,
                        preparingForecast = forecast.value == null,
                        onToggleTracking = {},
                        onDismiss = {},
                    )
                }
            }
        }

        assertReadable("Estimating…")
        composeRule.onNodeWithText("1h 59m 37s").assertDoesNotExist()
        composeRule.runOnIdle {
            forecast.value = MangaForecast(
                pageCharacters = List(221) { 100 },
                priorBooks = listOf(MangaPriorBook(pages = 100, characters = 10000, readingSeconds = 5000.0)),
            )
        }
        assertReadable("89.3 pages / h")
        assertReadable("28m 54s")
        assertReadable("Time to Finish")
        assertReadable("≈ 4h 26m")
        assertReadable("Based on text left and your reading history.")
        assertReadable("34 quick page turns (3s or less).")
        composeRule.onNodeWithText("Estimating…").assertDoesNotExist()
    }

    @Test
    fun forecastWaitsForDataAndHandlesTheLastTwoPagesWithoutOcr() {
        val empty = ReadingStatistics("Volume", "2026-05-19")
        val statistics = mutableStateOf(empty)
        val pageIndex = mutableStateOf(0)
        val forecast = MangaForecast(pageCharacters = List(40) { 0 })
        composeRule.setContent {
            MaterialTheme {
                MangaStatisticsSheet(
                    state = ReaderStatisticsState(false, statistics.value, statistics.value, statistics.value),
                    textState = null,
                    pageIndex = pageIndex.value,
                    pageCount = 40,
                    forecast = forecast,
                    preparingForecast = pageIndex.value == 39,
                    onToggleTracking = {},
                    onDismiss = {},
                )
            }
        }
        assertReadable("Keep reading to estimate")
        composeRule.runOnIdle {
            statistics.value = empty.copy(
                charactersRead = 38,
                readingTime = 1111.0,
                mangaPageSeconds = mapOf(1 to 1, 30 to 37),
            )
            pageIndex.value = 38
        }
        assertReadable("<1m")
        assertReadable("Based on your reading history.")
        assertReadable("1 quick page turn (3s or less).")
        composeRule.runOnIdle { pageIndex.value = 39 }
        assertReadable("0s")
        composeRule.onNodeWithText("Estimating…").assertDoesNotExist()
        composeRule.onNodeWithText("Based on your reading history.").assertDoesNotExist()
    }

    private fun assertReadable(text: String) {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        // BasicText rounds to integer pixels. Compare actual lines with the measured
        // node, allowing that single pixel, including when a value wraps in a narrow row.
        val node = composeRule.onNodeWithText(text).fetchSemanticsNode()
        val layout = layouts.single()
        assertEquals(text.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            val right = layout.getLineRight(line)
            val bottom = layout.getLineBottom(line)
            assertTrue(
                "Clipped $text at $right × $bottom in ${node.size}",
                !layout.isLineEllipsized(line) && layout.getLineLeft(line) >= -1f &&
                    right <= node.size.width + 1 && bottom <= node.size.height + 1,
            )
        }
    }

    @Test
    fun enabledSheetShowsLoadingStateBeforeStatisticsLoad() {
        composeRule.setContent {
            MaterialTheme {
                MangaStatisticsSheet(
                    state = null,
                    textState = null,
                    pageIndex = 0,
                    pageCount = 4,
                    onToggleTracking = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Manga Statistics").assertIsDisplayed()
        composeRule.onNodeWithText("Loading statistics...").assertIsDisplayed()
    }
}
