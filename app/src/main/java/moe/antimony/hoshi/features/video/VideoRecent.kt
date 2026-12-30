package moe.antimony.hoshi.features.video

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.ai.MarkdownText
import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.resolveVideoTranslation
import moe.antimony.hoshi.features.reader.sentence.SentenceText
import moe.antimony.hoshi.features.reader.sentence.withJapaneseGlyphs

/** Freeze both the visible speakers and the end of the list before pausing the decoder. */
internal class VideoRecent private constructor(
    val recent: List<VideoCue>, val opened: List<VideoCue>, val position: Long, val delay: Long,
) {
    val origin = if (recent.last() === opened.last()) recent.lastIndex else recent.size
    fun selected(index: Int) = if (index == origin) opened.last() else recent[index]
    fun time(cue: VideoCue) = (cue.startMs + delay).coerceAtLeast(0)

    companion object {
        fun snapshot(cues: List<VideoCue>, visible: List<VideoCue>, position: Long, delay: Long): VideoRecent? {
            val last = VideoSubtitles.nextIndex(cues, position - delay).let { if (it < 0) cues.lastIndex else it - 1 }
            if (last < 0) return null
            val recent = cues.subList((last - 35).coerceAtLeast(0), last + 1).toList()
            val opened = visible.ifEmpty {
                VideoSubtitles.activeIndices(cues, position - delay, true, VideoSubtitles.DISPLAY_LIMIT).map(cues::get)
            }
            if (opened.isEmpty()) return null
            return VideoRecent(recent, opened, position, delay)
        }
    }
}

@Composable
internal fun VideoStudyNotes(cue: VideoCue, furigana: Boolean, delay: Long = 0, grammar: VideoGrammar? = null) {
    val sentence by produceState(videoCaptionSentence(cue), cue, furigana) {
        if (furigana) withContext(Dispatchers.Default) {
            captionSentence(listOf(cue), MangaFurigana::annotations)
        }?.let { value = it }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(videoTime(cue.startMs + delay), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        SentenceText(sentence, null, LocalContentColor.current, androidx.compose.ui.text.font.FontFamily.SansSerif,
            21f, 1.4f, furigana, { androidx.compose.ui.geometry.Offset.Zero }, {}, {})
        if (cue.translation.isNullOrBlank()) {
            Text(stringResource(R.string.video_no_notes), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            MaterialTheme(typography = MaterialTheme.typography.withJapaneseGlyphs()) {
                MarkdownText(cue.translation.replace("\n", "  \n"))
            }
            VideoGrammarLinks(grammar, sentence.text, cue.translation)
        }
    }
}

@Composable
internal fun VideoRecentPanel(
    page: VideoRecent, furigana: Boolean, close: () -> Unit, play: (VideoCue) -> Unit, study: VideoStudy,
    grammar: VideoGrammar? = null,
) {
    val settings by LocalHoshiAppContainer.current.readerSettingsRepository.settings
        .collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val style = settings.translationCard.normalized()
    var index by remember(page) { mutableIntStateOf(page.origin) }
    var menu by remember { mutableStateOf(false) }
    val current = page.selected(index)
    val visible = if (index == page.origin) page.opened else listOf(current)
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    fun select(at: Int) {
        val target = at.coerceIn(0, page.origin)
        if (index != target) {
            study.record(VideoStudyEvent.translationHistory, page.selected(target), "browse", (target - index).toDouble())
            index = target
        }
        menu = false
    }
    LaunchedEffect(page, index) {
        visible.filter { !it.translation.isNullOrBlank() }.forEach {
            study.record(VideoStudyEvent.translationView, it, "recent")
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val density = LocalDensity.current
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp), contentAlignment = Alignment.Center) {
            val card = style.resolveVideoTranslation(maxWidth.value.toDouble(), maxHeight.value.toDouble())
            val width = card.width.dp
            val height = card.height.dp
            val panelWidth = minOf(width, maxWidth)
            val wide = panelWidth >= 520.dp
            Surface(Modifier.size(width, height).testTag("video-recent").onPreviewKeyEvent { e ->
                val event = e.nativeKeyEvent
                if (event.action != KeyEvent.ACTION_DOWN || !event.hasNoModifiers()) false else when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> { select(index - 1); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { select(index + 1); true }
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { play(current); true }
                    KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ESCAPE -> { close(); true }
                    else -> false
                }
            }.focusRequester(focus).focusable(), shape = MaterialTheme.shapes.extraLarge) {
                LaunchedEffect(Unit) { focus.requestFocus() }
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (wide) Text(stringResource(R.string.video_recent), style = MaterialTheme.typography.titleMedium)
                        else Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.History, stringResource(R.string.video_recent)) }
                            DropdownMenu(menu, { menu = false }) {
                                for (i in page.recent.indices.reversed()) {
                                    val line = page.recent[i]
                                    DropdownMenuItem(text = { Text(videoTime(page.time(line)) + "  " + videoCaptionSentence(line).text,
                                        maxLines = 3, overflow = TextOverflow.Ellipsis) }, onClick = { select(i) })
                                }
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (index == page.origin) Text(videoTime(page.position)) else TextButton(onClick = { select(page.origin) }) {
                            Text(stringResource(R.string.video_back_to_pause, videoTime(page.position)))
                        }
                        TextButton(onClick = close) { Text(stringResource(R.string.action_done)) }
                    }
                    HorizontalDivider()
                    Row(Modifier.weight(1f)) {
                        if (wide) {
                            LaunchedEffect(index) { list.scrollToItem((index - 1).coerceIn(0, page.recent.lastIndex)) }
                            LazyColumn(Modifier.width((panelWidth * .26f).coerceIn(142.dp, 270.dp)).fillMaxHeight(), state = list) {
                                items(page.recent.size) { i ->
                                    val line = page.recent[i]
                                    Column(Modifier.fillMaxWidth().background(if (index == i) MaterialTheme.colorScheme.secondaryContainer
                                        else Color.Transparent).clickable { select(i) }.padding(12.dp)) {
                                        Text(videoTime(page.time(line)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                        Text(videoCaptionSentence(line).text, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            VerticalDivider()
                        }
                        key(index) {
                            CompositionLocalProvider(LocalDensity provides Density(density.density,
                                density.fontScale * (style.fontScale ?: 1.0).toFloat())) {
                                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(18.dp)) {
                                    visible.forEach { VideoStudyNotes(it, furigana, page.delay, grammar) }
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconButton({ select(index - 1) }, enabled = index > 0) { Icon(Icons.Rounded.KeyboardArrowUp, stringResource(R.string.video_previous)) }
                        IconButton({ select(index + 1) }, enabled = index < page.origin) { Icon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.video_next)) }
                        TextButton(onClick = { play(current) }) {
                            Icon(Icons.Rounded.PlayArrow, null)
                            Text(stringResource(R.string.video_play_here))
                        }
                    }
                }
            }
        }
    }
}
