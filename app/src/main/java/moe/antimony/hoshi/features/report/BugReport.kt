package moe.antimony.hoshi.features.report

import androidx.annotation.StringRes
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings
import moe.antimony.hoshi.network.readLimited
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal const val MAX_DESCRIPTION = 4000
internal const val MAX_SCREENSHOT_BYTES = 4 * 1024 * 1024

internal enum class ReportArea(@param:StringRes val label: Int, val value: String) {
    General(R.string.report_general, "General"),
    Manga(R.string.settings_manga, "Manga"),
    Books(R.string.settings_epub, "Books & EPUB"),
    Video(R.string.main_tab_video, "Video"),
    Podcasts(R.string.main_tab_podcasts, "Podcasts"),
    Dictionary(R.string.main_tab_dictionary, "Dictionary"),
    Anki(R.string.settings_anki, "Anki"),
    Sync(R.string.advanced_http_sync, "Book Sync"),
    Statistics(R.string.settings_statistics, "Statistics"),
}

/** One immutable payload per ID. An unchanged retry after a lost receipt is idempotent. */
internal data class BugReport(
    val version: String,
    val device: String,
    val area: ReportArea = ReportArea.General,
    val description: String = "",
    val screenshot: ByteArray? = null,
) {
    val id by lazy { ByteArray(8).also { SecureRandom().nextBytes(it) }.toHexString() }
    val characters get() = description.codePointCount(0, description.length)
    val ready get() = (description.isNotBlank() || screenshot != null) &&
        characters <= MAX_DESCRIPTION && version.length in 1..80 && device.length in 1..128 &&
        (screenshot == null || screenshot.size in 1..MAX_SCREENSHOT_BYTES)

    fun edit(
        area: ReportArea = this.area,
        description: String = this.description,
        screenshot: ByteArray? = this.screenshot,
    ): BugReport = if (area == this.area && description == this.description && screenshot.contentEquals(this.screenshot)) {
        this
    } else copy(area = area, description = description, screenshot = screenshot)
}

internal enum class ReportResult(@param:StringRes val message: Int) {
    Sent(R.string.report_sent),
    Setup(R.string.report_setup),
    Credentials(R.string.report_credentials),
    Invalid(R.string.report_invalid),
    Conflict(R.string.report_conflict),
    TooLarge(R.string.report_too_large),
    RateLimited(R.string.report_rate_limit),
    Full(R.string.report_full),
    Unconfirmed(R.string.report_unconfirmed),
}

internal val HttpSyncSettings.acceptsReports: Boolean
    get() = baseUrl == HttpSyncSettings.DEFAULT_BASE_URL && bearerToken.isNotBlank()

@Serializable
private class ReportBody(
    val platform: String,
    val area: String,
    val version: String,
    val device: String,
    val description: String,
    val screenshotBase64: String? = null,
)

/** Only a deliberate send reads credentials. No diagnostics, sync metadata or media names. */
internal class BugReportClient(
    private val currentSettings: suspend () -> HttpSyncSettings,
    clientBuilder: () -> OkHttpClient.Builder = { OkHttpClient.Builder() },
) {
    private val client by lazy {
        clientBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    suspend fun send(report: BugReport): ReportResult = withContext(Dispatchers.IO) {
        if (!report.ready) return@withContext ReportResult.Invalid
        val body = ReportBody(
            "android", report.area.value, report.version, report.device, report.description,
            report.screenshot?.let { Base64.getEncoder().encodeToString(it) },
        )
        val json = Json.encodeToString(ReportBody.serializer(), body)
        val settings = currentSettings()
        if (!settings.acceptsReports) return@withContext ReportResult.Setup
        val request = Request.Builder()
            .url("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/bug-reports/${report.id}")
            .header("Authorization", "Bearer ${settings.bearerToken}")
            .put(json.toRequestBody("application/json".toMediaType()))
            .build()
        ensureActive()
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(ReportResult.Unconfirmed)
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use { it.receipt(report.id) }
                    } catch (_: Exception) {
                        ReportResult.Unconfirmed
                    }
                    continuation.resume(outcome)
                }
            })
        }
    }

    private fun Response.receipt(id: String): ReportResult = when (code) {
        200, 201 -> {
            val bytes = body?.byteStream()?.readLimited(4096) ?: byteArrayOf()
            val receipt = Json.parseToJsonElement(bytes.decodeToString()).jsonObject["id"]
            if (receipt == JsonPrimitive(id)) ReportResult.Sent else ReportResult.Unconfirmed
        }
        400, 422 -> ReportResult.Invalid
        401, 403 -> ReportResult.Credentials
        409 -> ReportResult.Conflict
        413 -> ReportResult.TooLarge
        429 -> ReportResult.RateLimited
        507 -> ReportResult.Full
        else -> ReportResult.Unconfirmed
    }
}
