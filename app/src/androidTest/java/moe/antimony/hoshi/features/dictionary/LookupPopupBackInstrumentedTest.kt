package moe.antimony.hoshi.features.dictionary

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.core.view.children
import androidx.test.platform.app.InstrumentationRegistry
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.dictionary.DictionaryRepository
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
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

    /** The card's own back button did this; Back closed the whole card however many links were followed. */
    @Test fun backUndoesFollowedLinksBeforeItClosesTheirCard() = withLinkedWords { dictionary ->
        var popups by mutableStateOf(listOf(card("猫甲", dictionary.lookup("猫甲"))))
        show { LookupPopupAndroidStack(popups, { popups = it }, { null }, Modifier.fillMaxSize()) }
        followLinksAndReturn {
            back()
            compose.runOnIdle { assertEquals(1, popups.size) }
        }
        back()
        compose.runOnIdle { assertEquals(0 to 0, popups.size to closed) }
        back()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun backUndoesFollowedLinksInTheSearchResultsBeforeItLeavesTheScreen() = withLinkedWords {
        show { DictionarySearchView(ReaderSettings(), onNavigateUp = {}) }
        // Not a key: it would only hide the keyboard that the search field opens.
        fun leave() {
            compose.waitForIdle()
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        }
        compose.onNode(hasSetTextAction()).performTextInput("猫甲")
        compose.onNode(hasSetTextAction()).performImeAction()
        followLinksAndReturn(::leave)
        assertEquals(0, closed)
        leave()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    /** 猫甲 links to 鳥丙, and that to 犬乙. */
    private fun followLinksAndReturn(back: () -> Unit) {
        awaitWord("猫甲")
        for (linked in listOf("鳥丙", "犬乙")) {
            evaluate("document.querySelector('a[href]').click()")
            awaitWord(linked)
        }
        for (previous in listOf("鳥丙", "猫甲")) {
            back()
            awaitWord(previous)
        }
    }

    private fun withLinkedWords(test: (DictionaryRepository) -> Unit) {
        val title = "Back links ${UUID.randomUUID()}"
        fun link(word: String) = """{"type":"structured-content","content":{"tag":"a","href":"?query=$word","content":"$word"}}"""
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                for ((name, text) in mapOf(
                    "index.json" to """{"title":"$title","format":3,"revision":"1"}""",
                    "term_bank_1.json" to """[["猫甲","ねここう","","",1,[${link("鳥丙")}],1,""],["鳥丙","とりへい","","",1,[${link("犬乙")}],2,""],""" +
                        """["犬乙","いぬおつ","","",1,["definition"],3,""]]""",
                )) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }
        val dictionary = (compose.activity.application as HoshiApplication).appContainer.dictionaryRepository
        try {
            dictionary.importDictionary(archive.toByteArray().inputStream(), lowRamImport = true)
            test(dictionary)
        } finally {
            dictionary.loadDictionaries(DictionaryType.Term).firstOrNull { it.index.title == title }?.let {
                dictionary.deleteDictionary(DictionaryType.Term, it.path.name)
            }
        }
    }

    private fun awaitWord(word: String) = compose.waitUntil(15_000) {
        word in evaluate("document.querySelector('.expression')?.textContent")
    }

    private fun evaluate(script: String): String {
        fun find(view: View): WebView? = view as? WebView ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::find)
        val result = AtomicReference("null")
        val done = CountDownLatch(1)
        compose.runOnUiThread {
            find(compose.activity.window.decorView)?.evaluateJavascript(script) { result.set(it); done.countDown() } ?: done.countDown()
        }
        check(done.await(5, TimeUnit.SECONDS)) { "JavaScript callback timed out" }
        return result.get()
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

    private fun card(word: String, results: List<LookupResult> = listOf(LookupResult(word, word, emptyArray(), term(word), 0))): LookupPopupItem {
        val selection = ReaderSelectionData(word, word, ReaderSelectionRect(40.0, 60.0, 20.0, 20.0), null)
        return requireNotNull(createLookupPopupItem(selection, LookupPopupOptions(isVertical = false), emptyMap()) { _, _, _ -> results }).first
    }

    private fun term(word: String) =
        TermResult(word, word, "", arrayOf(GlossaryEntry("Test", "\"gloss\"", "", "")), emptyArray(), emptyArray())
}
