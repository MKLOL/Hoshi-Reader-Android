package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoUploadsTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val account = MutableStateFlow<String?>("A")
    private fun movie(id: String) = VideoMovie(id, "Show " + id, File(id + ".mp4"), series = null)

    @After fun cleanUp() { scope.cancel() }

    @Test fun explicitQueueDeduplicatesAndCancelsWithoutResurrectingProgress() = runBlocking<Unit> {
        val started = mutableListOf<String>()
        val finish = CompletableDeferred<Unit>()
        lateinit var late: (Float) -> Unit
        val queue = VideoUploads(scope, account) { _, movie, _, report ->
            started += movie.id
            if (movie.id == "one") {
                late = report
                report(.7f)
                report(.2f)
                awaitCancellation()
            }
            finish.await()
        }
        assertTrue(queue.add("A", movie("one"), true))
        assertFalse(queue.add("A", movie("one"), true))
        assertTrue(queue.add("A", movie("two"), true))
        assertTrue(queue.add("A", movie("three"), true))
        assertEquals(listOf("one"), started)
        assertEquals(.7f, queue.state.value.items.getValue("one").progress)
        assertNull(queue.state.value.items.getValue("two").progress)
        queue.cancel("A", "two")
        queue.cancel("A", "one")
        late(.99f)
        assertEquals(listOf("one", "three"), started)
        assertEquals(setOf("three"), queue.state.value.items.keys)
        finish.complete(Unit)
        withTimeout(2000) { queue.state.first { it.completed == 1L } }
        assertTrue(queue.state.value.items.isEmpty())
    }

    @Test fun accountSwitchForgetsQueuedWorkAndIgnoresStaleCancellationAndCallbacks() {
        lateinit var late: (Float) -> Unit
        val started = mutableListOf<String>()
        val queue = VideoUploads(scope, account) { owner, item, _, progress ->
            started += owner + item.id
            if (owner == "A") late = progress
            awaitCancellation()
        }
        queue.add("A", movie("one"), true)
        queue.add("A", movie("two"), true)
        account.value = "B"
        assertTrue(queue.state.value.items.isEmpty())
        assertFalse(queue.add("A", movie("one"), true))
        assertTrue(queue.add("B", movie("one"), true))
        queue.cancel("A", "one")
        late(.8f)
        assertEquals(0f, queue.state.value.items.getValue("one").progress)
        account.value = null
        assertTrue(queue.state.value.items.isEmpty())
        assertEquals(listOf("Aone", "Bone"), started)
    }

    @Test fun failureAllowsAnExplicitRetryAndDoesNotStrandTheNextUpload() {
        var fail = true
        val queue = VideoUploads(scope, account) { _, _, _, _ ->
            if (fail) throw IOException()
        }
        queue.add("A", movie("one"), true)
        assertEquals(R.string.video_sync_failed, queue.state.value.items.getValue("one").error)
        fail = false
        assertTrue(queue.add("A", movie("two"), true))
        assertTrue(queue.add("A", movie("one"), true))
        assertTrue(queue.state.value.items.isEmpty())
        assertEquals(2L, queue.state.value.completed)
    }

    @Test fun uploadStorageErrorsExplainWhetherTheTransferStartedAndAllowRetry() {
        val queue = VideoUploads(scope, account) { _, movie, _, _ ->
            when (movie.id) {
                "preflight" -> throw VideoUploadQuotaExceeded()
                "partial" -> throw HttpSyncException("Not enough space", 507)
                "other" -> throw HttpSyncException("Service unavailable", 503)
            }
        }
        for ((id, message) in mapOf(
            "preflight" to R.string.video_upload_quota,
            "partial" to R.string.video_upload_storage_full,
            "other" to R.string.video_sync_failed,
        )) {
            assertTrue(queue.add("A", movie(id), true))
            assertEquals(message, queue.state.value.items.getValue(id).error)
        }
        assertEquals(0L, queue.state.value.completed)
        assertTrue(queue.add("A", movie("fits"), true))
        assertEquals(1L, queue.state.value.completed)
    }

    @Test fun transportCannotStartAnUploadUnderADifferentAccount() = runBlocking<Unit> {
        val server = ContentAddressedKv(cacheIdentity = "B")
        val cache = temp.newFolder()
        val sync = VideoBookSync { VideoBookSyncStore(server, cache) }
        val error = runCatching { sync.upload("A", movie("one"), true) {} }.exceptionOrNull()
        assertTrue(error is VideoSyncNotConfigured)
        assertTrue(server.putKeys.isEmpty())
    }
}
