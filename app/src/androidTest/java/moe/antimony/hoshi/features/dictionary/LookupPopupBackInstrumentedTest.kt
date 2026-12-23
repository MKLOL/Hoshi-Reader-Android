package moe.antimony.hoshi.features.dictionary

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import kotlinx.coroutines.flow.MutableStateFlow
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Every screen shares this stack, so Back closes its newest card, then the one below, and only then acts on the screen. */
class LookupPopupBackInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var closed = 0

    @Test fun backClosesOneCardAtATimeBeforeTheScreen() {
        var popups by mutableStateOf(listOf(card("猫"), card("鳥")))
        show { LookupPopupAndroidStack(popups, { popups = it }, { null }, Modifier.fillMaxSize()) }
        assertBackOrder { popups }
    }

    @Test fun backAlsoClosesCardsDeliveredThroughAFlow() {
        val popups = MutableStateFlow(emptyList<LookupPopupItem>())
        show {
            LookupPopupAndroidStack(
                onPopupsChange = { popups.value = it }, lookupChildPopup = { null }, modifier = Modifier.fillMaxSize(),
                livePopups = popups,
            )
        }
        compose.runOnIdle { popups.value = listOf(card("猫"), card("鳥")) }
        assertBackOrder { popups.value }
    }

    private fun assertBackOrder(popups: () -> List<LookupPopupItem>) {
        for (left in listOf(listOf("猫"), emptyList())) {
            back()
            compose.runOnIdle {
                assertEquals(left, popups().map { it.state.selection.text })
                assertEquals(0, closed)
            }
        }
        back()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    private fun show(stack: @Composable () -> Unit) = compose.setContent {
        CompositionLocalProvider(LocalHoshiAppContainer provides (compose.activity.application as HoshiApplication).appContainer) {
            HoshiReaderTheme(darkTheme = false, dynamicColor = false) {
                BackHandler { closed++ }
                stack()
            }
        }
    }

    private fun back() {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    }

    private fun card(word: String): LookupPopupItem {
        val term = TermResult(word, word, "", arrayOf(GlossaryEntry("Test", "\"gloss\"", "", "")), emptyArray(), emptyArray())
        val selection = ReaderSelectionData(word, word, ReaderSelectionRect(40.0, 60.0, 20.0, 20.0), null)
        return requireNotNull(createLookupPopupItem(selection, LookupPopupOptions(isVertical = false), emptyMap()) { _, _, _ ->
            listOf(LookupResult(word, word, emptyArray(), term, 0))
        }).first
    }
}
