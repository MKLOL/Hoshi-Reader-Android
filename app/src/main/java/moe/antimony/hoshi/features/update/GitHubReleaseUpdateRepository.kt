package moe.antimony.hoshi.features.update

import android.os.Build
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

internal data class AppVersion(
    private val major: Int,
    private val minor: Int,
    private val patch: Int,
) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val VersionRegex = Regex("""^v?(\d+)\.(\d+)\.(\d+)$""")

        fun parse(raw: String): AppVersion? {
            val match = VersionRegex.matchEntire(raw.trim()) ?: return null
            return AppVersion(
                major = match.groupValues[1].toIntOrNull() ?: return null,
                minor = match.groupValues[2].toIntOrNull() ?: return null,
                patch = match.groupValues[3].toIntOrNull() ?: return null,
            )
        }
    }
}

internal data class GitHubRelease(
    val tagName: String,
    val htmlUrl: String,
    val assets: List<GitHubReleaseAsset>,
)

internal data class GitHubReleaseAsset(
    val name: String,
    val browserDownloadUrl: String,
    val digest: String?,
    val fallbackDownloadUrls: List<String> = emptyList(),
)

internal data class AvailableUpdate(
    val versionName: String,
    val releaseUrl: String,
    val assetName: String,
    val downloadUrl: String,
    val fallbackDownloadUrls: List<String> = emptyList(),
    val sha256: String?,
)

internal fun AvailableUpdate.downloadUrlCandidates(): List<String> =
    (listOf(downloadUrl) + fallbackDownloadUrls).distinct()

internal fun AvailableUpdate.downloadUrlAfterFailed(failedDownloadUrl: String?): String =
    if (failedDownloadUrl == null) {
        downloadUrl
    } else {
        val candidates = downloadUrlCandidates()
        candidates.getOrNull(candidates.indexOf(failedDownloadUrl) + 1) ?: downloadUrl
    }

internal fun GitHubRelease.availableUpdateOrNull(
    currentVersionName: String,
    supportedAbis: List<String> = AndroidSupportedAbis.current(),
    edition: AppEdition = AppEdition.installed,
    installedEdition: AppEdition = AppEdition.installed,
): AvailableUpdate? {
    val releaseVersion = AppVersion.parse(tagName) ?: return null
    val currentVersion = AppVersion.parse(currentVersionName) ?: return null
    if (!releaseVersion.replaces(currentVersion, edition, installedEdition)) return null

    val normalizedVersion = releaseVersion.toString()
    val apkAssets = assets.filter {
        it.name.endsWith(".apk", ignoreCase = true) && isHttpsUpdateUrl(it.browserDownloadUrl) &&
            AppEdition.ofAsset(it.name) == edition
    }
    // Manga-era APK name (v1.0.0+) takes priority. We fall back to upstream's split-ABI
    // selector (matches "Hoshi-Reader-v…-<abi>.apk") so the app stays compatible if a
    // release ever ships ABI-split assets, then to the legacy single "Hoshi-Reader-v…"
    // name for releases predating the rename, then to a lone APK asset. This keeps users
    // on 0.8.x auto-updating across the boundary as long as the release ships a single APK.
    // Only this one name is ever the edition without video, and the filter above keeps it away
    // from every fallback. A release without the wanted edition has no update for this device.
    val expectedManga = edition.assetName(normalizedVersion)
    val expectedReaderLegacy = "Hoshi-Reader-v$normalizedVersion.apk"
    val selectedAsset = apkAssets.firstOrNull { it.name == expectedManga }
        ?: apkAssets.selectCompatibleAbiAsset(normalizedVersion, supportedAbis)
        ?: apkAssets.firstOrNull { it.name == expectedReaderLegacy }
        ?: apkAssets.singleOrNull()?.takeUnless { it.splitAbi(normalizedVersion) != null }
        ?: return null
    return AvailableUpdate(
        versionName = normalizedVersion,
        releaseUrl = htmlUrl,
        assetName = selectedAsset.name,
        downloadUrl = selectedAsset.browserDownloadUrl,
        fallbackDownloadUrls = selectedAsset.fallbackDownloadUrls.takeIf { selectedAsset.normalizedSha256() != null }.orEmpty(),
        sha256 = selectedAsset.normalizedSha256(),
    )
}

private fun List<GitHubReleaseAsset>.selectCompatibleAbiAsset(
    normalizedVersion: String,
    supportedAbis: List<String>,
): GitHubReleaseAsset? {
    val assetsByAbi = mapNotNull { asset ->
        val abi = asset.splitAbi(normalizedVersion) ?: return@mapNotNull null
        abi to asset
    }
    return supportedAbis.firstNotNullOfOrNull { abi ->
        assetsByAbi.singleOrNull { (assetAbi, _) -> assetAbi == abi }?.second
    }
}

private fun GitHubReleaseAsset.splitAbi(normalizedVersion: String): String? {
    val prefix = listOf("Hoshi-Reader", "Hoshi-Manga")
        .map { "$it-v$normalizedVersion-" }
        .firstOrNull(name::startsWith) ?: return null
    return name.takeIf { it.endsWith(".apk") }?.removePrefix(prefix)?.removeSuffix(".apk")
}

private object AndroidSupportedAbis {
    fun current(): List<String> =
        runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
}

private fun GitHubReleaseAsset.normalizedSha256(): String? =
    digest
        ?.removePrefix("sha256:")
        ?.takeIf { it.matches(Regex("[A-Fa-f0-9]{64}")) }

internal interface ReleaseUpdateRepository {
    suspend fun latestRelease(): GitHubRelease
}

internal interface GitHubHttpClient {
    fun get(url: String, headers: Map<String, String>): String
}

internal class GitHubReleaseUpdateRepository(
    private val latestReleaseUrl: String = LatestReleaseUrl,
    private val downloadMirrorPrefixes: List<String> = DefaultDownloadMirrorPrefixes,
    private val httpClient: GitHubHttpClient = UrlConnectionGitHubHttpClient(),
) : ReleaseUpdateRepository {
    override suspend fun latestRelease(): GitHubRelease {
        val headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "Hoshi-Manga-Android",
        )
        val release = GitHubReleaseJson.parse(httpClient.get(latestReleaseUrl, headers))
        return release.copy(assets = release.assets.map { asset ->
            asset.copy(fallbackDownloadUrls = downloadMirrorPrefixes.map { it + asset.browserDownloadUrl }.distinct())
        })
    }

    companion object {
        // The releases endpoint is driven by [UpdateConfig] so a fork can repoint the
        // updater at its own release feed by editing one constant.
        const val LatestReleaseUrl = UpdateConfig.LATEST_RELEASE_API_URL
    }
}

internal class UrlConnectionGitHubHttpClient(
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as javax.net.ssl.HttpsURLConnection },
) : GitHubHttpClient {
    /** GitHub answers for a renamed repository with a redirect to its permanent address. */
    override fun get(url: String, headers: Map<String, String>): String {
        var target = url
        repeat(MAX_REDIRECTS + 1) {
            when (val reply = request(target, headers)) {
                is Reply.Body -> return reply.text
                is Reply.Redirect -> target = sameHostRedirect(target, reply.location)
                    ?: throw GitHubReleaseException("GitHub update check was redirected to an unexpected address.")
            }
        }
        throw GitHubReleaseException("GitHub update check was redirected too many times.")
    }

    private sealed interface Reply {
        data class Body(val text: String) : Reply
        data class Redirect(val location: String?) : Reply
    }

    private fun request(url: String, headers: Map<String, String>): Reply {
        require(isHttpsUpdateUrl(url))
        val connection = open(URL(url))
        // HttpURLConnection would follow to any host. Every hop is checked here instead.
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        return connection.use {
            val code = it.responseCode
            if (code in REDIRECT_CODES) return@use Reply.Redirect(it.getHeaderField("Location"))
            if (code !in 200..299) {
                val retryAfter = it.getHeaderField("Retry-After")
                throw GitHubReleaseException("GitHub update check failed with HTTP $code${retryAfter?.let { value -> " (retry after $value)" }.orEmpty()}.")
            }
            it.inputStream.use { input ->
                val result = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (result.size() + read > 2 * 1024 * 1024) throw GitHubReleaseException("Release metadata too large")
                    result.write(buffer, 0, read)
                }
                Reply.Body(result.toString("UTF-8"))
            }
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 3
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}

/** The redirect target, resolved against [current], or null unless it stays on the same HTTPS origin. */
internal fun sameHostRedirect(current: String, location: String?): String? = runCatching {
    val from = URI(current)
    val to = from.resolve(requireNotNull(location?.takeIf(String::isNotBlank)))
    to.toString().takeIf {
        isHttpsUpdateUrl(it) && to.host.equals(from.host, ignoreCase = true) && to.port == from.port
    }
}.getOrNull()

private val DefaultDownloadMirrorPrefixes = listOf(
    "https://gh-proxy.com/",
    "https://gh.llkk.cc/",
    "https://ghpull.com/",
    "https://fastgit.cc/",
)

internal class GitHubReleaseException(message: String) : RuntimeException(message)

internal object GitHubReleaseJson {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(rawJson: String): GitHubRelease {
        val release = json.decodeFromString<GitHubReleaseResponse>(rawJson)
        return GitHubRelease(
            tagName = release.tagName,
            htmlUrl = release.htmlUrl,
            assets = release.assets.map { asset ->
                GitHubReleaseAsset(
                    name = asset.name,
                    browserDownloadUrl = asset.browserDownloadUrl,
                    digest = asset.digest,
                )
            },
        )
    }
}

@Serializable
private data class GitHubReleaseResponse(
    @SerialName("tag_name") val tagName: String,
    @SerialName("html_url") val htmlUrl: String,
    val assets: List<GitHubReleaseAssetResponse> = emptyList(),
)

@Serializable
private data class GitHubReleaseAssetResponse(
    val name: String,
    val digest: String? = null,
    @SerialName("browser_download_url") val browserDownloadUrl: String,
)

private inline fun <T : HttpURLConnection, R> T.use(block: (T) -> R): R =
    try {
        block(this)
    } finally {
        disconnect()
    }
