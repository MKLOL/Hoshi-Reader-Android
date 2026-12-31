package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.LookupResult
import moe.antimony.hoshi.epub.SasayakiMatch
import moe.antimony.hoshi.dictionary.LookupEngine
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.anki.AnkiMiningContext
import moe.antimony.hoshi.features.anki.AnkiVideoSource
import moe.antimony.hoshi.features.mangareader.MangaFurigana
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import java.util.UUID
import moe.antimony.hoshi.features.reader.PopupCardStyle

internal data class LookupPopupOptions(
    val isVertical: Boolean,
    val isFullWidth: Boolean = false,
    val width: Int = 320,
    val height: Int = 250,
    val swipeToDismiss: Boolean = false,
    val swipeThreshold: Int = 40,
    val reducedMotionScrolling: Boolean = false,
    val reducedMotionScrollPercent: Int = 100,
    val reducedMotionSwipeThreshold: Int = 40,
    val popupScale: Double = 1.0,
    val cardStyle: PopupCardStyle = PopupCardStyle(),
    val topInset: Double = 0.0,
    val bottomInset: Double = 0.0,
    val dictionarySettings: DictionarySettings = DictionarySettings(),
    val darkMode: Boolean = false,
    val eInkMode: Boolean = false,
    val audioSettings: AudioSettings = AudioSettings(),
    val popupActionBar: Boolean = false,
    val documentTitle: String? = null,
    val coverPath: String? = null,
    val studySource: String? = null,
    val videoMining: AnkiVideoSource? = null,
)

internal data class LookupPopupItem(
    val id: String = UUID.randomUUID().toString(),
    val state: LookupPopupState,
    val clearSelectionSignal: Int = 0,
    val sasayakiCue: SasayakiMatch? = null,
)

internal data class LookupPopupState(
    /** Preview hosts are smaller than the real window; keep the reading window’s UI scale. */
    val previewUiScale: Double? = null,
    val selection: ReaderSelectionData,
    val results: List<LookupResult>,
    val dictionaryStyles: Map<String, String> = emptyMap(),
    val dictionarySettings: DictionarySettings = DictionarySettings(),
    val isVertical: Boolean = true,
    val isFullWidth: Boolean = false,
    val width: Int = 320,
    val height: Int = 250,
    val swipeToDismiss: Boolean = false,
    val swipeThreshold: Int = 40,
    val reducedMotionScrolling: Boolean = false,
    val reducedMotionScrollPercent: Int = 100,
    val reducedMotionSwipeThreshold: Int = 40,
    val popupScale: Double = 1.0,
    val cardStyle: PopupCardStyle = PopupCardStyle(),
    val topInset: Double = 0.0,
    val bottomInset: Double = 0.0,
    val darkMode: Boolean = false,
    val eInkMode: Boolean = false,
    val audioSettings: AudioSettings = AudioSettings(),
    val popupActionBar: Boolean = false,
    val ankiContext: AnkiMiningContext = AnkiMiningContext(sentence = selection.sentence),
    val mangaPrefix: String = "",
)

// Only these inputs change the document. The native host applies position and scale in place.
internal fun LookupPopupState.hasSameDocumentAs(other: LookupPopupState): Boolean =
    results === other.results && dictionaryStyles == other.dictionaryStyles &&
        dictionarySettings == other.dictionarySettings && darkMode == other.darkMode &&
        eInkMode == other.eInkMode && audioSettings == other.audioSettings &&
        swipeToDismiss == other.swipeToDismiss && swipeThreshold == other.swipeThreshold &&
        reducedMotionScrolling == other.reducedMotionScrolling &&
        reducedMotionScrollPercent == other.reducedMotionScrollPercent &&
        reducedMotionSwipeThreshold == other.reducedMotionSwipeThreshold

internal fun clearPopupSelectionHighlights(popups: List<LookupPopupItem>): List<LookupPopupItem> =
    popups.map { popup -> popup.copy(clearSelectionSignal = popup.clearSelectionSignal + 1) }

internal val LookupResult.matchedCharacterCount: Int get() = matched.codePointCount(0, matched.length)

internal fun createLookupPopupItem(
    selection: ReaderSelectionData,
    options: LookupPopupOptions,
    dictionaryStyles: Map<String, String>? = null,
    lookup: (String, Int, Int) -> List<LookupResult> = LookupEngine::lookup,
): Pair<LookupPopupItem, Int>? {
    val settings = options.dictionarySettings.normalized()
    val tap = selection.mangaOcrTap
    val offset = selection.sentenceOffset
    if (tap != null && offset != null && selection.studySurface == null) {
        val candidate = runCatching {
            MangaFurigana.containingWord(tap.first, tap.second, selection.text, settings.scanLength)
        }.getOrNull()
        if (candidate != null) {
            val (word, prefix) = candidate
            if (selection.sentence.startsWith(word, offset - prefix.length)) {
                // Resolve once, before drawing. A shorter dictionary hit must leave the original tap alone.
                val query = selection.copy(text = word, sentenceOffset = null)
                val hits = runCatching { lookupTap(query, settings, null, lookup) }.getOrNull()
                if (hits != null && hits.firstOrNull()?.matched == word) {
                    return popupFromResults(selection, options, dictionaryStyles, hits, prefix)
                }
            }
        }
    }
    val results = runCatching {
        lookupTap(selection, settings, options.studySource, lookup)
    }.getOrDefault(emptyList())
    return popupFromResults(selection, options, dictionaryStyles, results)
}

// The synchronous manga path has already resolved this exact tap, including its grammar.
internal fun popupFromResults(
    selection: ReaderSelectionData,
    options: LookupPopupOptions,
    dictionaryStyles: Map<String, String>?,
    results: List<LookupResult>,
    mangaPrefix: String = "",
): Pair<LookupPopupItem, Int>? {
    val settings = options.dictionarySettings.normalized()
    val first = results.firstOrNull() ?: return null
    return LookupPopupItem(
        state = LookupPopupState(
            selection = selection,
            results = results,
            dictionaryStyles = dictionaryStyles ?: currentDictionaryStyles(),
            dictionarySettings = settings,
            isVertical = options.isVertical,
            isFullWidth = options.isFullWidth,
            width = options.width,
            height = options.height,
            swipeToDismiss = options.swipeToDismiss,
            swipeThreshold = options.swipeThreshold,
            reducedMotionScrolling = options.reducedMotionScrolling,
            reducedMotionScrollPercent = options.reducedMotionScrollPercent,
            reducedMotionSwipeThreshold = options.reducedMotionSwipeThreshold,
            popupScale = options.popupScale,
            cardStyle = options.cardStyle,
            topInset = options.topInset,
            bottomInset = options.bottomInset,
            darkMode = options.darkMode,
            eInkMode = options.eInkMode,
            audioSettings = options.audioSettings,
            popupActionBar = options.popupActionBar,
            mangaPrefix = mangaPrefix,
            ankiContext = AnkiMiningContext(
                sentence = selection.sentence,
                documentTitle = options.documentTitle,
                coverPath = options.coverPath,
                sentenceOffset = selection.sentenceOffset?.minus(mangaPrefix.length),
                videoMining = options.videoMining,
            ),
        ),
    ) to first.matchedCharacterCount
}

internal fun currentDictionaryStyles(): Map<String, String> =
    runCatching {
        LookupEngine.dictionaryStyles()
    }.getOrDefault(emptyMap())

internal fun closeChildPopups(
    popups: List<LookupPopupItem>,
    parentIndex: Int,
): List<LookupPopupItem> = popups.take(parentIndex + 1)

/** A word looked up inside a card replaces the cards above it, or just closes them when it has no entry. */
internal fun popupsAfterChildLookup(
    popups: List<LookupPopupItem>,
    parentIndex: Int,
    child: LookupPopupItem?,
): List<LookupPopupItem> = closeChildPopups(popups, parentIndex) + listOfNotNull(child)

internal fun dismissPopupAt(
    popups: List<LookupPopupItem>,
    index: Int,
): List<LookupPopupItem> =
    if (index == 0) {
        emptyList()
    } else {
        closeChildPopups(popups, index - 1).mapIndexed { popupIndex, popup ->
            if (popupIndex == index - 1) {
                popup.copy(clearSelectionSignal = popup.clearSelectionSignal + 1)
            } else {
                popup
            }
        }
    }

internal fun List<LookupPopupItem>.withLookupPopupVisualOptions(
    darkMode: Boolean,
    eInkMode: Boolean,
    audioSettings: AudioSettings,
    popupScale: Double = 1.0,
    cardStyle: PopupCardStyle = PopupCardStyle(),
): List<LookupPopupItem> =
    map { popup ->
        popup.copy(
            state = popup.state.copy(
                darkMode = darkMode,
                eInkMode = eInkMode,
                audioSettings = audioSettings,
                popupScale = popupScale,
                cardStyle = cardStyle,
            ),
        )
    }

internal fun List<LookupPopupItem>.withRootSelectionOffset(
    offsetX: Double,
    offsetY: Double,
): List<LookupPopupItem> {
    if (isEmpty() || offsetX == 0.0 && offsetY == 0.0) return this
    return mapIndexed { index, popup ->
        if (index != 0) {
            popup
        } else {
            val rect = popup.state.selection.rect
            popup.copy(
                state = popup.state.copy(
                    selection = popup.state.selection.copy(
                        rect = rect.copy(
                            x = rect.x + offsetX,
                            y = rect.y + offsetY,
                        ),
                    ),
                ),
            )
        }
    }
}

internal fun closeChildPopupsForScrolledParent(
    popups: List<LookupPopupItem>,
    parentIndex: Int,
): List<LookupPopupItem> =
    if (parentIndex >= popups.lastIndex) {
        popups
    } else {
        closeChildPopups(popups, parentIndex).mapIndexed { index, popup ->
            if (index == parentIndex) {
                popup.copy(clearSelectionSignal = popup.clearSelectionSignal + 1)
            } else {
                popup
            }
        }
    }
