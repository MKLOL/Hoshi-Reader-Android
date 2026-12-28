package moe.antimony.hoshi.features.reader

import kotlinx.serialization.json.Json
import moe.antimony.hoshi.navigation.AppRoute
import moe.antimony.hoshi.navigation.SettingsDetailSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VideoPopupCardStyleTest {
    @Test fun onlyVideoEntryRestoresTheVideoPreview() {
        val serializer = AppRoute.SettingsDetailRoute.serializer()
        val original = Json.decodeFromString(serializer, """{"section":"PopupCards"}""")
        assertFalse(original.videoPreview)
        val player = AppRoute.SettingsDetailRoute(SettingsDetailSection.PopupCards, videoPreview = true)
        assertEquals(player, Json.decodeFromString(serializer, Json.encodeToString(serializer, player)))
    }

    @Test fun videoDefaultsFollowTheAvailableWindowAndScaleTheFrameOnce() {
        assertEquals(ResolvedPopupCardStyle(960.0, 768.0, 1.0, 1.0),
            PopupCardStyle().resolveVideoTranslation(1000.0, 800.0))
        val customized = PopupCardStyle(width = 420.0, height = 340.0, scale = 1.5, fontScale = 1.25)
        assertEquals(ResolvedPopupCardStyle(630.0, 510.0, 1.0, 1.25),
            customized.resolveVideoTranslation(1000.0, 800.0))
    }

    @Test fun tinySavedCardsKeepControlsUsableWithinSplitScreenBounds() {
        val tiny = PopupCardStyle(width = 100.0, height = 100.0, scale = 0.5)
        assertEquals(ResolvedPopupCardStyle(320.0, 260.0, 1.0, 1.0),
            tiny.resolveVideoTranslation(720.0, 460.0))
        assertEquals(ResolvedPopupCardStyle(280.0, 230.0, 1.0, 1.0),
            tiny.resolveVideoTranslation(280.0, 230.0))
    }
}
