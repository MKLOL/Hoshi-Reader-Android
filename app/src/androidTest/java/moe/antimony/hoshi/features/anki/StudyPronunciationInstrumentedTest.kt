package moe.antimony.hoshi.features.anki

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StudyPronunciationInstrumentedTest {
    @Test fun stalledOnlineProviderStillLeavesTimeForLocalPronunciation() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = app.cacheDir.resolve("speech-test-" + UUID.randomUUID()).apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = folder }
        val remote = object : HttpSyncKvTransport {
            override val cacheIdentity = "test"
            override suspend fun get(key: String): HttpSyncKvFetched? = throw IOException("offline")
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = error("No listing")
            override suspend fun put(key: String, contentType: String, body: ByteArray) = error("No write")
            override suspend fun delete(key: String) = error("No deletion")
        }
        val release = CountDownLatch(1)
        val lookups = AtomicInteger()
        val synthesized = AtomicInteger()
        val repo = AnkiRepository(
            context, AnkiDroidBackendAdapter(AndroidAnkiContentApi(context)),
            object : AnkiSettingsRepository {
                override val settings = MutableStateFlow(AnkiSettings())
                override suspend fun update(transform: (AnkiSettings) -> AnkiSettings) = error("No changes")
            },
            studyClient = { remote }, networkPresent = { true }, requestStudyFlush = {},
            loadAudioSettings = { AudioSettings() },
            findWordAudio = { _, _, _ ->
                lookups.incrementAndGet()
                release.await(5, TimeUnit.SECONDS)
                null
            },
            synthesizeWord = { reading ->
                assertEquals("はし", reading)
                synthesized.incrementAndGet()
                // One second of silent PCM for the normal AAC encoder. No TTS engine or playback.
                ByteBuffer.allocate(44 + 176400).order(ByteOrder.LITTLE_ENDIAN)
                    .put("RIFF".toByteArray()).putInt(176436).put("WAVEfmt ".toByteArray()).putInt(16)
                    .putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
                    .put("data".toByteArray()).putInt(176400).array()
            },
        )
        try {
            var receipt: Pair<Boolean, Boolean>? = null
            withTimeout(5000L) {
                repo.mineEntry("""{"expression":"橋","reading":"はし","matched":"橋"}""",
                    AnkiMiningContext("橋"), emptyList(), emptyList(), expectedAccount = remote.cacheIdentity,
                    batchReceipt = { uploaded, missing -> receipt = uploaded to missing })
            }
            assertEquals(1, lookups.get())
            assertEquals(1, synthesized.get())
            assertEquals(false to false, receipt)
            val stored = JSONObject(folder.walk().single { it.extension == "pending" }.readText())
            val attachment = stored.getJSONArray("media").getJSONObject(0)
            assertTrue(attachment.getString("data").isNotBlank())
            assertTrue(stored.getJSONObject("fields").getString("ExpressionAudio").contains(attachment.getString("name")))
        } finally {
            release.countDown()
            folder.deleteRecursively()
        }
    }
}
