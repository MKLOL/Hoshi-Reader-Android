package moe.antimony.hoshi.features.update

import android.content.pm.PackageInfo
import moe.antimony.hoshi.BuildConfig

/**
 * The two APKs of a release. They share the package, signing key and version, so either installs
 * over the other and keeps all data. Installs from before the split only know the name with video.
 */
internal enum class AppEdition(private val suffix: String) {
    WithVideo(""),
    WithoutVideo("-no-video");

    fun assetName(version: String): String = "Hoshi-Manga-v$version$suffix.apk"

    companion object {
        val installed: AppEdition = of(BuildConfig.VIDEO_PLAYER)

        fun of(videoPlayer: Boolean): AppEdition = if (videoPlayer) WithVideo else WithoutVideo

        /** Every other name, including the ones older releases used, is the edition with video. */
        fun ofAsset(name: String): AppEdition = of(!name.endsWith("${WithoutVideo.suffix}.apk"))
    }
}

internal val AvailableUpdate.edition: AppEdition get() = AppEdition.ofAsset(assetName)
internal val UpdateDownloadRecord.edition: AppEdition get() = AppEdition.ofAsset(assetName)

/** What the APK itself declares. Requires PackageManager.GET_META_DATA. */
internal val PackageInfo.edition: AppEdition
    get() = AppEdition.of(applicationInfo?.metaData?.getBoolean("moe.antimony.hoshi.VIDEO_PLAYER", true) ?: true)

/** Whether installing this version changes the app: it is newer, or the other edition of the same version. */
internal fun AppVersion.replaces(current: AppVersion, edition: AppEdition, installed: AppEdition): Boolean =
    this > current || this == current && edition != installed
