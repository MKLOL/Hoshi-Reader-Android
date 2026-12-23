package moe.antimony.hoshi.features.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.BuildConfig

internal data class UpdateApkArchiveInfo(
    val packageName: String?,
    val versionName: String?,
    val edition: AppEdition,
)

internal fun shouldDeleteUpdateApk(
    archiveInfo: UpdateApkArchiveInfo?,
    currentPackageName: String,
    currentVersionName: String,
    installedEdition: AppEdition = AppEdition.installed,
): Boolean =
    archiveInfo?.packageName == currentPackageName &&
        archiveInfo.versionName == currentVersionName &&
        archiveInfo.edition == installedEdition

internal class UpdateApkCleanup(
    private val context: Context,
    private val downloadManager: AndroidUpdateDownloadManager,
    private val store: UpdateDownloadStore,
) {
    suspend fun deleteCurrentVersionApks() = withContext(Dispatchers.IO) {
        val deletedFileNames = downloadManager.updateApkFiles()
            .filter { file ->
                shouldDeleteUpdateApk(
                    archiveInfo = context.packageManager.archiveInfo(file.absolutePath),
                    currentPackageName = context.packageName,
                    currentVersionName = BuildConfig.VERSION_NAME,
                )
            }
            .filter { file -> file.delete() }
            .map { file -> file.name }
            .toSet()
        // This runs in the background now, alongside the UI and the check worker, so only the
        // record that pointed at a deleted file may be cleared, never a replacement.
        val record = store.load()
        if (record?.fileName?.let { it in deletedFileNames } == true) {
            store.clear(record)
        }
    }
}

private fun PackageManager.archiveInfo(path: String): UpdateApkArchiveInfo? {
    val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
    } else {
        @Suppress("DEPRECATION")
        getPackageArchiveInfo(path, PackageManager.GET_META_DATA)
    } ?: return null
    return UpdateApkArchiveInfo(
        packageName = packageInfo.packageName,
        versionName = packageInfo.versionName,
        edition = packageInfo.edition,
    )
}
