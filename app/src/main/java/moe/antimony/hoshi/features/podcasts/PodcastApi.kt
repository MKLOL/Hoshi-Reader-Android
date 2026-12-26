package moe.antimony.hoshi.features.podcasts

import java.io.File
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.features.sync.http.HttpSyncSettings
import moe.sui.booksync.PodcastTransport

internal typealias PodcastHttpException = moe.sui.booksync.PodcastHttpException
internal typealias DownloadProblem = moe.sui.booksync.PodcastDownloadProblem

internal class PodcastApi {
    companion object {
        /** One connection pool for the repository and the download worker. */
        val shared by lazy { PodcastApi() }
    }

    private val transport = PodcastTransport(debug = BuildConfig.DEBUG)

    fun request(settings: HttpSyncSettings, suffix: String, post: Boolean = false) =
        transport.request(settings.baseUrl, settings.bearerToken, suffix, post)

    suspend fun access(settings: HttpSyncSettings) = transport.access(settings.baseUrl, settings.bearerToken)

    suspend fun catalogue(settings: HttpSyncSettings) = transport.catalogue(settings.baseUrl, settings.bearerToken)

    suspend fun prepare(settings: HttpSyncSettings, id: String) =
        transport.prepare(settings.baseUrl, settings.bearerToken, id)

    suspend fun transcript(settings: HttpSyncSettings, id: String) =
        transport.transcript(settings.baseUrl, settings.bearerToken, id)

    suspend fun download(
        settings: HttpSyncSettings,
        id: String,
        original: Boolean,
        temporary: File,
        progress: suspend (Int) -> Unit,
    ) = transport.download(settings.baseUrl, settings.bearerToken, id, original, temporary, progress)
}
