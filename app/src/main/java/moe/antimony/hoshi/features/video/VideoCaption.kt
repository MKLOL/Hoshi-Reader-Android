package moe.antimony.hoshi.features.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.manhhao.hoshi.LookupResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.features.ai.MarkdownText
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupAndroidStack
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.sentence.ReaderSentence
import moe.antimony.hoshi.features.reader.sentence.SentenceText
import moe.antimony.hoshi.features.reader.sentence.withJapaneseGlyphs
import moe.antimony.hoshi.features.reader.sentence.sentenceLookupQuery
import moe.antimony.hoshi.ui.theme.LocalPlatformDensity
import java.text.BreakIterator
import java.util.Locale

/**
 * A full-picture overlay so that the reader's native dictionary uses the whole window.
 * Only the caption accepts touches during playback. Freeze the cue before pausing because
 * the decoder can report one more position change while the first lookup is in flight.
 */
@Composable
internal fun VideoCaption(
    frame: VideoCaptionFrame,
    onLookupChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onLookupResize: () -> Unit = {},
    headerBottomPx: Int = 0,
    fontSize: Float = 28f,
    showFurigana: Boolean = true,
    boxOpacity: Float = 0.58f,
    title: String = "",
    lookup: (String, Int, Int) -> List<LookupResult> = LocalHoshiAppContainer.current.dictionaryRepository::lookup,
    fullWidthOverride: Boolean? = null,
    onPopupBoundsChanged: (List<ReaderSelectionRect>) -> Unit = {},
    playback: VideoPlayback? = null,
    study: VideoStudy? = null,
    onRecent: ((VideoCaptionFrame) -> Unit)? = null,
    onTranslateBounds: (Rect) -> Unit = {},
    card: CardInProgress? = null,
    grammar: VideoGrammar? = null,
) {
    val dictionary = LocalHoshiAppContainer.current.dictionaryRepository
    // The caption keeps its first tap callback, so read what can change later through state.
    val options by rememberUpdatedState(captionLookupOptions(title, fullWidthOverride))
    val density = LocalPlatformDensity.current ?: LocalDensity.current
    val scope = rememberCoroutineScope()
    val onActive by rememberUpdatedState(onLookupChanged)
    var pinned by remember { mutableStateOf<VideoCaptionFrame?>(null) }
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var request by remember { mutableStateOf<Job?>(null) }
    var lookupRevision by remember { mutableStateOf(0L) }
    var popups by remember { mutableStateOf<List<LookupPopupItem>>(emptyList()) }
    var highlight by remember { mutableStateOf<IntRange?>(null) }
    var missing by remember { mutableStateOf<Int?>(null) }
    var notes by remember { mutableStateOf(false) }
    var viewport by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val snapshot = pinned ?: frame
    val shown = snapshot.lines
    // The player prepares nearby lines, so their readings are there from the first frame. After a
    // long seek they can follow, even once a tap has pinned the line.
    val prepared = remember(shown, showFurigana) { if (showFurigana) captionSentence(shown, MangaFurigana::known) else null }
    var sentence by remember(shown, showFurigana) {
        mutableStateOf(prepared ?: checkNotNull(captionSentence(shown) { emptyList() }))
    }
    LaunchedEffect(shown, showFurigana) {
        if (showFurigana && prepared == null) {
            withContext(Dispatchers.Default) { captionSentence(shown, MangaFurigana::annotations) }?.let { sentence = it }
        }
    }

    fun clear() {
        lookupRevision++
        request?.cancel()
        request = null
        popups = emptyList()
        highlight = null
        missing = null
        notes = false
    }

    fun dismiss() {
        if (pinned == null || card?.holdsLookup == true) return
        study?.record(VideoStudyEvent.popupDismiss)
        clear()
        pinned = null
        onActive(false)
    }

    fun inspect() {
        clear()
        if (pinned == null) {
            pinned = snapshot
            onActive(true)
        }
    }

    fun select(word: ReaderSelectionData) {
        if (card?.holdsLookup == true) return
        inspect()
        val revision = lookupRevision
        val cue = miningCue(shown, word.sentenceOffset)
        study?.record(VideoStudyEvent.wordTap, cue)
        val mining = playback?.let { session ->
            videoMiningSource(session, shown, word, { session.captureFrame() },
                onMined = { study?.record(VideoStudyEvent.cardSent, cue) },
                onAttempt = {
                    study?.record(VideoStudyEvent.cardAttempt, cue)
                    card?.begin()
                },
                onFinished = { card?.end() },
                onFailed = { study?.record(VideoStudyEvent.cardFailure, cue) },
                onPronunciation = { study?.record(VideoStudyEvent.pronunciation, cue, it) }) {
                pinned === snapshot && lookupRevision == revision
            }
        }
        // Anchor horizontally to the glyph and vertically to the entire visible cue.
        val selection = word.copy(
            normalizedOffset = null,
            rect = word.rect.copy(
                y = (rowBounds.top - origin.y) / density.density.toDouble(),
                height = rowBounds.height / density.density.toDouble(),
            ),
        )
        highlight = selection.videoHighlight(1)
        request = scope.launch {
            val result = withContext(Dispatchers.IO) {
                createLookupPopupItem(selection.inLine(shown), options.copy(videoMining = mining), lookup = lookup)
            }
            study?.record(VideoStudyEvent.lookupResult, cue, value = if (result == null) 0.0 else 1.0)
            if (result == null) {
                val hasTerms = withContext(Dispatchers.IO) {
                    runCatching { dictionary.loadDictionaries(DictionaryType.Term).any { it.isEnabled } }.getOrDefault(false)
                }
                missing = if (hasTerms) R.string.video_caption_no_match else R.string.video_caption_no_dictionary
            } else {
                highlight = selection.videoHighlight(result.second)
                popups = listOf(result.first)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { lookupRevision++; if (pinned != null) onActive(false) }
    }
    BackHandler(enabled = pinned != null, onBack = ::dismiss)
    val dismissLayer = if (pinned == null) Modifier else Modifier.pointerInput(Unit) {
        detectTapGestures { dismiss() }
    }
    Box(
        Modifier.fillMaxSize().onGloballyPositioned {
            if (viewport.width > 0 && viewport != it.size && pinned != null && !notes) onLookupResize()
            viewport = it.size
            origin = it.positionInRoot()
        }.then(dismissLayer),
        contentAlignment = Alignment.BottomCenter,
    ) {
        key(shown) {
            CaptionRow(
                hasTranslation = onRecent != null || snapshot.translations.isNotEmpty(),
                onTranslateBounds = onTranslateBounds,
                translate = {
                    if (onRecent != null) onRecent(snapshot) else {
                        inspect()
                        notes = true
                    }
                },
                modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp)
                    .onGloballyPositioned { rowBounds = it.boundsInRoot() },
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState())
                        .background(Color.Black.copy(alpha = boxOpacity.coerceIn(0f, 1f)), RoundedCornerShape(10.dp))
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    BoxWithConstraints {
                        // Reclaim space on phone-sized panes before reducing the font.
                        Box(Modifier.padding(horizontal = if (maxWidth < 380.dp) 4.dp else 10.dp)) {
                            SentenceText(
                                sentence = sentence,
                                highlight = highlight,
                                foreground = Color.White,
                                fontFamily = FontFamily.SansSerif,
                                fontSizeSp = fontSize,
                                fitFont = ::videoCaptionSize,
                                balanceLines = true,
                                lineHeightMultiplier = 1.4f,
                                showFurigana = showFurigana,
                                screenOrigin = { origin },
                                onTapOutside = ::dismiss,
                                onTapSeparator = {}, // A near miss must not close the card and resume the video.
                                onWordTap = ::select,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.captionActions(sentence, { origin }, ::select),
                            )
                        }
                    }
                }
            }
        }
        // Keep feedback out of the scroll layout. A miss must not move the next tap.
        val rowTop = (rowBounds.top - origin.y).toInt().coerceIn(0, viewport.height)
        val belowRowTop = viewport.height - rowTop
        missing?.let { message ->
            Text(
                stringResource(message),
                modifier = Modifier.padding(bottom = with(LocalDensity.current) { belowRowTop.toDp() } + 8.dp)
                    .testTag("video-no-match")
                    .background(Color.Black.copy(alpha = 0.88f), RoundedCornerShape(12.dp))
                    .clickable(onClickLabel = stringResource(R.string.action_close), onClick = ::dismiss)
                    .padding(vertical = 8.dp, horizontal = 12.dp),
                color = Color.White,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (popups.isNotEmpty()) {
            val insets = WindowInsets.safeDrawing
            val direction = LocalLayoutDirection.current
            // Full-width and nested cards can ignore the word anchor. Give the stack
            // only the space above the cue, including when late readings reflow it.
            LookupPopupAndroidStack(
                viewportInsets = Insets.of(
                    insets.getLeft(density, direction),
                    maxOf(insets.getTop(density), headerBottomPx),
                    insets.getRight(density, direction),
                    maxOf(insets.getBottom(density), belowRowTop),
                ),
                popups = popups,
                onPopupsChange = {
                    if (it.size > popups.size) study?.record(VideoStudyEvent.dictionaryTap)
                    if (it.isEmpty()) dismiss() else popups = it
                },
                lookupChildPopup = { createLookupPopupItem(it,
                    options.copy(videoMining = popups.firstOrNull()?.state?.ankiContext?.videoMining), lookup = lookup) },
                onPopupBoundsChanged = onPopupBoundsChanged,
                dismissOnOutsideStylusTouch = false,
                modifier = Modifier.fillMaxSize(),
            )
            // After the stack, so that it comes before the stack's own handler.
            if (card?.holdsLookup == true) BackHandler {}
        }
    }

    if (notes) {
        VideoStudyPanel(R.string.sentence_mode_translation, ::dismiss) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
                val japanese = MaterialTheme.typography.withJapaneseGlyphs()
                // A Chinese translation needs its own shapes. Any other can hold Japanese words.
                val chinese = LocalConfiguration.current.locales[0].language == "zh"
                snapshot.translations.forEachIndexed { i, line ->
                    val sentence = remember(line) { videoCaptionSentence(line).text }
                    Text(sentence, style = japanese.titleMedium,
                        modifier = Modifier.padding(top = if (i == 0) 0.dp else 24.dp, bottom = 10.dp))
                    MaterialTheme(typography = if (chinese) MaterialTheme.typography else japanese) {
                        MarkdownText(markdown = line.translation.orEmpty().replace("\n", "  \n"))
                    }
                    VideoGrammarLinks(grammar, sentence, line.translation.orEmpty())
                }
            }
        }
    }
}

@Composable
private fun CaptionRow(
    hasTranslation: Boolean,
    onTranslateBounds: (Rect) -> Unit,
    translate: () -> Unit,
    modifier: Modifier,
    caption: @Composable () -> Unit,
) {
    Layout(modifier = modifier.testTag("video-caption-row"), content = {
        caption()
        if (hasTranslation) {
            IconButton(
                onClick = translate,
                modifier = Modifier.size(48.dp).testTag("video-translate")
                    .onGloballyPositioned { onTranslateBounds(Rect(it.positionOnScreen(), it.size.toSize())) }
                    .background(Color.Black.copy(alpha = 0.65f), CircleShape),
            ) {
                Icon(Icons.Rounded.Translate, stringResource(R.string.video_caption_notes), tint = Color.White)
            }
        }
    }) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val button = children.getOrNull(1)?.measure(loose)
        val gap = 8.dp.roundToPx()
        val reserved = if (button == null) 0 else button.width + gap
        val width = constraints.maxWidth
        val text = children.first().measure(loose.copy(maxWidth = (width - reserved).coerceAtLeast(0)))
        val height = maxOf(text.height, button?.height ?: 0)
        // Keep short subtitles centered on the picture. Shift only as far as
        // needed for Translate, which stays beside the visible scrolling area.
        val x = minOf((width - text.width) / 2, width - text.width - reserved).coerceAtLeast(0)
        layout(width, height) {
            text.place(x, (height - text.height) / 2)
            button?.place(x + text.width + gap, height - button.height)
        }
    }
}

@Composable
private fun captionLookupOptions(title: String, fullWidthOverride: Boolean?): LookupPopupOptions {
    val container = LocalHoshiAppContainer.current
    val reader by container.readerSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val dictionary by container.dictionarySettingsRepository.settings.collectAsStateWithLifecycle(initialValue = DictionarySettings())
    val audio by container.audioSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = AudioSettings())
    val density = LocalPlatformDensity.current ?: LocalDensity.current
    return LookupPopupOptions(
        isVertical = false,
        isFullWidth = fullWidthOverride ?: reader.popupFullWidth,
        width = reader.popupWidth,
        height = reader.popupHeight,
        swipeToDismiss = reader.popupSwipeToDismiss,
        swipeThreshold = reader.popupSwipeThreshold,
        reducedMotionScrolling = reader.popupReducedMotionScrolling,
        reducedMotionScrollPercent = reader.popupReducedMotionScrollPercent,
        reducedMotionSwipeThreshold = reader.popupReducedMotionSwipeThreshold,
        popupScale = reader.popupScale,
        cardStyle = reader.dictionaryCard,
        topInset = WindowInsets.safeDrawing.getTop(density) / density.density.toDouble(),
        bottomInset = WindowInsets.safeDrawing.getBottom(density) / density.density.toDouble(),
        dictionarySettings = dictionary.normalized(),
        darkMode = MaterialTheme.colorScheme.background.luminance() < 0.5f,
        eInkMode = reader.eInkMode,
        audioSettings = audio,
        documentTitle = title,
    )
}

/** Keyboard and screen reader users can choose a word without a pointer coordinate. */
@Composable
private fun Modifier.captionActions(
    sentence: ReaderSentence,
    origin: () -> Offset,
    select: (ReaderSelectionData) -> Unit,
): Modifier {
    val density = LocalPlatformDensity.current ?: LocalDensity.current
    val resources = LocalResources.current
    var anchor by remember { mutableStateOf(ReaderSelectionRect(0.0, 0.0, 0.0, 0.0)) }
    val text = sentence.text
    val words = remember(text) {
        val iterator = BreakIterator.getWordInstance(Locale.JAPANESE).apply { setText(text) }
        buildList {
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE && size < 24) {
                val word = text.substring(start, end)
                if (word.any { it.isLetterOrDigit() || it.isHighSurrogate() }) {
                    sentenceLookupQuery(text, start)?.let { add(word to it) }
                }
                start = end
                end = iterator.next()
            }
        }
    }
    return onGloballyPositioned {
        val point = it.positionInRoot() - origin()
        val scale = density.density.toDouble()
        anchor = ReaderSelectionRect(point.x / scale, point.y / scale, it.size.width / scale, it.size.height / scale)
    }.semantics {
        customActions = words.map { (word, query) ->
            CustomAccessibilityAction(resources.getString(R.string.video_caption_lookup, word)) {
                select(ReaderSelectionData(query.text, text, anchor, null, query.startOffset))
                true
            }
        }
    }
}

/** Fit a near miss on one line without making long or accessibility-sized captions tiny. */
internal fun videoCaptionSize(size: Float, width: Int, available: Int): Float {
    if (width <= available || width <= 0) return size
    val fit = size * (available - 2).coerceAtLeast(0) / width
    return if (fit >= maxOf(18f, size * .875f)) fit else size
}
