package moe.antimony.hoshi.features.update

import kotlinx.coroutines.flow.first
import java.io.File

internal sealed interface UpdateDownloadStatus {
    data object None : UpdateDownloadStatus
    data class Downloading(val downloadId: Long) : UpdateDownloadStatus
    data class Downloaded(val file: File) : UpdateDownloadStatus
}

internal interface UpdateDownloadController {
    suspend fun statusFor(update: AvailableUpdate): UpdateDownloadStatus
    suspend fun enqueue(update: AvailableUpdate): Long
}

internal sealed interface UpdateCheckOutcome {
    data object UpToDate : UpdateCheckOutcome
    data object NoInstallableAsset : UpdateCheckOutcome
    /** The latest release cannot give this device the edition it asked for. */
    data class EditionUnavailable(val versionName: String, val edition: AppEdition) : UpdateCheckOutcome
    data class Skipped(val update: AvailableUpdate) : UpdateCheckOutcome
    data class Available(val update: AvailableUpdate) : UpdateCheckOutcome
    data class DownloadStarted(val update: AvailableUpdate, val downloadId: Long) : UpdateCheckOutcome
    data class DownloadInProgress(val update: AvailableUpdate, val downloadId: Long) : UpdateCheckOutcome
    data class DownloadAlreadyFinished(val update: AvailableUpdate, val file: File) : UpdateCheckOutcome
}

internal class UpdateCheckService(
    private val currentVersionName: String,
    private val releaseRepository: ReleaseUpdateRepository,
    private val downloadController: UpdateDownloadController,
    private val updateStore: UpdateDownloadStore,
) {
    suspend fun check(ignoreSkipped: Boolean = false): UpdateCheckOutcome {
        val release = releaseRepository.latestRelease()
        val releaseVersion = AppVersion.parse(release.tagName) ?: return UpdateCheckOutcome.NoInstallableAsset
        val currentVersion = AppVersion.parse(currentVersionName) ?: return UpdateCheckOutcome.UpToDate
        val edition = updateStore.edition.first()
        val installed = updateStore.installedEdition
        if (releaseVersion <= currentVersion && edition == installed) return UpdateCheckOutcome.UpToDate
        val update = release.availableUpdateOrNull(currentVersionName, edition = edition, installedEdition = installed)
            ?: return if (edition == installed && edition == AppEdition.WithVideo) UpdateCheckOutcome.NoInstallableAsset
            else UpdateCheckOutcome.EditionUnavailable(maxOf(releaseVersion, currentVersion).toString(), edition)
        return when (val status = downloadController.statusFor(update)) {
            is UpdateDownloadStatus.Downloaded -> UpdateCheckOutcome.DownloadAlreadyFinished(update, status.file)
            is UpdateDownloadStatus.Downloading -> UpdateCheckOutcome.DownloadInProgress(update, status.downloadId)
            UpdateDownloadStatus.None -> {
                val expected = updateStore.load()
                val record = expected?.takeIf { it.matches(update) }
                // A download can start after the first status query releases its lock.
                // Reconcile it again instead of replacing its ID with availability state.
                if (record?.status?.isInFlight == true || record?.status == UpdateDownloadRecordStatus.Downloaded) {
                    return when (val refreshed = downloadController.statusFor(update)) {
                        is UpdateDownloadStatus.Downloaded -> UpdateCheckOutcome.DownloadAlreadyFinished(update, refreshed.file)
                        is UpdateDownloadStatus.Downloading -> UpdateCheckOutcome.DownloadInProgress(update, refreshed.downloadId)
                        UpdateDownloadStatus.None -> UpdateCheckOutcome.Available(update)
                    }
                }
                if (record?.status == UpdateDownloadRecordStatus.Skipped && !ignoreSkipped) {
                    return UpdateCheckOutcome.Skipped(update)
                }
                if (record?.status != UpdateDownloadRecordStatus.Skipped &&
                    record?.status != UpdateDownloadRecordStatus.Failed
                ) {
                    updateStore.saveAvailableIfUnchanged(update, expected)
                }
                UpdateCheckOutcome.Available(update)
            }
        }
    }

    suspend fun download(update: AvailableUpdate): UpdateCheckOutcome.DownloadStarted =
        UpdateCheckOutcome.DownloadStarted(update, downloadController.enqueue(update))
}
