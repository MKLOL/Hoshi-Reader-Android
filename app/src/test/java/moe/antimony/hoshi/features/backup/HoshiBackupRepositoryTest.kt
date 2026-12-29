package moe.antimony.hoshi.features.backup

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.CRC32
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class HoshiBackupRepositoryTest {
    @Test
    fun failedDictionaryRebuildRestoresTheOriginalDirectory() = runBlocking {
        val files = Files.createTempDirectory("restore-dict-rollback").toFile()
        try {
            val dictionaries = files.resolve("Dictionaries").apply { mkdirs() }
            dictionaries.resolve("original.txt").writeText("original")
            var rebuilds = 0
            val repository = HoshiBackupRepository(files, dictionariesRestored = {
                if (++rebuilds == 1) error("Cannot read restored dictionary")
            })
            val failure = runCatching { repository.restoreDictionaries(zipBytes("Term/new/index.json" to """{"title":"new","format":3,"revision":"1"}""".toByteArray()).inputStream()) }
            assertTrue(failure.isFailure)
            assertEquals(2, rebuilds)
            assertEquals("original", dictionaries.resolve("original.txt").readText())
            assertFalse(dictionaries.resolve("Term/new/index.json").exists())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun cancellationWhileArchiveReadFinishesKeepsOriginalCollectionAndRemovesStaging() = runBlocking {
        for (folder in listOf("Books", "Dictionaries")) {
            val filesDir = Files.createTempDirectory("hoshi-cancelled-restore").toFile()
            val current = filesDir.resolve("$folder/keep.txt").apply {
                parentFile!!.mkdirs()
                writeText("original collection")
            }
            val archive = zipBytes("replacement.txt" to "new collection".toByteArray())
            val readEntered = CountDownLatch(1)
            val finishRead = CountDownLatch(1)
            val input = object : ByteArrayInputStream(archive) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(bytes, offset, length)
                    if (count > 0 && available() == 0) {
                        readEntered.countDown()
                        check(finishRead.await(5, TimeUnit.SECONDS)) { "Test did not release archive read" }
                    }
                    return count
                }
            }
            val repository = HoshiBackupRepository(filesDir)
            val restore = launch(Dispatchers.IO) {
                if (folder == "Books") repository.restoreBooks(input) else repository.restoreDictionaries(input)
            }
            try {
                assertTrue("Restore must reach the final archive chunk", readEntered.await(5, TimeUnit.SECONDS))
                restore.cancel()
            } finally {
                finishRead.countDown()
                restore.join()
            }
            try {
                assertTrue(restore.isCancelled)
                assertEquals("original collection", current.readText())
                assertFalse(filesDir.resolve("$folder/replacement.txt").exists())
                assertEquals(listOf(folder), filesDir.listFiles().orEmpty().map { it.name })
            } finally {
                filesDir.deleteRecursively()
            }
        }
    }

    @Test
    fun exportBooksWritesIosCompatibleArchiveContentsWithoutTopLevelBooksDirectory() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-export").toFile()
        val booksDir = filesDir.resolve("Books")
        booksDir.resolve("book-a").mkdirs()
        booksDir.resolve("shelves.json").writeText("""[{"name":"Shelf","bookIds":["book-a"]}]""")
        booksDir.resolve("book-a/metadata.json").writeText("""{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""")
        val output = ByteArrayOutputStream()

        HoshiBackupRepository(filesDir).exportBooks(output)

        val entries = zipEntryNames(output.toByteArray())
        assertEquals(listOf("book-a/", "book-a/metadata.json", "shelves.json"), entries)
        assertFalse(entries.any { it == "Books/" || it.startsWith("Books/") })
    }

    @Test
    fun exportBooksWritesAndroidReadableLocalHeadersWithoutZip64SizePlaceholders() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-headers").toFile()
        val booksDir = filesDir.resolve("Books")
        booksDir.resolve("book-a").mkdirs()
        booksDir.resolve("book-a/metadata.json").writeText("""{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""")
        val output = ByteArrayOutputStream()

        HoshiBackupRepository(filesDir).exportBooks(output)

        val firstHeader = firstLocalFileHeader(output.toByteArray())
        assertFalse(firstHeader.extraFieldIds.contains(ZIP64_EXTRA_FIELD_ID))
        assertFalse(firstHeader.compressedSize == ZIP64_SIZE_PLACEHOLDER)
        assertFalse(firstHeader.uncompressedSize == ZIP64_SIZE_PLACEHOLDER)
    }

    @Test
    fun restoreBooksReplacesCurrentBooksDirectoryWithArchiveContents() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-restore").toFile()
        val booksDir = filesDir.resolve("Books")
        booksDir.mkdirs()
        booksDir.resolve("old/metadata.json").also { file ->
            file.parentFile?.mkdirs()
            file.writeText("""{"id":"old","title":"old","folder":"old","lastAccess":1.0}""")
        }
        val archive = zipBytes(
            "shelves.json" to """[{"name":"Restored","bookIds":["new"]}]""".toByteArray(),
            "new/metadata.json" to """{"id":"new","title":"new","folder":"new","lastAccess":1.0}""".toByteArray(),
        )

        HoshiBackupRepository(filesDir).restoreBooks(ByteArrayInputStream(archive))

        assertFalse(booksDir.resolve("old/metadata.json").exists())
        assertEquals("""[{"name":"Restored","bookIds":["new"]}]""", booksDir.resolve("shelves.json").readText())
        assertRestoredNow("""{"id":"new","title":"new","folder":"new","lastAccess":1.0}""", booksDir.resolve("new/metadata.json").readText())
    }

    @Test
    fun restoreBooksAcceptsIosZip64LocalHeaderArchive() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-ios-zip64").toFile()
        val booksDir = filesDir.resolve("Books").also { it.mkdirs() }
        booksDir.resolve("old/metadata.json").also { file ->
            file.parentFile?.mkdirs()
            file.writeText("""{"id":"old","title":"old","folder":"old","lastAccess":1.0}""")
        }
        val archive = zipWithIosStyleZip64LocalHeader(
            "book-a/metadata.json",
            """{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""".toByteArray(),
        )

        HoshiBackupRepository(filesDir).restoreBooks(ByteArrayInputStream(archive))

        assertFalse(booksDir.resolve("old/metadata.json").exists())
        assertRestoredNow("""{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""", booksDir.resolve("book-a/metadata.json").readText())
    }

    @Test
    fun aRestoredBookCountsAsImportedNowAndKeepsWhatOnlyIosWrites() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-import-date").toFile()
        val record = """{"id":"b","title":"b","folder":"b","lastAccess":8.0E8,"importedAt":"2026-01-01T00:00:00Z","contentType":"mokuro","syncId":"b_1"}"""

        HoshiBackupRepository(filesDir).restoreBooks(zipBytes("b/metadata.json" to record.toByteArray()).inputStream())

        val restored = Json.parseToJsonElement(filesDir.resolve("Books/b/metadata.json").readText()).jsonObject
        assertRestoredNow(record, restored.toString())
        assertEquals("the shelf still knows it was opened", 800000000.0, restored.getValue("lastOpenedAt").jsonPrimitive.content.toDouble(), 0.0)
    }

    @Test
    fun aFolderNameOnlyAnIphoneCanStoreIsShortenedAndTheBookKeepsItsIdentity() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-long-name").toFile()
        val title = "転".repeat(100)
        fun record(id: String, folder: String) =
            """{"id":"$id","title":"$title","folder":"$folder","cover":"Books/$folder/cover.jpg","lastAccess":1.0}""".toByteArray()

        HoshiBackupRepository(filesDir).restoreBooks(zipBytes(
            "$title/metadata.json" to record("first", title),
            "$title/cover.jpg" to byteArrayOf(1),
            "$title-1/metadata.json" to record("second", "$title-1"),
            "short/metadata.json" to """{"id":"short","title":"short","folder":"short","lastAccess":1.0}""".toByteArray(),
        ).inputStream())

        val folders = filesDir.resolve("Books").listFiles().orEmpty().filter { it.isDirectory }
        assertTrue(folders.joinToString { it.name }, folders.all { it.name.toByteArray().size <= 255 })
        val books = folders.associateBy { Json.parseToJsonElement(it.resolve("metadata.json").readText()).jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(setOf("first", "second", "short"), books.keys)
        for ((id, original) in listOf("first" to title, "second" to "$title-1")) {
            val folder = books.getValue(id)
            val restored = Json.parseToJsonElement(folder.resolve("metadata.json").readText()).jsonObject
            assertEquals(folder.name, restored.getValue("folder").jsonPrimitive.content)
            assertEquals("Books/${folder.name}/cover.jpg", restored.getValue("cover").jsonPrimitive.content)
            assertEquals(moe.antimony.hoshi.features.sync.http.deriveSyncId(title, original), restored.getValue("syncId").jsonPrimitive.content)
        }
        assertTrue(books.getValue("first").resolve("cover.jpg").isFile)
    }

    /** [actual] is [archived] with only the import date (and the open it used to imply) changed. */
    private fun assertRestoredNow(archived: String, actual: String) {
        val restored = Json.parseToJsonElement(actual).jsonObject
        val importedAt = Instant.parse(restored.getValue("importedAt").jsonPrimitive.content)
        assertTrue("$importedAt", importedAt.isAfter(Instant.now().minusSeconds(60)))
        assertEquals(Json.parseToJsonElement(archived).jsonObject - "importedAt", restored - "importedAt" - "lastOpenedAt")
    }

    @Test
    fun restoreBooksDeletesOldCopiedSasayakiAudioWhenRestoredBookHasNoAudio() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-restore-no-audio").toFile()
        val booksDir = filesDir.resolve("Books")
        booksDir.resolve("book-a/Sasayaki").mkdirs()
        booksDir.resolve("book-a/Sasayaki/sasayaki_audio.m4b").writeBytes(byteArrayOf(1, 2, 3))
        booksDir.resolve("book-a/sasayaki_playback.json").writeText(
            """{"lastPosition":1.0,"audioFileName":"sasayaki_audio.m4b"}""",
        )
        val archive = zipBytes(
            "book-a/metadata.json" to """{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""".toByteArray(),
            "book-a/sasayaki_playback.json" to """{"lastPosition":2.0}""".toByteArray(),
        )

        HoshiBackupRepository(filesDir).restoreBooks(ByteArrayInputStream(archive))

        assertFalse(booksDir.resolve("book-a/Sasayaki/sasayaki_audio.m4b").exists())
        assertEquals("""{"lastPosition":2.0}""", booksDir.resolve("book-a/sasayaki_playback.json").readText())
    }

    @Test
    fun restoreBooksDeletesOldCopiedSasayakiAudioWhenRestoredBookUsesExternalAudio() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-restore-external-audio").toFile()
        val booksDir = filesDir.resolve("Books")
        booksDir.resolve("book-a/Sasayaki").mkdirs()
        booksDir.resolve("book-a/Sasayaki/sasayaki_audio.m4b").writeBytes(byteArrayOf(1, 2, 3))
        booksDir.resolve("book-a/sasayaki_playback.json").writeText(
            """{"lastPosition":1.0,"audioFileName":"sasayaki_audio.m4b"}""",
        )
        val archive = zipBytes(
            "book-a/metadata.json" to """{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""".toByteArray(),
            "book-a/sasayaki_playback.json" to
                """{"lastPosition":2.0,"audioUri":"content://media/external/audio/media/1"}""".toByteArray(),
        )

        HoshiBackupRepository(filesDir).restoreBooks(ByteArrayInputStream(archive))

        assertFalse(booksDir.resolve("book-a/Sasayaki/sasayaki_audio.m4b").exists())
        assertEquals(
            """{"lastPosition":2.0,"audioUri":"content://media/external/audio/media/1"}""",
            booksDir.resolve("book-a/sasayaki_playback.json").readText(),
        )
    }

    @Test
    fun restoreBooksRejectsZipSlipArchiveWithoutDeletingCurrentBooks() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-zipslip").toFile()
        val booksDir = filesDir.resolve("Books")
        booksDir.mkdirs()
        booksDir.resolve("keep.txt").writeText("keep")
        val archive = zipBytes("../escape.txt" to "bad".toByteArray())

        try {
            HoshiBackupRepository(filesDir).restoreBooks(ByteArrayInputStream(archive))
            fail("Expected zip slip archive to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("Unsafe backup entry"))
        }

        assertEquals("keep", booksDir.resolve("keep.txt").readText())
        assertFalse(filesDir.resolve("escape.txt").exists())
    }

    @Test
    fun restoreBooksRejectsDamagedEntryWithoutReplacingCurrentBooks() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-corrupt").toFile()
        val booksDir = filesDir.resolve("Books").also { it.mkdirs() }
        booksDir.resolve("keep.txt").writeText("current library")
        val content = "restored data".toByteArray()
        val archive = ByteArrayOutputStream().run {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry("restored.txt").apply {
                    method = ZipEntry.STORED
                    size = content.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(content) }.value
                })
                zip.write(content)
                zip.closeEntry()
            }
            toByteArray()
        }
        val dataOffset = 30 + ushort(26, archive) + ushort(28, archive)
        archive[dataOffset] = (archive[dataOffset].toInt() xor 1).toByte()

        try {
            HoshiBackupRepository(filesDir).restoreBooks(ByteArrayInputStream(archive))
            fail("Expected damaged backup to be rejected")
        } catch (_: CorruptBackupException) {
        }

        assertEquals("current library", booksDir.resolve("keep.txt").readText())
        assertFalse(booksDir.resolve("restored.txt").exists())
        assertEquals(listOf("Books"), filesDir.listFiles().orEmpty().map { it.name })
    }

    @Test
    fun exportBooksPreservesPlatformSpecificSasayakiAudioKeysWithoutCrossPlatformInterpretation() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-external-audio").toFile()
        val bookRoot = filesDir.resolve("Books/book-a").also { it.mkdirs() }
        bookRoot.resolve("metadata.json").writeText("""{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""")
        val playback = """
            {
                "lastPosition": 12.5,
                "delay": 0.2,
                "rate": 1.1,
                "audioUri": "content://media/external/audio/media/1",
                "audioBookmark": "ios-bookmark-data",
                "audioFileName": null
            }
        """.trimIndent()
        bookRoot.resolve("sasayaki_playback.json").writeText(playback)
        val output = ByteArrayOutputStream()

        HoshiBackupRepository(filesDir).exportBooks(output)

        val exported = Json.parseToJsonElement(
            zipText(output.toByteArray(), "book-a/sasayaki_playback.json"),
        ).jsonObject
        assertEquals("12.5", exported.getValue("lastPosition").jsonPrimitive.content)
        assertEquals("content://media/external/audio/media/1", exported.getValue("audioUri").jsonPrimitive.content)
        assertEquals("ios-bookmark-data", exported.getValue("audioBookmark").jsonPrimitive.content)
        assertTrue(exported["audioFileName"].toString() == "null")
    }

    @Test
    fun exportBooksKeepsPortableCopiedSasayakiAudioFileInArchive() = runBlocking {
        val filesDir = Files.createTempDirectory("hoshi-books-backup-copied-audio").toFile()
        val bookRoot = filesDir.resolve("Books/book-a").also { it.mkdirs() }
        bookRoot.resolve("metadata.json").writeText("""{"id":"book-a","title":"book-a","folder":"book-a","lastAccess":1.0}""")
        bookRoot.resolve("Sasayaki").mkdirs()
        bookRoot.resolve("Sasayaki/sasayaki_audio.m4b").writeBytes(byteArrayOf(1, 2, 3))
        bookRoot.resolve("sasayaki_playback.json").writeText(
            """
            {
                "lastPosition": 12.5,
                "delay": 0.2,
                "rate": 1.1,
                "audioUri": null,
                "audioFileName": "sasayaki_audio.m4b"
            }
            """.trimIndent(),
        )
        val output = ByteArrayOutputStream()

        HoshiBackupRepository(filesDir).exportBooks(output)

        val entries = zipEntryNames(output.toByteArray())
        val exported = Json.parseToJsonElement(
            zipText(output.toByteArray(), "book-a/sasayaki_playback.json"),
        ).jsonObject
        assertTrue(entries.contains("book-a/Sasayaki/sasayaki_audio.m4b"))
        assertEquals("null", exported["audioUri"].toString())
        assertEquals("sasayaki_audio.m4b", exported.getValue("audioFileName").jsonPrimitive.content)
    }

    @Test
    fun booksBackupFileNameMatchesIosTimestampShapeAndExtension() {
        val instant = Instant.parse("2026-05-10T07:08:09Z")

        val name = booksBackupFileName(instant, ZoneId.of("UTC"))

        assertEquals("Books_2026-05-10_07-08-09.hoshi", name)
    }

    @Test
    fun exportAndRestoreDictionariesUseIosFolderArchiveShape() = runBlocking {
        val sourceDir = Files.createTempDirectory("hoshi-dictionaries-backup-source").toFile()
        sourceDir.resolve("Dictionaries/Term/JMdict").mkdirs()
        sourceDir.resolve("Dictionaries/Term/JMdict/index.json").writeText("""{"title":"JMdict","format":3,"revision":"1"}""")
        sourceDir.resolve("Dictionaries/config.json").writeText("""{"termDictionaries":[]}""")
        val output = ByteArrayOutputStream()
        HoshiBackupRepository(sourceDir).exportDictionaries(output)
        val targetDir = Files.createTempDirectory("hoshi-dictionaries-backup-target").toFile()
        targetDir.resolve("Dictionaries/old/index.json").also { file ->
            file.parentFile?.mkdirs()
            file.writeText("""{"title":"Old","format":3,"revision":"1"}""")
        }

        HoshiBackupRepository(targetDir).restoreDictionaries(ByteArrayInputStream(output.toByteArray()))

        assertFalse(targetDir.resolve("Dictionaries/old/index.json").exists())
        assertEquals("""{"title":"JMdict","format":3,"revision":"1"}""", targetDir.resolve("Dictionaries/Term/JMdict/index.json").readText())
        assertEquals("""{"termDictionaries":[]}""", targetDir.resolve("Dictionaries/config.json").readText())
        assertFalse(zipEntryNames(output.toByteArray()).any { it == "Dictionaries/" || it.startsWith("Dictionaries/") })
    }

    private fun zipEntryNames(bytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
                zip.closeEntry()
            }
        }
        return names
    }

    private fun zipText(bytes: ByteArray, name: String): String {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == name) {
                    return zip.readBytes().decodeToString()
                }
                zip.closeEntry()
            }
        }
        fail("Missing zip entry: $name")
        return ""
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun firstLocalFileHeader(bytes: ByteArray): LocalFileHeader {
        assertEquals(LOCAL_FILE_HEADER_SIGNATURE, uint(0, bytes))
        val compressedSize = uint(18, bytes)
        val uncompressedSize = uint(22, bytes)
        val nameLength = ushort(26, bytes)
        val extraLength = ushort(28, bytes)
        val extraOffset = 30 + nameLength
        val extraFieldIds = buildList {
            var offset = extraOffset
            val end = extraOffset + extraLength
            while (offset + 4 <= end) {
                val id = ushort(offset, bytes)
                val size = ushort(offset + 2, bytes)
                add(id)
                offset += 4 + size
            }
        }
        return LocalFileHeader(compressedSize, uncompressedSize, extraFieldIds)
    }

    private fun zipWithIosStyleZip64LocalHeader(name: String, bytes: ByteArray): ByteArray {
        val normalZip = zipBytes(name to bytes)
        val nameLength = ushort(26, normalZip)
        val extraLength = ushort(28, normalZip)
        val extraOffset = 30 + nameLength
        val dataOffset = extraOffset + extraLength
        val zip64Extra = byteArrayOf(
            0x01, 0x00,
            0x10, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        val patched = (normalZip.copyOfRange(0, dataOffset) + zip64Extra + normalZip.copyOfRange(dataOffset, normalZip.size))
            .copyOf()
        writeUShort(patched, 4, 45)
        writeUInt(patched, 18, ZIP64_SIZE_PLACEHOLDER)
        writeUInt(patched, 22, ZIP64_SIZE_PLACEHOLDER)
        writeUShort(patched, 28, extraLength + zip64Extra.size)

        val eocdOffset = findSignature(patched, END_OF_CENTRAL_DIRECTORY_SIGNATURE)
        val centralDirectoryOffset = uint(eocdOffset + 16, patched)
        writeUInt(patched, eocdOffset + 16, centralDirectoryOffset + zip64Extra.size)
        return patched
    }

    private fun ushort(offset: Int, bytes: ByteArray): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun uint(offset: Int, bytes: ByteArray): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    private fun writeUShort(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xff).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xff).toByte()
    }

    private fun writeUInt(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value and 0xff).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xff).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xff).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun findSignature(bytes: ByteArray, signature: Long): Int {
        for (offset in bytes.size - 4 downTo 0) {
            if (uint(offset, bytes) == signature) return offset
        }
        fail("Missing zip signature: $signature")
        return -1
    }

    private data class LocalFileHeader(
        val compressedSize: Long,
        val uncompressedSize: Long,
        val extraFieldIds: List<Int>,
    )

    private companion object {
        const val LOCAL_FILE_HEADER_SIGNATURE = 0x04034b50L
        const val END_OF_CENTRAL_DIRECTORY_SIGNATURE = 0x06054b50L
        const val ZIP64_EXTRA_FIELD_ID = 0x0001
        const val ZIP64_SIZE_PLACEHOLDER = 0xffffffffL
    }
}
