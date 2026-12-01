package moe.antimony.hoshi.features.update

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import moe.antimony.hoshi.R
import java.io.File

@Suppress("DEPRECATION")
internal fun Context.isHoshiUpgrade(file: File, expectedVersion: String): Boolean = runCatching {
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val installed = packageManager.getPackageInfo(packageName, flags)
    val apk = packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
    apk.isUpgradeOf(installed, expectedVersion)
}.getOrDefault(false)

internal fun PackageInfo.isUpgradeOf(installed: PackageInfo, expectedVersion: String): Boolean {
    val apk = this
    val installedSigners = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
    val signing = apk.signingInfo ?: return false
    return isVerifiedUpgrade(
        installed.packageName, installed.longVersionCode, installedSigners,
        apk.packageName, apk.longVersionCode, apk.versionName, expectedVersion, signing.apkContentsSigners.toSet(),
        signing.signingCertificateHistory.orEmpty().toSet(),
    )
}

internal fun <T> isVerifiedUpgrade(
    currentPackage: String, currentCode: Long, currentSigners: Set<T>,
    apkPackage: String, apkCode: Long, apkVersion: String?, releaseVersion: String,
    apkSigners: Set<T>, history: Set<T>,
): Boolean =
    currentPackage == apkPackage && apkCode > currentCode && apkVersion == releaseVersion &&
        currentSigners.isNotEmpty() && apkSigners.isNotEmpty() &&
        (apkSigners == currentSigners ||
            (apkSigners.size == 1 && currentSigners.size == 1 && currentSigners.single() in history))

internal suspend fun openDownloadedUpdate(context: Context, file: File, record: UpdateDownloadRecord): String? {
    val valid = withContext(Dispatchers.IO) {
        file.parentFile == File(context.filesDir, "verified-updates") && file.name == record.fileName &&
            record.downloadIsInstallable(file) && context.isHoshiUpgrade(file, record.versionName)
    }
    if (!valid) return context.getString(R.string.update_invalid_apk)
    val appName = context.getString(R.string.app_name)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.parse("package:${context.packageName}"))
        return runCatching {
            context.startActivity(settingsIntent)
            context.getString(R.string.update_allow_installs, appName)
        }.getOrElse {
            context.getString(R.string.update_allow_installs_settings, appName)
        }
    }

    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file,
    )
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, AndroidUpdateDownloadManager.ApkMimeType)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    intent.clipData = ClipData.newUri(context.contentResolver, "$appName update", uri)
    return try {
        context.startActivity(intent)
        null
    } catch (_: ActivityNotFoundException) {
        context.getString(R.string.update_no_installer)
    } catch (_: SecurityException) {
        context.getString(R.string.update_installer_blocked, appName)
    }
}
