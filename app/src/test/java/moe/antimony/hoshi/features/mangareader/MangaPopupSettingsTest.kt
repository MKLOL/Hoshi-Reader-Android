package moe.antimony.hoshi.features.mangareader

import moe.antimony.hoshi.features.audio.AudioPlaybackMode
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.reader.PopupCardStyle
import moe.antimony.hoshi.features.reader.ReaderSettings
import org.junit.Assert.*
import org.junit.Test

class MangaPopupSettingsTest {
    @Test fun dictionaryPreparesTheOpenedPageAndFollowsActualLookupUse() {
        assertTrue(prepareDictionaryOnPageOpen(204, 204, null))
        assertFalse(prepareDictionaryOnPageOpen(205, 204, null))
        assertTrue(prepareDictionaryOnPageOpen(204, 204, 204))
        assertTrue(prepareDictionaryOnPageOpen(205, 204, 204))
        assertTrue(prepareDictionaryOnPageOpen(203, 204, 204))
        assertFalse(prepareDictionaryOnPageOpen(206, 204, 204))
    }

    @Test fun mangaUsesTheSameCardAppearanceAndBehaviorAsTheEditor() {
        val style = PopupCardStyle(width = 510.0, height = 430.0, scale = 1.8, fontScale = 1.3)
        val settings = ReaderSettings(dictionaryCard = style, popupScale = 1.25,
            popupFullWidth = true, popupActionBar = true, popupSwipeToDismiss = true,
            popupSwipeThreshold = 55, popupReducedMotionScrolling = true,
            popupReducedMotionScrollPercent = 80, popupReducedMotionSwipeThreshold = 60)
        val audio = AudioSettings(enableAutoplay = true, playbackMode = AudioPlaybackMode.Duck).withLocalAudioEnabled(true)
        val options = mangaLookupPopupOptions(settings, DictionarySettings(), audio, false, "Sample", "/books/sample/cover.jpg")
        assertEquals(style, options.cardStyle)
        assertEquals(1.25, options.popupScale, 0.0)
        assertTrue(options.isFullWidth)
        assertTrue(options.popupActionBar)
        assertTrue(options.swipeToDismiss)
        assertEquals(55, options.swipeThreshold)
        assertTrue(options.reducedMotionScrolling)
        assertEquals(80, options.reducedMotionScrollPercent)
        assertEquals(60, options.reducedMotionSwipeThreshold)
        assertEquals("Sample", options.documentTitle)
        assertEquals("The card must use the sources, autoplay and playback mode from Settings", audio, options.audioSettings)
        assertEquals("/books/sample/cover.jpg", options.coverPath)
    }
}
