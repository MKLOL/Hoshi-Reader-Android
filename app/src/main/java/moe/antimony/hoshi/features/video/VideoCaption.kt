package moe.antimony.hoshi.features.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.core.graphics.Insets
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.sentence.ReaderSentence
import moe.antimony.hoshi.features.reader.sentence.SentenceText
import moe.antimony.hoshi.features.reader.sentence.sentenceLookupQuery
import moe.antimony.hoshi.ui.theme.LocalPlatformDensity
import java.text.BreakIterator
import java.util.Locale

// Keep the tapped line in place even if opening the card hides the transport controls.
private data class CapturedCaption(val cue: VideoCue, val sentence: ReaderSentence, val placement: Modifier)

/**
 * A full-picture overlay so that the reader's native dictionary uses the whole window.
 * Only the caption accepts touches during playback. Freeze the cue before pausing because
 * the decoder can report one more position change while the first lookup is in flight.
 */
@Composable
internal fun VideoCaption(
    cue: VideoCue,
    showTranslation: Boolean,
    onLookupChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    fontSize: Float = 23f,
    showFurigana: Boolean = true,
    boxOpacity: Float = 0.58f,
    title: String = "",
) {
    val dictionary = LocalHoshiAppContainer.current.dictionaryRepository
    val options = captionLookupOptions(title)
    val scope = rememberCoroutineScope()
    val onActive by rememberUpdatedState(onLookupChanged)
    var pinned by remember { mutableStateOf<CapturedCaption?>(null) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var request by remember { mutableStateOf<Job?>(null) }
    var popups by remember { mutableStateOf<List<LookupPopupItem>>(emptyList()) }
    var highlight by remember { mutableStateOf<IntRange?>(null) }
    var missing by remember { mutableStateOf<Int?>(null) }
    var notes by remember { mutableStateOf(false) }
    val shown = pinned?.cue ?: cue
    val original = remember(shown) { videoCaptionSentence(shown) }
    var prepared by remember(original, showFurigana) { mutableStateOf(original) }
    val sentence = pinned?.sentence ?: prepared
    LaunchedEffect(original, showFurigana) {
        if (showFurigana) {
            prepared = withContext(Dispatchers.Default) { original.withVideoReadings() }
        }
    }

    fun clear() {
        request?.cancel()
        request = null
        popups = emptyList()
        highlight = null
        missing = null
        notes = false
    }

    fun dismiss() {
        if (pinned == null) return
        clear()
        pinned = null
        onActive(false)
    }

    fun inspect() {
        clear()
        if (pinned == null) {
            pinned = CapturedCaption(shown, sentence, modifier)
            onActive(true)
        }
    }

    fun select(word: ReaderSelectionData) {
        inspect()
        val selection = word.copy(normalizedOffset = null)
        highlight = selection.videoHighlight(1)
        request = scope.launch {
            val result = withContext(Dispatchers.IO) {
                createLookupPopupItem(selection, options, lookup = dictionary::lookup)
            }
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
        onDispose { if (pinned != null) onActive(false) }
    }
    BackHandler(enabled = pinned != null, onBack = ::dismiss)
    val dismissLayer = if (pinned == null) Modifier else Modifier.pointerInput(Unit) {
        detectTapGestures { dismiss() }
    }
    Box(
        Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }.then(dismissLayer),
        contentAlignment = Alignment.BottomCenter,
    ) {
        key(shown) {
            Column(
                modifier = (pinned?.placement ?: modifier)
                    .widthIn(max = 960.dp)
                    .padding(horizontal = 12.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                missing?.let { message ->
                    Text(
                        stringResource(message),
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.88f), RoundedCornerShape(12.dp))
                            .clickable(onClickLabel = stringResource(R.string.action_close), onClick = ::dismiss)
                            .padding(vertical = 8.dp, horizontal = 12.dp),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Column(
                    Modifier
                        .background(Color.Black.copy(alpha = boxOpacity.coerceIn(0f, 1f)), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SentenceText(
                        sentence = sentence,
                        highlight = highlight,
                        foreground = Color.White,
                        fontFamily = FontFamily.SansSerif,
                        fontSizeSp = fontSize,
                        lineHeightMultiplier = 1.4f,
                        showFurigana = showFurigana,
                        screenOrigin = { origin },
                        onTapOutside = ::dismiss,
                        onWordTap = ::select,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.captionActions(sentence, { origin }, ::select),
                    )
                    val translation = shown.translation
                    if (showTranslation && !translation.isNullOrBlank()) {
                        TranslationPreview(translation, fontSize) {
                            inspect()
                            notes = true
                        }
                    }
                }
            }
        }
        if (popups.isNotEmpty()) {
            val insets = WindowInsets.safeDrawing
            val density = LocalDensity.current
            val direction = LocalLayoutDirection.current
            LookupPopupAndroidStack(
                viewportInsets = Insets.of(insets.getLeft(density, direction), insets.getTop(density),
                    insets.getRight(density, direction), insets.getBottom(density)),
                popups = popups,
                onPopupsChange = { if (it.isEmpty()) dismiss() else popups = it },
                lookupChildPopup = { createLookupPopupItem(it, options, lookup = dictionary::lookup) },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    if (notes) {
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text(stringResource(R.string.sentence_mode_translation)) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    Text(sentence.text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp))
                    MarkdownText(markdown = shown.translation.orEmpty().replace("\n", "  \n"))
                }
            },
            confirmButton = {
                TextButton(onClick = ::dismiss) { Text(stringResource(R.string.action_close)) }
            },
        )
    }
}

/** The first line of a study SRT is its translation. Keep the rest available on demand. */
@Composable
private fun TranslationPreview(markdown: String, fontSize: Float, open: () -> Unit) {
    val preview = remember(markdown) { videoTranslationPreview(markdown) }
    Row(
        modifier = Modifier
            .clickable(onClickLabel = stringResource(R.string.video_caption_notes), onClick = open)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.Translate,
            contentDescription = null,
            tint = Color(0xFFFFD991),
            modifier = Modifier.padding(end = 6.dp).size(18.dp),
        )
        Text(
            text = preview,
            modifier = Modifier.weight(1f, fill = false),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            fontSize = (fontSize * 0.76f).sp,
            lineHeight = fontSize.sp,
            color = Color(0xFFFFE5AF),
        )
    }
}

@Composable
private fun captionLookupOptions(title: String): LookupPopupOptions {
    val container = LocalHoshiAppContainer.current
    val reader by container.readerSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val dictionary by container.dictionarySettingsRepository.settings.collectAsStateWithLifecycle(initialValue = DictionarySettings())
    val audio by container.audioSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = AudioSettings())
    val density = LocalPlatformDensity.current ?: LocalDensity.current
    return LookupPopupOptions(
        isVertical = false,
        isFullWidth = reader.popupFullWidth,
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
