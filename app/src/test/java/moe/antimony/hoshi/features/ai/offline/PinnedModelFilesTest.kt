package moe.antimony.hoshi.features.ai.offline

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PinnedModelFilesTest {
    @get:Rule val temp = TemporaryFolder()

    private val good = "original pinned model".toByteArray()
    private val corrupt = ByteArray(good.size) { 42 }
    private val model = LlmModelCatalog.DEFAULT.copy(sizeBytes = good.size.toLong(), sha256 =
        MessageDigest.getInstance("SHA-256").digest(good).joinToString("") { "%02x".format(it) })

    private class Fixture(val live: File, val legacy: File, val make: () -> PinnedModelFiles)
    private fun fixture(read: suspend (File) -> String = ::modelDigest): Fixture {
        val live = File(temp.newFolder(), model.fileName)
        val legacy = File(temp.newFolder(), model.fileName)
        val receipts = temp.newFolder()
        return Fixture(live, legacy) {
            PinnedModelFiles(model, live, legacy, receipts, { file ->
                listOf(file.path, Files.getAttribute(file.toPath(), "unix:ino"),
                    Files.getAttribute(file.toPath(), "unix:ctime")).joinToString(":")
            }, read)
        }
    }

    @Test fun goodLegacyReplacesSameSizeCorruptDestination() = runBlocking {
        val f = fixture()
        f.live.writeBytes(corrupt)
        f.legacy.writeBytes(good)
        assertEquals(f.live, f.make().available())
        assertArrayEquals(good, f.live.readBytes())
        assertFalse(f.legacy.exists())
    }

    @Test fun invalidLegacyIsNeverPromotedAndCanBeReplacedWithADownload() = runBlocking {
        val f = fixture()
        f.legacy.writeBytes(corrupt)
        f.live.writeBytes(corrupt)
        val files = f.make()
        assertNull(files.available())
        assertTrue(f.legacy.exists())
        files.prepareForDownload()
        assertFalse(f.live.exists())
        assertTrue(f.legacy.exists())
        files.partial.writeBytes(corrupt)
        assertFalse(files.publish(files.partial))
        files.partial.writeBytes(good)
        assertTrue(files.publish(files.partial))
        assertEquals(f.live, f.make().available())
        assertArrayEquals(good, f.live.readBytes())
    }

    @Test fun corruptLegacyDoesNotBlockFallbackLookupDuringDownloadAndRemovalWaitsForIt() = runBlocking {
        val f = fixture()
        f.legacy.writeBytes(corrupt)
        val files = f.make()
        val access = PinnedModelAccess()
        val finish = CompletableDeferred<Unit>()
        val downloading = async(start = CoroutineStart.UNDISPATCHED) {
            access.download(files) { partial ->
                partial.writeBytes(good)
                finish.await()
            }
        }
        withTimeout(2_000) { assertNull(access.available(files)) }
        val removal = launch(start = CoroutineStart.UNDISPATCHED) { access.remove { files.remove() } }
        assertFalse(removal.isCompleted)
        assertTrue(files.partial.exists())
        finish.complete(Unit)
        assertTrue(downloading.await())
        removal.join()
        assertNull(access.available(files))
    }

    @Test fun legacyPartialCanResumeWithoutOverwritingANewerPartial() = runBlocking {
        val f = fixture()
        val old = File(f.legacy.path + ".part")
        old.writeBytes(good.copyOf(3))
        val files = f.make()
        files.prepareForDownload()
        assertArrayEquals(good.copyOf(3), files.partial.readBytes())
        old.writeBytes(good.copyOf(2))
        files.prepareForDownload()
        assertArrayEquals(good.copyOf(3), files.partial.readBytes())
    }

    @Test fun receiptsSurviveReopenAndInvalidateOnSameLengthReplacement() = runBlocking {
        var hashes = 0
        val f = fixture { file -> hashes++; modelDigest(file) }
        f.live.writeBytes(good)
        assertEquals(f.live, f.make().available())
        assertEquals(f.live, f.make().available())
        assertEquals(1, hashes)
        val replacement = File(f.live.parentFile, "replacement").apply { writeBytes(corrupt) }
        assertTrue(replacement.renameTo(f.live))
        assertNull(f.make().available())
        assertNull(f.make().available())
        assertEquals(2, hashes)
    }

    @Test fun cancelledVerificationPreservesBothInputs() = runBlocking {
        val f = fixture { throw kotlinx.coroutines.CancellationException("stopped") }
        f.legacy.writeBytes(good)
        f.live.writeBytes(corrupt)
        assertTrue(runCatching { f.make().available() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertArrayEquals(good, f.legacy.readBytes())
        assertArrayEquals(corrupt, f.live.readBytes())
    }
}
