package moe.antimony.hoshi.features.bookshelf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.podcasts.PodcastConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainShellAdaptiveUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun compactWindowUsesBottomNavigationAndReservesBottomSpace() {
        setShellContent(widthDp = 360, heightDp = 780)

        composeRule.onNodeWithTag(LayoutTag).assertTextEquals(MainShellNavigationLayout.BottomBar.name)

        val rootBounds = composeRule.onNodeWithTag(RootTag).getUnclippedBoundsInRoot()
        val contentBounds = composeRule.onNodeWithTag(ContentTag).getUnclippedBoundsInRoot()
        val navigationBounds = composeRule.onNodeWithTag(CompactNavigationBarTag).getUnclippedBoundsInRoot()

        // System inset height varies. The content must stop at the top of the actual bar.
        assertEquals(navigationBounds.top.value, contentBounds.bottom.value, 1f)
        assertTrue(
            "navigationBounds=$navigationBounds rootBounds=$rootBounds contentBounds=$contentBounds",
            navigationBounds.height >= MainShellLayoutSpec.forWidthDp(360).compactNavigationHeightDp,
        )
        assertTrue(
            "navigationBounds=$navigationBounds rootBounds=$rootBounds contentBounds=$contentBounds",
            navigationBounds.bottom <= rootBounds.bottom,
        )
    }

    @Test
    fun compactExtraOpensEachChildAndKeepsItsParentSelected() {
        var selected by mutableStateOf(MainTab.Books)
        var podcasts by mutableStateOf(PodcastConnection.NotSetUp)
        var setups = 0
        var retries = 0
        composeRule.setContent {
            MaterialTheme {
                HoshiMainShell(
                    selectedTab = selected,
                    onSelectedTabChange = { selected = it },
                    modifier = Modifier.requiredSize(360.dp, 700.dp),
                ) { modifier, spec ->
                    if (selected == MainTab.Extra) {
                        ExtraTab(
                            modifier = modifier,
                            layoutSpec = spec,
                            podcasts = podcasts,
                            onSelectedTabChange = { selected = it },
                            onPodcastSetup = { setups++ },
                            onPodcastRetry = { retries++ },
                        )
                    } else {
                        Text(selected.name, modifier.testTag(ContentTag))
                    }
                }
            }
        }

        val bar = hasAnyAncestor(hasTestTag(CompactNavigationBarTag))
        val extra = composeRule.onNode(bar and hasText(label(MainTab.Extra)))
        for (tab in extraTabs()) {
            composeRule.onNode(bar and hasText(label(tab))).assertDoesNotExist()
        }
        extra.assertIsDisplayed().performClick()

        // Podcasts stays discoverable, and says what is missing: settings only help where they can.
        for ((state, words, expected) in listOf(
            Triple(PodcastConnection.NotSetUp, R.string.extra_podcasts_setup, 1 to 0),
            Triple(PodcastConnection.Checking, R.string.extra_podcasts_checking, 1 to 0),
            Triple(PodcastConnection.Unreachable, R.string.extra_podcasts_unreachable, 1 to 1),
            Triple(PodcastConnection.Refused, R.string.extra_podcasts_refused, 2 to 1),
        )) {
            composeRule.runOnIdle { podcasts = state }
            composeRule.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(words)).assertIsDisplayed().performClick()
            composeRule.runOnIdle {
                assertEquals(state.name, expected, setups to retries)
                assertEquals(MainTab.Extra, selected)
            }
        }
        composeRule.runOnIdle { podcasts = PodcastConnection.Available }
        for (tab in extraTabs()) {
            composeRule.onNodeWithText(label(tab)).assertIsDisplayed().performClick()
            composeRule.onNodeWithTag(ContentTag).assertTextEquals(tab.name)
            extra.assertIsSelected().performClick()
        }
    }

    @Test
    fun mediumWindowUsesNavigationRailAndReservesStartSpace() {
        setShellContent(widthDp = 700, heightDp = 780, selectedTab = MainTab.Web)

        composeRule.onNodeWithTag(LayoutTag).assertTextEquals(MainShellNavigationLayout.NavigationRail.name)
        composeRule.onNodeWithText(label(MainTab.Extra)).assertIsSelected()
        for (tab in extraTabs()) composeRule.onNodeWithText(label(tab)).assertDoesNotExist()

        val contentBounds = composeRule.onNodeWithTag(ContentTag).getUnclippedBoundsInRoot()

        // A forced tablet viewport can start left of x=0 on a phone-sized test device.
        val rootBounds = composeRule.onNodeWithTag(RootTag).getUnclippedBoundsInRoot()
        assertTrue("root=$rootBounds, content=$contentBounds", contentBounds.left > rootBounds.left)
        assertTrue(contentBounds.width < rootBounds.width)
    }

    @Test
    fun fullscreenWebHidesAndRestoresBottomBar() {
        assertFullscreenWeb(widthDp = 360)
    }

    @Test
    fun fullscreenWebHidesAndRestoresRail() {
        assertFullscreenWeb(widthDp = 700)
    }

    private fun assertFullscreenWeb(widthDp: Int) {
        var fullscreen by mutableStateOf(false)
        var width by mutableStateOf(widthDp)
        var contentDisposed = false
        composeRule.setContent {
            MaterialTheme {
                HoshiMainShell(
                    selectedTab = MainTab.Web,
                    onSelectedTabChange = {},
                    hideNavigation = fullscreen,
                    modifier = Modifier.requiredSize(width.dp, 700.dp).testTag(RootTag),
                ) { modifier, _ ->
                    DisposableEffect(Unit) { onDispose { contentDisposed = true } }
                    Box(modifier.testTag(ContentTag))
                }
            }
        }

        val extra = composeRule.onNodeWithText(label(MainTab.Extra))
        val content = composeRule.onNodeWithTag(ContentTag)
        val root = composeRule.onNodeWithTag(RootTag).getUnclippedBoundsInRoot()
        val normal = content.getUnclippedBoundsInRoot()
        extra.assertIsSelected()
        assertTrue(normal != root)

        composeRule.runOnIdle { fullscreen = true }
        extra.assertDoesNotExist()
        assertEquals(root, content.getUnclippedBoundsInRoot())

        // Rotate across the 600dp breakpoint with the controls hidden and visible.
        composeRule.runOnIdle { width = if (widthDp == 360) 700 else 360 }
        extra.assertDoesNotExist()
        assertEquals(composeRule.onNodeWithTag(RootTag).getUnclippedBoundsInRoot(), content.getUnclippedBoundsInRoot())
        composeRule.runOnIdle { fullscreen = false }
        extra.assertIsSelected()
        composeRule.runOnIdle { width = widthDp }
        extra.assertIsSelected()
        assertEquals(normal, content.getUnclippedBoundsInRoot())
        composeRule.runOnIdle { assertFalse("Toggling fullscreen recreated the page", contentDisposed) }
    }

    @Test
    fun expandedSettingsListStaysVisibleAndConstrained() {
        composeRule.setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .requiredSize(width = 840.dp, height = 900.dp)
                        .testTag(RootTag),
                ) {
                    SettingsTab(
                        onDestination = {},
                        layoutSpec = MainShellLayoutSpec.forWidthDp(840),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        val rootBounds = composeRule.onNodeWithTag(RootTag).getUnclippedBoundsInRoot()
        val firstRowBounds = composeRule.onNodeWithText("Dictionaries").getUnclippedBoundsInRoot()
        val lastRowBounds = composeRule.onNodeWithText("About").getUnclippedBoundsInRoot()

        assertTrue(firstRowBounds.top > 0.dp)
        assertTrue(lastRowBounds.bottom <= rootBounds.bottom)
        assertTrue(firstRowBounds.width < rootBounds.width)
    }

    private fun label(tab: MainTab): String = InstrumentationRegistry.getInstrumentation().targetContext.getString(tab.labelRes)

    private fun setShellContent(widthDp: Int, heightDp: Int, selectedTab: MainTab = MainTab.Books) {
        composeRule.setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .requiredSize(width = widthDp.dp, height = heightDp.dp)
                        .testTag(RootTag),
                ) {
                    HoshiMainShell(
                        selectedTab = selectedTab,
                        onSelectedTabChange = {},
                        modifier = Modifier.fillMaxSize(),
                    ) { modifier, layoutSpec ->
                        Box(modifier = modifier.testTag(ContentTag)) {
                            Text(
                                text = layoutSpec.navigationLayout.name,
                                modifier = Modifier.testTag(LayoutTag),
                            )
                        }
                    }
                }
            }
        }
    }

    private val DpRect.width
        get() = right - left

    private val DpRect.height: Float
        get() = (bottom - top).value

    private companion object {
        const val RootTag = "main-shell-root"
        const val ContentTag = "main-shell-content"
        const val LayoutTag = "main-shell-layout"
    }
}
