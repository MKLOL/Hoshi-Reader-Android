package moe.antimony.hoshi.features.sync.integration

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sync.http.HttpSyncBookParts
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.antimony.hoshi.features.sync.http.listReaderKeys
import moe.antimony.hoshi.features.sync.http.payloadManifestKey
import moe.antimony.hoshi.features.sync.http.payloadZipKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A rate limit passes by itself. A size limit does not. The two must never be taken for each other. */
class RateLimitIntegrationTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
        private const val ID = "integration_manga"
    }

    @get:Rule val temp = TemporaryFolder()
    private val server get() = serverRule.server
    private val devices = mutableListOf<SyncDevice>()

    @Before fun reset() = server.reset()
    @After fun close() = devices.forEach(SyncDevice::close)

    private fun device(parts: HttpSyncBookParts, decorate: (HttpSyncKvTransport) -> HttpSyncKvTransport = { it }) = SyncDevice(
        "phone", SyncEngine.V3, temp.newFolder(), server, installationId = UUID.nameUUIDFromBytes("phone".toByteArray()).toString(),
        decorateTransport = decorate, parts = parts,
    ).also { devices += it }

    private fun SyncDevice.refusals() = repo.booksDirectory.resolve(".http_sync_refused_uploads.json")
    private fun puts(path: String) = server.requests().filter { it.method == "PUT" && path in it.path }

    @Test
    fun rateLimitInTheMiddleOfABookSentInPartsWaitsAndContinues() = runBlocking {
        var sent = 0
        val phone = device(HttpSyncBookParts(thresholdBytes = 1000, partBytes = 1000)) { base ->
            object : HttpSyncKvTransport by base {
                override suspend fun putFileSlice(
                    key: String, contentType: String, file: File, offset: Long, length: Long, onByteProgress: ((Long, Long) -> Unit)?,
                ): HttpSyncKvWriteResponse {
                    if (++sent == 3) server.failNext("/v1/kv/$key", 429, method = "PUT")
                    return base.putFileSlice(key, contentType, file, offset, length, onByteProgress)
                }
            }
        }
        phone.importManga()
        val started = System.nanoTime()
        val outcome = phone.sync()
        assertEquals(emptyList<String>(), outcome.errors)
        assertEquals(1, outcome.uploadedPayloads)
        assertTrue("It waited", System.nanoTime() - started >= 2_000_000_000)
        val parts = server.client().listReaderKeys("book-parts/v1/$ID/")
        assertEquals(sent, parts.size)
        assertEquals("Only the refused part is sent twice", parts.size + 1, puts("/book-parts/").size)
        assertNotNull(server.client().get("books/$ID/payload.parts.v1"))
        assertFalse("Nothing was refused for good", phone.refusals().exists())
    }

    @Test
    fun sizeLimitIsRememberedAndNotRepeatedLikeARateLimit() = runBlocking {
        val phone = device(HttpSyncBookParts())
        phone.importManga()
        server.failNext("/v1/kv/${payloadZipKey(ID)}", 413, count = 20, method = "PUT")
        repeat(3) { assertEquals(1, phone.sync().errors.size) }
        assertEquals(1, puts(payloadZipKey(ID)).size)
        assertTrue(phone.refusals().exists())
    }

    @Test
    fun rateLimitThatOutlastsEveryRetryIsAnOrdinaryFailure() = runBlocking {
        var limited = true
        val phone = device(HttpSyncBookParts()) { base ->
            object : HttpSyncKvTransport by base {
                override suspend fun putFile(key: String, contentType: String, file: File, onByteProgress: ((Long, Long) -> Unit)?) =
                    if (limited && key == payloadZipKey(ID)) throw HttpSyncException("Too many requests (HTTP 429).", 429)
                    else base.putFile(key, contentType, file, onByteProgress)
            }
        }
        phone.importManga()
        assertEquals(1, phone.sync().errors.size)
        assertFalse(phone.refusals().exists())
        limited = false
        assertEquals(emptyList<String>(), phone.sync().errors)
        assertNotNull(server.client().get(payloadManifestKey(ID)))
    }
}
