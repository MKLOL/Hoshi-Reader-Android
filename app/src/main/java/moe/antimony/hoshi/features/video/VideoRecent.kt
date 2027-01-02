package moe.antimony.hoshi.features.video

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.ai.MarkdownText
import moe.antimony.hoshi.features.ai.MarkdownTableAction
import moe.antimony.hoshi.features.ai.parseMarkdown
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
internal fun VideoStudyNotes(
    cue: VideoCue, furigana: Boolean, delay: Long = 0, grammar: VideoGrammar? = null,
    subtitle: SavedSubtitle? = null, movie: VideoMovie? = null,
) {
    val sentence by produceState(videoCaptionSentence(cue), cue, furigana) {
        if (furigana) withContext(Dispatchers.Default) {
            captionSentence(listOf(cue), MangaFurigana::annotations)
        }?.let { value = it }
    }
    val container = LocalHoshiAppContainer.current
    val store = container.videoSavedStudy
    val saved by store.state.collectAsStateWithLifecycle()
    val onLine = remember(saved, subtitle) {
        if (subtitle == null) emptyList() else saved?.items.orEmpty().filter { it.subtitle.sameLine(subtitle) }
    }
    var preview by remember(cue) { mutableStateOf<CardRequest?>(null) }
    val notes = remember(cue.translation) { cue.translation?.let { parseMarkdown(it.replace("\n", "  \n")) } }
    val vocabulary = remember(notes, sentence.text) { notes?.videoVocabulary(sentence.text).orEmpty() }
    val replaced by produceState(emptyMap<Int, Map<Int, String>>(), cue, vocabulary) {
        if (vocabulary.isNotEmpty()) {
            val text = sentence.text
            try {
                value = withContext(Dispatchers.Default) {
                    vocabulary.videoDictionaryForms(text, container.dictionarySettingsRepository.settings.first(),
                        container.dictionaryRepository::lookup)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Original lesson remains available during a dictionary update. */ }
        }
    }
    val queued = onLine.mapNotNull { it.word }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(videoTime(cue.startMs + delay), color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            if (subtitle != null) SavedLessonButton(subtitle, onLine.firstOrNull { it.word == null })
        }
        SentenceText(sentence, null, LocalContentColor.current, androidx.compose.ui.text.font.FontFamily.SansSerif,
            21f, 1.4f, furigana, { Offset.Zero }, {}, { selection ->
                val offset = selection.sentenceOffset
                if (subtitle != null && offset != null) {
                    val row = vocabulary.values.firstOrNull { row ->
                        row.offset?.let { offset in it until it + row.surface.length } == true
                    }
                    preview = CardRequest(subtitle, movie, offset, row)
                }
            })
        if (cue.translation.isNullOrBlank() || notes == null) {
            Text(stringResource(R.string.video_no_notes), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            MaterialTheme(typography = MaterialTheme.typography.withJapaneseGlyphs()) {
                MarkdownText(notes, firstColumn = { table, index ->
                    val row = vocabulary[index]
                    if (subtitle == null || row == null || table.parent !== notes) null else
                        MarkdownTableAction(queued.any(row::queued),
                            replaced[index].orEmpty()) {
                            preview = CardRequest(subtitle, movie, row = row)
                        }
                })
            }
            VideoGrammarLinks(grammar, sentence.text, cue.translation)
        }
    }
    preview?.let { VideoCardPreview(it) { preview = null } }
}

@Composable
internal fun VideoRecentPanel(
    page: VideoRecent, furigana: Boolean, close: () -> Unit, play: (VideoCue) -> Unit, study: VideoStudy,
    grammar: VideoGrammar? = null, translateButton: Rect? = null,
    playback: VideoPlayback? = null, onSaved: (() -> Unit)? = null,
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
    Dialog(onDismissRequest = close, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        val density = LocalDensity.current
        // The dialog and the immersive player have different window origins. Keep the
        // button in screen coordinates, excluding the keyboard from the panel bounds.
        val anchored = translateButton != null
        if (anchored) {
            // A dialog owns a new window. Match the player so its navigation bar
            // cannot displace the target when the subtitle is at the very bottom.
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            LaunchedEffect(window) {
                window ?: return@LaunchedEffect
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        var origin by remember { mutableStateOf(Offset.Zero) }
        BoxWithConstraints(Modifier.fillMaxSize()
            .windowInsetsPadding(if (anchored) WindowInsets.displayCutout
                else WindowInsets.systemBars.union(WindowInsets.displayCutout))
            .padding(if (anchored) 0.dp else 8.dp)
            .onGloballyPositioned { origin = it.positionOnScreen() },
            contentAlignment = AbsoluteAlignment.TopLeft,
        ) {
            val card = style.resolveVideoTranslation(maxWidth.value.toDouble(), maxHeight.value.toDouble())
            val available = IntSize(constraints.maxWidth, constraints.maxHeight)
            val side = with(density) { 48.dp.roundToPx() }
            val button = translateButton?.takeUnless { it.isEmpty }?.let {
                val center = (it.center - origin).round()
                IntRect(
                    IntOffset((center.x - side / 2).coerceIn(0, (available.width - side).coerceAtLeast(0)),
                        (center.y - side / 2).coerceIn(0, (available.height - side).coerceAtLeast(0))),
                    IntSize(side, side),
                )
            }
            val panel = with(density) {
                recentPanelBounds(available, IntSize(card.width.dp.roundToPx(), card.height.dp.roundToPx()),
                    button, 8.dp.roundToPx(), 240.dp.roundToPx())
            }
            val panelWidth = with(density) { panel.width.toDp() }
            val wide = panelWidth >= 520.dp
            val textDensity = Density(density.density, density.fontScale * card.fontScale.toFloat())
            Surface(Modifier.absoluteOffset { panel.topLeft }
                .size(panelWidth, with(density) { panel.height.toDp() })
                .testTag("video-recent").onPreviewKeyEvent { e ->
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
                            CompositionLocalProvider(LocalDensity provides textDensity) {
                                DropdownMenu(menu, { menu = false }) {
                                    for (i in page.recent.indices.reversed()) {
                                        val line = page.recent[i]
                                        DropdownMenuItem(text = {
                                            // DropdownMenu measures intrinsic widths. SentenceText uses BoxWithConstraints.
                                            Column(Modifier.width(236.dp).padding(vertical = 6.dp)) {
                                                Text(videoTime(page.time(line)), style = MaterialTheme.typography.labelMedium)
                                                RecentJapanese(line, furigana)
                                                RecentTranslation(line.translation)
                                            }
                                        }, onClick = { select(i) })
                                    }
                                }
                            }
                        }
                        if (onSaved != null) IconButton(onSaved) {
                            Icon(Icons.Rounded.CollectionsBookmark, stringResource(R.string.video_saved_study))
                        }
                        Spacer(Modifier.weight(1f))
                        if (index == page.origin) Text(videoTime(page.position)) else TextButton(onClick = { select(page.origin) }) {
                            Text(stringResource(R.string.video_back_to_pause, videoTime(page.position)))
                        }
                        TextButton(onClick = close) { Text(stringResource(R.string.action_done)) }
                    }
                    HorizontalDivider()
                    CompositionLocalProvider(LocalDensity provides textDensity) {
                        Row(Modifier.weight(1f)) {
                            if (wide) {
                                LaunchedEffect(index) { list.scrollToItem(index.coerceIn(0, page.recent.lastIndex)) }
                                RecentSidebar(panelWidth.value, playback?.options?.recentWidth ?: 0f,
                                    { playback?.options?.saveRecentWidth(it) }) { width ->
                                    LazyColumn(Modifier.width(width.dp).fillMaxHeight(), state = list) {
                                        items(page.recent.size) { i ->
                                            val line = page.recent[i]
                                            Column(Modifier.fillMaxWidth().testTag("video-recent-item-$i")
                                                .background(if (index == i) MaterialTheme.colorScheme.secondaryContainer
                                                else Color.Transparent).clickable { select(i) }.padding(12.dp)) {
                                                Text(videoTime(page.time(line)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                                RecentJapanese(line, furigana)
                                                RecentTranslation(line.translation)
                                            }
                                        }
                                    }
                                }
                            }
                            key(index) {
                                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(18.dp)) {
                                    visible.forEach { cue -> key(cue) {
                                        VideoStudyNotes(cue, furigana, page.delay, grammar,
                                            playback?.let { SavedSubtitle.of(it, cue) }, playback?.movie)
                                    } }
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
            if (button != null) {
                FilledTonalIconButton(close, Modifier.absoluteOffset { button.topLeft }
                    .size(48.dp).testTag("video-recent-close")) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.action_close))
                }
            }
        }
    }
}

/** Keep enough space for the lesson. A temporary narrow window never changes the saved ratio. */
internal class RecentSubtitleWidth(width: Float, preferred: Float) {
    val available = (width - DIVIDER).coerceAtLeast(1f)
    val minimum = minOf(140f, available * .3f)
    val maximum = maxOf(minimum, available - 320f)
    val base = (if (preferred > 0f && preferred < 1f) preferred * available
        else (width * .3f).coerceIn(164f, 360f)).coerceIn(minimum, maximum)

    fun adjusted(delta: Float) = (base + delta).coerceIn(minimum, maximum)

    companion object { const val DIVIDER = 24f }
}

@Composable
internal fun RecentSidebar(panelWidth: Float, preferred: Float, save: (Float) -> Unit, content: @Composable (Float) -> Unit) {
    val layout = remember(panelWidth, preferred) { RecentSubtitleWidth(panelWidth, preferred) }
    val density = LocalDensity.current.density
    var offset by remember(layout) { mutableFloatStateOf(0f) }
    val width = layout.adjusted(offset)
    val label = stringResource(R.string.video_recent_width)
    val reset = stringResource(R.string.video_recent_width_reset)
    val latestSave by rememberUpdatedState(save)
    content(width)
    Box(Modifier.width(RecentSubtitleWidth.DIVIDER.dp).fillMaxHeight().testTag("video-recent-divider")
        .draggable(rememberDraggableState { offset += it / density }, Orientation.Horizontal,
            reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
            onDragStopped = {
                save(layout.adjusted(offset) / layout.available)
                offset = 0f
            })
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { latestSave(0f) }) }
        .semantics {
            contentDescription = label
            progressBarRangeInfo = ProgressBarRangeInfo(width, layout.minimum..layout.maximum)
            setProgress { target ->
                val adjusted = target.coerceIn(layout.minimum, layout.maximum)
                if (adjusted == width || !adjusted.isFinite()) false
                else { save(adjusted / layout.available); true }
            }
            customActions = listOf(CustomAccessibilityAction(reset) { save(0f); true })
        }, contentAlignment = Alignment.Center) {
        VerticalDivider()
        Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(24.dp, 44.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.large).padding(2.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun RecentJapanese(cue: VideoCue, furigana: Boolean) {
    key(cue, furigana) {
        val sentence by produceState(videoCaptionSentence(cue)) {
            if (furigana) value = withContext(Dispatchers.Default) { value.withVideoReadings() }
        }
        SentenceText(sentence, null, LocalContentColor.current, androidx.compose.ui.text.font.FontFamily.SansSerif,
            16f, 1.35f, furigana, { Offset.Zero }, {}, {}, preview = true)
    }
}

@Composable
internal fun RecentTranslation(markdown: String?) {
    if (markdown.isNullOrBlank()) return
    key(markdown) {
        val preview by produceState<String?>(null) {
            value = withContext(Dispatchers.Default) { videoTranslationPreview(markdown) }
        }
        preview?.let {
            Text(it, Modifier.padding(top = 3.dp).testTag("video-recent-translation"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Prefer a full card above the finger. On very short screens use the wider
 * side of the button instead, keeping the scrolling area usable. */
internal fun recentPanelBounds(
    available: IntSize, requested: IntSize, button: IntRect?, gap: Int, minHeight: Int,
): IntRect {
    val w = available.width
    val h = available.height
    fun centered(left: Int, top: Int, right: Int, bottom: Int): IntRect {
        val width = minOf(requested.width, (right - left).coerceAtLeast(0))
        val height = minOf(requested.height, (bottom - top).coerceAtLeast(0))
        return IntRect(IntOffset(left + (right - left - width) / 2, top + (bottom - top - height) / 2),
            IntSize(width, height))
    }
    val full = centered(0, 0, w, h)
    if (button == null || !full.overlaps(button.inflate(gap))) return full
    val above = button.top - gap
    val below = h - button.bottom - gap
    val left = button.left - gap
    val right = w - button.right - gap
    return when {
        above >= minHeight -> centered(0, 0, w, above)
        below >= minHeight -> centered(0, h - below, w, h)
        left >= right && left >= minHeight -> centered(0, 0, left, h)
        right >= minHeight -> centered(w - right, 0, w, h)
        above >= below -> centered(0, 0, w, above)
        else -> centered(0, h - below, w, h)
    }
}
