package moe.antimony.hoshi.epub

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderTextFilterTest {
    @Test
    fun countsTheCharactersThePageShowsForEveryKindOfReference() {
        val page = "<body><p>&#28450;&#x5B57;&hellip;あ&nbsp;い&mdash;&lt;う&gt;&amp;<ruby>本<rt>ほん</rt></ruby></p></body>"
        assertEquals("漢字あいう本", page.filteredReaderText())
        // Escaped once more it is text about a reference, and shown as such.
        assertEquals("nbsp", "&amp;nbsp;".filteredReaderText())
    }
}
