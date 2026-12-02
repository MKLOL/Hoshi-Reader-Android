package moe.antimony.hoshi.features.mangareader

import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.mokuro.MokuroBook
import moe.antimony.hoshi.mokuro.MokuroBookParser
import moe.antimony.hoshi.mokuro.MokuroPage
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

abstract class MangaReaderTestHost {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    protected fun evaluate(web: WebView, script: String): String {
        val latch = CountDownLatch(1)
        var output = "null"
        compose.runOnUiThread { web.evaluateJavascript(script) { output = it; latch.countDown() } }
        assertTrue("JavaScript timed out", latch.await(5, TimeUnit.SECONDS))
        return output
    }

    protected fun mountReader(immersive: Boolean = true, realBook: File? = null, initialPage: Int = 1): MutableState<Boolean> {
        val activity = compose.activity
        val container = (activity.application as HoshiApplication).appContainer
        val root = realBook ?: temporary.newFolder("fullscreen")
        val book = if (realBook != null) MokuroBookParser().parse(root) else {
            val image = Bitmap.createBitmap(80, 240, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(Color.WHITE)
                root.resolve("page.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally {
                image.recycle()
            }
            MokuroBook("Fullscreen fixture", (0..1).map { index ->
                MokuroPage(index, "page.png", 80, 240, emptyList())
            }, null)
        }
        val repository = BookRepository(temporary.newFolder("library"))
        val opened = mutableStateOf(false)
        compose.runOnUiThread { activity.enableEdgeToEdge() }
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                HoshiReaderTheme(darkTheme = false, dynamicColor = false) {
                    if (opened.value) {
                        if (immersive) MangaReaderSystemBarsEffect()
                        MangaReaderScreen(
                            book = book,
                            bookRoot = root,
                            initialPageIndex = initialPage,
                            repository = repository,
                            readerSettings = ReaderSettings(),
                            onReaderSettingsChange = {},
                            dictionarySettings = DictionarySettings(),
                            onReaderKeyEventHandlerChange = {},
                            onBookmarkSaved = {},
                            onClose = { opened.value = false },
                        )
                    }
                }
            }
        }

        return opened
    }

    protected fun findWebView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findWebView(view.getChildAt(it)) }
        else -> null
    }
}
