package moe.antimony.hoshi.features.sync.integration

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.backup.HoshiBackupRepository
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncMetadataBlob
import moe.antimony.hoshi.features.sync.http.metadataKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Sync deletes and replaces books, so these state what must never happen to a library: production
 * engines, map exchange and hooks of several installs over real HTTP. The iOS app keeps the same
 * rules in `SyncReconcileRaceTests`.
 */
class LibraryProtectionIntegrationTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
    }

    @get:Rule val temp = TemporaryFolder()
    private val server get() = serverRule.server
    private val devices = mutableListOf<SyncDevice>()
    private val directories = mutableMapOf<String, File>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before fun reset() = server.reset()
    @After fun close() = devices.forEach(SyncDevice::close)

    private fun files(name: String): File = directories.getOrPut(name) { temp.newFolder(name) }

    private fun device(
        name: String,
        cloudCatalogue: Boolean = false,
        decorate: (HttpSyncKvTransport) -> HttpSyncKvTransport = { it },
    ): SyncDevice = SyncDevice(
        name, SyncEngine.V3, files(name), server,
        installationId = UUID.nameUUIDFromBytes(name.toByteArray()).toString(),
        decorateTransport = decorate, cloudCatalogue = cloudCatalogue,
    ).also { devices += it }

    private suspend fun remoteMetadata(syncId: String): HttpSyncMetadataBlob =
        json.decodeFromString(server.client().get(metadataKey(syncId))!!.body.toString(Charsets.UTF_8))

    @Test
    fun aBookBroughtBackByABackupSurvivesTheNextSyncAndReturnsToOtherDevices() = runBlocking {
        val phone = device("phone")
        phone.importNovel()
        phone.sync()
        val tablet = device("tablet")
        tablet.sync()
        val backup = HoshiBackupRepository(files("phone"))
        val archive = ByteArrayOutputStream().also { backup.exportBooks(it) }.toByteArray()
        phone.deleteBook(phone.books().single())
        phone.sync()
        tablet.sync()
        assertEquals("the deletion reached the tablet", 0, tablet.books().size)
        assertNotNull(remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)

        backup.restoreBooks(archive.inputStream())
        assertEquals(emptyList<String>(), phone.sync().errors)

        assertEquals(SyncCorpus.NOVEL_SYNC_ID, phone.books().single().metadata.syncId)
        assertNull(remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
        tablet.sync()
        assertEquals(SyncCorpus.NOVEL_SYNC_ID, tablet.books().single().metadata.syncId)
    }
}
