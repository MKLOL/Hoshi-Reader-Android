package moe.antimony.hoshi.features.update

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import android.content.ActivityNotFoundException
import android.content.Context
import moe.antimony.hoshi.R
import moe.sui.study.ApkVersion
import moe.sui.study.ApkUpdates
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
    ApkVersion.isUpgrade(currentPackage, currentCode, currentSigners, apkPackage, apkCode,
        apkVersion, releaseVersion, apkSigners, history)


internal suspend fun openDownloadedUpdate(context: Context, file: File, record: UpdateDownloadRecord): String? {
    val valid = withContext(Dispatchers.IO) {
        file.parentFile == File(context.filesDir, "verified-updates") && file.name == record.fileName &&
            record.downloadIsInstallable(file) && context.isHoshiUpgrade(file, record.versionName)
    }
    if (!valid) return context.getString(R.string.update_invalid_apk)
    val appName = context.getString(R.string.app_name)
    if (ApkUpdates.needsPermission(context)) {
        val settingsIntent = ApkUpdates.permissionIntent(context)
        return runCatching {
            context.startActivity(settingsIntent)
            context.getString(R.string.update_allow_installs, appName)
        }.getOrElse {
            context.getString(R.string.update_allow_installs_settings, appName)
        }
    }

    val intent = ApkUpdates.installerIntent(context, "${context.packageName}.fileprovider", file, "$appName update")
    return try {
        context.startActivity(intent)
        null
    } catch (_: ActivityNotFoundException) {
        context.getString(R.string.update_no_installer)
    } catch (_: SecurityException) {
        context.getString(R.string.update_installer_blocked, appName)
    }
}
