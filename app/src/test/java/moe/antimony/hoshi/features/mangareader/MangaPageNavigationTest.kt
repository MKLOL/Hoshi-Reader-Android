package moe.antimony.hoshi.features.mangareader

import moe.antimony.hoshi.features.reader.ReaderNavigationDirection
import moe.antimony.hoshi.features.reader.ReaderSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaPageNavigationTest {
    @Test
    fun forwardAdvancesToTheNextPage() {
        assertEquals(
            3,
            MangaPageNavigation.targetIndex(
                currentIndex = 2,
                pageCount = 10,
                direction = ReaderNavigationDirection.Forward,
            ),
        )
    }

    @Test
    fun backwardMovesToThePreviousPage() {
        assertEquals(
            1,
            MangaPageNavigation.targetIndex(
                currentIndex = 2,
                pageCount = 10,
                direction = ReaderNavigationDirection.Backward,
            ),
        )
    }

    @Test
    fun forwardAtLastPageReturnsNull() {
        assertNull(
            MangaPageNavigation.targetIndex(
                currentIndex = 9,
                pageCount = 10,
                direction = ReaderNavigationDirection.Forward,
            ),
        )
    }

    @Test
    fun backwardAtFirstPageReturnsNull() {
        assertNull(
            MangaPageNavigation.targetIndex(
                currentIndex = 0,
                pageCount = 10,
                direction = ReaderNavigationDirection.Backward,
            ),
        )
    }

    @Test
    fun emptyBookNeverNavigates() {
        assertNull(
            MangaPageNavigation.targetIndex(
                currentIndex = 0,
                pageCount = 0,
                direction = ReaderNavigationDirection.Forward,
            ),
        )
    }

    @Test
    fun rightSwipeMovesForwardInRightToLeftManga() {
        // The next page sits on the left; a right swipe drags it into view like a filmstrip.
        assertEquals(
            ReaderNavigationDirection.Forward,
            MangaPageNavigation.directionForSwipe(MangaSwipeDirection.Right),
        )
    }

    @Test
    fun leftSwipeMovesBackwardInRightToLeftManga() {
        assertEquals(
            ReaderNavigationDirection.Backward,
            MangaPageNavigation.directionForSwipe(MangaSwipeDirection.Left),
        )
    }

    @Test
    fun eInkModeDisablesMangaPageTurnAnimation() {
        assertFalse(
            shouldAnimateMangaPageTurns(
                ReaderSettings(
                    eInkMode = true,
                    disablePageTurnAnimation = false,
                ),
            ),
        )
    }

    @Test
    fun behaviorSettingDisablesMangaPageTurnAnimationWithoutEInkMode() {
        assertFalse(
            shouldAnimateMangaPageTurns(
                ReaderSettings(
                    eInkMode = false,
                    disablePageTurnAnimation = true,
                ),
            ),
        )
    }

    @Test
    fun colorScreensKeepAnimationWhenNeitherSwitchIsEnabled() {
        assertTrue(
            shouldAnimateMangaPageTurns(
                ReaderSettings(
                    eInkMode = false,
                    disablePageTurnAnimation = false,
                ),
            ),
        )
    }

    @Test
    fun largeWebViewSkipsPageTurnSnapshotCapture() {
        assertFalse(
            shouldCaptureMangaPageTurnSnapshot(
                settings = ReaderSettings(),
                width = 1080,
                height = 2400,
            ),
        )
    }

    @Test
    fun rapidReversalDoesNotWaitForAnAlreadyReadyPage() {
        fun capture(destination: Int, ready: Int?) = shouldCaptureMangaPageTurnSnapshot(
            ReaderSettings(), width = 720, height = 1280, destination = destination, readyPage = ready,
        )
        // The intermediate page is still preparing HTML. There is no WebView reload on return.
        assertTrue(capture(4, 3))
        assertFalse(capture(3, 3))
        assertTrue(capture(3, 4))
        assertTrue(capture(3, null))
    }

    @Test
    fun bubbleTranslationWaitsForBothSettingsEvenWhenACloudKeyIsConfigured() {
        val settings = moe.antimony.hoshi.features.ai.AiChatSettings(apiKey = "fixture", promptText = "translate")
        val local = moe.antimony.hoshi.features.ai.offline.OfflineTranslationSettings(useOnDeviceTranslation = true)
        assertNull(mangaTranslationTarget(settings, null))
        assertNull(mangaTranslationTarget(null, local))
        assertTrue(requireNotNull(mangaTranslationTarget(settings, local)).onDevice)
        assertFalse(requireNotNull(mangaTranslationTarget(settings, local.copy(useOnDeviceTranslation = false))).onDevice)
    }

    @Test
    fun moderateWebViewCapturesPageTurnSnapshot() {
        assertTrue(
            shouldCaptureMangaPageTurnSnapshot(
                settings = ReaderSettings(),
                width = 720,
                height = 1280,
            ),
        )
    }

    @Test
    fun disabledAnimationSkipsPageTurnSnapshotCapture() {
        assertFalse(
            shouldCaptureMangaPageTurnSnapshot(
                settings = ReaderSettings(disablePageTurnAnimation = true),
                width = 720,
                height = 1280,
            ),
        )
    }

    @Test
    fun invalidWebViewSizeSkipsPageTurnSnapshotCapture() {
        assertFalse(
            shouldCaptureMangaPageTurnSnapshot(
                settings = ReaderSettings(),
                width = 0,
                height = 1280,
            ),
        )
    }

    @Test
    fun negativeCurrentIndexClampsForwardToFirstPageAndBlocksBackward() {
        // A stale/uninitialised bookmark can land off the range.
        assertEquals(
            0,
            MangaPageNavigation.targetIndex(currentIndex = -1, pageCount = 10, direction = ReaderNavigationDirection.Forward),
        )
        assertNull(
            MangaPageNavigation.targetIndex(currentIndex = -1, pageCount = 10, direction = ReaderNavigationDirection.Backward),
        )
    }

    @Test
    fun currentIndexPastEndClampsBackwardToLastPageAndBlocksForward() {
        assertEquals(
            9,
            MangaPageNavigation.targetIndex(currentIndex = 10, pageCount = 10, direction = ReaderNavigationDirection.Backward),
        )
        assertNull(
            MangaPageNavigation.targetIndex(currentIndex = 10, pageCount = 10, direction = ReaderNavigationDirection.Forward),
        )
    }

    @Test
    fun zeroPageCountNeverNavigates() {
        assertNull(MangaPageNavigation.targetIndex(currentIndex = 0, pageCount = 0, direction = ReaderNavigationDirection.Forward))
        assertNull(MangaPageNavigation.targetIndex(currentIndex = 0, pageCount = 0, direction = ReaderNavigationDirection.Backward))
    }
}
