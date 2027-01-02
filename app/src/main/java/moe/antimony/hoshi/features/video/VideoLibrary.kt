package moe.antimony.hoshi.features.video

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import moe.antimony.hoshi.R

@Composable
internal fun VideoLibrary(
    modifier: Modifier,
    pending: Uri?,
    consume: () -> Unit,
    onPlay: (String) -> Unit,
    model: VideoLibraryModel = viewModel(),
) {
    val state by model.state.collectAsStateWithLifecycle()
    var remove by remember { mutableStateOf<VideoMovie?>(null) }
    var uploadId by rememberSaveable { mutableStateOf<String?>(null) }
    var uploadOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var separate by rememberSaveable { mutableStateOf(false) }
    var statistics by rememberSaveable { mutableStateOf(false) }
    var saved by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    var pickShow by rememberSaveable { mutableStateOf<String?>(null) }
    var publishShow by rememberSaveable { mutableStateOf<String?>(null) }
    var externalFolder by rememberSaveable { mutableStateOf(false) }
    var reconnectId by rememberSaveable { mutableStateOf<String?>(null) }
    val artwork by model.artwork.state.collectAsStateWithLifecycle()
    val account = artwork.account
    val hasShows = state.movies.any { it.series != null }
    LaunchedEffect(account, hasShows) { if (account != null && hasShows) model.refreshArtwork() }
    val cover = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pickShow?.let { model.chooseArtwork(it, uri) }
        pickShow = null
    }
    val drive = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) model.select(it, external = true)
    }
    val reconnect = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) reconnectId?.let { model.reconnect(it, uri) }
        reconnectId = null
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) model.folder(tree, externalFolder)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) model.select(it)
    }
    val add = { picker.launch(arrayOf("*/*")) }
    // The retained tab may have switched Book Sync accounts in Settings.
    LaunchedEffect(model) { if (state.ready) model.refresh() }
    val incoming = remember { IncomingVideo<Uri>() }
    LaunchedEffect(pending, state.operation) {
        incoming.take(pending, busy = state.operation != null)?.let {
            model.select(listOf(it))
            consume()
        }
    }
    LaunchedEffect(state.openId, pending, state.operation) {
        // The effect above may just have taken the next file. Only the model already knows.
        val latest = model.state.value
        if (!incoming.isWaiting(pending) && latest.operation == null) latest.openId?.let {
            model.consumed()
            onPlay(it)
        }
    }
    VideoShowBrowser(
        state = state,
        modifier = modifier,
        onPlay = onPlay,
        onBrowse = model::browse,
        onDownload = model::download,
        onCancel = model::cancelDownload,
        onCancelUpload = model::cancelUpload,
        onAdd = add,
        onSeparate = { separate = true },
        onRemove = { remove = it },
        onSetWatched = { movie, watched -> model.setWatched(movie, watched, state.owner) },
        actions = VideoLibraryActions(
            saved = { saved = true }, statistics = { statistics = true }, history = { history = true }, syncPositions = model::syncPositions,
            drive = { drive.launch(arrayOf("*/*")) },
            reconnect = { id -> reconnectId = id; reconnect.launch(arrayOf("*/*")) },
            folder = { external -> externalFolder = external; folder.launch(null) },
            artwork = model.artwork, choose = { pickShow = it; cover.launch(arrayOf("image/*")) },
            publish = { publishShow = it }, remove = model::removeArtwork,
        ),
        onUpload = { movie ->
            if (movie.source != null && movie.translation != null) model.browse()
            uploadOwner = account
            uploadId = movie.id
        },
    )
    if (saved && state.ready) VideoSavedStudyView(state, { saved = false })
    if (statistics) VideoStatistics { statistics = false }
    // Restored behind the file picker, the export would otherwise start before the library is loaded.
    if (history && state.ready) VideoTranslationHistory(movies = state.movies, close = { history = false }, owner = state.owner)
    publishShow?.let { show ->
        // Never redirect a pending confirmation to another account.
        val owner = rememberSaveable(show) { account.orEmpty() }
        if (owner != account) LaunchedEffect(owner, account) { publishShow = null }
        else VideoConfirmation(show, R.string.video_artwork_share, R.string.video_artwork_upload, { publishShow = null }) {
            publishShow = null
            model.uploadArtwork(show, owner)
        }
    }
    if (separate) SeparateVideoPicker({ separate = false }) { video, source, translation ->
        separate = false
        model.separate(video, source, translation)
    }
    remove?.let { movie ->
        VideoConfirmation(movie.title.ifEmpty { stringResource(R.string.video_damaged) },
            if (movie.externalUri != null) R.string.video_remove_link else R.string.video_remove_message,
            R.string.video_remove, { remove = null }) {
            remove = null
            model.remove(movie.id)
        }
    }
    uploadId?.let { id ->
        val movie = state.movies.firstOrNull { it.id == id }
        when {
            uploadOwner != account -> LaunchedEffect(id, account) { uploadId = null }
            movie == null -> if (state.ready) LaunchedEffect(id) { uploadId = null }
            movie.source == null || movie.translation == null -> {
                VideoConfirmation(movie.title, R.string.video_missing_files, R.string.video_open, { uploadId = null }) {
                    uploadId = null
                    onPlay(id)
                }
            }
            else -> {
                fun upload(series: VideoSeries?, decided: Boolean) {
                    uploadId = null
                    uploadOwner?.let { model.upload(it, movie, series, decided) }
                }
                VideoUploadDialog(movie, state, model::browse, { uploadId = null }, { upload(null, false) }) { upload(it, true) }
            }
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
    VideoMessages(state, model)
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
                val progress = state.progress
                if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            },
            confirmButton = { TextButton(onClick = model::cancel) { Text(stringResource(R.string.action_cancel)) } })
    }
    state.message?.let { message ->
        AlertDialog(onDismissRequest = model::dismiss,
            title = state.messageAbout?.let { titles ->
                { Text(titles, style = MaterialTheme.typography.titleMedium, maxLines = 4, overflow = TextOverflow.Ellipsis) }
            },
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(R.string.action_ok)) } })
    }
}
