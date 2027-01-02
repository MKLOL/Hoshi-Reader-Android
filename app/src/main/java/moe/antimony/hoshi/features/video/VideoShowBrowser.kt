package moe.antimony.hoshi.features.video

import android.content.Context
import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.catch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.theme.LocalHoshiEInkMode

internal class LibraryEntry(val local: VideoMovie?, val remote: CloudVideo?) {
    val id = remote?.id ?: requireNotNull(local).id
    val title = remote?.title ?: requireNotNull(local).title
    val series = if (remote != null) remote.series else local?.series
}

internal class VideoLibraryActions(
    val statistics: () -> Unit, val history: () -> Unit, val syncPositions: () -> Unit,
    val drive: () -> Unit, val folder: (external: Boolean) -> Unit, val reconnect: (String) -> Unit,
    val artwork: VideoShowArtwork, val choose: (String) -> Unit, val publish: (String) -> Unit, val remove: (String) -> Unit,
    val saved: () -> Unit = {},
)

/** A newly downloaded episode never outranks the one the reader actually watched last. */
internal fun videoContinueWatching(movies: List<VideoMovie>): VideoMovie? = movies.asSequence()
    .filter { it.playable && videoResumePosition(it.positionMs, it.durationMs) > 0 }
    .maxByOrNull { it.watchedAtMs }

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
    onSetWatched: (VideoMovie, Boolean) -> Unit,
    onUpload: (VideoMovie) -> Unit,
    actions: VideoLibraryActions? = null,
    onCancelUpload: (String) -> Unit = {},
) {
    var cloud by rememberSaveable { mutableStateOf(false) }
    var localFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var remoteFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var menuVisible by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    val selection = if (cloud) remoteFolder else localFolder
    val folders = remember(cloud, state.movies, state.cloud) {
        val entries = if (cloud) {
            val movies = state.movies.associateBy { it.id }
            state.cloud.orEmpty().map { LibraryEntry(movies[it.id], it) }
        } else state.movies.map { LibraryEntry(it, null) }
        videoFolders(entries, LibraryEntry::title, LibraryEntry::series)
    }
    val folder = folders.firstOrNull { it.key == selection && it.name != null }
    // Cached folders stay browsable during a refresh or outage. Only a complete listing identifies
    // missing uploads and distinguishes a new upload from replacing an existing copy.
    val catalogueLoaded = cloud && state.cloud != null && !state.listing && state.listError == null
    val uploadAgain = onUpload.takeIf { catalogueLoaded && state.operation == null }
    val uploading = state.uploads.filterValues { it.error == null }.keys
    val suggestions = remember(folders, catalogueLoaded) {
        if (!catalogueLoaded) emptyMap() else folders.filter { it.name != null }.associate { group ->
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
    // A restored queue knows IDs before it has episode titles. Cancellation works even while offline.
    val showTransfers = !cloud && folder == null && state.downloads.isNotEmpty()
    val transferTitles = remember(state.cloud, showTransfers) {
        if (showTransfers) state.cloud.orEmpty().associateBy { it.id } else emptyMap()
    }
    LaunchedEffect(cloud, showTransfers, state.cloud == null) {
        if ((cloud || showTransfers) && state.cloud == null && !state.listing && state.listError == null) onBrowse()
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
                if (actions != null && folder?.name != null) VideoArtworkMenu(folder.name, actions)
                if (actions != null && folder == null && !cloud) {
                    IconButton(onClick = actions.statistics) {
                        Icon(Icons.Rounded.BarChart, stringResource(R.string.video_stats_title))
                    }
                    Box {
                        IconButton(onClick = { tools = true }) {
                            Icon(Icons.Rounded.MoreVert, stringResource(R.string.video_library_tools))
                        }
                        DropdownMenu(expanded = tools, onDismissRequest = { tools = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.video_saved_study)) },
                                leadingIcon = { Icon(Icons.Rounded.CollectionsBookmark, null) },
                                onClick = { tools = false; actions.saved() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.video_translations_archive)) },
                                leadingIcon = { Icon(Icons.Rounded.History, null) },
                                onClick = { tools = false; actions.history() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.video_sync_positions)) },
                                leadingIcon = { Icon(Icons.Rounded.Sync, null) },
                                onClick = { tools = false; actions.syncPositions() })
                        }
                    }
                }
                if (cloud) {
                    if (actions != null) IconButton(onClick = actions.syncPositions, enabled = state.operation == null) {
                        Icon(Icons.Rounded.Sync, stringResource(R.string.video_sync_positions))
                    }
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
                            if (actions != null) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.video_add_folder)) },
                                    leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null) },
                                    onClick = { menuVisible = false; actions.folder(false) })
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(stringResource(R.string.video_link_drive)) },
                                    leadingIcon = { Icon(Icons.Rounded.Usb, null) },
                                    onClick = { menuVisible = false; actions.drive() })
                                DropdownMenuItem(text = { Text(stringResource(R.string.video_link_folder)) },
                                    leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) },
                                    onClick = { menuVisible = false; actions.folder(true) })
                            }
                        }
                    }
                }
            },
        )
        if (!state.ready || cloud && state.listing) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.uploads.isNotEmpty()) {
            // Keep cancellation accessible while scrolling, changing folders or refreshing the catalogue.
            LazyRow(Modifier.widthIn(max = 840.dp).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.uploads.entries.toList(), key = { it.key }) { (id, task) ->
                    val retry = if (task.error != null) state.movies.firstOrNull { it.id == id && it.playable } else null
                    UploadStatus(task, Modifier.fillParentMaxWidth(if (state.uploads.size > 1) 0.9f else 1f),
                        retry, onUpload) { onCancelUpload(id) }
                }
            }
        }
        if (cloud) (state.listError ?: R.string.video_history_failed.takeIf { state.historyFailed })
            ?.let { VideoListingError(it, onBrowse) }
        when {
            !state.ready -> return@Column
            !cloud && state.movies.isEmpty() && !showTransfers -> {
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
                    if (actions != null) TextButton(onClick = actions.drive) { Text(stringResource(R.string.video_link_drive)) }
                    TextButton(onClick = openCloud) { Text(stringResource(R.string.video_cloud_download)) }
                }
                return@Column
            }
            cloud && folders.isEmpty() && !catalogueLoaded -> return@Column
        }
        key(cloud, folder?.key) {
            var query by rememberSaveable { mutableStateOf("") }
            val context = LocalContext.current
            val entries = remember(folders, folder, query, cloud, context) {
                val needle = query.trim()
                val scope = when {
                    folder != null -> folder.episodes
                    !cloud -> state.movies.filter { it.series == null || needle.isNotEmpty() }
                        .sortedByDescending { it.watchedAtMs }.map { LibraryEntry(it, null) }
                    else -> folders.filter { it.name == null || needle.isNotEmpty() }.flatMap { it.episodes }
                }
                if (needle.isEmpty()) scope else scope.filter { matchesEpisode(context, it.title, it.series, needle) }
            }
            val available = remember(catalogueLoaded, folder, state.movies, state.cloud, state.downloads.keys, uploading) {
                if (!catalogueLoaded || folder != null) emptyList() else {
                    val remote = state.cloud.orEmpty().mapTo(hashSetOf()) { it.id }
                    state.movies.filter { it.playable && it.id !in remote && it.id !in state.downloads && it.id !in uploading }
                }
            }
            val uploads = remember(available, query, context) {
                val needle = query.trim()
                if (needle.isEmpty()) available else available.filter { matchesEpisode(context, it.title, it.series, needle) }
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
                if (state.movies.isNotEmpty() || cloud || query.isNotEmpty()) item(key = "search") {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Close, stringResource(R.string.action_clear))
                            }
                        }, placeholder = { Text(stringResource(R.string.video_search)) })
                }
                if (showTransfers && query.isBlank()) {
                    item(key = "transfers") {
                        Text(stringResource(R.string.video_transfers), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
                    }
                    itemsIndexed(state.downloads.entries.toList(), key = { _, item -> "transfer:" + item.key }) { index, item ->
                        val episode = transferTitles[item.key]
                        val title = episode?.title ?: stringResource(R.string.video_sync) + " · " + (index + 1)
                        LocalTransfer(title, item.value, episode, onDownload) { onCancel(item.key) }
                    }
                }
                if (showFolders) items(folders.filter { it.name != null }, key = { "show:" + it.key }) { group ->
                    ShowRow(group, suggestions[group.key], state.downloads, actions?.artwork, onPlay, onDownload, onCancel,
                        uploadAgain, uploading) {
                        if (cloud) remoteFolder = group.key else localFolder = group.key
                    }
                }
                if (catalogueLoaded && folders.isEmpty() && query.isBlank()) item {
                    Text(stringResource(R.string.video_cloud_empty), Modifier.padding(12.dp))
                }
                if (!showFolders && entries.isEmpty() && uploads.isEmpty()) item {
                    Text(stringResource(R.string.video_no_results), Modifier.padding(12.dp))
                }
                items(entries, key = { it.id }) { entry ->
                    if (entry.remote != null) {
                        CloudRow(entry, entry.id == next?.id, state.downloads[entry.id], onPlay, onDownload, onCancel,
                            uploadAgain?.takeUnless { entry.id in uploading })
                    } else {
                        val movie = requireNotNull(entry.local)
                        MovieRow(movie, { if (movie.playable) onPlay(movie.id) else openCloud() },
                            onRemove, onUpload.takeUnless { movie.id in uploading }, actions?.reconnect,
                            onSetWatched, movie.id in state.updatingWatched)
                    }
                }
                if (uploads.isNotEmpty()) {
                    item(key = "uploads") {
                        Text(stringResource(R.string.video_upload_from_device), style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
                    }
                    items(uploads, key = { "upload:" + it.id }) { movie ->
                        Card(onClick = { onUpload(movie) }, enabled = state.operation == null, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.CloudUpload, stringResource(R.string.video_upload_named, movie.title),
                                    tint = MaterialTheme.colorScheme.primary)
                                Text(movie.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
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
private fun VideoArtworkMenu(show: String, actions: VideoLibraryActions) {
    var expanded by remember(show) { mutableStateOf(false) }
    val state by actions.artwork.state.collectAsStateWithLifecycle()
    val local by produceState(false, show, state.revision) { value = actions.artwork.hasLocal(show) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Rounded.Image, stringResource(R.string.video_artwork))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.video_artwork_choose)) },
                leadingIcon = { Icon(Icons.Rounded.Image, null) },
                onClick = { expanded = false; actions.choose(show) })
            if (local) {
                if (state.account != null) DropdownMenuItem(text = { Text(stringResource(R.string.video_artwork_upload)) },
                    leadingIcon = { Icon(Icons.Rounded.CloudUpload, null) },
                    onClick = { expanded = false; actions.publish(show) })
                DropdownMenuItem(text = { Text(stringResource(R.string.video_artwork_remove)) },
                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                    onClick = { expanded = false; actions.remove(show) })
            }
        }
    }
}

@Composable
private fun VideoShowCover(show: String, artwork: VideoShowArtwork?) {
    if (artwork != null) {
        val snapshot by artwork.state.collectAsStateWithLifecycle()
        // A private choice survives account switches, the previous account's poster must not.
        val image = key(show, snapshot.account, snapshot.revision) {
            val picture by produceState<Bitmap?>(null, snapshot) {
                artwork.cover(show, snapshot).catch { /* Keep the last good image when offline. */ }.collect { value = it }
            }
            picture
        }
        if (image != null) {
            Image(image.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(54.dp, 76.dp).clip(MaterialTheme.shapes.small))
            return
        }
    }
    Icon(Icons.Rounded.Folder, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ShowRow(
    group: VideoFolder<LibraryEntry>, next: CloudVideo?, downloads: Map<String, VideoDownload>,
    artwork: VideoShowArtwork?,
    play: (String) -> Unit, download: (CloudVideo) -> Unit, cancel: (String) -> Unit,
    uploadAgain: ((VideoMovie) -> Unit)?, uploading: Set<String>, open: () -> Unit,
) {
    var pinned by rememberSaveable { mutableStateOf<String?>(null) }
    val shortcut = showShortcut(group.episodes, pinned, downloads, next)
    val resume = remember(group) {
        if (group.episodes.first().remote == null) videoContinueWatching(group.episodes.mapNotNull { it.local }) else null
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Surface(onClick = open, color = Color.Transparent) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                VideoShowCover(requireNotNull(group.name), artwork)
                Column(Modifier.weight(1f)) {
                    Text(requireNotNull(group.name), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val count = group.episodes.size
                    val caption = if (resume == null) pluralStringResource(R.plurals.video_episode_count, count, count)
                        else stringResource(R.string.video_continue, episodeLabel(resume.series) ?: videoTime(resume.positionMs))
                    Text(caption,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (resume != null) FilledIconButton(onClick = { play(resume.id) }) {
                    Icon(Icons.Rounded.PlayArrow, stringResource(R.string.video_continue_named, resume.title))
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
            }, { pinned = null; cancel(it) }, uploadAgain?.takeUnless { shortcut.id in uploading })
        }
    }
}

@Composable
private fun CloudRow(
    entry: LibraryEntry, suggested: Boolean, transfer: VideoDownload?,
    play: (String) -> Unit, download: (CloudVideo) -> Unit, cancel: (String) -> Unit,
    uploadAgain: ((VideoMovie) -> Unit)?,
) {
    Card(Modifier.fillMaxWidth()) { EpisodeContent(entry, suggested, transfer, play, download, cancel, uploadAgain) }
}

@Composable
private fun EpisodeContent(
    entry: LibraryEntry, suggested: Boolean, transfer: VideoDownload?,
    play: (String) -> Unit, download: (CloudVideo) -> Unit, cancel: (String) -> Unit,
    uploadAgain: ((VideoMovie) -> Unit)?,
) {
    val remote = requireNotNull(entry.remote)
    val ready = entry.local?.playable == true
    val error = transfer?.error
    val size = Formatter.formatFileSize(LocalContext.current, remote.bytes)
    val status = when {
        entry.local?.externalUri != null -> stringResource(R.string.video_drive)
        ready -> stringResource(R.string.video_on_device)
        transfer == null -> size
        else -> transferStatus(transfer)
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
        val installed = entry.local
        if (installed?.playable == true && transfer == null && uploadAgain != null) {
            var menu by remember(installed.id) { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.video_more_options_named, entry.title))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.video_upload_again)) },
                        leadingIcon = { Icon(Icons.Rounded.CloudUpload, null) },
                        onClick = { menu = false; uploadAgain(installed) })
                }
            }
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
            else -> CancelTransfer(entry.title, transfer.progress) { cancel(entry.id) }
        }
    }
}

@Composable
private fun transferStatus(transfer: VideoDownload) = when {
    transfer.error != null -> stringResource(transfer.error)
    transfer.progress == null -> stringResource(R.string.bookshelf_cloud_waiting)
    transfer.progress >= 0.98f -> stringResource(R.string.bookshelf_cloud_finishing)
    else -> stringResource(R.string.bookshelf_cloud_downloading_format, (transfer.progress * 100).toInt())
}

@Composable
private fun CancelTransfer(title: String, fraction: Float?, cancel: () -> Unit) {
    IconButton(onClick = cancel) {
        Box(contentAlignment = Alignment.Center) {
            if (fraction != null) CircularProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.size(34.dp),
                strokeWidth = 3.dp, trackColor = if (LocalHoshiEInkMode.current) Color.Transparent else MaterialTheme.colorScheme.outlineVariant,
            )
            Icon(if (fraction == null) Icons.Rounded.Close else Icons.Rounded.Stop,
                stringResource(R.string.video_cancel_named, title), Modifier.size(20.dp))
        }
    }
}

@Composable
private fun UploadStatus(
    task: VideoUpload, modifier: Modifier, retry: VideoMovie?, upload: (VideoMovie) -> Unit, cancel: () -> Unit,
) {
    val status = when {
        task.error != null -> stringResource(task.error)
        task.progress == null -> stringResource(R.string.video_upload_queued)
        task.progress >= 1f -> stringResource(R.string.video_uploaded)
        task.progress == 0f -> stringResource(R.string.video_uploading)
        else -> stringResource(R.string.video_upload_progress, (task.progress * 100).toInt())
    }
    Card(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.CloudUpload, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(task.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = MaterialTheme.typography.bodySmall,
                    color = if (task.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
            if (retry != null) IconButton(onClick = { upload(retry) }) {
                Icon(Icons.Rounded.Refresh, stringResource(R.string.video_retry_upload, task.title))
            }
            val action = if (task.error == null) R.string.video_cancel_upload else R.string.video_dismiss_upload
            IconButton(onClick = cancel) {
                Icon(Icons.Rounded.Close, stringResource(action, task.title))
            }
        }
        if (task.progress != null) LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun LocalTransfer(
    title: String, transfer: VideoDownload, episode: CloudVideo?, retry: (CloudVideo) -> Unit, cancel: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(transferStatus(transfer), style = MaterialTheme.typography.bodySmall,
                    color = if (transfer.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
            if (episode != null && transfer.error != null) {
                IconButton(onClick = { retry(episode) }) {
                    Icon(Icons.Rounded.Refresh, stringResource(R.string.video_retry_named, title))
                }
            }
            CancelTransfer(title, transfer.progress, cancel)
        }
    }
}

private val episodeCode = Regex("""(?i)^(?:s(\d+)\s*)?(?:e(\d+))?$""")

private fun matchesEpisode(context: Context, title: String, series: VideoSeries?, needle: String): Boolean {
    if (videoMatches(title, needle)) return true
    if (series == null) return false
    if (videoMatches(series.show, needle) || episodeLabel(context, series)?.let { videoMatches(it, needle) } == true) return true
    val code = episodeCode.matchEntire(needle) ?: return false
    val (season, episode) = code.destructured
    return (season.isEmpty() || season.toIntOrNull() == series.season) &&
        (episode.isEmpty() || episode.toIntOrNull() == series.episode)
}

@Composable
private fun episodeLabel(series: VideoSeries?) = episodeLabel(LocalContext.current, series)

private fun episodeLabel(context: Context, series: VideoSeries?): String? {
    val season = series?.season
    val episode = series?.episode
    return when {
        season != null && episode != null -> context.getString(R.string.video_season_episode, season, episode)
        episode != null -> context.getString(R.string.video_episode_number, episode)
        season != null -> context.getString(R.string.video_season_number, season)
        else -> null
    }
}

@Composable
private fun MovieRow(
    movie: VideoMovie, play: () -> Unit, remove: (VideoMovie) -> Unit, upload: ((VideoMovie) -> Unit)?,
    reconnect: ((String) -> Unit)?, setWatched: (VideoMovie, Boolean) -> Unit, updating: Boolean,
) {
    val width = 64.dp
    val pixels = with(LocalDensity.current) { width.toPx() }
    val swipe = remember(movie.id, movie.isWatched, movie.playable, updating, pixels) {
        AnchoredDraggableState(initialValue = EpisodeActions.Closed, anchors = DraggableAnchors {
            EpisodeActions.Start at pixels
            EpisodeActions.Closed at 0f
            EpisodeActions.End at -2f * pixels
        })
    }
    val side by remember(swipe) {
        derivedStateOf {
            when {
                swipe.requireOffset() > 0 -> EpisodeActions.Start
                swipe.requireOffset() < 0 -> EpisodeActions.End
                else -> EpisodeActions.Closed
            }
        }
    }
    val scope = rememberCoroutineScope()
    fun close() { scope.launch { swipe.animateTo(EpisodeActions.Closed) } }
    val watched = movie.isWatched
    val markText = stringResource(if (watched) R.string.video_episode_mark_unwatched else R.string.video_episode_mark_watched)
    val markIcon = if (watched) Icons.Rounded.Replay else Icons.Rounded.CheckCircle
    val colors = MaterialTheme.colorScheme

    // Dragging only reveals controls. Even a full swipe cannot remove anything or start playback.
    Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)) {
        if (side != EpisodeActions.Closed) {
            Row(Modifier.matchParentSize(),
                horizontalArrangement = if (side == EpisodeActions.Start) Arrangement.Start else Arrangement.End) {
                Surface(onClick = { close(); setWatched(movie, !watched) },
                    modifier = Modifier.width(width).fillMaxHeight(),
                    color = if (watched) colors.secondary else colors.tertiary) {
                    Box(contentAlignment = Alignment.Center) { Icon(markIcon, markText) }
                }
                if (side == EpisodeActions.End) {
                    Surface(onClick = { close(); remove(movie) }, modifier = Modifier.width(width).fillMaxHeight(),
                        color = colors.error) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.video_remove))
                        }
                    }
                }
            }
        }
        Card(onClick = { if (side == EpisodeActions.Closed) play() else close() }, enabled = !updating,
            modifier = Modifier.fillMaxWidth()
                .offset { IntOffset(swipe.requireOffset().roundToInt(), 0) }
                .anchoredDraggable(swipe, Orientation.Horizontal, enabled = movie.playable && !updating)) {
            MovieRowContent(movie, updating, remove, upload, reconnect, setWatched)
        }
    }
}

private enum class EpisodeActions { Closed, Start, End }

@Composable
private fun MovieRowContent(
    movie: VideoMovie, updating: Boolean, remove: (VideoMovie) -> Unit, upload: ((VideoMovie) -> Unit)?,
    reconnect: ((String) -> Unit)?, setWatched: (VideoMovie, Boolean) -> Unit,
) {
    var menu by remember(updating) { mutableStateOf(false) }
    Row(Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        when {
            updating -> CircularProgressIndicator(Modifier.size(40.dp))
            movie.playable && movie.isWatched -> Icon(Icons.Rounded.CheckCircle,
                stringResource(R.string.video_episode_watched), Modifier.size(40.dp), tint = MaterialTheme.colorScheme.tertiary)
            else -> Icon(if (movie.playable) Icons.Rounded.PlayCircle else Icons.Rounded.CloudDownload, null,
                Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(movie.title.ifEmpty { stringResource(R.string.video_damaged) }, maxLines = 2,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            val subs = when {
                !movie.playable -> R.string.video_cloud_download
                movie.translation != null -> R.string.video_bilingual
                movie.source != null -> R.string.video_japanese
                else -> R.string.video_no_subs
            }
            val storage = if (movie.externalUri != null) stringResource(R.string.video_drive) else null
            Text(listOfNotNull(episodeLabel(movie.series), storage, stringResource(subs)).joinToString(" · "),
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
            IconButton(onClick = { menu = true }, enabled = !updating) {
                Icon(Icons.Rounded.MoreVert, stringResource(R.string.video_actions))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (movie.playable) DropdownMenuItem(
                    text = { Text(stringResource(if (movie.isWatched) R.string.video_episode_mark_unwatched
                        else R.string.video_episode_mark_watched)) },
                    leadingIcon = { Icon(if (movie.isWatched) Icons.Rounded.Replay else Icons.Rounded.CheckCircle, null) },
                    onClick = { menu = false; setWatched(movie, !movie.isWatched) })
                if (movie.externalUri != null && reconnect != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.video_reconnect)) },
                    leadingIcon = { Icon(Icons.Rounded.Usb, null) },
                    onClick = { menu = false; reconnect(movie.id) })
                if (movie.playable && upload != null) DropdownMenuItem(text = { Text(stringResource(R.string.video_upload)) },
                    leadingIcon = { Icon(Icons.Rounded.CloudUpload, null) },
                    onClick = { menu = false; upload(movie) })
                DropdownMenuItem(text = { Text(stringResource(R.string.video_remove)) },
                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                    onClick = { menu = false; remove(movie) })
            }
        }
    }
}
