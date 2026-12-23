package moe.antimony.hoshi.features.web

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WebBrowserInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun text(id: Int) = compose.activity.getString(id)

    @Test fun touchingThePageEndsEditingSoThatTheAddressIsTheOneOnScreen() {
        val app = HoshiAppContainer(compose.activity)
        val session = WebSession()
        // Reserved, so nothing answers and the page area shows that it could not load.
        compose.runOnUiThread { session.open("https://page.invalid/", null) }
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                MaterialTheme { WebBrowser(Modifier.fillMaxSize(), {}, {}, false, {}, session = session) }
            }
        }
        compose.waitUntil(20_000) { session.page?.error == true }
        compose.onNodeWithContentDescription(text(R.string.web_edit)).performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.web_failed)).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
        compose.onNodeWithText("page.invalid").assertIsDisplayed()
    }
}
