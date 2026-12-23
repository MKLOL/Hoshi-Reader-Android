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

    @Test
    fun aBookDeletedWithoutAnAccountStaysInTheAccountConnectedLater() = runBlocking {
        val tablet = device("tablet")
        tablet.importNovel()
        tablet.sync()
        // The phone has its own copy and no sync token; the user deletes it to free space.
        val phone = device("phone").apply { connected = false }
        phone.importNovel()
        phone.deleteBook(phone.books().single())
        assertEquals(emptySet<String>(), phone.stagedDeletions())

        phone.connected = true
        assertEquals(emptyList<String>(), phone.sync().errors)
        tablet.sync()

        assertNull(remoteMetadata(SyncCorpus.NOVEL_SYNC_ID).deletedAt)
        assertEquals("the tablet keeps its book", 1, tablet.books().size)
        assertEquals("the phone gets the account's copy", 1, phone.books().size)
    }

    @Test
    fun aDeletionStaysWithTheAccountItWasMadeIn() = runBlocking {
        SyncTestServer.start().use { other ->
            val owner = device("owner")
            owner.importNovel()
            owner.sync()
            val phone = device("phone")
            phone.sync()
            val id = SyncCorpus.NOVEL_SYNC_ID
            val elsewhere = SyncDevice("other-owner", SyncEngine.V3, files("other-owner"), other).also { devices += it }
            elsewhere.importNovel()
            elsewhere.sync()

            // Deleted while the first account cannot be reached; then the second one is entered.
            phone.repo.deleteBookOffline(phone)
            val switched = SyncDevice("phone", SyncEngine.V3, files("phone"), other).also { devices += it }
            assertEquals(emptyList<String>(), switched.sync().errors)

            val blob = other.client().get(metadataKey(id))!!.body.toString(Charsets.UTF_8)
            assertNull("another account keeps its copy", json.decodeFromString<HttpSyncMetadataBlob>(blob).deletedAt)
            assertEquals("it still waits for its own account", setOf(id), switched.stagedDeletions(phone.settings.account))
            switched.books().forEach { switched.repo.deleteBook(it.root) }

            assertEquals(emptyList<String>(), phone.sync().errors)
            assertNotNull(remoteMetadata(id).deletedAt)
            assertEquals(emptySet<String>(), phone.stagedDeletions())
        }
    }

    /** Builds up to 1.2.5 staged deletions in one list for whichever account came next. */
    @Test
    fun deletionsStagedByAnOlderBuildAreNeverPublished() = runBlocking {
        val tablet = device("tablet")
        tablet.importNovel()
        tablet.sync()
        val phone = device("phone")
        phone.repo.booksDirectory.mkdirs()
        phone.repo.booksDirectory.resolve(".http_sync_deleted_books.json").writeText(
            """{"${SyncCorpus.NOVEL_SYNC_ID}":{"title":"${SyncCorpus.NOVEL_TITLE}","contentType":"epub","deletedAt":"${Instant.now()}"}}""",
        )
        assertEquals(emptyList<String>(), phone.sync().errors)
        tablet.sync()
        assertEquals(1, tablet.books().size)
        assertEquals(1, phone.books().size)
        // The old list does not get in the way of a new deletion.
        phone.deleteBook(phone.books().single())
        phone.sync()
        tablet.sync()
        assertEquals("a deletion made now is one", 0, tablet.books().size)
    }

    /** The staged record alone, as when the immediate push finds no network. */
    private suspend fun moe.antimony.hoshi.epub.BookRepository.deleteBookOffline(device: SyncDevice) {
        val entry = device.books().single()
        device.autoPush.stageBookDeletion(entry.metadata.syncId!!, entry.metadata.title!!, moe.antimony.hoshi.features.sync.http.HttpSyncContentType.Epub)
        deleteBook(entry.root)
    }
}
