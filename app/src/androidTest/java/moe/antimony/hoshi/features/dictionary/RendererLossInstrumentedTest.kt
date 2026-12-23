package moe.antimony.hoshi.features.dictionary

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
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
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.dictionary.DictionaryType
import moe.antimony.hoshi.features.ai.AiChatEntry
import moe.antimony.hoshi.features.ai.AiChatHistoryView
import moe.antimony.hoshi.features.ai.AiChatLog
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Android kills the app when any WebView leaves a lost renderer unhandled, so a failure here ends the test process. */
class RendererLossInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val container get() = (compose.activity.application as HoshiApplication).appContainer

    @Test fun nestedCardsCloseAndTheNextLookupOpensANewCard() {
        var popups by mutableStateOf(listOf(card("猫", 60.0), card("犬", 180.0)))
        show {
            LookupPopupAndroidStack(
                popups = popups, onPopupsChange = { popups = it }, lookupChildPopup = { null },
                modifier = Modifier.fillMaxSize(),
            )
        }
        val lost = waitForWebViews(2) { it.contains("猫") || it.contains("犬") }
        loseRenderer(lost.first())
        compose.waitUntil(10_000) { compose.runOnUiThread { popups.isEmpty() && webViews().isEmpty() } }

        compose.runOnIdle { popups = listOf(card("鳥", 60.0)) }
        waitForWebViews(1) { it.contains("鳥") }
    }

    @Test fun dictionarySearchShowsItsResultsAgain() {
        val title = "Renderer loss ${UUID.randomUUID()}"
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                fun file(name: String, value: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
                file("index.json", """{"title":"$title","format":3,"revision":"1"}""")
                file("term_bank_1.json", """[["猫甲","ねここう","","",1,["definition 猫甲"],1,""]]""")
            }
        }
        val dictionary = container.dictionaryRepository
        try {
            dictionary.importDictionary(archive.toByteArray().inputStream(), lowRamImport = true)
            show { DictionarySearchView(ReaderSettings(), onNavigateUp = {}) }
            compose.onNode(hasSetTextAction()).performTextInput("猫甲")
            compose.onNode(hasSetTextAction()).performImeAction()
            val lost = waitForWebViews(1) { it.contains("definition 猫甲") }.single()
            loseRenderer(lost)
            compose.waitUntil(15_000) { compose.runOnUiThread { webViews().singleOrNull().let { it != null && it !== lost } } }
            waitForWebViews(1) { it.contains("definition 猫甲") }
        } finally {
            dictionary.loadDictionaries(DictionaryType.Term).firstOrNull { it.index.title == title }?.let {
                dictionary.deleteDictionary(DictionaryType.Term, it.path.name)
            }
        }
    }

    @Test fun chatHistoryShowsItsRepliesAgain() {
        val log = AiChatLog(entries = listOf(AiChatEntry("猫", "", "model", "It means cat.", 0.0)))
        show { AiChatHistoryView(log, LookupPopupOptions(isVertical = false), onClose = {}) }
        val lost = waitForWebViews(1) { it.contains("It means cat.") }.single()
        loseRenderer(lost)
        compose.waitUntil(15_000) { compose.runOnUiThread { webViews().singleOrNull().let { it != null && it !== lost } } }
        waitForWebViews(1) { it.contains("It means cat.") }
    }

    private fun show(content: @Composable () -> Unit) = compose.setContent {
        CompositionLocalProvider(LocalHoshiAppContainer provides container) { MaterialTheme { content() } }
    }

    private fun card(word: String, y: Double): LookupPopupItem {
        val term = TermResult(word, word, "", arrayOf(GlossaryEntry("Test", "\"gloss $word\"", "", "")), emptyArray(), emptyArray())
        val selection = ReaderSelectionData(word, word, ReaderSelectionRect(40.0, y, 20.0, 20.0), null)
        return requireNotNull(createLookupPopupItem(selection, LookupPopupOptions(isVertical = false), emptyMap()) { _, _, _ ->
            listOf(LookupResult(word, word, emptyArray(), term, 0))
        }).first
    }

    private fun loseRenderer(web: WebView) {
        compose.runOnUiThread { assertTrue(web.webViewRenderProcess?.terminate() == true) }
    }

    private fun waitForWebViews(count: Int, matches: (String) -> Boolean): List<WebView> {
        var seen = emptyList<WebView>()
        compose.waitUntil(15_000) {
            seen = compose.runOnUiThread { webViews() }
            seen.size == count && seen.all { matches(text(it)) }
        }
        assertEquals(count, seen.size)
        return seen
    }

    private fun text(web: WebView): String {
        val result = AtomicReference("")
        val done = CountDownLatch(1)
        compose.runOnUiThread { web.evaluateJavascript("document.body?.textContent ?? ''") { result.set(it); done.countDown() } }
        done.await(2, TimeUnit.SECONDS)
        return result.get().orEmpty()
    }

    private fun webViews(): List<WebView> = descendants(compose.activity.window.decorView).filterIsInstance<WebView>().toList()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
