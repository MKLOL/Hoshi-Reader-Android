package moe.antimony.hoshi.features.video

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import moe.antimony.hoshi.R

@Composable
private fun StudyPanel(@StringRes name: Int, close: () -> Unit, contents: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 620.dp).fillMaxWidth().fillMaxHeight(0.95f),
            shape = MaterialTheme.shapes.extraLarge) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(name), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close) { Text(stringResource(R.string.action_done)) }
                }
                HorizontalDivider()
                contents()
            }
        }
    }
}

@Composable
internal fun VideoTranscript(
    cues: List<VideoCue>, time: Long, translate: Boolean, close: () -> Unit, seek: (VideoCue) -> Unit,
) {
    StudyPanel(R.string.video_transcript, close) {
        var search by remember { mutableStateOf("") }
        val active = remember(cues, time) { VideoSubtitles.activeIndex(cues, time, true) }
        val first = rememberLazyListState((active - 1).coerceAtLeast(0))
        val filtered = remember(search, cues, translate) {
            if (search.isBlank()) cues else cues.filter {
                it.text.contains(search, true) || translate && it.translation?.contains(search, true) == true
            }
        }
        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().padding(12.dp), singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            placeholder = { Text(stringResource(R.string.video_search_lines)) })
        if (filtered.isEmpty()) Text(stringResource(R.string.video_no_results), Modifier.padding(20.dp))
        LazyColumn(state = if (search.isBlank()) first else key(search) { rememberLazyListState() }) {
            itemsIndexed(filtered) { _, cue ->
                val background = if (cues.getOrNull(active) === cue) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
                Row(Modifier.fillMaxWidth().background(background).clickable { seek(cue) }.padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(videoTime(cue.startMs), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    Column(Modifier.weight(1f)) {
                        Text(cue.text)
                        if (translate) cue.translation?.lineSequence()?.firstOrNull()?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingToggle(@StringRes name: Int, checked: Boolean, toggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        val label = stringResource(name)
        Text(label, Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked, toggle, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun SettingSlider(@StringRes name: Int, value: Float, range: ClosedFloatingPointRange<Float>,
    steps: Int, display: String, set: (Float) -> Unit) {
    val label = stringResource(name)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(label, Modifier.weight(1f))
        Text(display, color = MaterialTheme.colorScheme.primary)
    }
    Slider(value, set, steps = steps, valueRange = range, modifier = Modifier.semantics { contentDescription = label })
}

@Composable
private fun Section(@StringRes title: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
}

@Composable
internal fun VideoOptions(session: VideoPlayback, movie: VideoMovie, choose: (Boolean) -> Unit, done: () -> Unit) {
    val prefs = session.options
    StudyPanel(R.string.video_options, done) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 22.dp)) {
            Section(R.string.video_subtitles)
            TextButton(onClick = { choose(false) }) { Text(stringResource(R.string.video_add_source)) }
            if (movie.source != null) {
                TextButton(onClick = { choose(true) }) { Text(stringResource(R.string.video_add_translation)) }
            } else {
                Text(stringResource(R.string.video_embedded_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (movie.translation != null) SettingToggle(R.string.video_translation, prefs.translate) { prefs.translate = it }
            if (movie.source != null) {
                SettingToggle(R.string.video_keep, prefs.keep) { prefs.keep = it }
                SettingToggle(R.string.video_furigana, prefs.furigana) { prefs.furigana = it }
                Section(R.string.video_delay)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    IconButton(onClick = { session.delayMs = (session.delayMs - 100).coerceAtLeast(-600000L) }) {
                        Icon(Icons.Rounded.Remove, stringResource(R.string.video_earlier))
                    }
                    Text(stringResource(R.string.video_delay_value, session.delayMs / 1000f))
                    IconButton(onClick = { session.delayMs = (session.delayMs + 100).coerceAtMost(600000L) }) {
                        Icon(Icons.Rounded.Add, stringResource(R.string.video_later))
                    }
                    TextButton(onClick = { session.delayMs = 0 }) { Text(stringResource(R.string.video_reset)) }
                }
                Text(stringResource(R.string.video_delay_hint), style = MaterialTheme.typography.bodySmall)
                Section(R.string.video_appearance)
                SettingSlider(R.string.video_size, prefs.size, 18f..46f, 27, prefs.size.toInt().toString()) { prefs.size = it }
                SettingSlider(R.string.video_inset, prefs.inset, 0f..160f, 31, prefs.inset.toInt().toString()) { prefs.inset = it }
                SettingSlider(R.string.video_opacity, prefs.opacity, 0f..1f, 19, "${(prefs.opacity * 100).toInt()}%") { prefs.opacity = it }
                TextButton(onClick = { prefs.size = 23f; prefs.inset = 16f; prefs.opacity = 0.58f; prefs.furigana = true }) {
                    Text(stringResource(R.string.video_reset))
                }
            }
            Section(R.string.video_playback)
            SettingSlider(R.string.video_speed, prefs.speed, 0.5f..2f, 11, "${prefs.speed}×") {
                prefs.speed = it
                session.speed(it)
            }
            SettingSlider(R.string.video_double_tap, prefs.seek.toFloat(), 1f..60f, 58,
                stringResource(R.string.video_seconds, prefs.seek)) { prefs.seek = kotlin.math.round(it).toInt() }
            if (session.audioUnavailable) Text(stringResource(R.string.video_no_audio), color = MaterialTheme.colorScheme.error)
            if (session.audio.size > 1) {
                Section(R.string.video_audio)
                session.audio.forEachIndexed { i, choice ->
                    val label = choice.name
                    Row(Modifier.fillMaxWidth().clickable { session.selectAudio(choice) },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(choice.selected, { session.selectAudio(choice) })
                        Text(stringResource(R.string.video_track, i + 1, label))
                    }
                }
            }
            Section(R.string.video_picture)
            SettingToggle(R.string.video_fill, prefs.fill) { prefs.fill = it }
            SettingToggle(R.string.video_detect, prefs.automatic) { prefs.automatic = it }
            SettingSlider(R.string.video_zoom, prefs.zoom, 1f..2f, 19, "${(prefs.effectiveZoom * 100).toInt()}%") {
                prefs.zoom = it
            }
            TextButton(onClick = { prefs.zoom = 1f; prefs.fill = false; prefs.automatic = false }) {
                Text(stringResource(R.string.video_fit))
            }
        }
    }
}
