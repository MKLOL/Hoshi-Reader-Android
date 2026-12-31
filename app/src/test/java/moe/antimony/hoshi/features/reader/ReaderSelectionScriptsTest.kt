package moe.antimony.hoshi.features.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderSelectionScriptsTest {
    // ReaderSelectionUnicodeWebViewTest exercises the API in a real WebView, including
    // the original one-argument highlight call used by EPUB and nested cards.
    @Test
    fun exposesClearSelectionInvocationForNativeDismissPaths() {
        assertEquals("window.hoshiSelection.clearSelection()", ReaderSelectionScripts.clearInvocation())
    }
}
