package moe.antimony.hoshi.features.reader

import java.io.File
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory
import moe.antimony.hoshi.features.news.LegacyNewsIllustrations
import moe.antimony.hoshi.features.news.NewsArticleEpubWriter
import moe.antimony.hoshi.epub.EpubBook
import moe.antimony.hoshi.epub.EpubResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderWebResourceBridgeTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun servesSanitizedEpubCssWithUtf8EncodingOnlyForLocalHost() {
        val bridge = ReaderWebResourceBridge(
            book = bookWithResource(
                path = "styles/main.css",
                mediaType = "text/css",
                bytes = "-epub-line-break: strict;".toByteArray(),
            ),
            fontFileForRequest = { null },
        )

        val resource = bridge.resourceForUrl("https://hoshi.local/epub/styles/main.css")

        assertEquals("text/css", resource?.mediaType)
        assertEquals("UTF-8", resource?.encoding)
        assertTrue(resource!!.data.decodeToString().contains("line-break: strict;"))
        assertNull(bridge.resourceForUrl("https://example.com/epub/styles/main.css"))
    }

    @Test
    fun servesDecodedFontRequestsThroughFontProvider() {
        val fontFile = temporaryFolder.newFile("Klee One.ttf")
        fontFile.writeBytes(byteArrayOf(1, 2, 3))
        val bridge = ReaderWebResourceBridge(
            book = bookWithResource("chapter.xhtml", "application/xhtml+xml", ByteArray(0)),
            fontFileForRequest = { fileName -> if (fileName == "Klee One.ttf") fontFile else null },
        )

        val resource = bridge.resourceForUrl("https://hoshi.local/fonts/Klee%20One.ttf")

        assertEquals("font/ttf", resource?.mediaType)
        assertEquals(null, resource?.encoding)
        assertEquals(listOf(1.toByte(), 2.toByte(), 3.toByte()), resource?.data?.toList())
    }

    @Test
    fun preservesEncodedEpubPathsUntilResourceResolution() {
        val bridge = ReaderWebResourceBridge(
            book = bookWithResource("images/cover%2520%23+art.jpg", "image/jpeg", byteArrayOf(1, 2, 3)),
            fontFileForRequest = { null },
        )
        val url = "https://hoshi.local/epub/images/cover%2520%23+art.jpg"

        assertEquals(listOf<Byte>(1, 2, 3), bridge.resourceForUrl(url)?.data?.toList())
        assertEquals(listOf<Byte>(1, 2, 3), bridge.imageResourceForUrl(url)?.data?.toList())
        assertNull(bridge.resourceForUrl("https://hoshi.local/epub/images/cover%20%23+art.jpg"))
    }

    @Test
    fun servesEpubHtmlWithSingleEarlyViewportMeta() {
        val bridge = ReaderWebResourceBridge(
            book = bookWithResource(
                path = "chapter.xhtml",
                mediaType = "application/xhtml+xml",
                bytes = """
                    <html>
                    <head><meta name="viewport" content="width=320"></head>
                    <body><p>Reader text</p></body>
                    </html>
                """.trimIndent().toByteArray(),
            ),
            fontFileForRequest = { null },
        )

        val resource = bridge.resourceForUrl("https://hoshi.local/epub/chapter.xhtml")
        val html = resource!!.data.decodeToString()

        assertEquals("application/xhtml+xml", resource.mediaType)
        assertEquals("UTF-8", resource.encoding)
        assertEquals(1, Regex("""<meta\s+name=["']viewport["']""").findAll(html).count())
        assertTrue(html.contains("width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"))
        assertTrue(html.contains("""user-scalable=no" />"""))
        assertTrue(html.contains("<p>Reader text</p>"))
    }

    @Test
    fun rejectsMissingAndMalformedResources() {
        val bridge = ReaderWebResourceBridge(
            book = bookWithResource("chapter.xhtml", "application/xhtml+xml", ByteArray(0)),
            fontFileForRequest = { null },
        )

        assertNull(bridge.resourceForUrl("not a url"))
        assertNull(bridge.resourceForUrl("https://hoshi.local/epub/missing.css"))
        assertNull(bridge.resourceForUrl("https://hoshi.local/fonts/Missing.ttf"))
    }

    @Test
    fun resolvesOnlyLocalEpubImageResourcesForFullscreenViewer() {
        val bridge = ReaderWebResourceBridge(
            book = EpubBook(
                title = "Book",
                chapters = emptyList(),
                resources = mapOf(
                    "OPS/images/cover.jpg" to EpubResource("image/jpeg", byteArrayOf(1, 2, 3)),
                    "OPS/chapter.xhtml" to EpubResource("application/xhtml+xml", "<p>Text</p>".toByteArray()),
                ),
            ),
            fontFileForRequest = { null },
        )

        val image = bridge.imageResourceForUrl("https://hoshi.local/epub/OPS/images/cover.jpg")

        assertEquals("image/jpeg", image?.mediaType)
        assertEquals(null, image?.encoding)
        assertEquals(listOf(1.toByte(), 2.toByte(), 3.toByte()), image?.data?.toList())
        assertNull(bridge.imageResourceForUrl("https://hoshi.local/epub/OPS/chapter.xhtml"))
        assertNull(bridge.imageResourceForUrl("https://example.com/epub/OPS/images/cover.jpg"))
        assertNull(bridge.imageResourceForUrl("not a url"))
    }

    @Test
    fun savedNewsIllustrationsLoadOnDemandAndReopenOfflineWithoutChangingTheBook() {
        val article = "https://daily.example.org/story"
        val photo = "https://cdn.example.org/cat.jpg?edition=1&lang=ja"
        val root = temporaryFolder.newFolder()
        val cache = temporaryFolder.newFolder()
        NewsArticleEpubWriter.write(root, NewsArticleEpubWriter.Input(
            title = "図書館", sourceName = "Daily", sourceUrl = article,
            bodyXhtml = """<p>猫</p><img alt="猫" src="https://cdn.example.org/cat.jpg?edition=1&amp;lang=ja"/>""",
        ))
        val href = NewsArticleEpubWriter.ARTICLE_HREF
        val original = File(root, href).readBytes()
        val book = bookWithResource(href, "application/xhtml+xml", original)
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte()) + ByteArray(30)
        var attempts = 0
        for (online in listOf(false, true, false)) {
            val images = LegacyNewsIllustrations(cache, article) { url, _ ->
                attempts++
                assertEquals(photo, url)
                if (!online) throw IOException("Offline")
                jpeg
            }
            val bridge = ReaderWebResourceBridge(book, { null }, images)
            val chapter = bridge.resourceForUrl("https://hoshi.local/epub/$href")!!
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(chapter.data.inputStream())
            val image = document.getElementsByTagName("img").item(0) as org.w3c.dom.Element
            assertEquals("猫", image.getAttribute("alt"))
            val url = "https://hoshi.local" + image.getAttribute("src")
            val before = attempts
            val response = bridge.resourceForUrl(url)
            if (before == 0) {
                assertNull(response)
            } else {
                assertEquals("image/jpeg", response?.mediaType)
                assertTrue(jpeg.contentEquals(bridge.imageResourceForUrl(url)?.data))
            }
            assertNull(bridge.resourceForUrl(photo))
        }
        assertEquals(2, attempts)
        assertTrue(original.contentEquals(File(root, href).readBytes()))
        val ordinary = ReaderWebResourceBridge(book, { null })
        val chapter = ordinary.resourceForUrl("https://hoshi.local/epub/$href")!!.data.decodeToString()
        assertTrue(chapter.contains("https://cdn.example.org/cat.jpg"))
        assertNull(ordinary.resourceForUrl(photo))
    }

    @Test
    fun legacyNewsResolvesOnlyBoundedRasterIllustrationsReferencedByTheSavedChapter() {
        val urls = (1..10).map { "https://cdn.example.org/picture-$it" }
        val illustrations = LegacyNewsIllustrations(temporaryFolder.root, "https://news.example.org/article") { _, _ ->
            "Ordinary text response".toByteArray()
        }
        val markup = """<html xmlns="http://www.w3.org/1999/xhtml"><body>""" +
            urls.joinToString("") { """<img src="$it"/>""" } + """<img src="book-cover.jpg"/></body></html>"""
        val localized = illustrations.localizeChapter(markup)
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(localized.byteInputStream())
        val images = document.getElementsByTagName("img")
        fun src(index: Int) = (images.item(index) as org.w3c.dom.Element).getAttribute("src")
        assertTrue(src(7).startsWith("/news-illustrations/"))
        assertEquals(urls[8], src(8))
        assertEquals("book-cover.jpg", src(10))
        assertNull(illustrations.load("/news-illustrations/missing"))
        assertNull(illustrations.load(src(0)))
        assertNull(illustrations.cached(src(0)))
    }

    private fun bookWithResource(
        path: String,
        mediaType: String,
        bytes: ByteArray,
    ): EpubBook =
        EpubBook(
            title = "Book",
            chapters = emptyList(),
            resources = mapOf(path to EpubResource(mediaType = mediaType, bytes = bytes)),
        )
}
