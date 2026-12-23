package moe.antimony.hoshi.features.sync.http

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import moe.antimony.hoshi.features.reader.CompositeReaderSettingsSyncStore
import moe.antimony.hoshi.features.reader.ReaderSettingRecord
import moe.antimony.hoshi.features.reader.ReaderSettingsRepository
import moe.antimony.hoshi.features.sasayaki.SasayakiSettingsRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A choice made while a clock was wrong must not stop the settings of every device. The iOS app
 * keeps the same rules in its `ReaderPreferencesParityTests`.
 */
class ReaderSettingsClockTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val stored = FakeKvTransport()
    private val writtenAt = mutableMapOf<String, Long>()

    /** A server whose own clock is right: it dates every write. */
    private val server = object : HttpSyncKvTransport by stored {
        override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse =
            stored.put(key, contentType, body).also { writtenAt[key] = real }

        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
            val page = stored.list(prefix, since, cursor, limit)
            return page.copy(keys = page.keys.map { it.copy(lastModified = Instant.ofEpochMilli(writtenAt.getValue(it.key)).toString()) })
        }
    }
    private val day = 86_400_000L
    private val real = Instant.parse("2026-12-20T12:00:00Z").toEpochMilli()

    @After fun close() = scope.cancel()

    /** One installation with its own clock, which a test can set. */
    private inner class Device(name: String) {
        val id: String = UUID.nameUUIDFromBytes(name.toByteArray()).toString()
        var clock = real
        private fun store(file: String) = PreferenceDataStoreFactory.create(scope = scope) { File(temp.root, "$file.preferences_pb") }
        val reader = ReaderSettingsRepository(store("$name-reader"), syncDeviceId = id, nowMillis = { clock })
        val audio = SasayakiSettingsRepository(store("$name-audio"), syncDeviceId = id, nowMillis = { clock })
        private val lane = HttpSyncReaderSettings(
            CompositeReaderSettingsSyncStore(reader, audio) { clock }, nowMillis = { clock },
        )
        val key get() = READER_SETTINGS_PREFIX + id
        suspend fun sync(): ReaderSettingsSyncResult = lane.sync(server).also { assertEquals(emptyList<ReaderSettingsSyncError>(), it.errors) }
        suspend fun fontSize() = reader.settings.first().fontSize
    }

    private fun published(key: String): Map<String, ReaderSettingRecord> =
        json.decodeFromString<HttpSyncReaderSettingsBlob>(stored.kv.getValue(key).body.toString(Charsets.UTF_8)).records

    private suspend fun seed(key: String, records: Map<String, ReaderSettingRecord>, at: Long) {
        val blob = HttpSyncReaderSettingsBlob(deviceId = key.removePrefix(READER_SETTINGS_PREFIX), records = records)
        stored.put(key, "application/json", json.encodeToString(HttpSyncReaderSettingsBlob.serializer(), blob).toByteArray())
        writtenAt[key] = at
    }

    @Test
    fun choicesFromAClockThatWasAheadDoNotStopAnyDevicesSettings() = runBlocking {
        val phone = Device("phone")
        phone.clock = real + 366 * day
        phone.reader.update { it.copy(fontSize = 30) }
        phone.audio.update { it.copy(autoPause = !it.autoPause) }
        val records = phone.reader.snapshot().records + phone.audio.snapshot().records
        assertEquals(setOf("fontSize", "sasayaki.autoPause"), records.keys)
        // As an older build published them, on a server with the right time.
        seed(phone.key, records, real)

        phone.clock = real
        val tablet = Device("tablet")
        tablet.reader.update { it.copy(lineHeight = 2.0) }
        assertTrue("another device goes on", tablet.sync().uploaded)
        assertEquals("a date that far ahead wins nothing", 22, tablet.fontSize())

        assertTrue("the device replaces its key", phone.sync().uploaded)
        assertEquals("the choice itself is kept", 30, phone.fontSize())
        for (record in published(phone.key).values) assertTrue("${record.editedAt}", record.editedAt in real - 1..real + 60_000)

        phone.clock += 1_000
        phone.reader.update { it.copy(fontSize = 24) }
        phone.sync()
        tablet.clock += 2_000
        assertTrue(tablet.sync().downloaded)
        assertEquals(24, tablet.fontSize())
        assertFalse("settled", phone.sync().uploaded)
    }

    @Test
    fun anotherDevicesFutureRecordsAreLeftOutAndItsOthersStillArrive() = runBlocking {
        val phone = Device("phone")
        val peer = READER_SETTINGS_PREFIX + UUID.nameUUIDFromBytes("peer".toByteArray())
        val peerId = peer.removePrefix(READER_SETTINGS_PREFIX)
        seed(peer, mapOf(
            "fontSize" to ReaderSettingRecord(JsonPrimitive(40), real + 366 * day, peerId),
            "mangaShowFurigana" to ReaderSettingRecord(JsonPrimitive(false), real - 20, peerId),
        ), real)
        assertTrue(phone.sync().downloaded)
        assertEquals(22, phone.fontSize())
        assertNull(phone.reader.snapshot().records["fontSize"])
        assertEquals(false, phone.reader.settings.first().mangaShowFurigana)
    }

    @Test
    fun aClockThatIsBehindDoesNotRedateChoices() = runBlocking {
        val phone = Device("phone")
        phone.reader.update { it.copy(fontSize = 30) }
        assertTrue(phone.sync().uploaded)
        val chosen = phone.reader.snapshot().records.getValue("fontSize").editedAt
        seed(phone.key, published(phone.key), real)

        phone.clock = real - 3 * day
        assertFalse(phone.sync().uploaded)
        assertEquals("the server's time shows that the date is right", chosen, phone.reader.snapshot().records.getValue("fontSize").editedAt)
        // A new choice is dated by the server's time, not three days before the last one.
        phone.reader.update { it.copy(fontSize = 26) }
        assertTrue(phone.reader.snapshot().records.getValue("fontSize").editedAt > chosen)

        // A server last written before those dates shows that they are the wrong ones.
        seed(phone.key, published(phone.key), phone.clock - 60_000)
        assertTrue(phone.sync().uploaded)
        val corrected = phone.reader.snapshot().records.getValue("fontSize")
        assertEquals(JsonPrimitive(26), corrected.value)
        assertTrue(corrected.editedAt < chosen)
    }
}
