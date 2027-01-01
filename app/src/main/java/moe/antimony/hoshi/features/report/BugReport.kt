package moe.antimony.hoshi.features.report

import androidx.annotation.StringRes
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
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
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal const val MAX_DESCRIPTION = 4000
internal const val MAX_SCREENSHOT_BYTES = 4 * 1024 * 1024

internal const val REGULAR_VIDEO_LIMIT = 10L * 1024 * 1024
internal const val ADMIN_VIDEO_LIMIT = 40L * 1024 * 1024

/** Only a private, prepared MP4 lives here, never the selected URI or source filename. */
internal class ReportVideo(val file: File, val bytes: Long, val durationMs: Long) {
    fun intact() = file.isFile && file.length() == bytes
}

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
    val video: ReportVideo? = null,
    val attachLogs: Boolean = true,
    val snapshot: SupportSnapshot = supportLog.snapshot(),
) {
    val id by lazy { ByteArray(8).also { SecureRandom().nextBytes(it) }.toHexString() }
    val characters = description.codePointCount(0, description.length)
    val logBlock = if (attachLogs) snapshot.block(MAX_DESCRIPTION - characters) else null
    val logsDoNotFit = attachLogs && logBlock == null
    val reportText get() = description + logBlock.orEmpty()
    val ready get() = (description.isNotBlank() || screenshot != null || video != null) &&
        (video == null || (screenshot == null && video.bytes in 1..ADMIN_VIDEO_LIMIT && video.durationMs > 0)) &&
        !logsDoNotFit && characters <= MAX_DESCRIPTION && version.length in 1..80 && device.length in 1..128 &&
        (screenshot == null || screenshot.size in 1..MAX_SCREENSHOT_BYTES)

    fun edit(
        area: ReportArea = this.area,
        description: String = this.description,
        screenshot: ByteArray? = this.screenshot,
        video: ReportVideo? = this.video,
        attachLogs: Boolean = this.attachLogs,
    ): BugReport = if (area == this.area && description == this.description &&
        screenshot.contentEquals(this.screenshot) && video === this.video && attachLogs == this.attachLogs) {
        this
    } else copy(area = area, description = description, screenshot = screenshot, video = video, attachLogs = attachLogs)
}

internal enum class ReportResult(@param:StringRes val message: Int) {
    Sent(R.string.report_sent),
    Setup(R.string.report_setup),
    Credentials(R.string.report_credentials),
    Invalid(R.string.report_invalid),
    Conflict(R.string.report_conflict),
    TooLarge(R.string.report_too_large),
    VideoTooLarge(R.string.report_video_too_large),
    VideoUnavailable(R.string.report_video_unavailable),
    VideoMissing(R.string.report_video_missing),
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

/** Credentials are used only for the selected video’s limit and a deliberate send. No sync metadata or media names. */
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

    /** An offline, old or unexpected server never grants the higher limit. No attachment data is sent. */
    suspend fun videoLimit(): Long = withContext(Dispatchers.IO) {
        try {
            val settings = currentSettings()
            if (!settings.acceptsReports) return@withContext REGULAR_VIDEO_LIMIT
            val request = Request.Builder()
                .url("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/bug-reports/limits")
                .header("Authorization", "Bearer ${settings.bearerToken}")
                .build()
            execute(request, REGULAR_VIDEO_LIMIT, 5) {
                if (it.code == 200 && it.field("maxVideoBytes") == JsonPrimitive(ADMIN_VIDEO_LIMIT)) {
                    ADMIN_VIDEO_LIMIT
                } else REGULAR_VIDEO_LIMIT
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            REGULAR_VIDEO_LIMIT
        }
    }

    suspend fun send(report: BugReport): ReportResult = withContext(Dispatchers.IO) {
        if (!report.ready) return@withContext ReportResult.Invalid
        val video = report.video
        if (video != null && !video.intact()) return@withContext ReportResult.VideoMissing
        val body = ReportBody(
            "android", report.area.value, report.version, report.device, report.reportText,
            report.screenshot?.let { Base64.getEncoder().encodeToString(it) },
        )
        val json = Json.encodeToString(ReportBody.serializer(), body)
        val settings = currentSettings()
        if (!settings.acceptsReports || !report.snapshot.current) return@withContext ReportResult.Setup
        val payload = if (video == null) {
            json.toRequestBody("application/json".toMediaType())
        } else {
            MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("report", json)
                .addFormDataPart("video", "report.mp4", video.file.asRequestBody("video/mp4".toMediaType()))
                .build()
        }
        val request = Request.Builder()
            .url("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/bug-reports/${report.id}")
            .header("Authorization", "Bearer ${settings.bearerToken}")
            .put(payload)
            .build()
        ensureActive()
        execute(request, ReportResult.Unconfirmed, if (video == null) 45 else 300) {
            it.receipt(report.id, video != null)
        }
    }

    private suspend fun <T> execute(request: Request, fallback: T, seconds: Long, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(seconds, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(fallback)
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use(read)
                    } catch (_: Exception) {
                        fallback
                    }
                    continuation.resume(outcome)
                }
            })
        }

    private fun Response.field(name: String) = Json.parseToJsonElement(
        (body?.byteStream()?.readLimited(4096) ?: byteArrayOf()).decodeToString(),
    ).jsonObject[name]

    private fun Response.receipt(id: String, video: Boolean): ReportResult = when (code) {
        200, 201 -> if (field("id") == JsonPrimitive(id)) ReportResult.Sent else ReportResult.Unconfirmed
        400, 422 -> if (video) ReportResult.VideoUnavailable else ReportResult.Invalid
        404, 405, 415, 503 -> if (video) ReportResult.VideoUnavailable else ReportResult.Unconfirmed
        401, 403 -> ReportResult.Credentials
        409 -> ReportResult.Conflict
        413 -> if (video) ReportResult.VideoTooLarge else ReportResult.TooLarge
        429 -> ReportResult.RateLimited
        507 -> ReportResult.Full
        else -> ReportResult.Unconfirmed
    }
}
