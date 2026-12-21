package moe.antimony.hoshi.features.web

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.EpubBookParser
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter
import moe.antimony.hoshi.features.reader.sentence.EpubSentenceSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebReaderTest {
    @get:Rule val temp = TemporaryFolder()
    private val url = "https://novel.example.org/private-article?token=private-query#private-fragment"

    @Test fun renderedTextOpensAsAnOrdinaryEpubWithoutThePrivateAddress() {
        val article = webReaderArticle(url, "Site", Json.encodeToString("物語\n東京で雨が降った。\n次の朝。"))
        val root = temp.newFolder(article.folder)
        NewsArticleEpubWriter.write(root, article.input)
        val book = EpubBookParser().parse(root)
        assertEquals("物語", book.title)
        val chapter = root.resolve(book.chapters.single().href).readText()
        assertEquals(
            listOf("物語", "novel.example.org", "東京で雨が降った。", "次の朝。"),
            EpubSentenceSegmenter.segment(0, chapter).map { it.text },
        )
        assertFalse(root.walk().filter { it.isFile }.any { "private-" in it.readText() })
    }

    @Test fun untrustedResultNeverBecomesMarkupOrAFileName() {
        val raw = Json.encodeToString("../<img src='x'>\n本文。</p><script>alert(0)</script>\n一 & 二")
        val article = webReaderArticle(url, "", raw)
        assertTrue(article.folder.matches(Regex("web-[a-f0-9]{64}")))
        val root = temp.newFolder(article.folder)
        NewsArticleEpubWriter.write(root, article.input)
        val chapter = root.resolve(NewsArticleEpubWriter.ARTICLE_HREF).readText()
        assertTrue("&lt;script&gt;" in chapter)
        assertTrue("一 &amp; 二" in chapter)
        assertFalse("<script" in chapter || "<img" in chapter)
    }

    @Test fun repeatedSavesOfTheSameSnapshotReopenTheSameFolder() {
        val raw = Json.encodeToString("\n本文。")
        val first = webReaderArticle(url, url, raw)
        assertEquals("novel.example.org", first.input.title)
        assertEquals(first.folder, webReaderArticle("https://novel.example.org/path", "Title changed", raw).folder)
        assertNotEquals(first.folder, webReaderArticle(url, "Site", Json.encodeToString("\n改訂版。")).folder)
        assertNotEquals(first.folder, webReaderArticle("https://another.example.org", "Site", raw).folder)
    }

    @Test fun rejectsInvalidPagesOrOversizedResultsWithoutSavingAPartialArticle() {
        for (result in listOf(
            "null", "{}", Json.encodeToString("headline\n "), Json.encodeToString("no delimiter"),
            Json.encodeToString("\n" + "字".repeat(140_000)), Json.encodeToString("\n文".repeat(4097)),
        )) {
            assertThrows(IllegalArgumentException::class.java) { webReaderArticle(url, "", result) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            webReaderArticle("file:///book/article", "", Json.encodeToString("headline\ntext"))
        }
    }
}
