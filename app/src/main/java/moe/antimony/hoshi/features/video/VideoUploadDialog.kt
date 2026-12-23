package moe.antimony.hoshi.features.video

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R

private enum class UploadTarget { Standalone, New, Existing }

@Composable
internal fun VideoUploadDialog(
    movie: VideoMovie, state: VideoLibraryState, retry: () -> Unit, dismiss: () -> Unit,
    undecided: (() -> Unit)? = null, upload: (VideoSeries?) -> Unit,
) {
    LaunchedEffect(state.cloud == null) {
        if (state.cloud == null && !state.listing && state.listError == null) retry()
    }
    val entries = state.cloud.orEmpty()
    val shows = remember(entries) {
        videoFolders(entries, CloudVideo::title, CloudVideo::series).filter { it.name != null }
    }
    val suggestion = remember(movie, entries, state.movies) { uploadSuggestion(movie, entries, state.movies) }
    val original = suggestion.series
    val initial = when {
        original == null -> UploadTarget.Standalone
        shows.any { it.key == original.key } -> UploadTarget.Existing
        else -> UploadTarget.New
    }
    val ready = !state.listing && state.cloud != null && state.listError == null
    var menu by remember { mutableStateOf(false) }
    var target by rememberSaveable(ready) { mutableStateOf(initial) }
    var decided by rememberSaveable(ready) { mutableStateOf(suggestion.decided) }
    var name by rememberSaveable(ready) { mutableStateOf(original?.show.orEmpty()) }
    var season by rememberSaveable(ready) { mutableStateOf(original?.season?.toString().orEmpty()) }
    var episode by rememberSaveable(ready) { mutableStateOf(original?.episode?.toString().orEmpty()) }
    fun choose(option: UploadTarget, group: VideoFolder<CloudVideo>? = null) {
        menu = false
        target = option
        decided = true
        val likely = original ?: VideoNames.likely(movie.title).takeIf { group == null }
        val same = group != null && group.key == original?.key
        val last = group?.episodes?.lastOrNull { it.series?.episode != null }?.series
        name = group?.name ?: if (initial == UploadTarget.Existing) "" else likely?.show.orEmpty()
        val suggestedSeason = if (same || group == null) likely?.season else last?.season
        val next = if (same || group == null) likely?.episode else last?.episode?.plus(1)
        season = suggestedSeason?.toString().orEmpty()
        episode = next?.takeIf { it <= 9999 }?.toString().orEmpty()
    }
    val series = if (target == UploadTarget.Standalone) null
        else VideoSeries(name.trim(), season.toIntOrNull(), episode.toIntOrNull())
    val duplicate = target == UploadTarget.New && shows.any { it.key == series?.key }
    val valid = series == null || series.isValid() && !duplicate
    val standalone = stringResource(R.string.video_standalone)
    val create = stringResource(R.string.video_new_show)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(movie.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    state.listError != null -> VideoListingError(state.listError, retry)
                    !ready -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.video_listing))
                    }
                    else -> {
                        Text(stringResource(R.string.video_show), style = MaterialTheme.typography.labelLarge)
                        Box {
                            OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
                                val label = when (target) {
                                    UploadTarget.New -> create
                                    UploadTarget.Standalone -> standalone
                                    UploadTarget.Existing -> name
                                }
                                Text(label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Icon(Icons.Rounded.ArrowDropDown, null)
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text(standalone) }, leadingIcon = { Icon(Icons.Rounded.Movie, null) },
                                    onClick = { choose(UploadTarget.Standalone) })
                                DropdownMenuItem(text = { Text(create) }, leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null) },
                                    onClick = { choose(UploadTarget.New) })
                                shows.forEach { show ->
                                    DropdownMenuItem(text = { Text(requireNotNull(show.name)) },
                                        leadingIcon = { Icon(Icons.Rounded.Folder, null) },
                                        onClick = { choose(UploadTarget.Existing, show) })
                                }
                            }
                        }
                        if (target == UploadTarget.New) {
                            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                                label = { Text(stringResource(R.string.video_show_name)) }, isError = !valid && name.isNotEmpty())
                            if (!valid && name.isNotEmpty()) Text(
                                stringResource(if (duplicate) R.string.video_show_exists else R.string.video_show_invalid),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        if (target != UploadTarget.Standalone) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EpisodeNumberField(R.string.video_season, season) { season = it }
                                EpisodeNumberField(R.string.video_episode, episode) { episode = it }
                            }
                        }
                        Text(stringResource(R.string.video_sync_message))
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = {
            TextButton(enabled = ready && valid, onClick = { if (decided || undecided == null) upload(series) else undecided() }) { Text(stringResource(R.string.video_upload)) }
        },
    )
}

@Composable
private fun RowScope.EpisodeNumberField(labelId: Int, text: String, edit: (String) -> Unit) {
    OutlinedTextField(text, { if (it.length <= 4 && it.all(Char::isDigit)) edit(it) },
        modifier = Modifier.weight(1f), label = { Text(stringResource(labelId)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}
