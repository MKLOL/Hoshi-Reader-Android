package moe.antimony.hoshi.features.mangareader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QueryStats
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.ContentType
import moe.antimony.hoshi.epub.MangaForecast
import moe.antimony.hoshi.epub.MangaPriorBook
import moe.antimony.hoshi.features.reader.BookReadingSummary
import moe.antimony.hoshi.epub.MangaProgress
import moe.antimony.hoshi.epub.ReadingStatistics
import moe.antimony.hoshi.epub.mangaAveragePageSeconds
import moe.antimony.hoshi.epub.mangaProgress
import moe.antimony.hoshi.features.reader.ReaderBottomPanel
import moe.antimony.hoshi.features.reader.ReaderStatisticsState
import moe.antimony.hoshi.features.reader.formatDurationSeconds
import moe.antimony.hoshi.features.reader.readerSheetDensityMetrics
import moe.antimony.hoshi.features.reader.readerSheetStyle
import moe.antimony.hoshi.features.statistics.formatStatisticsCount
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

@Composable
internal fun MangaStatisticsSheet(
    state: ReaderStatisticsState?,
    textState: MangaTextReadState?,
    pageIndex: Int,
    pageCount: Int,
    forecast: MangaForecast? = null,
    preparingForecast: Boolean = false,
    onToggleTracking: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetStyle = readerSheetStyle()
    ReaderBottomPanel(
        sheetStyle = sheetStyle,
        onDismiss = onDismiss,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(start = 20.dp, top = 4.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                MangaStatisticsHeader(
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    isTracking = state?.isTracking == true,
                    showToggle = state != null,
                    onToggleTracking = onToggleTracking,
                )
            }
            if (state == null) {
                item {
                    MangaStatisticsLoadingCard()
                }
            } else {
                item {
                    val allTime = state.allTime
                    val progress = remember(
                        allTime.charactersRead, allTime.readingTime, allTime.mangaPageSeconds,
                        pageIndex, pageCount, forecast,
                    ) {
                        allTime.mangaProgress(mangaStatisticsPosition(pageIndex), pageCount, forecast)
                    }
                    MangaStatisticsSection(
                        title = stringResource(R.string.reader_statistics_all_time),
                        icon = Icons.Rounded.QueryStats,
                        statistic = state.allTime,
                        charactersRead = textState?.allTimeCharacters,
                        accentColor = MaterialTheme.colorScheme.primary,
                        progress = progress,
                        forecast = forecast,
                        preparingForecast = preparingForecast,
                    )
                }
                item {
                    MangaStatisticsSection(
                        title = stringResource(R.string.reader_statistics_session),
                        icon = Icons.Rounded.Timer,
                        statistic = state.session,
                        charactersRead = textState?.sessionCharacters,
                        accentColor = MaterialTheme.colorScheme.secondary,
                    )
                }
                item {
                    MangaStatisticsSection(
                        title = stringResource(R.string.reader_statistics_today),
                        icon = Icons.Rounded.QueryStats,
                        statistic = state.today,
                        charactersRead = textState?.todayCharacters,
                        accentColor = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }
    }
}

@Composable
private fun MangaStatisticsHeader(
    pageIndex: Int,
    pageCount: Int,
    isTracking: Boolean,
    showToggle: Boolean,
    onToggleTracking: () -> Unit,
) {
    val progress = mangaPageProgress(pageIndex, pageCount)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.manga_statistics_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(
                            R.string.manga_statistics_page_of_format,
                            (pageIndex + 1).coerceIn(1, pageCount.coerceAtLeast(1)),
                            pageCount,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showToggle) {
                    IconButton(onClick = onToggleTracking) {
                        Icon(
                            imageVector = if (isTracking) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isTracking) {
                                stringResource(R.string.reader_statistics_pause)
                            } else {
                                stringResource(R.string.reader_statistics_start)
                            },
                        )
                    }
                }
            }
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            )
        }
    }
}

@Composable
private fun MangaStatisticsLoadingCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator()
            Text(
                text = stringResource(R.string.manga_statistics_loading),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(start = 16.dp),
            )
        }
    }
}


@Composable
private fun MangaStatisticsSection(
    title: String,
    icon: ImageVector,
    statistic: ReadingStatistics,
    accentColor: Color,
    charactersRead: Int? = null,
    progress: MangaProgress? = null,
    forecast: MangaForecast? = null,
    preparingForecast: Boolean = false,
) {
    val pageSeconds = if (progress != null) progress.secondsPerPage else {
        remember(statistic.charactersRead, statistic.readingTime) { statistic.mangaAveragePageSeconds() }
    }
    val metrics = readerSheetDensityMetrics()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
            MangaStatisticRow(
                stringResource(R.string.manga_statistics_page_turns),
                formatStatisticsCount(statistic.charactersRead),
            )
            if (progress != null && progress.pages != statistic.charactersRead) {
                MangaStatisticsDivider()
                MangaStatisticRow(
                    stringResource(R.string.manga_statistics_pace_pages),
                    formatStatisticsCount(progress.pages),
                )
            }
            if (charactersRead != null) {
                MangaStatisticsDivider()
                MangaStatisticRow(
                    stringResource(R.string.manga_statistics_characters_read),
                    formatStatisticsCount(charactersRead),
                )
            }
            MangaStatisticsDivider()
            MangaStatisticRow(
                stringResource(R.string.manga_statistics_pace),
                pageSeconds?.let { secondsPerPage ->
                    stringResource(
                        R.string.manga_statistics_pace_format,
                        String.format(Locale.getDefault(), "%.1f", 3600.0 / secondsPerPage),
                    )
                } ?: stringResource(R.string.manga_statistics_pace_pending),
            )
            MangaStatisticsDivider()
            MangaStatisticRow(
                stringResource(R.string.manga_statistics_reading_time),
                formatDurationSeconds(statistic.readingTime),
            )
            if (progress != null) {
                MangaStatisticsDivider()
                MangaStatisticRow(
                    stringResource(R.string.manga_statistics_pages_remaining),
                    formatStatisticsCount(progress.remainingPages),
                )
                MangaStatisticsDivider()
                MangaTimeToFinish(progress, forecast, preparingForecast)
            }
            Spacer(modifier = Modifier.height(metrics.statisticsSectionBottomPaddingDp.dp))
        }
    }
}

@Composable
private fun MangaTimeToFinish(progress: MangaProgress, forecast: MangaForecast?, preparing: Boolean) {
    val seconds = progress.remainingSeconds
    val estimate = when {
        progress.remainingPages == 0 -> stringResource(R.string.manga_statistics_estimate_finished)
        preparing -> stringResource(R.string.manga_statistics_estimating)
        seconds == null -> stringResource(R.string.manga_statistics_estimate_pending)
        forecast == null -> formatDurationSeconds(seconds)
        seconds < 60 -> stringResource(R.string.manga_statistics_estimate_under_minute)
        else -> {
            val minutes = (seconds / 60).roundToLong()
            when {
                minutes < 60 -> stringResource(R.string.manga_statistics_estimate_minutes, minutes)
                minutes % 60 == 0L -> stringResource(R.string.manga_statistics_estimate_hours, minutes / 60)
                else -> stringResource(R.string.manga_statistics_estimate_hours_minutes, minutes / 60, minutes % 60)
            }
        }
    }
    MangaStatisticRow(stringResource(R.string.manga_statistics_time_to_finish), estimate)
    if (preparing || forecast == null || seconds == null || seconds <= 0) return
    val hasText = remember(forecast.pageCharacters) { forecast.pageCharacters.any { it > 0 } }
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            text = stringResource(
                when {
                    !hasText -> R.string.manga_statistics_estimate_history
                    progress.historyBooks > 0 -> R.string.manga_statistics_estimate_text_history
                    else -> R.string.manga_statistics_estimate_text_current
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (progress.quickTurns > 0) {
            Text(
                text = pluralStringResource(R.plurals.manga_statistics_quick_turns, progress.quickTurns, progress.quickTurns),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MangaStatisticRow(label: String, value: String) {
    val metrics = readerSheetDensityMetrics()
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = metrics.statisticsRowVerticalPaddingDp.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(end = 8.dp))
        Text(text = value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MangaStatisticsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

internal fun List<BookReadingSummary>.mangaPriorBooks(currentId: String, currentSyncId: String?): List<MangaPriorBook> {
    // The current volume may have no summary yet. Exclude its other copies even on the first page.
    // Core picks one eligible copy per other sync ID after checking page counts and timing.
    return asSequence()
        .filter { it.contentType == ContentType.Mokuro && it.bookId != currentId }
        .filter { (it.pagesRead ?: 0) > 0 && it.charactersRead > 0 && it.totalSeconds.isFinite() && it.totalSeconds > 0 }
        .distinctBy { it.bookId }
        .filter { currentSyncId == null || it.syncId != currentSyncId }
        .map { MangaPriorBook(requireNotNull(it.pagesRead), it.charactersRead, it.totalSeconds, it.syncId) }
        .toList()
}

internal fun mangaStatisticsPosition(pageIndex: Int): Int =
    pageIndex.coerceIn(-1, Int.MAX_VALUE - 1) + 1

internal fun mangaStatisticsCounterAfterPageChange(
    currentCounter: Int,
    fromPageIndex: Int,
    toPageIndex: Int,
): Int =
    currentCounter.coerceAtLeast(0) + max(toPageIndex - fromPageIndex, 0)

/**
 * Whether a page change counts as reading for both the page counter and the OCR character
 * counter: only while statistics are tracking (a paused session records nothing, like the
 * time) and only for real turns, never for a "Go to page" jump.
 */
internal fun mangaPageChangeCountsAsRead(isTracking: Boolean, countAsRead: Boolean): Boolean =
    isTracking && countAsRead

internal fun mangaPageProgress(pageIndex: Int, pageCount: Int): Float {
    if (pageCount <= 0) return 0f
    return (mangaStatisticsPosition(pageIndex).toFloat() / pageCount.toFloat()).coerceIn(0f, 1f)
}
