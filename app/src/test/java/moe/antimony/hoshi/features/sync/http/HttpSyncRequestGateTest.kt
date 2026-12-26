package moe.antimony.hoshi.features.sync.http

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.video.CloudVideo
import moe.antimony.hoshi.features.video.VIDEO_PROGRESS_PREFIX
import moe.antimony.hoshi.features.video.VideoBookSyncStore
import moe.antimony.hoshi.features.video.VideoProgress
import moe.antimony.hoshi.features.video.VideoProgressSync
import moe.antimony.hoshi.features.video.VideoRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpSyncRequestGateTest {
    @get:Rule val temp = TemporaryFolder()
    private var clock = 1_000_000L
    private val waits = mutableListOf<Long>()
    private fun gate(interval: Long) = HttpSyncRequestGate(interval, { synchronized(this) { clock } }) {
        synchronized(this) { waits += it; clock += it }
    }

    @Test fun burstsPassAtOnceButNoMinuteExceedsTheServersLimit() = runBlocking {
        val gate = gate(150)
        val sent = List(2_000) { gate.await(); clock }
        assertEquals("An opening video or page turn does not wait", sent.first(), sent[59])
        for (start in sent.indices) {
            val minute = sent.drop(start).takeWhile { it < sent[start] + 60_000 }.size
            assertTrue("$minute requests in a minute", minute <= 460)
        }
        clock += 60_000
        waits.clear()
        repeat(60) { gate.await() }
        assertTrue("A pause restores the burst", waits.isEmpty())
    }

    @Test fun oneRefusalHoldsBackEveryRequest() = runBlocking {
        val gate = gate(0)
        gate.await()
        gate.block(7_000)
        gate.block(2_000)
        gate.await()
        assertEquals(listOf(7_000L), waits)
        gate.await()
        assertEquals(1, waits.size)
    }

    /** Like production: a fixed number of requests in each minute, then 429 with Retry-After. */
    private inner class LimitedServer(private val limit: Int, private val retryAfter: String?) : AutoCloseable {
        val values = sortedMapOf<String, ByteArray>()
        var refused = 0
        private var window = clock / 60_000
        private var used = 0
        private val pool = Executors.newFixedThreadPool(8)
        private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = pool
            createContext("/") { call ->
                call.requestBody.readBytes()
                val allowed = synchronized(this@HttpSyncRequestGateTest) {
                    if (clock / 60_000 != window) { window = clock / 60_000; used = 0 }
                    (++used <= limit).also { if (!it) refused++ }
                }
                val path = call.requestURI.path.removePrefix("/v1/kv").removePrefix("/")
                val body = when {
                    !allowed -> """{"error":"slow down"}""".encodeToByteArray()
                    path.isEmpty() -> list(call.requestURI.query.orEmpty())
                    else -> values[path] ?: ByteArray(0)
                }
                if (!allowed && retryAfter != null) call.responseHeaders.add("Retry-After", retryAfter)
                call.sendResponseHeaders(if (allowed) 200 else 429, body.size.toLong())
                call.responseBody.use { it.write(body) }
            }
            start()
        }
        val url = "http://127.0.0.1:${http.address.port}"

        private fun list(query: String): ByteArray {
            val options = query.split('&').associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val size = options.getValue("limit").toInt()
            val found = values.keys.filter { it.startsWith(options["prefix"].orEmpty()) && it > options["cursor"].orEmpty() }
            val page = found.take(size)
            // The KV service returns null on the last page, including a full final page.
            val truncated = page.size < found.size
            return Json.encodeToString(HttpSyncKvList(page.map {
                HttpSyncKvKeyMeta(it, "2026-12-22T00:00:00Z", "etag-$it", values.getValue(it).size.toLong(), "application/json")
            }, truncated, page.lastOrNull()?.takeIf { truncated })).encodeToByteArray()
        }

        override fun close() { http.stop(0); pool.shutdownNow() }
    }

    @Test fun largeLibraryLoadsCompletelyWithItsHistoryWhileTheServerLimitsRequests() = runBlocking {
        val now = 1_798_000_000_000L
        LimitedServer(limit = 200, retryAfter = "60").use { server ->
            fun id(number: Int) = number.toString().padStart(64, '0')
            for (number in 1..300) {
                val hash = "a".repeat(64)
                val entry = CloudVideo(id(number), "Show e$number", 5, "mkv", hash, hash, hash, show = "Show", season = 1, episode = number)
                server.values[entry.key] = Json.encodeToString(CloudVideo.serializer(), entry).encodeToByteArray()
                for (device in listOf("a", "b")) server.values["$VIDEO_PROGRESS_PREFIX${entry.id}/${device.repeat(32)}.json"] =
                    Json.encodeToString(VideoProgress(1_400_000, 1_400_000, now - number)).encodeToByteArray()
            }
            val client = HttpSyncKvClient(server.url, "t", gate = gate(0))
            val entries = VideoBookSyncStore(client, temp.newFolder()).list()
            assertEquals(300, entries.size)
            val watched = VideoProgressSync(VideoRepository(File(temp.root, "library")), { now }) { client }.catalogue(entries)
            assertEquals("No read that was refused may look like an unwatched episode", 300, watched.count { it.positionMs > 0 })
            assertTrue(server.refused > 0)
            assertTrue("Every wait is the one the server asked for: $waits", waits.all { it in 1..60_000 })
        }
    }

    @Test fun missingRetryAfterWaitsLongerEachTimeAndAPersistentLimitStillFails() = runBlocking {
        LimitedServer(limit = 0, retryAfter = null).use { server ->
            val client = HttpSyncKvClient(server.url, "t", gate = gate(0))
            val failure = runCatching { client.getBounded("videos/v1/index/x", 10) }.exceptionOrNull()
            assertEquals(429, (failure as HttpSyncException).httpCode)
            assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L), waits)
        }
    }

    @Test fun largeTransferDoesNotHoldBackBookmarksOrPositions() = runBlocking {
        val arrived = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.executor = pool
        http.createContext("/") { call ->
            call.requestBody.readBytes()
            if (call.requestURI.path.endsWith("/0.part")) { arrived.countDown(); finish.await() }
            val reply = """{"key":"k","lastModified":"now","etag":"e","size":1,"contentType":"c"}"""
            call.sendResponseHeaders(200, reply.length.toLong())
            call.responseBody.use { it.write(reply.encodeToByteArray()) }
        }
        http.start()
        try {
            val client = HttpSyncKvClient("http://127.0.0.1:${http.address.port}", "t", gate = gate(150))
            val file = temp.newFile().apply { writeText("a very large book") }
            val transfer = async(Dispatchers.IO) { client.putFileSlice("book-parts/v1/a/b/0.part", "x", file, 2, 4) }
            assertTrue(arrived.await(10, TimeUnit.SECONDS))
            withTimeout(10_000) { repeat(20) { client.put("sync/maps/bookmarks/$it.json", "application/json", byteArrayOf(1)) } }
            assertTrue(transfer.isActive)
            assertTrue("The gate counts requests, not their duration", waits.isEmpty())
            finish.countDown()
            transfer.await()
            Unit
        } finally {
            finish.countDown()
            http.stop(0)
            pool.shutdownNow()
        }
    }

    @Test fun writesAndEveryUploadedPartAreRepeatedWithTheSameBytes() = runBlocking {
        val bodies = mutableListOf<Pair<String, String>>()
        val refusals = mutableSetOf<String>()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.createContext("/") { call ->
            val name = call.requestURI.path.substringAfter("/v1/")
            val body = call.requestBody.readBytes().decodeToString()
            val refuse = refusals.add(name)
            if (!refuse) bodies += name to body
            val reply = if (refuse) "{}" else """{"uploadId":"u","key":"k","lastModified":"now","etag":"e","size":1,"contentType":"c"}"""
            if (refuse) call.responseHeaders.add("Retry-After", "3")
            call.sendResponseHeaders(if (refuse) 429 else 200, reply.length.toLong())
            call.responseBody.use { it.write(reply.encodeToByteArray()) }
        }
        http.start()
        try {
            val client = HttpSyncKvClient("http://127.0.0.1:${http.address.port}", "t",
                multipartPartSizeBytes = 4, multipartThresholdBytes = 4, gate = gate(0))
            client.put("small", "text/plain", "value".encodeToByteArray())
            client.putFile("large", "text/plain", temp.newFile().apply { writeText("abcdefghij") })
            assertEquals("value", bodies.first().second)
            assertEquals(listOf("abcd", "efgh", "ij"), bodies.filter { it.second in setOf("abcd", "efgh", "ij") }.map { it.second })
            assertTrue(waits.isNotEmpty() && waits.all { it == 3_000L })
        } finally {
            http.stop(0)
        }
    }
}
