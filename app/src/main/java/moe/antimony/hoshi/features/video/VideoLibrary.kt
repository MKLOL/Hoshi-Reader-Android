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
import androidx.compose.ui.platform.LocalView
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
    var separate by rememberSaveable { mutableStateOf(false) }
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
        onAdd = add,
        onSeparate = { separate = true },
        onRemove = { remove = it },
        onUpload = { movie ->
            if (movie.source != null && movie.translation != null) model.browse()
            uploadId = movie.id
        },
    )
    if (separate) SeparateVideoPicker({ separate = false }) { video, source, translation ->
        separate = false
        model.separate(video, source, translation)
    }
    remove?.let { movie ->
        VideoConfirmation(movie.title.ifEmpty { stringResource(R.string.video_damaged) },
            R.string.video_remove_message, R.string.video_remove, { remove = null }) {
            remove = null
            model.remove(movie.id)
        }
    }
    uploadId?.let { id ->
        val movie = state.movies.firstOrNull { it.id == id }
        when {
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
                    model.upload(movie, series, decided)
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
                // Scope this to the visible transfer dialog, including during fingerprinting.
                if (label == R.string.video_uploading) {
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
        AlertDialog(onDismissRequest = model::dismiss,
            title = state.messageAbout?.let { titles ->
                { Text(titles, style = MaterialTheme.typography.titleMedium, maxLines = 4, overflow = TextOverflow.Ellipsis) }
            },
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = model::dismiss) { Text(stringResource(R.string.action_ok)) } })
    }
}
