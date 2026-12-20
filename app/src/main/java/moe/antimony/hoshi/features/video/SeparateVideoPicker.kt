package moe.antimony.hoshi.features.video

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R

/** Separate SAF requests let each file come from a different provider or folder. */
@Composable
internal fun SeparateVideoPicker(close: () -> Unit, start: (Uri, Uri?, Uri?) -> Unit) {
    var video by rememberSaveable { mutableStateOf<Uri?>(null) }
    var source by rememberSaveable { mutableStateOf<Uri?>(null) }
    var translation by rememberSaveable { mutableStateOf<Uri?>(null) }
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.video_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                VideoFileButton(R.string.video_choose_movie, video) { video = it }
                VideoFileButton(R.string.video_japanese, source) {
                    source = it
                    if (it == null) translation = null
                }
                VideoFileButton(R.string.video_choose_trans, translation, enabled = source != null) { translation = it }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = {
            Button(onClick = { video?.let { start(it, source, translation) } },
                enabled = video != null && (source == null || source != translation)) {
                Text(stringResource(R.string.video_start))
            }
        })
}

@Composable
private fun VideoFileButton(label: Int, uri: Uri?, enabled: Boolean = true, select: (Uri?) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) select(picked)
    }
    var name by remember(uri) { mutableStateOf<String?>(null) }
    LaunchedEffect(uri) {
        if (uri != null) name = withContext(Dispatchers.IO) {
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(modifier = Modifier.weight(1f), enabled = enabled,
            onClick = { picker.launch(arrayOf("*/*")) }) {
            if (uri == null) Icon(Icons.Rounded.Add, null)
            Column(Modifier.padding(start = 5.dp)) {
                Text(stringResource(label), maxLines = 2)
                name?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (uri != null) IconButton(onClick = { select(null) }) {
            Icon(Icons.Rounded.Close, stringResource(R.string.video_clear_pick, stringResource(label)))
        }
    }
}
