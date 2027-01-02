package moe.antimony.hoshi.features.video

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.reader.DailyReading
import moe.antimony.hoshi.features.reader.formatDurationSeconds
import moe.antimony.hoshi.features.settings.GroupCard
import moe.antimony.hoshi.features.statistics.HeatmapLegend
import moe.antimony.hoshi.features.statistics.ReadingHeatmapGrid
import moe.antimony.hoshi.features.statistics.StatisticsBarRow
import moe.antimony.hoshi.features.statistics.TrendChartCard
import moe.antimony.hoshi.features.statistics.buildReadingHeatmap
import moe.antimony.hoshi.features.statistics.formatStatisticsDate
import moe.antimony.hoshi.features.statistics.rollingAverageSeries
import moe.antimony.hoshi.features.statistics.weekdayDistribution
import moe.antimony.hoshi.features.statistics.weekdayLabels
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.statistics.streakDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
internal fun VideoStatistics(onDismiss: () -> Unit) = VideoStatistics(null, onDismiss)

@Composable
internal fun VideoStatistics(currentMovieId: String?, onDismiss: () -> Unit) =
    MediaStatistics(MediaStudyKind.Video, currentMovieId, onDismiss)

private val VideoDashboard.podcast get() = kind == MediaStudyKind.Podcast
private val VideoDashboard.playbackLabel get() = if (podcast) R.string.podcasts_stats_listening else R.string.video_stats_watch
private val VideoDashboard.cuesLabel get() = if (podcast) R.string.podcasts_stats_cues else R.string.video_stats_cues
private val VideoDashboard.timeInfo get() = if (podcast) R.string.podcasts_stats_time_info else R.string.video_stats_time_info

/** Podcast playback can advance while this sheet is open, even without an episode change. */
internal fun mediaStatisticsTicks(resetHour: Int, clock: () -> ZonedDateTime = { ZonedDateTime.now() }) = flow {
    while (true) {
        val now = clock()
        val today = streakDate(now, resetHour)
        emit(today to now.zone)
        val reset = mediaReset(today.plusDays(1), resetHour, now.zone)
        delay(Duration.between(clock().toInstant(), reset).toMillis().coerceIn(100L, 30_000L))
    }
}

/** A periodic read must leave the goal slider enabled. Serialize the whole read or edit-and-read
 * so a delayed snapshot can never replace a newer edit. All requests originate on the UI thread. */
internal class MediaStatisticsState(private val load: suspend () -> VideoDashboard) {
    private val requests = Mutex()
    private var pending by mutableIntStateOf(0)
    val busy get() = pending > 0
    var data by mutableStateOf<VideoDashboard?>(null)
        private set
    var message by mutableIntStateOf(0)

    suspend fun refresh(@StringRes failure: Int, update: (suspend () -> Unit)? = null) {
        val blocking = update != null || data == null
        if (blocking) pending++
        try {
            requests.withLock {
                if (blocking || message == failure) message = 0
                update?.invoke()
                data = load()
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            message = failure
        } finally {
            if (blocking) pending--
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MediaStatistics(kind: MediaStudyKind, currentMovieId: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val container = LocalHoshiAppContainer.current
    val reader = container.readerSettingsRepository
    val settings by reader.settings.collectAsStateWithLifecycle(initialValue = null)
    // Reading settings opens a migration transaction. Reuse the observed value for every
    // refresh, including a refresh that completes after the user changed their reset hour.
    val resetHour by rememberUpdatedState(settings?.statisticsDayResetHour ?: return)
    val podcast = kind == MediaStudyKind.Podcast
    val saved = if (podcast) null else container.videoSavedStudy.state.collectAsStateWithLifecycle().value
    val store = remember(kind) { VideoStudyStore.get(context, kind) }
    val loadError = if (podcast) R.string.podcasts_stats_load_error else R.string.video_stats_load_error
    val scope = rememberCoroutineScope()
    val state = remember(store) { MediaStatisticsState { store.load(resetHour) } }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var history by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }

    fun refresh(@StringRes failure: Int = loadError, update: (suspend () -> Unit)? = null) {
        scope.launch { state.refresh(failure, update) }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) refresh(R.string.video_stats_export_error) {
            // Finish the file even if the activity closes while exporting.
            withContext(NonCancellable) { store.export(uri) }
            state.message = R.string.video_stats_exported
        }
    }
    fun back() {
        if (state.busy) return
        when {
            history -> { history = false; state.message = 0 }
            selected != null -> selected = null
            else -> onDismiss()
        }
    }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // Start in the dialog composition. A fast store read in the parent can finish
        // before this separate window subscribes, leaving its initial loading frame stale.
        var clockGeneration by remember { mutableIntStateOf(0) }
        LifecycleStartEffect(context, resetHour, clockGeneration) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { clockGeneration++ }
            }
            val filter = IntentFilter(Intent.ACTION_TIMEZONE_CHANGED).apply { addAction(Intent.ACTION_TIME_CHANGED) }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            // A single lifecycle registration owns the initial load and the rollover clock.
            val ticks = scope.launch {
                var first = true
                mediaStatisticsTicks(resetHour).collect { (today, zone) ->
                    val last = state.data
                    if (!state.busy && (first || last == null || last.historyUnavailable || last.today != today ||
                            last.zone != zone || last.resetHour != resetHour || last.version != store.version)) {
                        state.refresh(loadError)
                        first = false
                    }
                }
            }
            onStopOrDispose {
                ticks.cancel()
                context.unregisterReceiver(receiver)
            }
        }
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                val data = state.data
                val busy = state.busy
                val message = state.message
                val dashboard = remember(data, saved) {
                    data?.let { it.includingBatchCards(saved?.dailyAdds(it.resetHour).orEmpty()) }
                }
                val episode = dashboard?.episodes?.firstOrNull { it.latest.movieId == selected }
                val nested = episode != null || history
                Row(Modifier.widthIn(max = 780.dp).fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (nested) IconButton(onClick = ::back) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back))
                    }
                    Text(if (history) stringResource(R.string.video_stats_history) else
                        episode?.latest?.title ?: stringResource(if (podcast) R.string.podcasts_stats_title else R.string.video_stats_title),
                        style = MaterialTheme.typography.titleLarge, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (tab == 2 && !nested) IconButton(onClick = { history = true }) {
                        Icon(Icons.Rounded.Tune, stringResource(R.string.video_stats_history))
                    }
                    TextButton(onClick = onDismiss, enabled = !busy || dashboard == null) {
                        Text(stringResource(R.string.action_done))
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val notice = if (message == 0 && dashboard?.historyUnavailable == true) loadError else message
                if (notice != 0) {
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(notice), Modifier.weight(1f),
                            color = if (message == R.string.video_stats_exported) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error)
                        if (dashboard == null || notice == loadError) TextButton(onClick = { refresh() }) { Text(stringResource(R.string.action_retry)) }
                    }
                }
                if (dashboard == null) return@Column
                if (!nested) {
                    PrimaryTabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.background) {
                        listOf(R.string.statistics_tab_overview, R.string.statistics_trends_title, R.string.video_stats_episodes)
                            .forEachIndexed { i, label ->
                                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(stringResource(label)) })
                            }
                    }
                }
                Box(Modifier.widthIn(max = 780.dp).fillMaxWidth().weight(1f)) {
                    when {
                        history -> HistoryOptions(dashboard, busy,
                            toggle = { refresh(R.string.video_stats_save_error) { store.recording(it) } },
                            clear = { refresh(R.string.video_stats_save_error) { store.clear(); query = "" } },
                            export = { export.launch(if (podcast) "Seiun-Podcast.jsonl" else "Seiun-Video.jsonl") })
                        episode != null -> EpisodeDetail(episode, dashboard)
                        tab == 0 -> VideoOverview(dashboard, busy) { goal ->
                            refresh(R.string.video_stats_save_error) { store.goal(goal, resetHour) }
                        }
                        tab == 1 -> VideoTrends(dashboard)
                        else -> EpisodeList(dashboard, currentMovieId, query, { query = it }, { selected = it })
                    }
                }
            }
        }
    }
}

private fun elapsed(ms: Long) = formatDurationSeconds(ms / 1000.0)
private fun count(value: Long) = NumberFormat.getIntegerInstance().format(value)
private val spacing = Arrangement.spacedBy(12.dp)
private val listPadding = PaddingValues(16.dp)

@Composable
private fun StudyCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    GroupCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Value(@StringRes label: Int, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = spacing) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Measures(data: VideoDashboard, stats: VideoStudyMetrics, details: Boolean = false) {
    if (details) Value(R.string.video_stats_total, elapsed(stats.elapsedMs))
    Value(data.playbackLabel, elapsed(stats.watchedMs))
    if (details) Value(R.string.video_stats_paused, elapsed(stats.pausedMs))
    Value(R.string.video_stats_focus, elapsed(stats.focusedMs))
    Value(R.string.video_stats_taps, count(stats.wordTaps))
    Value(R.string.video_stats_lookups, count(stats.lookups))
    Value(R.string.video_stats_translations, count(stats.translations))
    Value(data.cuesLabel, count(stats.cues))
    if (!data.podcast) Value(R.string.video_stats_cards, count(stats.cards))
    if (details) {
        Value(R.string.video_stats_pauses, count(stats.pauses))
        Value(R.string.video_stats_inputs, count(stats.inputs))
        Value(R.string.video_stats_seeks, count(stats.seeks))
        Value(if (data.podcast) R.string.podcasts_stats_replays else R.string.video_stats_rewinds, count(stats.replays))
        if (!data.podcast) Value(R.string.video_stats_frames, count(stats.frames))
        if (stats.translationRequests > 0) Value(R.string.video_stats_requests, count(stats.translationRequests))
        if (stats.linesSaved > 0) Value(R.string.video_stats_lines_saved, count(stats.linesSaved))
        Value(R.string.video_stats_completions, count(stats.completions))
    }
}

@Composable
private fun VideoOverview(data: VideoDashboard, busy: Boolean, goal: (Int) -> Unit) {
    val reading = remember(data) {
        data.days.map { (date, value) -> DailyReading(date.toString(), value.metrics.watchedMs / 1000.0, 0) }
    }
    val today = data.days[data.today]?.metrics ?: VideoStudyMetrics()
    LazyColumn(verticalArrangement = spacing, contentPadding = listPadding) {
        item {
            StudyCard(stringResource(R.string.statistics_today_title)) {
                Caption(formatStatisticsDate(data.today.toString()))
                Text(elapsed(today.watchedMs), style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Caption(stringResource(data.playbackLabel))
                Value(R.string.video_stats_focus, elapsed(today.focusedMs))
                Value(R.string.video_stats_taps, count(today.wordTaps))
                Value(R.string.video_stats_translations, count(today.translations))
                Value(data.cuesLabel, count(today.cues))
                if (!data.historyUnavailable && (data.recording || data.episodes.isNotEmpty())) TodayTimeline(data)
            }
        }
        item { GoalCard(data, today, busy, goal) }
        item {
            StudyCard(stringResource(R.string.video_stats_all_time)) {
                Measures(data, data.totals)
                Caption(stringResource(data.timeInfo))
            }
        }
        item {
            StudyCard(stringResource(R.string.statistics_heatmap_title)) {
                val heatmap = remember(reading, data.today) { buildReadingHeatmap(reading, data.today) }
                ReadingHeatmapGrid(heatmap, Modifier.align(Alignment.CenterHorizontally))
                HeatmapLegend(stringResource(R.string.statistics_heatmap_less),
                    stringResource(R.string.statistics_heatmap_more), Modifier.align(Alignment.End))
            }
        }
        item {
            StudyCard(stringResource(R.string.statistics_weekday_title)) {
                val weekdays = remember(reading) { weekdayDistribution(reading) }
                val peak = (weekdays.maxOrNull() ?: 0.0).coerceAtLeast(1.0)
                weekdayLabels().forEachIndexed { i, label ->
                    StatisticsBarRow(label, formatDurationSeconds(weekdays[i]), (weekdays[i] / peak).toFloat())
                }
            }
        }
    }
}

@Composable
internal fun GoalCard(data: VideoDashboard, today: VideoStudyMetrics, busy: Boolean, onGoal: (Int) -> Unit) {
    val streak = data.streak
    var slider by remember(data.goal) { mutableIntStateOf(data.goal) }
    // Keep the draft during the write. Reconcile only once the saved value is available.
    LaunchedEffect(busy) { if (!busy) slider = data.goal }
    var exact by rememberSaveable { mutableStateOf(false) }
    StudyCard(pluralStringResource(R.plurals.statistics_streak_days, streak.current, streak.current)) {
        Caption(listOf(pluralStringResource(R.plurals.statistics_streak_longest_days, streak.longest, streak.longest),
            pluralStringResource(R.plurals.statistics_streak_goal_days, streak.daysMet, streak.daysMet)).joinToString(" · "))
        val goalMs = data.goal * 60_000L
        LinearProgressIndicator(progress = { (today.watchedMs.toFloat() / goalMs).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        Caption(if (today.watchedMs >= goalMs) stringResource(R.string.statistics_streak_today_done)
            else stringResource(R.string.statistics_streak_today_progress_format, elapsed(today.watchedMs), elapsed(goalMs)))
        Value(R.string.statistics_streak_goal, stringResource(R.string.statistics_streak_goal_minutes_format, slider))
        Slider(value = slider.toFloat().coerceAtMost(120f), onValueChange = { slider = it.roundToInt() },
            onValueChangeFinished = { if (slider != data.goal) onGoal(slider) }, valueRange = 1f..120f,
            steps = 118, enabled = !busy)
        TextButton(onClick = { exact = true }, enabled = !busy) { Text(stringResource(R.string.video_stats_set_goal)) }
        Caption(stringResource(R.string.video_stats_goal_info,
            LocalTime.of(data.resetHour, 0).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))))
    }
    if (exact) {
        var text by rememberSaveable { mutableStateOf(data.goal.toString()) }
        val minutes = text.toIntOrNull()?.takeIf { it in 1..600 }
        AlertDialog(onDismissRequest = { exact = false },
            title = { Text(stringResource(R.string.statistics_streak_goal)) },
            text = {
                OutlinedTextField(text, { text = it.filter(Char::isDigit).take(3) },
                    singleLine = true, isError = minutes == null, label = { Text(stringResource(R.string.video_stats_minutes)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            },
            confirmButton = {
                TextButton(enabled = !busy && minutes != null, onClick = { exact = false; minutes?.let(onGoal) }) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = { TextButton(onClick = { exact = false }) { Text(stringResource(R.string.action_cancel)) } })
    }
}

@Composable
private fun TodayTimeline(data: VideoDashboard) {
    val byTitle = remember(data) {
        data.timeline().entries.sortedByDescending { it.value.sum() }
    }
    HorizontalDivider()
    Text(stringResource(R.string.statistics_today_timeline), style = MaterialTheme.typography.titleSmall)
    if (byTitle.isEmpty()) {
        Caption(stringResource(R.string.video_stats_timeline_empty))
        return
    }
    val colors = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.secondary, MaterialTheme.colorScheme.outline)
    val other = stringResource(R.string.video_stats_timeline_other)
    val rows = remember(byTitle, other) {
        val top = byTitle.take(3).map { it.key to it.value }
        if (byTitle.size <= 3) top else top + (other to LongArray(24) { hour -> byTitle.drop(3).sumOf { it.value[hour] } })
    }
    val values = remember(rows) { List(24) { hour -> rows.sumOf { it.second[hour] } } }
    var hour by remember(values, data.today, data.resetHour) { mutableIntStateOf(values.indexOfLast { it > 0 }.coerceAtLeast(0)) }
    val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    val readout = stringResource(R.string.video_stats_timeline_selected,
        LocalTime.of((hour + data.resetHour) % 24, 0).format(time), elapsed(values[hour]))
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(92.dp).semantics { contentDescription = readout }
        .pointerInput(values, data.today, data.resetHour) { detectTapGestures { hour = (it.x * 24 / size.width).toInt().coerceIn(0, 23) } }) {
        val width = size.width / 24f
        val peak = (values.maxOrNull() ?: 0L).coerceAtLeast(1)
        drawRect(grid.copy(alpha = 0.4f), Offset(width * hour, 0f), Size(width, size.height))
        for (i in 0..4) drawLine(grid, Offset(6 * i * width, 0f), Offset(6 * i * width, size.height))
        for (i in 0..23) {
            var y = size.height
            rows.forEachIndexed { n, (_, row) ->
                val height = size.height * row[i] / peak
                y -= height
                if (height > 0) drawRect(colors[n], Offset(width * (i + 0.1f), y), Size(width * 0.8f, height))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf(0, 6, 12, 18, 23).forEach { Caption(LocalTime.of((it + data.resetHour) % 24, 0).format(time)) }
    }
    Caption(readout)
    rows.forEachIndexed { i, (title, times) ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Canvas(Modifier.size(8.dp)) { drawCircle(colors[i]) }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Caption(elapsed(times.sum()))
        }
    }
}

private enum class VideoTrend(@param:StringRes val label: Int, val duration: Boolean = false, val read: (VideoStudyMetrics) -> Long) {
    Watch(R.string.video_stats_watch, true, VideoStudyMetrics::watchedMs),
    Focus(R.string.video_stats_focus, true, VideoStudyMetrics::focusedMs),
    Taps(R.string.video_stats_taps, read = VideoStudyMetrics::wordTaps),
    Translations(R.string.video_stats_translations, read = VideoStudyMetrics::translations),
    Cues(R.string.video_stats_cues, read = VideoStudyMetrics::cues),
    Cards(R.string.video_stats_cards, read = VideoStudyMetrics::cards),
}

@Composable
private fun VideoTrends(data: VideoDashboard) {
    var range by rememberSaveable { mutableIntStateOf(30) }
    val days = remember(data, range) {
        data.days.filterKeys { it > data.today.minusDays(range.toLong()) }
    }
    val totals = remember(days) { VideoStudyMetrics().apply { days.values.forEach { this += it.metrics } } }
    LazyColumn(contentPadding = listPadding, verticalArrangement = spacing) {
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = spacing) {
                for (n in listOf(7, 14, 30, 90)) {
                    FilterChip(selected = n == range, onClick = { range = n }, label = {
                        Text(pluralStringResource(R.plurals.statistics_trends_range_days, n, n))
                    })
                }
            }
        }
        item { StudyCard(stringResource(R.string.video_stats_range, range)) { Measures(data, totals, true) } }
        items(VideoTrend.entries.filterNot { data.podcast && it == VideoTrend.Cards }) { trend ->
            val points = remember(data, range, trend) {
                rollingAverageSeries(data.days.mapValues { trend.read(it.value.metrics).toDouble() }, data.today, range)
            }
            val number = remember { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 } }
            val format: (Double) -> String = { if (trend.duration) elapsed(it.roundToLong()) else number.format(it) }
            val label = when (trend) {
                VideoTrend.Watch -> data.playbackLabel
                VideoTrend.Cues -> data.cuesLabel
                else -> trend.label
            }
            TrendChartCard(title = stringResource(label), points = points,
                formatValue = format, formatTick = format)
        }
    }
}

@Composable
private fun EpisodeLabel(row: VideoStudySession) {
    val number = when {
        row.season != null && row.episode != null -> stringResource(R.string.video_season_episode, row.season, row.episode)
        row.episode != null -> stringResource(R.string.video_episode_number, row.episode)
        row.season != null -> stringResource(R.string.video_season_number, row.season)
        else -> null
    }
    val label = listOfNotNull(row.show?.takeIf { it != row.title }, number).joinToString(" · ")
    if (label.isNotEmpty()) Caption(label)
}

@Composable
private fun EpisodeList(data: VideoDashboard, currentId: String?, query: String, search: (String) -> Unit, select: (String) -> Unit) {
    val date = remember(data.zone) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(data.zone) }
    val results = remember(data, currentId, query) {
        val term = query.trim()
        data.episodes.filter {
            val row = it.latest
            listOfNotNull(row.title, row.show, row.episode?.toString()).any { field -> field.contains(term, true) }
        }.sortedByDescending { it.latest.movieId == currentId }
    }
    LazyColumn(contentPadding = listPadding, verticalArrangement = spacing) {
        if (!data.recording) item { Caption(stringResource(R.string.video_stats_disabled)) }
        if (data.incomplete) item { Caption(stringResource(R.string.video_stats_incomplete)) }
        if (data.episodes.isNotEmpty()) item {
            OutlinedTextField(value = query, onValueChange = search, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.video_stats_search)) })
        }
        if (!data.historyUnavailable && results.isEmpty() && (data.recording || data.episodes.isNotEmpty())) item {
            Caption(stringResource(when {
                data.episodes.isNotEmpty() -> R.string.video_no_results
                data.podcast -> R.string.podcasts_stats_empty
                else -> R.string.video_stats_empty
            }))
        }
        items(results, key = { it.latest.movieId }) { episode ->
            val row = episode.latest
            val stats = episode.metrics
            GroupCard {
                Column(Modifier.fillMaxWidth().clickable { select(row.movieId) }.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (row.movieId == currentId) Text(stringResource(R.string.video_stats_current),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    EpisodeLabel(row)
                    Text(row.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (stats.elapsedMs > 0) LinearProgressIndicator(
                        progress = { (stats.watchedMs.toFloat() / stats.elapsedMs).coerceIn(0f, 1f) },
                        trackColor = MaterialTheme.colorScheme.tertiary, modifier = Modifier.fillMaxWidth())
                    Value(R.string.video_stats_first_finish,
                        episode.firstFinishMs?.let(::elapsed) ?: stringResource(R.string.video_stats_unfinished))
                    Value(R.string.video_stats_total,
                        stringResource(R.string.video_stats_time_mark, elapsed(stats.elapsedMs), elapsed(stats.pausedMs)))
                    Value(data.playbackLabel, elapsed(stats.watchedMs))
                    Caption(stringResource(R.string.video_stats_counts, count(stats.wordTaps), count(stats.translations)))
                    Caption(stringResource(R.string.video_stats_session_count, episode.sessions.size) + " · " +
                        date.format(Instant.ofEpochMilli(row.endedMs)))
                }
            }
        }
    }
}

@Composable
private fun EpisodeDetail(episode: VideoStudyEpisode, data: VideoDashboard) {
    val date = remember(data.zone) { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(data.zone) }
    LazyColumn(contentPadding = listPadding, verticalArrangement = spacing) {
        item {
            StudyCard(episode.latest.title) {
                EpisodeLabel(episode.latest)
                if (episode.latest.durationMs > 0) {
                    LinearProgressIndicator(
                        progress = { (episode.latest.positionMs.toFloat() / episode.latest.durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                    Caption(stringResource(R.string.video_stats_position,
                        videoTime(episode.latest.positionMs), videoTime(episode.latest.durationMs)))
                }
                Value(R.string.video_stats_first_finish,
                    episode.firstFinishMs?.let(::elapsed) ?: stringResource(R.string.video_stats_unfinished))
                Measures(data, episode.metrics, true)
                Caption(stringResource(data.timeInfo))
                Caption(stringResource(R.string.video_stats_count_help))
            }
        }
        item { Text(stringResource(R.string.video_stats_sessions), style = MaterialTheme.typography.titleMedium) }
        items(episode.sessions, key = { it.id }) { row ->
            var expanded by rememberSaveable { mutableStateOf(false) }
            GroupCard {
                Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(date.format(Instant.ofEpochMilli(row.startedMs)), style = MaterialTheme.typography.titleMedium)
                    Caption(stringResource(R.string.video_stats_position, videoTime(row.startPositionMs), videoTime(row.positionMs)))
                    if (expanded) Measures(data, row.metrics, true)
                    else Value(R.string.video_stats_total, stringResource(R.string.video_stats_time_mark,
                        elapsed(row.metrics.elapsedMs), elapsed(row.metrics.pausedMs)))
                }
            }
        }
    }
}

@Composable
private fun HistoryOptions(data: VideoDashboard, busy: Boolean, toggle: (Boolean) -> Unit, clear: () -> Unit, export: () -> Unit) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val available = !busy && data.episodes.isNotEmpty()
    LazyColumn(contentPadding = listPadding, verticalArrangement = spacing) {
        item {
            StudyCard(stringResource(R.string.video_stats_episodes)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = spacing) {
                    Text(stringResource(R.string.video_stats_record), modifier = Modifier.weight(1f))
                    Switch(checked = data.recording, onCheckedChange = toggle, enabled = !busy)
                }
                Caption(stringResource(R.string.video_stats_record_help))
                Value(R.string.video_stats_storage, Formatter.formatShortFileSize(LocalContext.current, data.bytes))
                if (data.incomplete) Caption(stringResource(R.string.video_stats_incomplete))
            }
        }
        item {
            StudyCard(stringResource(R.string.video_stats_history)) {
                Caption(stringResource(if (data.podcast) R.string.podcasts_stats_export_info else R.string.video_stats_export_info))
                OutlinedButton(onClick = export, enabled = available) { Text(stringResource(R.string.video_stats_export)) }
                TextButton(onClick = { confirm = true }, enabled = available,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.video_stats_clear))
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.video_stats_clear)) },
        text = { Text(stringResource(R.string.video_stats_confirm_clear)) },
        confirmButton = { TextButton(onClick = { confirm = false; clear() }, enabled = available) {
            Text(stringResource(R.string.action_clear), color = MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.action_cancel)) } },
    )
}
