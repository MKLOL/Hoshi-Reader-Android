package moe.antimony.hoshi.features.report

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
    private val draft = BugReport(version = "1.2 (3)", device = "Phone · Android 15")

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
                check(request.url.isHttps && request.url.host == "dragos.games" && request.url.port == 443)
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
            for (address in listOf("", "http://dragos.games/api/book_sync", "https://example.com/api/book_sync",
                "https://dragos.games:444/api/book_sync", "https://dragos.games/api/book_sync?test",
                "https://dragos.games/api/book_sync/other", "https://dragos.games.example.com/api/book_sync")) {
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
}
