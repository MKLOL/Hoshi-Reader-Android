package moe.antimony.hoshi.features.video

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.theme.LocalHoshiEInkMode

internal class LibraryEntry(val local: VideoMovie?, val remote: CloudVideo?) {
    val id = remote?.id ?: requireNotNull(local).id
    val title = remote?.title ?: requireNotNull(local).title
    val series = if (remote != null) remote.series else local?.series
}

/**
 * Keep a shortcut the user pressed in place through completion. Play must not start the next download.
 * An active transfer comes next. A failed one stays in the show's folder with its Retry button.
 */
internal fun showShortcut(
    episodes: List<LibraryEntry>, pinned: String?, downloads: Map<String, VideoDownload>, next: CloudVideo?,
): LibraryEntry? = episodes.firstOrNull { it.id == pinned }
    ?: episodes.firstOrNull { it.remote != null && downloads[it.id]?.error == null && it.id in downloads }
    ?: episodes.firstOrNull { it.id == next?.id }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VideoShowBrowser(
    state: VideoLibraryState,
    modifier: Modifier,
    onPlay: (String) -> Unit,
    onBrowse: () -> Unit,
    onDownload: (CloudVideo) -> Unit,
    onCancel: (String) -> Unit,
    onAdd: () -> Unit,
    onSeparate: () -> Unit,
    onRemove: (VideoMovie) -> Unit,
    onUpload: (VideoMovie) -> Unit,
) {
    var cloud by rememberSaveable { mutableStateOf(false) }
    var localFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var remoteFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var menuVisible by remember { mutableStateOf(false) }
    val selection = if (cloud) remoteFolder else localFolder
    val folders = remember(cloud, state.movies, state.cloud) {
        val entries = if (cloud) {
            val movies = state.movies.associateBy { it.id }
            state.cloud.orEmpty().map { LibraryEntry(movies[it.id], it) }
        } else state.movies.map { LibraryEntry(it, null) }
        videoFolders(entries, LibraryEntry::title, LibraryEntry::series)
    }
    val folder = folders.firstOrNull { it.key == selection && it.name != null }
    // Cached folders stay browsable during a refresh or outage, but their recommendations may be stale.
    val canSuggest = cloud && !state.listing && state.listError == null
    val suggestions = remember(folders, canSuggest) {
        if (!canSuggest) emptyMap() else folders.filter { it.name != null }.associate { group ->
            group.key to suggestedEpisode(group.episodes.mapNotNull { it.remote }, group.episodes.mapNotNull { it.local })
        }
    }
    val openCloud = {
        remoteFolder = localFolder
        cloud = true
        onBrowse()
    }
    val back = {
        when {
            cloud && folder != null -> remoteFolder = null
            cloud -> cloud = false
            else -> localFolder = null
        }
    }
    BackHandler(enabled = cloud || folder != null, onBack = back)
    // A restored screen or an account switch can leave no catalogue to display.
    LaunchedEffect(cloud, state.cloud == null) {
        if (cloud && state.cloud == null && !state.listing && state.listError == null) onBrowse()
    }
    // Removing the last episode or switching accounts must not leave a stale directory open.
    LaunchedEffect(cloud, selection, folder == null, state.ready, state.cloud != null) {
        if (folder == null && selection != null) {
            if (cloud && state.cloud != null) remoteFolder = null
            if (!cloud && state.ready) localFolder = null
        }
    }

    Column(modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        horizontalAlignment = Alignment.CenterHorizontally) {
        TopAppBar(
            title = {
                Column {
                    if (cloud && folder != null) Text(stringResource(R.string.video_sync),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(folder?.name ?: stringResource(if (cloud) R.string.video_sync else R.string.video_title),
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            },
            windowInsets = WindowInsets(0),
            navigationIcon = {
                if (cloud || folder != null) IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back))
                }
            },
            actions = {
                if (cloud) {
                    IconButton(onClick = onBrowse, enabled = !state.listing) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.news_refresh))
                    }
                } else {
                    IconButton(onClick = openCloud) { Icon(Icons.Rounded.CloudDownload, stringResource(R.string.video_sync)) }
                    Box {
                        IconButton(onClick = { menuVisible = true }) { Icon(Icons.Rounded.Add, stringResource(R.string.video_add)) }
                        DropdownMenu(expanded = menuVisible, onDismissRequest = { menuVisible = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.video_together)) },
                                onClick = { menuVisible = false; onAdd() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.video_separate)) },
                                onClick = { menuVisible = false; onSeparate() })
                        }
                    }
                }
            },
        )
        if (!state.ready || cloud && state.listing) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (cloud) (state.listError ?: R.string.video_history_failed.takeIf { state.historyFailed })
            ?.let { VideoListingError(it, onBrowse) }
        when {
            !state.ready -> return@Column
            !cloud && state.movies.isEmpty() -> {
                Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(28.dp),
                    verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Rounded.VideoLibrary, null, Modifier.size(50.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.video_empty), style = MaterialTheme.typography.headlineMedium)
                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.video_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(22.dp))
                    Button(onClick = onAdd) { Text(stringResource(R.string.video_add)) }
                    TextButton(onClick = onSeparate) { Text(stringResource(R.string.video_separate)) }
                    TextButton(onClick = openCloud) { Text(stringResource(R.string.video_cloud_download)) }
                }
                return@Column
            }
            cloud && folders.isEmpty() -> {
                if (state.cloud != null && !state.listing && state.listError == null)
                    Text(stringResource(R.string.video_cloud_empty), Modifier.padding(24.dp))
                return@Column
            }
        }
        key(cloud, folder?.key) {
            var query by rememberSaveable { mutableStateOf("") }
            val entries = remember(folders, folder, query) {
                val needle = query.trim()
                val scope = folder?.episodes ?: folders.filter { it.name == null || needle.isNotEmpty() }.flatMap { it.episodes }
                scope.filter { videoMatches(it.title, needle) || it.series?.show?.let { show -> videoMatches(show, needle) } == true }
            }
            val next = folder?.let { suggestions[it.key] }
            val initial = if (next == null) 0 else entries.indexOfFirst { it.id == next.id }.coerceAtLeast(0)
            val list = rememberLazyListState(initialFirstVisibleItemIndex = initial)
            val opened = remember { next != null }
            LaunchedEffect(next != null) {
                // The suggestion can arrive after the rows. Do not move a list the user has scrolled.
                if (!opened && next != null && !list.canScrollBackward) list.scrollToItem(initial)
            }
            val showFolders = folder == null && query.isBlank()
            LazyColumn(Modifier.widthIn(max = 840.dp).fillMaxSize(), state = list,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "search") {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Close, stringResource(R.string.action_clear))
                            }
                        }, placeholder = { Text(stringResource(R.string.video_search)) })
                }
                if (showFolders) items(folders.filter { it.name != null }, key = { "show:" + it.key }) { group ->
                    ShowRow(group, suggestions[group.key], state.downloads, onPlay, onDownload, onCancel) {
                        if (cloud) remoteFolder = group.key else localFolder = group.key
                    }
                }
                if (!showFolders && entries.isEmpty()) item { Text(stringResource(R.string.video_no_results), Modifier.padding(12.dp)) }
                items(entries, key = { it.id }) { entry ->
                    if (entry.remote != null) {
                        CloudRow(entry, entry.id == next?.id, state.downloads[entry.id], onPlay, onDownload, onCancel)
                    } else {
                        val movie = requireNotNull(entry.local)
                        MovieRow(movie, { if (movie.playable) onPlay(movie.id) else openCloud() }, onRemove, onUpload)
                    }
                }
            }
        }
    }
}

@Composable
internal fun VideoListingError(message: Int, retry: () -> Unit) {
    Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(message), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = retry) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
private fun ShowRow(
    group: VideoFolder<LibraryEntry>, next: CloudVideo?, downloads: Map<String, VideoDownload>,
    play: (String) -> Unit, download: (CloudVideo) -> Unit, cancel: (String) -> Unit, open: () -> Unit,
) {
    var pinned by rememberSaveable { mutableStateOf<String?>(null) }
    val shortcut = showShortcut(group.episodes, pinned, downloads, next)
    Card(modifier = Modifier.fillMaxWidth()) {
        Surface(onClick = open, color = Color.Transparent) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(Icons.Rounded.Folder, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(requireNotNull(group.name), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val count = group.episodes.size
                    Text(pluralStringResource(R.plurals.video_episode_count, count, count),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
            }
        }
        if (shortcut?.remote != null) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            EpisodeContent(shortcut, shortcut.id == next?.id, downloads[shortcut.id], {
                // On return, offer the next episode again.
                pinned = null
                play(it)
            }, {
                pinned = it.id
                download(it)
            }, { pinned = null; cancel(it) })
        }
    }
}

@Composable
private fun CloudRow(
    entry: LibraryEntry, suggested: Boolean, transfer: VideoDownload?,
    play: (String) -> Unit, download: (CloudVideo) -> Unit, cancel: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) { EpisodeContent(entry, suggested, transfer, play, download, cancel) }
}

@Composable
private fun EpisodeContent(
    entry: LibraryEntry, suggested: Boolean, transfer: VideoDownload?,
    play: (String) -> Unit, download: (CloudVideo) -> Unit, cancel: (String) -> Unit,
) {
    val remote = requireNotNull(entry.remote)
    val ready = entry.local?.playable == true
    val error = transfer?.error
    val size = Formatter.formatFileSize(LocalContext.current, remote.bytes)
    val status = when {
        ready -> stringResource(R.string.video_on_device)
        error != null -> stringResource(error)
        transfer == null -> size
        transfer.progress == null -> stringResource(R.string.bookshelf_cloud_waiting)
        transfer.progress >= 0.98f -> stringResource(R.string.bookshelf_cloud_finishing)
        else -> stringResource(R.string.bookshelf_cloud_downloading_format, (transfer.progress * 100).toInt())
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val label = if (suggested && transfer == null && !ready) stringResource(R.string.video_up_next) else null
            Text(listOfNotNull(label, episodeLabel(entry.series), status).joinToString(" · "),
                style = if (label == null) MaterialTheme.typography.bodySmall else MaterialTheme.typography.labelMedium,
                color = when {
                    error != null && !ready -> MaterialTheme.colorScheme.error
                    label != null -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                })
        }
        when {
            ready -> FilledIconButton(onClick = { play(entry.id) }) {
                Icon(Icons.Rounded.PlayArrow, stringResource(R.string.video_play_named, entry.title))
            }
            transfer == null || error != null -> FilledTonalIconButton(onClick = { download(remote) }) {
                val icon = if (error != null) Icons.Rounded.Refresh else Icons.Rounded.Download
                val label = if (error != null) R.string.video_retry_named else R.string.video_download_named
                Icon(icon, stringResource(label, entry.title))
            }
            else -> IconButton(onClick = { cancel(entry.id) }) {
                val fraction = transfer.progress
                Box(contentAlignment = Alignment.Center) {
                    if (fraction != null) CircularProgressIndicator(
                        progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.size(34.dp),
                        strokeWidth = 3.dp, trackColor = if (LocalHoshiEInkMode.current) Color.Transparent else MaterialTheme.colorScheme.outlineVariant,
                    )
                    Icon(if (fraction == null) Icons.Rounded.Close else Icons.Rounded.Stop,
                        stringResource(R.string.video_cancel_named, entry.title), Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun episodeLabel(series: VideoSeries?): String? {
    val season = series?.season
    val episode = series?.episode
    return when {
        season != null && episode != null -> stringResource(R.string.video_season_episode, season, episode)
        episode != null -> stringResource(R.string.video_episode_number, episode)
        season != null -> stringResource(R.string.video_season_number, season)
        else -> null
    }
}

@Composable
private fun MovieRow(movie: VideoMovie, play: () -> Unit, remove: (VideoMovie) -> Unit, upload: (VideoMovie) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Card(onClick = play, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(if (movie.playable) Icons.Rounded.PlayCircle else Icons.Rounded.CloudDownload, null,
                Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(movie.title.ifEmpty { stringResource(R.string.video_damaged) }, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                val subs = when {
                    !movie.playable -> R.string.video_cloud_download
                    movie.translation != null -> R.string.video_bilingual
                    movie.source != null -> R.string.video_japanese
                    else -> R.string.video_no_subs
                }
                Text(listOfNotNull(episodeLabel(movie.series), stringResource(subs)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall)
                if (movie.durationMs > 0) {
                    Text(videoTime(movie.positionMs) + " / " + videoTime(movie.durationMs), style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(
                        progress = { (movie.positionMs.toFloat() / movie.durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.video_actions)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (movie.playable) DropdownMenuItem(text = { Text(stringResource(R.string.video_upload)) },
                        leadingIcon = { Icon(Icons.Rounded.CloudUpload, null) },
                        onClick = { menu = false; upload(movie) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.video_remove)) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                        onClick = { menu = false; remove(movie) })
                }
            }
        }
    }
}
