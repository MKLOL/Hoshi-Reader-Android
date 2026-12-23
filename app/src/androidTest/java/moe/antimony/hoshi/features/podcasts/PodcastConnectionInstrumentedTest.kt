package moe.antimony.hoshi.features.podcasts

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Podcasts tile used to ask for a setup that was complete whenever the first check had failed. */
class PodcastConnectionInstrumentedTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "podcast-connection-${UUID.randomUUID()}"
    private val folder = File(target.cacheDir, name).apply { mkdirs() }

    /** Neither the lessons nor the validated account of the installed app are touched. */
    private val context = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = folder
        override fun getNoBackupFilesDir() = folder
        override fun getSharedPreferences(preferences: String, mode: Int) = target.getSharedPreferences("$name-$preferences", mode)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settings = HttpSyncSettingsRepository(
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(folder, "sync.preferences_pb") }),
    )
    @Volatile private var answer: Pair<Int, String> = 200 to """{"enabled":true}"""
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response =
            newFixedLengthResponse(Response.Status.lookup(answer.first), "application/json", answer.second)
    }

    @After fun close() {
        runBlocking { settings.update { it.copy(bearerToken = "") } }
        server.stop()
        scope.cancel()
        target.deleteSharedPreferences("$name-${PodcastKeys.ACCESS_PREFS}")
        folder.deleteRecursively()
    }

    @Test fun retryReachesAServerThatIsBackAndARefusalIsNotCalledUnreachable() = runBlocking {
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        answer = 503 to "{}"
        val repository = PodcastRepository(context, settings, MutableStateFlow(true))
        suspend fun await(state: PodcastConnection) = withTimeout(20_000) { repository.connection.first { it == state } }
        await(PodcastConnection.NotSetUp)
        settings.update { it.copy(baseUrl = "http://127.0.0.1:${server.listeningPort}", bearerToken = "first") }
        await(PodcastConnection.Unreachable)

        answer = 200 to """{"enabled":true}"""
        repository.retry()
        await(PodcastConnection.Available)
        assertEquals(true, repository.access.value)

        // Another token, which this server does not know.
        answer = 401 to "{}"
        settings.update { it.copy(bearerToken = "second") }
        await(PodcastConnection.Refused)
        assertEquals(false, repository.access.value)
    }
}
