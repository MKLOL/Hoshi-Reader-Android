package moe.antimony.hoshi.features.video

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoContentEndTest {
    @get:Rule val temp = TemporaryFolder()

    private fun clip(name: String) = checkNotNull(javaClass.getResourceAsStream("/video/$name")).readBytes()
    private fun file(bytes: ByteArray): File = temp.newFile().apply { writeBytes(bytes) }

    @Test fun aCutMatroskaFileIsNotWhole() {
        val whole = clip("ten-bit.mkv")
        assertTrue(isWholeFile(file(whole)))
        assertFalse(isWholeFile(file(whole.copyOf(whole.size - 1))))
        assertFalse(isWholeFile(file(clip("damaged.mkv"))))
        assertFalse("Written without a size", isWholeFile(file(clip("no-index.mkv"))))
    }

    @Test fun aCutMp4FileIsNotWhole() {
        fun boxes(vararg sizes: Pair<String, Int>, wide: Boolean = false) = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).run {
                for ((type, body) in sizes) {
                    val large = wide && type == "mdat"
                    writeInt(if (large) 1 else body + 8)
                    writeBytes(type)
                    if (large) writeLong(body + 16L)
                    write(ByteArray(body))
                }
            }
        }.toByteArray()
        for (wide in listOf(false, true)) {
            val whole = boxes("ftyp" to 16, "moov" to 300, "mdat" to 5_000, wide = wide)
            assertTrue(isWholeFile(file(whole)))
            assertFalse(isWholeFile(file(whole.copyOf(3_000))))
        }
    }

    @Test fun otherFilesCannotTell() {
        assertFalse(isWholeFile(file(ByteArray(0))))
        assertFalse(isWholeFile(file(ByteArray(64))))
        assertFalse(isWholeFile(file(clip("wide.wmv"))))
        assertFalse(isWholeFile(File(temp.root, "missing.mkv")))
    }
}
