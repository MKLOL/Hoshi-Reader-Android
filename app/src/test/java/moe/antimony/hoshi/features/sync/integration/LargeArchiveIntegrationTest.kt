package moe.antimony.hoshi.features.sync.integration

import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.features.sync.http.BOOKS_MAP_KEY
import moe.antimony.hoshi.features.sync.http.HttpSyncBookParts
import moe.antimony.hoshi.features.sync.http.HttpSyncContentType
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFileFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadKeys
import moe.antimony.hoshi.features.sync.http.HttpSyncPayloadManifest
import moe.antimony.hoshi.features.sync.http.listReaderKeys
import moe.antimony.hoshi.features.sync.http.metadataKey
import moe.antimony.hoshi.features.sync.http.payloadManifestKey
import moe.antimony.hoshi.features.sync.http.payloadZipKey
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Books above the server's size for one value, in the format the iOS app introduced. The iOS
 * counterparts are the `testLarge…` cases of its `SyncReconcileRaceTests`.
 */
class LargeArchiveIntegrationTest {
    companion object {
        @JvmField @ClassRule val serverRule = SyncTestServerRule()
        private const val PART = 1000
        private const val ID = "integration_manga"
    }

    @get:Rule val temp = TemporaryFolder()
    private val server get() = serverRule.server
    private val devices = mutableListOf<SyncDevice>()
    private val directories = mutableMapOf<String, File>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before fun reset() = server.reset()
    @After fun close() = devices.forEach(SyncDevice::close)

    /** Splits everything above one part, unless [large] says the archives fit. */
    private fun device(
        name: String,
        large: Boolean = true,
        cloudCatalogue: Boolean = false,
        decorate: (HttpSyncKvTransport) -> HttpSyncKvTransport = { it },
    ): SyncDevice = SyncDevice(
        name, SyncEngine.V3, directories.getOrPut(name) { temp.newFolder(name) }, server,
        installationId = UUID.nameUUIDFromBytes(name.toByteArray()).toString(),
        decorateTransport = decorate, cloudCatalogue = cloudCatalogue,
        parts = if (large) HttpSyncBookParts(thresholdBytes = PART.toLong(), partBytes = PART) else HttpSyncBookParts(),
    ).also { devices += it }

    /** Records the parts a device sends and fetches, and can fail either. */
    private class PartTraffic(
        private val base: HttpSyncKvTransport,
        val sent: MutableList<String> = CopyOnWriteArrayList(),
        val fetched: MutableList<String> = CopyOnWriteArrayList(),
        val beforeSend: suspend (String) -> Unit = {},
        val beforeFetch: suspend (String) -> Unit = {},
    ) : HttpSyncKvTransport by base {
        override suspend fun putFileSlice(
            key: String, contentType: String, file: File, offset: Long, length: Long, onByteProgress: ((Long, Long) -> Unit)?,
        ): HttpSyncKvWriteResponse {
            beforeSend(key)
            return base.putFileSlice(key, contentType, file, offset, length, onByteProgress).also { sent += key }
        }

        override suspend fun downloadToFile(key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?): HttpSyncKvFileFetched? {
            beforeFetch(key)
            return base.downloadToFile(key, targetFile, onByteProgress).also { fetched += key }
        }
    }

    private val splitKeys = HttpSyncPayloadKeys.split(HttpSyncContentType.Mokuro, ID)

    private suspend fun serverKeys(prefix: String): Set<String> =
        server.client().listReaderKeys(prefix).mapTo(mutableSetOf()) { it.key }

    private suspend fun manifest(key: String): HttpSyncPayloadManifest? =
        server.client().get(key)?.let { json.decodeFromString(it.body.toString(Charsets.UTF_8)) }

    private suspend fun booksMap(): Map<String, String> =
        json.decodeFromString(server.client().get(BOOKS_MAP_KEY)!!.body.toString(Charsets.UTF_8))

    private fun assertSameFiles(expected: Map<String, ByteArray>, actual: Map<String, ByteArray>) {
        assertEquals(expected.keys, actual.keys)
        for ((name, bytes) in expected) assertArrayEquals(name, bytes, actual.getValue(name))
    }

    @Test
    fun aMangaTooLargeForOneValueTravelsInPartsAndDownloadsOnlyWhenAsked() = runBlocking {
        val phone = device("phone")
        val source = phone.importManga()
        assertEquals(1, phone.sync().uploadedPayloads)
        assertEquals("books/$ID/payload.parts.v1", splitKeys.manifest)
        val manifest = manifest(splitKeys.manifest)!!
        val keys = serverKeys("books/$ID/")
        assertTrue("$keys", splitKeys.manifest in keys && payloadManifestKey(ID) !in keys && payloadZipKey(ID) !in keys)
        val prefix = "book-parts/v1/$ID/${manifest.sha256.removePrefix("sha256:")}/"
        val count = ((manifest.sizeBytes + PART - 1) / PART).toInt()
        assertTrue(count > 2)
        assertEquals((0 until count).mapTo(mutableSetOf()) { "$prefix$it.part" }, serverKeys("book-parts/v1/$ID/"))

        lateinit var traffic: PartTraffic
        val tablet = device("tablet", cloudCatalogue = true) { base -> PartTraffic(base).also { traffic = it } }
        assertEquals(emptyList<String>(), tablet.sync().errors)
        val listed = tablet.cloudBooks!!.records().single()
        assertEquals(manifest.sizeBytes, listed.sizeBytes)
        assertNotNull("the cover comes from its own key", listed.coverFile)
        assertEquals(0, tablet.books().size)
        assertEquals(emptyList<String>(), traffic.fetched)

        tablet.cloudBooks!!.requestDownload(ID)
        val outcome = tablet.sync()
        assertEquals(emptyList<String>(), outcome.errors)
        assertEquals(1, outcome.downloadedPayloads)
        assertEquals((0 until count).map { "$prefix$it.part" }, traffic.fetched)
        assertSameFiles(phone.payloadFiles(source), tablet.payloadFiles(tablet.book(ID).root))

        for (device in listOf(phone, tablet)) {
            val steady = device.sync()
            assertEquals(emptyList<String>(), steady.errors)
            assertEquals(0, steady.transferredPayloads)
        }
        assertTrue(ID in booksMap())
    }

    @Test
    fun anInterruptedUploadPublishesNothingAndGoesOnWhereItStopped() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        var failing = true
        val phone = device("phone") { base ->
            PartTraffic(base, sent = sent, beforeSend = { if (failing && sent.size == 2) throw HttpSyncException("Network error.") })
        }
        phone.importManga()
        assertEquals(1, phone.sync().errors.size)
        assertEquals(2, sent.size)
        assertNull(manifest(splitKeys.manifest))

        // Time passes: the archive is packed again and must come out the same.
        Thread.sleep(2_100)
        failing = false
        assertEquals(emptyList<String>(), phone.sync().errors)
        assertEquals("it is the same archive", 1, sent.map { it.substringBeforeLast('/') }.toSet().size)
        assertEquals("no part is sent twice", sent.toSet().size, sent.size)
        assertEquals(sent.toSet(), serverKeys("book-parts/v1/$ID/"))
        assertNotNull(manifest(splitKeys.manifest))
    }

    @Test
    fun aDownloadGoesOnAfterItsLastWholePartAndNeverInstallsAWrongOne() = runBlocking {
        val phone = device("phone")
        val source = phone.importManga()
        phone.sync()
        val prefix = "book-parts/v1/$ID/${manifest(splitKeys.manifest)!!.sha256.removePrefix("sha256:")}/"
        val good = server.client().get("${prefix}2.part")!!.body

        val fetched = CopyOnWriteArrayList<String>()
        val tablet = device("tablet") { base -> PartTraffic(base, fetched = fetched) }
        server.client().delete("${prefix}2.part")
        val missing = tablet.sync()
        assertEquals(1, missing.errors.size)
        assertEquals("said in the app's language", 1, tablet.lastResult!!.localizedErrors.size)
        assertEquals(0, tablet.books().size)

        for (bad in listOf(good.copyOf(good.size - 1), ByteArray(good.size))) {
            server.client().put("${prefix}2.part", "application/octet-stream", bad)
            assertEquals(1, tablet.sync().errors.size)
            assertEquals(0, tablet.books().size)
        }
        // The last attempt assembled a whole archive with one wrong part: it starts over.
        fetched.clear()
        server.client().put("${prefix}2.part", "application/octet-stream", good)
        assertEquals(emptyList<String>(), tablet.sync().errors)
        assertSameFiles(phone.payloadFiles(source), tablet.payloadFiles(tablet.book(ID).root))
        assertEquals("${prefix}0.part", fetched.first())

        // A dropped connection keeps the parts before it.
        var drop = true
        val laptopFetched = CopyOnWriteArrayList<String>()
        val laptop = device("laptop") { base ->
            PartTraffic(base, fetched = laptopFetched, beforeFetch = { if (drop && it.endsWith("/2.part")) throw HttpSyncException("Network error.") })
        }
        assertEquals(1, laptop.sync().errors.size)
        assertEquals("two whole parts are here", 2, laptopFetched.size)
        drop = false
        assertEquals(emptyList<String>(), laptop.sync().errors)
        assertEquals("every part once", laptopFetched.toSet().size, laptopFetched.size)
        assertSameFiles(phone.payloadFiles(source), laptop.payloadFiles(laptop.book(ID).root))
    }

    @Test
    fun anEditionPublishedElsewhereDuringTheUploadIsNotReplaced() = runBlocking {
        val other = device("other", large = false)
        other.importManga(pageCount = 2)
        var publish: suspend () -> Unit = { other.sync() }
        val phone = device("phone") { base -> PartTraffic(base, beforeSend = { publish(); publish = {} }) }
        phone.importManga()
        assertEquals(1, phone.sync().errors.size)
        assertNull("no second manifest", manifest(splitKeys.manifest))
        assertNotNull(manifest(payloadManifestKey(ID)))
    }

    @Test
    fun aReplacementOfAnotherStorageFormatIsRefusedWithoutPackingItAgain() = runBlocking {
        val small = device("phone", large = false)
        small.importManga()
        small.sync()
        val published = manifest(payloadManifestKey(ID))
        small.close()

        val sent = CopyOnWriteArrayList<String>()
        val phone = device("phone") { base -> PartTraffic(base, sent = sent) }
        val book = phone.book(ID)
        book.root.resolve("images/0001.jpg").writeBytes(ByteArray(5000) { it.toByte() })
        phone.codec.refreshPayloadContentSha(book.root)
        phone.codec.markPayloadContentDirty(book.root)

        repeat(2) { assertEquals(1, phone.sync().errors.size) }
        assertEquals(emptyList<String>(), sent)
        assertEquals(published, manifest(payloadManifestKey(ID)))
        assertNull(manifest(splitKeys.manifest))
        val refusals = phone.repo.booksDirectory.resolve(".http_sync_refused_uploads.json")
        val refusedAt = refusals.readText()
        phone.sync()
        assertEquals("the third pass did not try again", refusedAt, refusals.readText())
        assertTrue("the user's file stays", phone.codec.hasPayloadContentDirty(book.root))
    }

    @Test
    fun anArchiveTheServerRefusesIsSentOnceAndEverythingElseSyncs() = runBlocking {
        val uploads = CopyOnWriteArrayList<String>()
        val phone = device("phone", large = false) { base ->
            object : HttpSyncKvTransport by base {
                override suspend fun putFile(key: String, contentType: String, file: File, onByteProgress: ((Long, Long) -> Unit)?): HttpSyncKvWriteResponse {
                    uploads += key
                    if (key == payloadZipKey(ID)) throw HttpSyncException("Body too large (HTTP 413).", 413)
                    return base.putFile(key, contentType, file, onByteProgress)
                }
            }
        }
        phone.importManga()
        phone.importNovel()
        repeat(3) {
            assertEquals("still reported", 1, phone.sync().errors.size)
        }
        assertEquals(1, uploads.count { it == payloadZipKey(ID) })
        assertNull(manifest(payloadManifestKey(ID)))
        assertNull("the shared map does not claim a book the server does not have", server.client().get(BOOKS_MAP_KEY))
        assertEquals("the other book is there", 1, uploads.count { it != payloadZipKey(ID) })

        // Another file is another try.
        val root = phone.book(ID).root
        root.resolve("images/0003.jpg").writeText("smaller")
        phone.codec.refreshPayloadContentSha(root)
        phone.codec.markPayloadContentDirty(root)
        phone.sync()
        assertEquals(2, uploads.count { it == payloadZipKey(ID) })
    }

    @Test
    fun twoArchiveVersionsOfOneBookAreReportedAndNeitherIsInstalled() = runBlocking {
        val phone = device("phone", large = false)
        phone.importManga()
        phone.sync()
        val body = server.client().get(payloadManifestKey(ID))!!.body
        server.client().put(splitKeys.manifest, "application/json", body)
        val tablet = device("tablet")
        val outcome = tablet.sync()
        assertTrue("${outcome.errors}", outcome.errors.any { "Conflicting archive versions" in it })
        assertEquals(0, tablet.books().size)
    }

    /** What an iPhone's upload looks like to this device, down to the shared map. */
    @Test
    fun aBookStoredInPartsStaysInTheSharedMapOfADeviceThatOnlyListsIt() = runBlocking {
        val phone = device("phone", cloudCatalogue = true)
        phone.importNovel()
        phone.sync()
        val client = server.client()
        val hash = "sha256:${"b".repeat(64)}"
        client.put(metadataKey("big_manga"), "application/json",
            """{"title":"Big Manga","contentType":"mokuro","importedAt":"2026-12-20T00:00:00.000Z"}""".toByteArray())
        client.put("books/big_manga/payload.parts.v1", "application/json",
            """{"sha256":"sha256:${"a".repeat(64)}","sizeBytes":1000000000,"originalName":"Big Manga","format":"mokuro","contentSha256":"$hash"}""".toByteArray())
        client.put(BOOKS_MAP_KEY, "application/json", json.encodeToString(booksMap() + ("big_manga" to hash)).toByteArray())

        assertEquals(emptyList<String>(), phone.sync().errors)
        assertEquals(hash, booksMap()["big_manga"])
        assertEquals("Big Manga", phone.cloudBooks!!.records().single().title)
    }

    private fun fullPasses(): Int = server.requests().count { it.method == "GET" && "prefix=books%2F" in it.path && "cursor" !in it.path }

    /**
     * What builds up to 1.2.6 leave behind: they pass over the parts manifest, end their full pass
     * without an error, remember every key they saw as handled and publish the map without the book.
     */
    private suspend fun SyncDevice.lastSyncedByAnOlderVersion() {
        val map = server.client().put(BOOKS_MAP_KEY, "application/json", json.encodeToString(booksMap() - ID).toByteArray())
        val cache = repo.booksDirectory.resolve(".http_sync_exchange_cache.json")
        val state = json.parseToJsonElement(cache.readText()).jsonObject.toMutableMap()
        state["booksEtag"] = JsonPrimitive(map.etag)
        state["books"] = JsonObject(state.getValue("books").jsonObject - ID)
        state["legacyEtags"] = JsonObject(server.client().listReaderKeys("books/").associate { it.key to JsonPrimitive(it.etag) })
        state -= "unavailableBooks"
        cache.writeText(JsonObject(state).toString())
    }

    @Test
    fun aBookInPartsUploadedBeforeTheUpdateIsFoundByTheFirstSyncAfterIt() = runBlocking {
        val before = device("tablet", cloudCatalogue = true)
        before.importNovel()
        assertEquals(emptyList<String>(), before.sync().errors)
        val phone = device("phone")
        phone.importManga()
        assertEquals(emptyList<String>(), phone.sync().errors)
        before.lastSyncedByAnOlderVersion()

        val tablet = device("tablet", cloudCatalogue = true)
        assertEquals(emptyList<String>(), tablet.sync().errors)
        assertEquals("The result names it instead of nothing to sync", 1, tablet.lastResult!!.newCloudBooks)
        assertEquals(ID, tablet.cloudBooks!!.records().single().syncId)
        phone.sync()
        assertTrue("The device that has it puts it back into the shared map", ID in booksMap())

        // Once is enough, also after another start.
        tablet.sync()
        server.clearRequests()
        assertEquals(emptyList<String>(), device("tablet", cloudCatalogue = true).sync().errors)
        assertEquals(0, fullPasses())
    }

    @Test
    fun theFirstSyncAfterTheUpdateNeedsNoFullPassWithoutSuchABook() = runBlocking {
        val before = device("tablet", large = false)
        before.importNovel()
        before.importManga()
        assertEquals(emptyList<String>(), before.sync().errors)
        val cache = before.repo.booksDirectory.resolve(".http_sync_exchange_cache.json")
        val etags = json.parseToJsonElement(cache.readText()).jsonObject.getValue("legacyEtags").jsonObject
        assertEquals("What 1.2.6 stored is what this version stores", server.etags().filterKeys(etags::containsKey),
            etags.mapValues { it.value.jsonPrimitive.content })

        server.clearRequests()
        val after = device("tablet", large = false).sync()
        assertEquals(emptyList<String>(), after.errors)
        assertEquals(0, fullPasses())
        assertFalse("${server.requests()}", server.requests().any { it.method == "PUT" })
    }

    @Test
    fun theUploadOfABookInPartsEndsWithTheSharedMap() = runBlocking {
        val phone = device("phone")
        phone.importManga()
        assertEquals(emptyList<String>(), phone.sync().errors)
        assertTrue(ID in booksMap())
        server.clearRequests()
        phone.sync()
        assertEquals("Its own manifest is no news", 0, fullPasses())
    }

    @Test
    fun aBookWhoseArchiveIsNotUploadedYetIsKeptInTheMapAndCounted() = runBlocking {
        val tablet = device("tablet")
        tablet.importNovel()
        tablet.sync()
        val client = server.client()
        val hash = "sha256:${"c".repeat(64)}"
        client.put(metadataKey("elsewhere"), "application/json",
            """{"title":"Elsewhere","contentType":"epub","importedAt":"2026-12-20T00:00:00.000Z"}""".toByteArray())
        client.put(BOOKS_MAP_KEY, "application/json", json.encodeToString(booksMap() + ("elsewhere" to hash)).toByteArray())

        repeat(2) {
            assertEquals(emptyList<String>(), tablet.sync().errors)
            assertEquals(setOf("elsewhere"), tablet.lastResult!!.unavailableBooks)
            assertEquals(hash, booksMap()["elsewhere"])
        }
        // Known and unchanged, it does not start a full pass on every poll.
        server.clearRequests()
        tablet.poll()
        assertFalse("${server.requests()}", server.requests().any { it.method == "PUT" })

        client.put(metadataKey("elsewhere"), "application/json",
            """{"title":"Elsewhere","contentType":"epub","deletedAt":"2026-12-21T00:00:00.000Z"}""".toByteArray())
        tablet.sync()
        assertEquals("a deleted book leaves the map", setOf(SyncCorpus.NOVEL_SYNC_ID), booksMap().keys)
        assertEquals(emptySet<String>(), tablet.lastResult!!.unavailableBooks)
    }
}
