package moe.antimony.hoshi.dictionary

import moe.sui.study.DictionaryArchiveCopy
import moe.sui.study.DictionaryReleases
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RecommendedDictionaryTransferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun byteLimitAcceptsTheExactSizeAndStopsOversizedStreams() {
        val archive = folder.newFile()
        val source = ByteArray(65537)
        DictionaryArchiveCopy.write(source.inputStream(), archive, source.size.toLong(), null)
        assertArrayEquals(source, archive.readBytes())
        assertThrows(DictionaryArchiveCopy.TooLarge::class.java) {
            DictionaryArchiveCopy.write(source.inputStream(), archive, 65536, null)
        }
        assertTrue(archive.length() <= 65536)
    }

    @Test fun validTermArchiveDoesNotNeedAReleaseList() {
        val archive = folder.newFile()
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("term_bank_1.json"))
            zip.write("[]".toByteArray())
            zip.closeEntry()
        }
        assertTrue(DictionaryReleases.ensureTerms(archive, "publisher/dict", "dict.zip",
            { error("Unexpected metadata request") }, { _, _ -> error("Unexpected download") }))
    }
}
