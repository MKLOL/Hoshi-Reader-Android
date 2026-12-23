package moe.antimony.hoshi.features.dictionary

import moe.antimony.hoshi.ui.theme.PlatformReaderUi
import moe.antimony.hoshi.ui.theme.largeScreenUiScale
import moe.antimony.hoshi.features.reader.dictionaryCardStyle
import moe.antimony.hoshi.ui.theme.currentPopupReadability
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.WindowCompat
import de.manhhao.hoshi.LookupResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.ProcessTextLookupRequest
import moe.antimony.hoshi.R
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.dictionary.LookupEngine
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.usesDarkInterface
import moe.antimony.hoshi.features.reader.usesDarkSystemBarIcons
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import moe.sui.dictionary.JapaneseTap
import kotlin.math.min

class ProcessTextLookupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = ProcessTextLookupRequest.fromIntent(intent) ?: run {
            Toast.makeText(this, R.string.process_text_no_match, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setFinishOnTouchOutside(true)

        setContent {
            val appContainer = remember { (application as HoshiApplication).appContainer }
            var readerSettings by remember { mutableStateOf<ReaderSettings?>(null) }
            LaunchedEffect(appContainer) {
                appContainer.readerSettingsRepository.settings.collect { settings ->
                    readerSettings = settings
                }
            }
            val loadedReaderSettings = readerSettings ?: return@setContent
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            CompositionLocalProvider(LocalHoshiAppContainer provides appContainer) {
                HoshiReaderTheme(
                    darkTheme = loadedReaderSettings.usesDarkInterface(systemDark),
                    eInkMode = loadedReaderSettings.eInkMode,
                    useDarkSystemBarIcons = loadedReaderSettings.usesDarkSystemBarIcons(systemDark),
                ) {
                    ProcessTextLookupOverlay(
                        query = request.query,
                        readerSettings = loadedReaderSettings,
                        appContainer = appContainer,
                        onClose = ::finish,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProcessTextLookupOverlay(
    query: String,
    readerSettings: ReaderSettings,
    appContainer: HoshiAppContainer,
    onClose: () -> Unit,
) = PlatformReaderUi {
    var popups by remember(query) { mutableStateOf<List<LookupPopupItem>>(emptyList()) }
    var error by remember(query) { mutableStateOf<Throwable?>(null) }
    val darkMode = MaterialTheme.colorScheme.background.luminanceForPopup() < 0.5f
    val density = LocalDensity.current
    val topInset = with(density) {
        WindowInsets.statusBars.getTop(this).toDp().value
    }
    val context = LocalContext.current
    fun closeWith(@StringRes message: Int) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        onClose()
    }
    fun options(dictionarySettings: DictionarySettings, audioSettings: AudioSettings) = LookupPopupOptions(
        isVertical = false,
        isFullWidth = false,
        width = readerSettings.popupWidth,
        height = readerSettings.popupHeight,
        swipeToDismiss = true,
        swipeThreshold = readerSettings.popupSwipeThreshold,
        reducedMotionScrolling = readerSettings.popupReducedMotionScrolling,
        reducedMotionScrollPercent = readerSettings.popupReducedMotionScrollPercent,
        reducedMotionSwipeThreshold = readerSettings.popupReducedMotionSwipeThreshold,
        popupScale = readerSettings.popupScale,
        cardStyle = readerSettings.dictionaryCard,
        dictionarySettings = dictionarySettings,
        topInset = topInset.toDouble(),
        darkMode = darkMode,
        eInkMode = readerSettings.eInkMode,
        audioSettings = audioSettings,
        popupActionBar = false,
    )

    LaunchedEffect(query) {
        runCatching {
            withContext(Dispatchers.IO) {
                appContainer.dictionaryRepository.ensureLookupQueryReady()
                val dictionarySettings = appContainer.dictionarySettingsRepository.settings.first().normalized()
                val audioSettings = appContainer.audioSettingsRepository.settings.first()
                val popup = processTextPopup(query, options(dictionarySettings, audioSettings))
                popup to (popup != null || appContainer.dictionaryRepository.loadDictionaries(DictionaryType.Term).any { it.isEnabled })
            }
        }.onSuccess { (popup, hasDictionary) ->
            if (popup == null) {
                closeWith(if (hasDictionary) R.string.process_text_no_match else R.string.process_text_no_dictionary)
            } else {
                popups = listOf(popup)
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            error = it
            closeWith(R.string.dictionary_lookup_failed)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(ComposeColor.Transparent)
            .clickable(
                indication = null,
                interactionSource = null,
                onClick = onClose,
            ),
    ) {
        val style = readerSettings.dictionaryCardStyle(currentPopupReadability())
        val displayedPopups = popups.mapIndexed { index, popup ->
            if (index == 0) {
                val centeredSelection = popup.state.selection.copy(
                    rect = ProcessTextLookupOverlayLayout.rootSelectionRect(
                        screenWidth = maxWidth.value.toDouble(),
                        screenHeight = maxHeight.value.toDouble(),
                        popupMaxWidth = style.width,
                        popupMaxHeight = style.height,
                        topInset = topInset.toDouble(),
                        bottomInset = popup.state.bottomInset,
                        uiScale = largeScreenUiScale(maxWidth.value.toDouble(), maxHeight.value.toDouble()),
                    ),
                )
                popup.copy(
                    state = popup.state.copy(
                        selection = centeredSelection,
                        topInset = topInset.toDouble(),
                    ),
                )
            } else {
                popup
            }
        }
        if (error == null) {
            LookupPopupAndroidStack(
                popups = displayedPopups,
                onPopupsChange = { next ->
                    if (next.isEmpty()) onClose() else popups = next
                },
                lookupChildPopup = { selection ->
                    createLookupPopupItem(
                        selection = selection,
                        options = displayedPopups.firstOrNull()?.state.let { root ->
                            options(root?.dictionarySettings ?: DictionarySettings(), root?.audioSettings ?: AudioSettings())
                        },
                    )
                },
                onRootPopupDismissed = {
                    onClose()
                    true
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** Looks up the first word of text selected in another app. The card's note keeps the whole selection. */
internal fun processTextPopup(
    text: String,
    options: LookupPopupOptions,
    lookup: (String, Int, Int) -> List<LookupResult> = LookupEngine::lookup,
): LookupPopupItem? {
    fun selection(start: Int) = ReaderSelectionData(
        text = text.substring(start),
        sentence = text,
        rect = ReaderSelectionRect(x = 0.0, y = 0.0, width = 1.0, height = 1.0),
        normalizedOffset = 0,
        sentenceOffset = start,
    )
    val settings = options.dictionarySettings
    if (JapaneseTap.scan(text, settings.scanLength) != text) {
        // An entry can contain a space or comma, where the lookup of a tapped word would stop.
        val whole = runCatching { lookup(text, settings.maxResults, settings.scanLength) }.getOrDefault(emptyList())
        if (whole.firstOrNull()?.matched == text) return popupFromResults(selection(0), options, null, whole)?.first
    }
    return processTextWordStarts(text).firstNotNullOfOrNull { start ->
        createLookupPopupItem(selection(start), options, lookup = lookup)?.first
    }
}

/** The start of the text, then past its punctuation, then past a number or Latin word without an entry. */
private fun processTextWordStarts(text: String): List<Int> {
    fun first(accepts: (Int) -> Boolean) = generateSequence(0) { it + Character.charCount(text.codePointAt(it)) }
        .takeWhile { it < text.length }.firstOrNull { accepts(text.codePointAt(it)) }
    return listOfNotNull(
        0,
        first(Character::isLetterOrDigit),
        first { Character.UnicodeScript.of(it) in japaneseScripts },
    ).distinct()
}

private val japaneseScripts = setOf(
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
)

internal object ProcessTextLookupOverlayLayout {
    fun rootSelectionRect(
        screenWidth: Double,
        screenHeight: Double,
        popupMaxWidth: Double,
        popupMaxHeight: Double,
        topInset: Double,
        bottomInset: Double,
        uiScale: Double = 1.0,
    ): ReaderSelectionRect {
        val popupWidth = min(screenWidth - ScreenBorderPadding * 2.0, popupMaxWidth * uiScale)
        val heightLimit = screenHeight - ScreenBorderPadding * 2.0 -
            if (uiScale == 1.0) 0.0 else topInset + bottomInset
        val popupHeight = min(heightLimit.coerceAtLeast(1.0), popupMaxHeight * uiScale)
        val availableHeight = screenHeight - topInset - bottomInset
        val safeCenterY = topInset + availableHeight / 2.0
        return ReaderSelectionRect(
            x = screenWidth / 2.0 - popupWidth / 2.0,
            y = safeCenterY - popupHeight / 2.0 - PopupPadding - SyntheticSelectionSize,
            width = SyntheticSelectionSize,
            height = SyntheticSelectionSize,
        )
    }

    private const val PopupPadding = 4.0
    private const val ScreenBorderPadding = 6.0
    private const val SyntheticSelectionSize = 1.0
}

private fun androidx.compose.ui.graphics.Color.luminanceForPopup(): Float =
    red * 0.2126f + green * 0.7152f + blue * 0.0722f
