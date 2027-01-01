package moe.antimony.hoshi.features.report

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings
import moe.antimony.hoshi.navigation.AppRoute
import moe.antimony.hoshi.navigation.SettingsDetailSection
import moe.antimony.hoshi.navigation.allowsReportCapture
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class BugReportTest {
    private val settings = HttpSyncSettings(bearerToken = "fixture")
    private val draft = BugReport(version = "1.2 (3)", device = "Phone · Android 15", attachLogs = false)

    @Test fun recentEventsAreBoundedFrozenAndNeverMakeAnEmptyReportSendable() {
        var time = 0L
        val log = SupportLog { time }
        log.record(SupportEvent.SYNC_STARTED)
        time = 901_000_000_000L
        log.record(SupportEvent.VIDEO_FALLBACK)
        time += 2_000_000_000L
        val report = BugReport("version", "device", snapshot = log.snapshot())
        assertTrue(report.attachLogs)
        assertFalse(report.ready)
        assertFalse(report.edit(description = "  ").ready)
        assertEquals("\n\n--- Seiun diagnostics ---\nT-2s VIDEO_FALLBACK\nT-0s REPORT_OPEN", report.logBlock)
        repeat(100) { log.record(SupportEvent.VIDEO_SEEK) }
        assertEquals(48, log.snapshot().block(4_000)!!.lines().count { it.endsWith("VIDEO_SEEK") })
        assertFalse(report.reportText.contains("VIDEO_SEEK"))
        val off = report.edit(attachLogs = false)
        assertNotEquals(report.id, off.id)
        assertNull(off.logBlock)
        assertEquals(report.logBlock, off.edit(attachLogs = true).logBlock)
    }

    @Test fun aConnectionChangeDuringSendCannotUploadAnOldSnapshot() = runBlocking {
        val log = SupportLog { 0L }
        log.record(SupportEvent.MANGA_OPEN)
        val report = BugReport("version", "device", description = "Problem", snapshot = log.snapshot())
        val client = BugReportClient({
            log.connectionChanged()
            settings
        }, { OkHttpClient.Builder().addInterceptor { error("must not upload") } })
        assertEquals(ReportResult.Setup, client.send(report))
        assertFalse(report.snapshot.current)
        assertTrue(log.snapshot().current)
        assertFalse(log.snapshot().block(MAX_DESCRIPTION)!!.contains("MANGA_OPEN"))
    }

    @Test fun longNotesKeepTheirExactTextAndNewestWholeLinesOrRequireOptOut() = runBlocking {
        val log = SupportLog { 0L }
        log.record(SupportEvent.SYNC_STARTED)
        log.record(SupportEvent.SYNC_FAILED)
        val suffix = "\n\n--- Seiun diagnostics ---\nT-0s SYNC_FAILED\nT-0s REPORT_OPEN"
        val note = "🔍".repeat(MAX_DESCRIPTION - suffix.length)
        val report = BugReport("version", "device", description = note, snapshot = log.snapshot())
        assertTrue(report.ready)
        assertEquals(note + suffix, report.reportText)
        assertTrue(report.edit(description = note + "a").logsDoNotFit)
        val full = report.edit(description = "🔍".repeat(MAX_DESCRIPTION))
        assertTrue(full.logsDoNotFit)
        assertFalse(full.ready)
        assertEquals(ReportResult.Invalid, BugReportClient({ error("must stay local") }).send(full))
        assertTrue(full.edit(attachLogs = false).ready)
        assertEquals(full.description, full.edit(attachLogs = false).reportText)
    }

    @Test fun textAndImageUploadsMatchPreviewIncludingAfterRetryAndOptOut() = runBlocking {
        val log = SupportLog { 0L }
        log.record(SupportEvent.BACKGROUND)
        val report = BugReport("version", "device", description = " 🔍 original ", snapshot = log.snapshot())
        MockWebServer().use { server ->
            val client = localClient(server)
            for (image in listOf(null, byteArrayOf(1))) {
                val on = report.edit(screenshot = image)
                val off = on.edit(attachLogs = false)
                for (item in listOf(on, on.edit(), off)) {
                    server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"${item.id}"}"""))
                    assertEquals(ReportResult.Sent, client.send(item))
                    val request = server.takeRequest()
                    val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    assertEquals(item.reportText, json.getValue("description").jsonPrimitive.content)
                    assertEquals(if (item.attachLogs) report.description + report.logBlock else report.description,
                        json.getValue("description").jsonPrimitive.content)
                    assertEquals(image != null, json.containsKey("screenshotBase64"))
                    log.record(SupportEvent.VIDEO_DECODER_ERROR)
                }
            }
        }
    }

    @Test fun reportCleanupLeavesRecentSharesAndUnrelatedFilesAlone() {
        val cache = kotlin.io.path.createTempDirectory("report-cleanup").toFile()
        val now = System.currentTimeMillis()
        try {
            fun file(name: String, age: Long) = java.io.File(cache, name).apply {
                parentFile!!.mkdirs()
                writeText("fixture")
                assertTrue(setLastModified(now - age))
            }
            val old = 86_500_000L
            val expired = listOf(file("report-videos/clip-a.mp4", old),
                file("diagnostics-exports/video-report-b.mp4", old), file("diagnostics-exports/video-report-c.jpg", old))
            val kept = listOf(file("diagnostics-exports/video-report-d.mp4", 60_000L),
                file("report-videos/clip-e.mp4", 10_000L), file("diagnostics-exports/other.mp4", old),
                file("report-videos/clip-unrelated.txt", old))
            cleanupReportFiles(cache, now)
            assertTrue(expired.none { it.exists() })
            assertTrue(kept.all { it.isFile })
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun credentialAndDiagnosticsScreensDoNotOfferAppCapture() {
        for (section in listOf(SettingsDetailSection.HttpSync, SettingsDetailSection.Advanced,
            SettingsDetailSection.ChatGpt, SettingsDetailSection.Diagnostics)) {
            assertFalse(AppRoute.SettingsDetailRoute(section).allowsReportCapture())
        }
        assertTrue(AppRoute.SettingsRoute.allowsReportCapture())
        assertTrue(AppRoute.ReaderRoute("fixture").allowsReportCapture())
    }

    /** Rewrite requests in this test only, before DNS or any socket is opened. */
    private fun localClient(server: MockWebServer, current: () -> HttpSyncSettings = { settings }) =
        BugReportClient({ current() }) {
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.isHttps && request.url.host == "seiun.moe" && request.url.port == 443)
                check(request.url.query == null)
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }
        }

    @Test fun attachmentAloneSendsOnlyReviewedFieldsAndRetriesTheSameId() = runBlocking {
        val image = ByteArray(200) { it.toByte() }
        val report = draft.edit(area = ReportArea.Video, screenshot = image)
        assertTrue(report.id.matches(Regex("[0-9a-f]{16}")))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"wrong"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"${report.id}"}"""))
            val client = localClient(server)
            assertEquals(ReportResult.Unconfirmed, client.send(report))
            assertEquals(ReportResult.Sent, client.send(report.edit(screenshot = image.clone())))
            repeat(2) {
                val request = server.takeRequest()
                assertEquals("PUT", request.method)
                assertEquals("/api/book_sync/v1/bug-reports/${report.id}", request.path)
                assertEquals("Bearer fixture", request.getHeader("Authorization"))
                val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                assertEquals(mapOf(
                    "platform" to "android", "area" to "Video", "description" to "",
                    "version" to report.version, "device" to report.device,
                    "screenshotBase64" to Base64.getEncoder().encodeToString(image),
                ), json.mapValues { it.value.jsonPrimitive.content })
            }
        }
    }

    @Test fun textAloneOmitsAttachmentAndRequiresAnExactReceipt() = runBlocking {
        val report = draft.edit(description = "\n🔍読めない\"!\n")
        MockWebServer().use { server ->
            val client = localClient(server)
            for (body in listOf("", "{}", "not JSON", """{"id":42}""", " ".repeat(4097) + """{"id":"${report.id}"}""")) {
                server.enqueue(MockResponse().setBody(body))
                assertEquals(ReportResult.Unconfirmed, client.send(report))
            }
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"${report.id}"}"""))
            assertEquals(ReportResult.Sent, client.send(report))
            val json = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertFalse(json.containsKey("screenshotBase64"))
            assertEquals(report.description, json.getValue("description").jsonPrimitive.content)
        }
    }

    @Test fun noRequestForCustomOrMissingCredentialsAndChangedSettingsAreRechecked() = runBlocking {
        val report = draft.edit(description = "Review")
        MockWebServer().use { server ->
            var active = settings
            val client = localClient(server) { active }
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(ReportResult.Credentials, client.send(report))
            active = settings.copy(bearerToken = " ")
            assertEquals(ReportResult.Setup, client.send(report))
            for (address in listOf("", "http://seiun.moe/api/book_sync", "https://example.com/api/book_sync",
                "https://seiun.moe:444/api/book_sync", "https://seiun.moe/api/book_sync?test",
                "https://seiun.moe/api/book_sync/other", "https://seiun.moe.example.com/api/book_sync")) {
                active = settings.copy(baseUrl = address)
                assertEquals(ReportResult.Setup, client.send(report))
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun redirectAndFailureCodesAreNeverReceipts() = runBlocking {
        val report = draft.edit(description = "Review")
        MockWebServer().use { server ->
            val client = localClient(server)
            val failures = mapOf(
                202 to ReportResult.Unconfirmed, 302 to ReportResult.Unconfirmed,
                400 to ReportResult.Invalid, 401 to ReportResult.Credentials, 403 to ReportResult.Credentials,
                409 to ReportResult.Conflict, 413 to ReportResult.TooLarge, 429 to ReportResult.RateLimited,
                500 to ReportResult.Unconfirmed, 507 to ReportResult.Full,
            )
            for (code in failures.keys) {
                server.enqueue(MockResponse().setResponseCode(code).addHeader("Location", server.url("/redirect"))
                    .setBody("""{"id":"${report.id}"}"""))
            }
            for ((_, expected) in failures) assertEquals(expected, client.send(report))
            assertEquals(failures.size, server.requestCount)
        }
    }

    @Test fun draftLimitsCountUnicodeCharactersAndEditsStartNewReports() = runBlocking {
        val client = BugReportClient(currentSettings = { error("Invalid draft must stay local") })
        val full = draft.edit(description = "🔍".repeat(4000))
        assertTrue(full.ready)
        for (invalid in listOf(draft, draft.edit(description = "  \n"), full.edit(description = full.description + "a"),
            draft.edit(screenshot = ByteArray(MAX_SCREENSHOT_BYTES + 1)), draft.edit(screenshot = byteArrayOf()))) {
            assertEquals(ReportResult.Invalid, client.send(invalid))
        }
        assertEquals(full.id, full.edit().id)
        assertNotEquals(full.id, full.edit(description = "Correction").id)
        assertNotEquals(full.id, full.edit(area = ReportArea.Manga).id)
        val image = full.edit(screenshot = byteArrayOf(1))
        assertNotEquals(full.id, image.id)
        assertNotEquals(image.id, image.edit(screenshot = null).id)
    }

    @Test fun onlyAuthenticatedExactVideoLimitsRaiseTheBudget() = runBlocking {
        MockWebServer().use { server ->
            var active = settings
            val client = localClient(server) { active }
            for ((code, body, expected) in listOf(
                Triple(200, """{"maxVideoBytes":41943040}""", ADMIN_VIDEO_LIMIT),
                Triple(200, """{"maxVideoBytes":"41943040"}""", REGULAR_VIDEO_LIMIT),
                Triple(200, """{"maxVideoBytes":41943041}""", REGULAR_VIDEO_LIMIT),
                Triple(200, """{"maxVideoBytes":10485760}""", REGULAR_VIDEO_LIMIT),
                Triple(200, " ".repeat(4097) + """{"maxVideoBytes":41943040}""", REGULAR_VIDEO_LIMIT),
                Triple(302, """{"maxVideoBytes":41943040}""", REGULAR_VIDEO_LIMIT),
                Triple(401, """{"maxVideoBytes":41943040}""", REGULAR_VIDEO_LIMIT),
                Triple(404, "old server", REGULAR_VIDEO_LIMIT),
            )) {
                server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                assertEquals(expected, client.videoLimit())
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/book_sync/v1/bug-reports/limits", request.path)
                assertEquals("Bearer fixture", request.getHeader("Authorization"))
                assertEquals(0L, request.bodySize)
            }
            val sent = server.requestCount
            active = settings.copy(baseUrl = "https://example.org")
            assertEquals(REGULAR_VIDEO_LIMIT, client.videoLimit())
            active = settings.copy(bearerToken = " ")
            assertEquals(REGULAR_VIDEO_LIMIT, client.videoLimit())
            assertEquals(sent, server.requestCount)
        }
    }

    @Test fun videoOnlyMultipartReusesPreparedBytesAndIdAfterLostReceipt() = runBlocking {
        val source = File.createTempFile("private-title", ".mp4")
        try {
            source.writeText("test-video-payload")
            val report = draft.edit(video = ReportVideo(source, source.length(), 1000), attachLogs = true)
            assertTrue(report.ready)
            assertNotEquals(report.id, report.edit(video = null).id)
            assertNotEquals(report.id, report.edit(video = ReportVideo(source, source.length(), 1000)).id)
            MockWebServer().use { server ->
                val client = localClient(server)
                for ((code, result) in listOf(201 to ReportResult.Unconfirmed, 413 to ReportResult.VideoTooLarge,
                    503 to ReportResult.VideoUnavailable, 409 to ReportResult.Conflict, 200 to ReportResult.Sent)) {
                    val id = if (code == 201) "wrong" else report.id
                    server.enqueue(MockResponse().setResponseCode(code).setBody("""{"id":"$id"}"""))
                    assertEquals(result, client.send(report.edit()))
                    val request = server.takeRequest()
                    assertEquals("PUT", request.method)
                    assertEquals("Bearer fixture", request.getHeader("Authorization"))
                    assertEquals("/api/book_sync/v1/bug-reports/${report.id}", request.path)
                    val type = requireNotNull(request.getHeader("Content-Type"))
                    assertTrue(type.startsWith("multipart/form-data"))
                    val boundary = type.substringAfter("boundary=")
                    val body = request.body.readUtf8()
                    assertFalse(body.contains(source.name))
                    val parts = body.split("--$boundary")
                    assertEquals(4, parts.size)
                    assertTrue(parts[1].contains("name=\"report\""))
                    assertFalse(parts[1].contains("filename="))
                    val json = Json.parseToJsonElement(parts[1].substringAfter("\r\n\r\n").trim()).jsonObject
                    assertEquals(mapOf("platform" to "android", "area" to "General", "description" to report.logBlock!!,
                        "version" to report.version, "device" to report.device), json.mapValues { it.value.jsonPrimitive.content })
                    assertTrue(parts[2].contains("name=\"video\"; filename=\"report.mp4\""))
                    assertTrue(parts[2].contains("Content-Type: video/mp4"))
                    assertEquals(source.readText(), parts[2].substringAfter("\r\n\r\n").removeSuffix("\r\n"))
                }
            }
        } finally {
            source.delete()
        }
    }

    @Test fun mixedOversizedAndMissingAttachmentsStayLocal() = runBlocking {
        val client = BugReportClient(currentSettings = { error("Invalid draft must stay local") })
        val source = File.createTempFile("private-title", ".mp4")
        try {
            val video = ReportVideo(source, 20, 500)
            val clip = draft.edit(video = video)
            assertEquals(ReportResult.Invalid, client.send(clip.edit(screenshot = byteArrayOf(1))))
            assertEquals(ReportResult.Invalid, client.send(clip.edit(video = ReportVideo(source, ADMIN_VIDEO_LIMIT + 1, 500))))
            assertEquals(ReportResult.Invalid, client.send(clip.edit(video = ReportVideo(source, 1, 0))))
            assertEquals(ReportResult.VideoMissing, client.send(clip))
            source.delete()
            assertEquals(ReportResult.VideoMissing, client.send(clip))
        } finally {
            source.delete()
        }
    }

    @Test fun bitrateReservesSpaceForSoundAndRespectsAccountBudget() {
        assertEquals(3_000_000, reportVideoBitrate(1000, true, REGULAR_VIDEO_LIMIT))
        val ordinary = reportVideoBitrate(120_000, true, REGULAR_VIDEO_LIMIT)
        assertTrue(ordinary < reportVideoBitrate(120_000, true, ADMIN_VIDEO_LIMIT))
        assertEquals(ordinary + 128_000, reportVideoBitrate(120_000, false, REGULAR_VIDEO_LIMIT))
        assertTrue(runCatching { reportVideoBitrate(Long.MAX_VALUE, false, ADMIN_VIDEO_LIMIT) }
            .exceptionOrNull() is ReportVideoTooLarge)
    }
}
