package moe.antimony.hoshi.features.video

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import moe.antimony.hoshi.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VideoLibrary(
    modifier: Modifier,
    pending: Uri?,
    consume: () -> Unit,
    onPlay: (String) -> Unit,
    model: VideoLibraryModel = viewModel(),
) {
    val state by model.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var remove by remember { mutableStateOf<VideoMovie?>(null) }
    var upload by remember { mutableStateOf<VideoMovie?>(null) }
    var separate by rememberSaveable { mutableStateOf(false) }
    var menuVisible by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) model.select(it)
    }
    val add = { picker.launch(arrayOf("*/*")) }
    // The retained tab may have switched Book Sync accounts in Settings.
    LaunchedEffect(model) { if (state.ready) model.refresh() }
    LaunchedEffect(pending, state.operation) {
        if (pending != null && state.operation == null) {
            model.select(listOf(pending))
            consume()
        }
    }
    LaunchedEffect(state.openId, pending, state.operation) {
        if (pending == null && state.operation == null) state.openId?.let {
            model.consumed()
            onPlay(it)
        }
    }
    Column(modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        horizontalAlignment = Alignment.CenterHorizontally) {
        TopAppBar(
            title = { Text(stringResource(R.string.video_title), fontWeight = FontWeight.SemiBold) },
            windowInsets = WindowInsets(0),
            actions = {
                IconButton(onClick = model::browse) { Icon(Icons.Rounded.CloudDownload, stringResource(R.string.video_sync)) }
                Box {
                    IconButton(onClick = { menuVisible = true }) { Icon(Icons.Rounded.Add, stringResource(R.string.video_add)) }
                    DropdownMenu(expanded = menuVisible, onDismissRequest = { menuVisible = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.video_together)) },
                            onClick = { menuVisible = false; add() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.video_separate)) },
                            onClick = { menuVisible = false; separate = true })
                    }
                }
            },
        )
        if (!state.ready) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (state.movies.isEmpty()) {
            Column(Modifier.weight(1f).widthIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(28.dp),
                verticalArrangement = Arrangement.Center) {
                Icon(Icons.Rounded.VideoLibrary, null, Modifier.size(50.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.video_empty), style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.video_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(22.dp))
                Button(onClick = add) { Text(stringResource(R.string.video_add)) }
                TextButton(onClick = { separate = true }) { Text(stringResource(R.string.video_separate)) }
                TextButton(onClick = model::browse) { Text(stringResource(R.string.video_cloud_download)) }
            }
        } else {
            val filtered = state.movies.filter { it.title.contains(query.trim(), ignoreCase = true) }
            LazyColumn(Modifier.widthIn(max = 840.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        placeholder = { Text(stringResource(R.string.video_search)) })
                }
                if (filtered.isEmpty()) item { Text(stringResource(R.string.video_no_results), Modifier.padding(12.dp)) }
                items(filtered, key = VideoMovie::id) { movie ->
                    var menu by remember { mutableStateOf(false) }
                    MovieRow(movie, { onPlay(movie.id) }) {
                        Box {
                            IconButton(onClick = { menu = true }) {
                                Icon(Icons.Rounded.MoreVert, stringResource(R.string.video_actions))
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.video_upload)) },
                                    leadingIcon = { Icon(Icons.Rounded.CloudUpload, null) },
                                    onClick = { menu = false; upload = movie })
                                DropdownMenuItem(text = { Text(stringResource(R.string.video_remove)) },
                                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                                    onClick = { menu = false; remove = movie })
                            }
                        }
                    }
                }
            }
        }
    }
    if (separate) SeparateVideoPicker({ separate = false }) { video, source, translation ->
        separate = false
        model.separate(video, source, translation)
    }
    remove?.let { movie ->
        VideoConfirmation(movie.title, R.string.video_remove_message, R.string.video_remove, { remove = null }) {
            remove = null
            model.remove(movie.id)
        }
    }
    upload?.let { movie ->
        val ready = movie.source != null && movie.translation != null
        VideoConfirmation(movie.title, if (ready) R.string.video_sync_message else R.string.video_missing_files,
            if (ready) R.string.video_upload else R.string.video_open, { upload = null }) {
            upload = null
            if (ready) model.upload(movie) else onPlay(movie.id)
        }
    }
    state.prompt?.let { prompt ->
        AlertDialog(onDismissRequest = model::dismiss,
            title = { Text(stringResource(R.string.video_choose_translation)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.video_choose_hint))
                listOfNotNull(prompt.source, prompt.translation).forEach { doc ->
                    TextButton(onClick = { model.choose(prompt, doc) }) { Text(doc.name) }
                }
            } },
            confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(R.string.action_cancel)) } })
    }
    state.cloud?.let { entries ->
        AlertDialog(onDismissRequest = model::dismiss, title = { Text(stringResource(R.string.video_sync)) },
            text = {
                if (entries.isEmpty()) Text(stringResource(R.string.video_cloud_empty))
                else LazyColumn {
                    items(entries, key = CloudVideo::id) { item ->
                        Row(Modifier.fillMaxWidth().clickable { model.download(item) }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(item.title, fontWeight = FontWeight.Medium)
                                Text(Formatter.formatFileSize(LocalContext.current, item.bytes), style = MaterialTheme.typography.bodySmall)
                            }
                            Icon(Icons.Rounded.Download, stringResource(R.string.video_cloud_download))
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(R.string.action_close)) } })
    }
    VideoMessages(state, model)
}

@Composable
private fun MovieRow(movie: VideoMovie, play: () -> Unit, actions: @Composable () -> Unit) {
    Card(onClick = play, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(Icons.Rounded.PlayCircle, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(movie.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                val subs = when {
                    movie.translation != null -> R.string.video_bilingual
                    movie.source != null -> R.string.video_japanese
                    else -> R.string.video_no_subs
                }
                val time = if (movie.durationMs > 0) " · " + videoTime(movie.positionMs) + " / " + videoTime(movie.durationMs) else ""
                Text(stringResource(subs) + time, style = MaterialTheme.typography.bodySmall)
                if (movie.durationMs > 0) LinearProgressIndicator(
                    progress = { (movie.positionMs.toFloat() / movie.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            actions()
        }
    }
}

@Composable
private fun VideoConfirmation(title: String, description: Int, action: Int, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Text(stringResource(description)) },
        dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = { TextButton(onClick = confirm) { Text(stringResource(action)) } })
}

@Composable
internal fun VideoMessages(state: VideoLibraryState, model: VideoLibraryModel) {
    state.operation?.let { label ->
        AlertDialog(onDismissRequest = {}, title = { Text(stringResource(label)) },
            text = {
                // Scope this to the visible transfer dialog, including during fingerprinting.
                if (label == R.string.video_uploading || label == R.string.video_downloading) {
                    val view = LocalView.current
                    DisposableEffect(view) {
                        val previous = view.keepScreenOn
                        view.keepScreenOn = true
                        onDispose { view.keepScreenOn = previous }
                    }
                }
                val progress = state.progress
                if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            },
            confirmButton = { TextButton(onClick = model::cancel) { Text(stringResource(R.string.action_cancel)) } })
    }
    state.message?.let { message ->
        AlertDialog(onDismissRequest = model::dismiss, text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(R.string.action_ok)) } })
    }
}
