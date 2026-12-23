package moe.antimony.hoshi.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EpubBookParserTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesExtractedEpubUsingContainerManifestAndSpineLikePoc() {
        val root = tempFolder.newFolder("book")
        writeExtractedEpub(root)

        val book = EpubBookParser().parse(root)

        assertEquals("Sample Book", book.title)
        assertEquals(
            listOf("OPS/text/chapter-2.xhtml", "OPS/text/chapter-1.xhtml"),
            book.chapters.map { it.href },
        )
        assertEquals("chapter-2", book.chapters.first().id)
        assertEquals("application/xhtml+xml", book.chapters.first().mediaType)
        assertEquals("<html><body>Second</body></html>", book.chapters.first().html)
        assertEquals("OPS/images/cover.jpg", book.coverHref)
        assertArrayEquals("body {}".toByteArray(), book.readResource("/OPS/styles/book.css"))
        assertEquals("text/css", book.mediaType("OPS/styles/book.css"))
        assertEquals("image/jpeg", book.mediaType("OPS/images/cover.jpg"))
    }

    @Test
    fun preservesSelfClosingExternalScriptsForDirectXhtmlLoading() {
        val root = tempFolder.newFolder("self-closing-script-book")
        writeExtractedEpub(
            root = root,
            firstChapterHtml = """
                <html>
                <head>
                  <script type="text/javascript" src="../js/kobo.js"/>
                </head>
                <body><p>Visible text</p></body>
                </html>
            """.trimIndent(),
        )

        val chapter = EpubBookParser().parse(root).chapters.last()

        assertEquals(
            """
            <html>
            <head>
              <script type="text/javascript" src="../js/kobo.js"/>
            </head>
            <body><p>Visible text</p></body>
            </html>
            """.trimIndent(),
            chapter.html,
        )
    }

    @Test
    fun parsesGeneratedFixtureWithReadableBookInfoAndXhtmlScriptsPreserved() {
        val root = tempFolder.newFolder("realistic-script-book")
        writeExtractedEpub(
            root = root,
            title = "Script Fixture",
            firstChapterHtml = """
                <html>
                <head>
                  <script type="text/javascript" src="../js/kobo.js"/>
                </head>
                <body>
                  <p>Alpha 123</p>
                  <rt>ignored ruby</rt>
                  <script>HiddenText</script>
                </body>
                </html>
            """.trimIndent(),
            secondChapterHtml = "<html><body><p>Second</p></body></html>",
        )

        val book = EpubBookParser().parse(root)

        assertEquals("Script Fixture", book.title)
        assertEquals("OPS/images/cover.jpg", book.coverHref)
        assertEquals(2, book.chapters.size)
        assertEquals("OPS/text/chapter-2.xhtml", book.chapters.first().href)
        assertEquals(14, book.bookInfo.characterCount)
        assertEquals(true, book.chapters.any { chapter -> selfClosingScriptRegex.containsMatchIn(chapter.html) })
        assertEquals("image/jpeg", book.mediaType(book.coverHref.orEmpty()))
    }

    @Test
    fun parsesGeneratedJapaneseEpubFixtureWithoutCrashing() {
        val root = tempFolder.newFolder("same-dream-book")
        writeSameDreamLikeExtractedEpub(root)

        val book = EpubBookParser().parse(root)

        assertEquals("また、同じ夢を見ていた", book.title)
        assertEquals(9, book.chapters.size)
        assertEquals("item/xhtml/p-cover.xhtml", book.chapters.first().href)
        assertEquals("item/image/cover.jpg", book.coverHref)
    }

    @Test
    fun missingEpubTitleUsesProvidedImportFileNameFallback() {
        val root = tempFolder.newFolder("missing-title-book")
        writeExtractedEpub(root, title = " ")

        val book = EpubBookParser().parse(root, fallbackTitle = "Source File")

        assertEquals("Source File", book.title)
    }

    @Test
    fun cachedBookInfoSkipsChapterTextParsingWhileResourcesRemainReadable() {
        val root = tempFolder.newFolder("cached-book")
        writeExtractedEpub(root)
        val parser = EpubBookParser()
        val original = parser.parse(root)

        val cached = parser.parse(root, cachedBookInfo = original.bookInfo)

        assertEquals(original.bookInfo, cached.bookInfo)
        assertEquals(original.chapters.map { it.href }, cached.chapters.map { it.href })
        assertEquals(listOf("", ""), cached.chapters.map { it.html })
        assertArrayEquals(
            original.chapters.first().html.toByteArray(),
            cached.readResource(cached.chapters.first().href),
        )
        assertEquals(original.characterCountAt(1, 0.5), cached.characterCountAt(1, 0.5))
    }

    @Test
    fun staleOrInvalidBookInfoIsRebuiltFromActualChapterText() {
        val root = tempFolder.newFolder("stale-book-info")
        writeExtractedEpub(root)
        val parser = EpubBookParser()
        val original = parser.parse(root)
        val firstHref = original.chapters.first().href
        val firstInfo = original.bookInfo.chapterInfo.getValue(firstHref)
        val staleInfos = listOf(
            original.bookInfo.copy(characterCount = -1),
            original.bookInfo.copy(characterCount = original.bookInfo.characterCount + 1),
            original.bookInfo.copy(chapterInfo = original.bookInfo.chapterInfo - firstHref),
            original.bookInfo.copy(chapterInfo = original.bookInfo.chapterInfo +
                (firstHref to firstInfo.copy(spineIndex = 1))),
            original.bookInfo.copy(chapterInfo = original.bookInfo.chapterInfo +
                (firstHref to firstInfo.copy(currentTotal = 1))),
        )

        for (staleInfo in staleInfos) {
            val recovered = parser.parse(root, cachedBookInfo = staleInfo)
            assertEquals(original.bookInfo, recovered.bookInfo)
            assertEquals(original.chapters, recovered.chapters)
        }
    }

    @Test
    fun opensPercentEncodedChapterCoverAndStylesheetFilenames() {
        val root = tempFolder.newFolder("encoded-paths")
        writeExtractedEpub(root)
        val replacements = listOf(
            Triple("text/chapter-1.xhtml", "text/chapter%201.xhtml", "text/chapter 1.xhtml"),
            Triple("styles/book.css", "styles/book%2Bstyle%25.css", "styles/book+style%.css"),
            Triple("images/cover.jpg", "images/cover%23art.jpg", "images/cover#art.jpg"),
        )
        replacements.forEach { (old, _, filename) ->
            root.resolve("OPS/$old").renameTo(root.resolve("OPS/$filename"))
        }
        val packageFile = root.resolve("OPS/package.opf")
        packageFile.writeText(replacements.fold(packageFile.readText()) { text, (old, encoded, _) ->
            text.replace(old, encoded)
        })

        val book = EpubBookParser().parse(root)

        assertEquals("<html><body>First</body></html>", book.chapters.last().html)
        assertEquals("OPS/text/chapter%201.xhtml", book.chapters.last().href)
        assertEquals("OPS/images/cover%23art.jpg", book.coverHref)
        assertArrayEquals(byteArrayOf(1, 2, 3), book.readResource(book.coverHref!!))
        assertArrayEquals("body {}".toByteArray(), book.readResource("OPS/styles/book%2Bstyle%25.css"))
        assertEquals("text/css", book.mediaType("OPS/styles/book%2Bstyle%25.css"))
    }

    @Test
    fun resolvesNestedEpub3NavigationAgainstItsOwnDirectory() {
        val root = tempFolder.newFolder("nested-nav")
        writeExtractedEpub(root)
        root.resolve("OPS/navigation").mkdirs()
        root.resolve("OPS/navigation/toc.xhtml").writeText(
            """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <head><title>Contents</title></head><body><nav epub:type="toc"><ol>
                <li><a href="../text/chapter-1.xhtml#part%201">First</a></li>
              </ol></nav></body>
            </html>
            """.trimIndent(),
        )
        val packageFile = root.resolve("OPS/package.opf")
        packageFile.writeText(packageFile.readText().replace(
            "</manifest>",
            """<item id="nav" href="navigation/toc.xhtml" media-type="application/xhtml+xml" properties="nav"/></manifest>""",
        ))

        val book = EpubBookParser().parse(root)

        assertEquals("First", book.toc.single().label)
        assertEquals("OPS/text/chapter-1.xhtml#part%201", book.toc.single().href)
    }

    @Test
    fun resolvesNestedEpub2NavigationAgainstItsOwnDirectory() {
        val root = tempFolder.newFolder("nested-ncx")
        writeExtractedEpub(root)
        root.resolve("OPS/navigation").mkdirs()
        root.resolve("OPS/navigation/toc.ncx").writeText(
            """
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
              <head/><docTitle><text>Contents</text></docTitle><navMap>
                <navPoint id="first" playOrder="1"><navLabel><text>First</text></navLabel>
                  <content src="../text/chapter-1.xhtml#part-1"/>
                </navPoint>
              </navMap>
            </ncx>
            """.trimIndent(),
        )
        val packageFile = root.resolve("OPS/package.opf")
        packageFile.writeText(packageFile.readText()
            .replace("</manifest>", """<item id="ncx" href="navigation/toc.ncx" media-type="application/x-dtbncx+xml"/></manifest>""")
            .replace("<spine ", """<spine toc="ncx" """))

        val book = EpubBookParser().parse(root)

        assertEquals("OPS/text/chapter-1.xhtml#part-1", book.toc.single().href)
    }

    // Android 9 and 10 reach app storage through a symlink, so the book root is not canonical.
    @Test
    fun findsGuideContentsThroughSymlinkedStorage() {
        val real = tempFolder.newFolder("data-data")
        writeExtractedEpub(real)
        val packageFile = real.resolve("OPS/package.opf")
        packageFile.writeText(packageFile.readText().replace(
            "</package>",
            """<guide><reference type="toc" href="./text/chapter-2.xhtml"/></guide></package>""",
        ))
        val root = tempFolder.root.resolve("data-user-0")
        java.nio.file.Files.createSymbolicLink(root.toPath(), real.canonicalFile.toPath())

        val book = EpubBookParser().parse(root)

        assertEquals(listOf(true, false), book.chapters.map { it.isGuideToc })
    }

    private fun writeExtractedEpub(
        root: File,
        title: String = "Sample Book",
        firstChapterHtml: String = "<html><body>First</body></html>",
        secondChapterHtml: String = "<html><body>Second</body></html>",
    ) {
        root.resolve("META-INF").mkdirs()
        root.resolve("META-INF/container.xml").writeText(
            """
            <?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OPS/package.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
            """.trimIndent(),
        )

        root.resolve("OPS/text").mkdirs()
        root.resolve("OPS/styles").mkdirs()
        root.resolve("OPS/images").mkdirs()
        root.resolve("OPS/js").mkdirs()
        root.resolve("OPS/text/chapter-1.xhtml").writeText(firstChapterHtml)
        root.resolve("OPS/text/chapter-2.xhtml").writeText(secondChapterHtml)
        root.resolve("OPS/styles/book.css").writeText("body {}")
        root.resolve("OPS/images/cover.jpg").writeBytes(byteArrayOf(1, 2, 3))
        root.resolve("OPS/js/kobo.js").writeText("")
        root.resolve("OPS/package.opf").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <dc:title>$title</dc:title>
              </metadata>
              <manifest>
                <item id="chapter-1" href="text/chapter-1.xhtml" media-type="application/xhtml+xml"/>
                <item id="chapter-2" href="text/chapter-2.xhtml" media-type="application/xhtml+xml"/>
                <item id="style" href="styles/book.css" media-type="text/css"/>
                <item id="cover" href="images/cover.jpg" media-type="image/jpeg" properties="cover-image"/>
                <item id="script" href="js/kobo.js" media-type="application/javascript"/>
              </manifest>
              <spine page-progression-direction="rtl">
                <itemref idref="chapter-2"/>
                <itemref idref="chapter-1"/>
              </spine>
            </package>
            """.trimIndent(),
        )
    }

    private fun writeSameDreamLikeExtractedEpub(root: File) {
        root.resolve("META-INF").mkdirs()
        root.resolve("META-INF/container.xml").writeText(
            """
            <?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="item/standard.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
            """.trimIndent(),
        )

        root.resolve("item/xhtml").mkdirs()
        root.resolve("item/style").mkdirs()
        root.resolve("item/image").mkdirs()
        val chapterHrefs = listOf(
            "p-cover.xhtml",
            "p-001.xhtml",
            "p-002.xhtml",
            "p-003.xhtml",
            "p-004.xhtml",
            "p-005.xhtml",
            "p-006.xhtml",
            "p-007.xhtml",
            "p-colophon.xhtml",
        )
        chapterHrefs.forEachIndexed { index, href ->
            root.resolve("item/xhtml/$href").writeText(
                """
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head>
                  <link rel="stylesheet" type="text/css" href="../style/book-style.css"/>
                  <link rel="stylesheet" type="text/css" href="../style/style-chuo.css"/>
                </head>
                <body><p>Chapter ${index + 1}</p></body>
                </html>
                """.trimIndent(),
            )
        }
        root.resolve("item/style/book-style.css").writeText("body { writing-mode: vertical-rl; }")
        root.resolve("item/style/style-chuo.css").writeText(".h-valign-width { -epub-writing-mode: horizontal-tb; }")
        root.resolve("item/image/cover.jpg").writeBytes(byteArrayOf(1, 2, 3))
        root.resolve("item/standard.opf").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>また、同じ夢を見ていた</dc:title>
              </metadata>
              <manifest>
                ${chapterHrefs.joinToString("\n                ") { href ->
                    """<item id="${href.substringBefore('.')}" href="xhtml/$href" media-type="application/xhtml+xml"/>"""
                }}
                <item id="book-style" href="style/book-style.css" media-type="text/css"/>
                <item id="style-chuo" href="style/style-chuo.css" media-type="text/css"/>
                <item id="cover" href="image/cover.jpg" media-type="image/jpeg" properties="cover-image"/>
              </manifest>
              <spine page-progression-direction="rtl">
                ${chapterHrefs.joinToString("\n                ") { href ->
                    """<itemref idref="${href.substringBefore('.')}"/>"""
                }}
              </spine>
            </package>
            """.trimIndent(),
        )
    }

    private companion object {
        val selfClosingScriptRegex = Regex("<script\\b[^>]*/>", RegexOption.IGNORE_CASE)
    }
}
