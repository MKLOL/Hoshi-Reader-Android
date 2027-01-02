package moe.antimony.hoshi.features.video

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.StudyUploadStatus
import moe.antimony.hoshi.features.anki.findSelectedDeck
import moe.antimony.hoshi.features.anki.findSelectedNoteType
import moe.antimony.hoshi.features.anki.studyDeck
import moe.antimony.hoshi.features.reader.ReaderSettings

@Composable
internal fun SavedLessonButton(subtitle: SavedSubtitle, current: VideoMark?) {
    val store = LocalHoshiAppContainer.current.videoSavedStudy
    val scope = rememberCoroutineScope()
    var remove by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val batch by store.batch.collectAsStateWithLifecycle()
    IconButton({
        if (current != null) remove = true else {
            saving = true
            scope.launch {
                try { failed = !store.add(VideoMark(subtitle)) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { failed = true }
                finally { saving = false }
            }
        }
    }, enabled = !saving && batch?.finished != false) {
        if (current == null) Icon(Icons.Rounded.BookmarkBorder, stringResource(R.string.video_save_lesson))
        else Icon(Icons.Rounded.Bookmark, stringResource(R.string.video_unsave_lesson), tint = MaterialTheme.colorScheme.primary)
    }
    if (current != null && remove) RemoveMark(current, { failed = true }) { remove = false }
    if (failed) Text(stringResource(R.string.video_bad_storage), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun RemoveMark(mark: VideoMark, failed: () -> Unit, close: () -> Unit) {
    val store = LocalHoshiAppContainer.current.videoSavedStudy
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = close,
        title = { Text(mark.word?.expression ?: mark.subtitle.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Text(stringResource(R.string.video_saved_remove)) },
        confirmButton = { TextButton({
            scope.launch {
                try { store.remove(mark) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { failed() }
                close()
            }
        }) { Text(stringResource(R.string.action_delete)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.action_cancel)) } })
}

private data class BatchConfirmation(val destination: VideoDestination, val items: List<VideoMark>)

@Composable
internal fun VideoBatchProgress(store: VideoSavedStudy, batch: VideoBatch?, clearConfirmation: () -> Unit) {
    val activity = LocalActivity.current
    // Consent never survives a pause. Only stop a confirmed batch when the panel
    // closes or becomes hidden, not during a temporary pause or host recreation.
    LifecycleResumeEffect(store) {
        onPauseOrDispose { clearConfirmation() }
    }
    LifecycleStartEffect(store, activity) {
        onStopOrDispose {
            if (activity?.isChangingConfigurations != true && store.batch.value?.finished == false) store.stop()
        }
    }
    if (batch == null || batch.finished) return
    AlertDialog(onDismissRequest = {}, text = {
        Column(Modifier.keepScreenOn(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.video_batch_progress, batch.done, batch.size))
            LinearProgressIndicator(progress = { batch.done.toFloat() / batch.size }, modifier = Modifier.fillMaxWidth())
        }
    }, confirmButton = {
        TextButton(store::stop, enabled = !batch.stopping) { Text(stringResource(R.string.video_batch_stop)) }
    })
}

@Composable
internal fun VideoSavedStudyView(
    library: VideoLibraryState,
    close: () -> Unit,
    player: VideoPlayback? = null,
    cues: List<VideoCue> = emptyList(),
    play: ((VideoCue) -> Unit)? = null,
) {
    val container = LocalHoshiAppContainer.current
    val store = container.videoSavedStudy
    val index by store.state.collectAsStateWithLifecycle()
    val batch by store.batch.collectAsStateWithLifecycle()
    val unavailable by store.error.collectAsStateWithLifecycle()
    val problems by store.problems.collectAsStateWithLifecycle()
    val repository = container.ankiRepository
    val reader by container.readerSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val destination by remember(container) { container.videoDestinations() }.collectAsStateWithLifecycle(initialValue = null)
    fun playableLine(line: SavedSubtitle): SavedSubtitle {
        if (line.canExport || player == null || line.movieId != player.movie.id || cues.none(line::sameCue)) return line
        return line.withPlayableClip(SavedSubtitle.of(player, line.cue))
    }
    val context = LocalContext.current.applicationContext
    var tab by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val words = tab ?: (batch != null || index?.items?.any { it.word != null } == true)
    LaunchedEffect(index) { if (index != null && tab == null) tab = words }
    var query by rememberSaveable { mutableStateOf("") }
    var checked by remember { mutableStateOf(emptySet<String>()) }
    var remove by remember { mutableStateOf<VideoMark?>(null) }
    var failed by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<CardRequest?>(null) }
    var lesson by remember { mutableStateOf<VideoMark?>(null) }
    var confirmation by remember { mutableStateOf<BatchConfirmation?>(null) }
    val matches = remember(index, words, query) {
        index?.items.orEmpty().filter { (it.word != null) == words && it.matches(query.trim()) }
    }
    val selected = remember(index, checked, query) { index?.selected(checked, query.trim()).orEmpty() }
    val hidden = remember(index, checked, query) {
        index?.items.orEmpty().count { it.id in checked && !it.matches(query.trim()) }
    }
    val running = batch?.finished == false
    val target = destination
    VideoStudyPanel(R.string.video_saved_study, close) {
        PrimaryTabRow(selectedTabIndex = if (words) 1 else 0) {
            Tab(!words, { tab = false }, text = { Text(stringResource(R.string.video_saved_lessons)) })
            Tab(words, { tab = true }, text = { Text(stringResource(R.string.video_saved_words)) })
        }
        OutlinedTextField(query, { query = it }, singleLine = true,
            placeholder = { Text(stringResource(R.string.video_saved_search)) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
        if (unavailable || failed) Text(stringResource(R.string.video_bad_storage),
            Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
        if (index == null && !unavailable) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (words && matches.isNotEmpty()) {
            val bulk = remember(index, query) { index?.bulkIds(query.trim()).orEmpty() }
            val all = selected.isNotEmpty() && checked.containsAll(bulk)
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({
                    checked = if (all) checked - selected.map { it.id }.toSet() else checked + bulk
                }, enabled = !running && (all || bulk.isNotEmpty()), modifier = Modifier.weight(1f)) {
                    Text(stringResource(if (all) R.string.video_clear_matching else R.string.video_select_matching))
                }
                Button({ target?.let { confirmation = BatchConfirmation(it, selected) } },
                    enabled = !running && library.ready && selected.isNotEmpty() && target?.ready == true,
                    modifier = Modifier.weight(1f).testTag("video-batch-add")) {
                    Text(stringResource(R.string.video_batch_add, selected.size))
                }
            }
            target?.problem?.let { message ->
                Text(stringResource(message), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            if (words) {
                item { StudyUploadStatus(repository, Modifier.padding(horizontal = 16.dp)) }
                if (hidden > 0) item {
                    Text(stringResource(R.string.video_batch_hidden, hidden), Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            if (matches.isEmpty() && index != null) item {
                Text(stringResource(if (words) R.string.video_queue_empty else R.string.video_saved_empty),
                    Modifier.padding(16.dp))
            }
            items(matches, key = { it.id }) { mark ->
                val subtitle = mark.subtitle
                val word = mark.word
                val movie = library.movies.firstOrNull { it.id == subtitle.movieId }
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (word != null) Checkbox(mark.id in checked, {
                        checked = if (it) checked + mark.id else checked - mark.id
                    }, enabled = !running && subtitle.canExport)
                    Column(Modifier.weight(1f).clickable {
                        if (word != null) preview = CardRequest(playableLine(subtitle), movie, existing = mark)
                        else lesson = mark
                    }.padding(horizontal = 6.dp, vertical = 10.dp)) {
                        Text(subtitle.title + " · " + videoTime(subtitle.start), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary)
                        if (word != null) {
                            Text(listOf(word.expression, word.reading).distinct().joinToString("　"),
                                style = MaterialTheme.typography.titleMedium)
                            if (word.meaning.isNotBlank()) Text(word.meaning, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        RecentJapanese(subtitle.cue, savedVideoFurigana(subtitle.movieId, player))
                        if (word != null && !subtitle.canExport) Text(stringResource(R.string.video_clip_repair),
                            color = MaterialTheme.colorScheme.error)
                        if (word == null) RecentTranslation(subtitle.cue.translation)
                        if (mark.unconfirmed) Text(stringResource(R.string.video_batch_uncertain), color = MaterialTheme.colorScheme.error)
                        problems[mark.id]?.let { reason ->
                            Text(stringResource(reason), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    IconButton({ remove = mark }, enabled = !running) {
                        Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.action_delete))
                    }
                }
                HorizontalDivider()
            }
        }
    }
    remove?.let { RemoveMark(it, { failed = true }) { remove = null } }
    lesson?.let { mark ->
        val line = mark.subtitle
        val movie = library.movies.firstOrNull { it.id == line.movieId }
        val grammar = movie?.let { rememberVideoGrammar(it, library.owner, true) }
        LaunchedEffect(index) { if (index?.items?.contains(mark) == false) lesson = null }
        VideoStudyPanel(R.string.video_saved_lessons, { lesson = null }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                Text(line.title, style = MaterialTheme.typography.titleLarge)
                val current = cues.firstOrNull(line::sameCue)
                if (play != null && player != null && current != null &&
                    line.replayable(player.movie.id, player.delayMs, player.duration)) {
                    TextButton({ play(current) }) { Text(stringResource(R.string.video_play_here)) }
                }
                val clip = playableLine(line)
                VideoStudyNotes(line.cue, savedVideoFurigana(line.movieId, player), clip.delay, grammar, clip, movie)
            }
        }
    }
    preview?.let { VideoCardPreview(it) { preview = null } }
    confirmation?.let { alert ->
        val confirmed = alert.destination
        val settings = confirmed.settings
        val retarget = confirmed.needsRetarget(alert.items)
        val retry = alert.items.any { it.unconfirmed }
        var accepted by remember(alert) { mutableStateOf(false) }
        var checkedDestination by remember(alert) { mutableStateOf(false) }
        val label = if (confirmed.account.useBookSync) stringResource(R.string.video_batch_sync,
            confirmed.username ?: confirmed.account.activeAccount.orEmpty().take(8), settings.studyDeck)
        else stringResource(R.string.video_batch_anki, settings.backendKind.name,
            settings.findSelectedDeck(settings.availableDecks)?.name.orEmpty(),
            settings.findSelectedNoteType(settings.availableNoteTypes)?.name.orEmpty())
        val changed = confirmed != target || alert.items != selected
        AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(stringResource(R.string.video_batch_destination, alert.items.size, label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.video_batch_info))
                    if (hidden > 0) Text(stringResource(R.string.video_batch_hidden, hidden))
                    if (retry) {
                        Text(stringResource(R.string.video_batch_uncertain), color = MaterialTheme.colorScheme.error)
                        Row(Modifier.fillMaxWidth().clickable { checkedDestination = !checkedDestination },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checkedDestination, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                            Text(stringResource(R.string.video_batch_retry_confirmation))
                        }
                    }
                    if (retarget) Row(Modifier.fillMaxWidth().clickable { accepted = !accepted },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(accepted, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                        Text(stringResource(R.string.video_batch_retarget, label))
                    }
                    if (changed) Text(stringResource(R.string.study_card_destination_changed), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton({
                    confirmation = null
                    val reset = reader.statisticsDayResetHour
                    store.send(alert.items, reset, confirmed.key) { mark, raw ->
                        exportVideoMark(context, repository, confirmed, library.movies, mark, raw)
                    }
                    checked = checked - alert.items.map { it.id }.toSet()
                }, enabled = !changed && (!retarget || accepted) && (!retry || checkedDestination)) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = { TextButton({ confirmation = null }) { Text(stringResource(R.string.action_cancel)) } })
    }
    VideoBatchProgress(store, batch) { confirmation = null }
    batch?.let { result ->
        if (result.finished) {
            val reset = reader.statisticsDayResetHour
            val tally by produceState(result.celebration(index, ZonedDateTime.now(), reset), result, index, reset) {
                do {
                    value = result.celebration(index, ZonedDateTime.now(), reset)
                    if (value == null) break
                    delay(60_000)
                } while (true)
            }
            AlertDialog(onDismissRequest = store::dismiss,
                title = tally?.let { count -> @Composable {
                    Text(pluralStringResource(R.plurals.video_batch_today, count, count))
                } },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.video_batch_summary, result.added, result.offline, result.failed))
                        if (result.missingPronunciation > 0) Text(stringResource(R.string.video_batch_missing_pronunciation,
                            result.missingPronunciation))
                        if (result.remaining > 0) Text(stringResource(R.string.video_batch_remaining, result.remaining))
                        if (result.failed > 0) Text(stringResource(R.string.video_batch_retry))
                    }
                },
                confirmButton = { TextButton(store::dismiss) { Text(stringResource(R.string.action_done)) } })
        }
    }
}
