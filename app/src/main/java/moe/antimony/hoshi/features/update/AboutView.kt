package moe.antimony.hoshi.features.update

import moe.antimony.hoshi.features.dictionary.openPopupExternalLink
import android.content.res.Resources
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import moe.antimony.hoshi.ui.resolve
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SeiunWebsite
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold
import moe.antimony.hoshi.features.settings.SettingsLoadState
import moe.antimony.hoshi.features.settings.collectAsSettingsLoadState
import moe.antimony.hoshi.features.storage.StorageCleanupCategoryId
import moe.antimony.hoshi.features.storage.StorageCleanupReport
import moe.antimony.hoshi.features.video.StoredVideos
import moe.antimony.hoshi.features.video.storedVideos
import java.io.File
import java.util.Locale

// Repo URL is driven by [UpdateConfig] so a fork can repoint the About-screen link by
// editing one constant.
private const val GitHubRepositoryUrl = UpdateConfig.REPO_URL

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AboutScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val appContainer = LocalHoshiAppContainer.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var transferBusy by remember { mutableStateOf(false) }
    val recordLoadState = appContainer.updateDownloadStore.record.collectAsSettingsLoadState()
    val record = (recordLoadState as? SettingsLoadState.Loaded)?.value
    LaunchedEffect(appContainer, lifecycleOwner, record?.downloadId) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                try {
                    // The final refresh validates the private APK. Do not rehash it every second.
                    val status = appContainer.updateDownloadManager.refresh()?.status
                    if (status?.isInFlight != true) return@repeatOnLifecycle
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A transient provider error can be retried on the next visible refresh.
                }
                delay(1_000)
            }
        }
    }
    val actionableRecord = record?.takeIf { it.shouldSurfaceInAbout(BuildConfig.VERSION_NAME) }
    var checkState by remember { mutableStateOf<AboutUpdateCheckState>(AboutUpdateCheckState.Idle) }
    var cleanupState by remember { mutableStateOf<StorageCleanupUiState>(StorageCleanupUiState.Idle) }
    var pendingCleanupConfirmation by remember { mutableStateOf<StorageCleanupReport?>(null) }
    var pendingAvailableUpdate by remember { mutableStateOf<AvailableUpdate?>(null) }
    var updatePromptMessage by remember { mutableStateOf<String?>(null) }
    val edition by appContainer.updateDownloadStore.edition.collectAsState(initial = null)
    var videosToLeave by remember { mutableStateOf<StoredVideos?>(null) }

    suspend fun checkForUpdate() {
        checkState = AboutUpdateCheckState.Checking
        checkState = runCatching {
            withContext(Dispatchers.IO) {
                appContainer.updateCheckService.check(ignoreSkipped = true)
            }
        }.fold(
            onSuccess = { outcome ->
                if (outcome is UpdateCheckOutcome.Available) {
                    pendingAvailableUpdate = outcome.update
                }
                AboutUpdateCheckState.Result(outcome)
            },
            onFailure = { error ->
                AboutUpdateCheckState.Error(
                    error.localizedMessage
                        ?: resources.getString(R.string.about_update_check_failed),
                )
            },
        )
    }

    /** Looks for the chosen edition at once, so the checkbox leads straight to its download. */
    fun chooseEdition(chosen: AppEdition) {
        transferBusy = true
        scope.launch {
            try {
                appContainer.updateDownloadManager.chooseEdition(chosen)
                checkForUpdate()
            } finally {
                transferBusy = false
            }
        }
    }

    videosToLeave?.let { videos ->
        LeaveVideosDialog(videos, onCancel = { videosToLeave = null }) {
            videosToLeave = null
            chooseEdition(AppEdition.WithoutVideo)
        }
    }

    pendingCleanupConfirmation?.let { report ->
        AlertDialog(
            onDismissRequest = { pendingCleanupConfirmation = null },
            title = { Text(stringResource(R.string.about_storage_cleanup_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.about_storage_cleanup_confirm_message_format,
                        formatStorageSize(report.totalSizeBytes),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingCleanupConfirmation = null
                        scope.launch {
                            cleanupState = StorageCleanupUiState.Cleaning(report)
                            cleanupState = runCatching {
                                withContext(Dispatchers.IO) {
                                    appContainer.storageCleanupRepository.clean(report)
                                }
                            }.fold(
                                onSuccess = { StorageCleanupUiState.Ready(it) },
                                onFailure = { error ->
                                    StorageCleanupUiState.Error(
                                        error.localizedMessage
                                            ?: resources.getString(R.string.about_storage_cleanup_failed),
                                    )
                                },
                            )
                        }
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCleanupConfirmation = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    pendingAvailableUpdate?.let { update ->
        AvailableUpdatePromptDialog(
            versionName = update.versionName,
            edition = update.edition,
            message = updatePromptMessage,
            onLater = {
                pendingAvailableUpdate = null
                updatePromptMessage = null
            },
            onSkip = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        appContainer.updateDownloadStore.skip(update)
                    }
                    pendingAvailableUpdate = null
                    updatePromptMessage = null
                }
            },
            onDownload = {
                scope.launch {
                    val outcome = runCatching {
                        withContext(Dispatchers.IO) {
                            appContainer.updateCheckService.download(update)
                        }
                    }.fold(
                        onSuccess = { AboutUpdateCheckState.Result(it) },
                        onFailure = { error ->
                            AboutUpdateCheckState.Error(
                                error.localizedMessage
                                    ?: resources.getString(R.string.about_update_download_failed),
                            )
                        },
                    )
                    checkState = outcome
                    if (outcome is AboutUpdateCheckState.Error) {
                        updatePromptMessage = outcome.message
                    } else {
                        pendingAvailableUpdate = null
                        updatePromptMessage = null
                    }
                }
            },
        )
    }

    SettingsDetailScaffold(
        title = stringResource(R.string.settings_about),
        onClose = onClose,
        modifier = modifier,
    ) { innerPadding ->
        if (recordLoadState !is SettingsLoadState.Loaded) return@SettingsDetailScaffold
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                AboutCard {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                        headlineContent = { Text(stringResource(R.string.app_name)) },
                        supportingContent = {
                            Column {
                                Text(
                                    stringResource(
                                        R.string.about_version_format,
                                        BuildConfig.VERSION_NAME,
                                        BuildConfig.VERSION_CODE,
                                    ),
                                )
                                FlowRow {
                                    SeiunWebsite.Support.Link(R.string.about_support)
                                    SeiunWebsite.Privacy.Link(R.string.about_privacy_policy)
                                }
                            }
                        },
                    )
                }
            }
            item {
                AboutCard {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            text = "GitHub",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.about_github_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(16.dp))
                        OutlinedButton(
                            onClick = {
                                context.openPopupExternalLink(GitHubRepositoryUrl)
                            },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            Text("GitHub")
                        }
                    }
                }
            }
            // ---- Attribution / credits card ----
            // Seiun is a fork of HuangAntimony's Android EPUB reader, which is
            // itself a recreation of Manhhao's web/iOS Hoshi Reader. Per GPLv3's
            // conspicuous-notice requirement, surface both upstreams + the license +
            // a short list of the open-source libraries the manga reading flow leans
            // on heavily so users know what they're standing on.
            item {
                AboutCard {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.about_credits),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.about_credits_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        CreditRow(
                            label = stringResource(R.string.about_credit_android),
                            description = stringResource(R.string.about_credit_android_body),
                            url = "https://github.com/HuangAntimony/Hoshi-Reader-Android",
                            context = context,
                        )
                        Spacer(Modifier.height(10.dp))
                        CreditRow(
                            label = stringResource(R.string.about_credit_original),
                            description = stringResource(R.string.about_credit_original_body),
                            url = "https://github.com/Manhhao/Hoshi-Reader",
                            context = context,
                        )
                        Spacer(Modifier.height(10.dp))
                        CreditRow(
                            label = stringResource(R.string.about_credit_mokuro),
                            description = stringResource(R.string.about_credit_mokuro_body),
                            url = "https://github.com/kha-white/mokuro",
                            context = context,
                        )
                        Spacer(Modifier.height(10.dp))
                        CreditRow(
                            label = stringResource(R.string.about_credit_mokuro_reader),
                            description = stringResource(R.string.about_credit_mokuro_reader_body),
                            url = "https://github.com/Gnathonic/mokuro-reader",
                            context = context,
                        )
                        Spacer(Modifier.height(10.dp))
                        CreditRow(
                            label = stringResource(R.string.about_credit_yomitan),
                            description = stringResource(R.string.about_credit_yomitan_body),
                            url = "https://github.com/yomidevs/yomitan",
                            context = context,
                        )
                        Spacer(Modifier.height(10.dp))
                        CreditRow(
                            label = stringResource(R.string.about_credit_anki),
                            description = stringResource(R.string.about_credit_anki_body),
                            url = "https://github.com/ankidroid/Anki-Android",
                            context = context,
                        )
                        Spacer(Modifier.height(16.dp))
                        // License row — GPLv3 requires conspicuous notice in the running
                        // program, satisfied here.
                        Text(
                            text = stringResource(R.string.about_license_heading),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.about_license_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                context.openPopupExternalLink("https://www.gnu.org/licenses/gpl-3.0.html")
                            },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            Text(stringResource(R.string.about_open_gpl))
                        }
                    }
                }
            }
            item {
                AboutCard {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.about_storage_cleanup),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = storageCleanupStatusText(resources, cleanupState),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val report = cleanupState.reportOrNull()
                        if (report != null && report.categories.isNotEmpty()) {
                            Spacer(Modifier.height(12.dp))
                            report.categories.forEach { category ->
                                Text(
                                    text = resources.getString(
                                        R.string.about_storage_category_format,
                                        resources.getString(category.id.titleRes),
                                        formatStorageSize(category.sizeBytes),
                                        formatItemCount(resources, category.itemCount),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        cleanupState = StorageCleanupUiState.Scanning
                                        cleanupState = runCatching {
                                            withContext(Dispatchers.IO) {
                                                appContainer.storageCleanupRepository.scan()
                                            }
                                        }.fold(
                                            onSuccess = { StorageCleanupUiState.Ready(it) },
                                            onFailure = { error ->
                                                StorageCleanupUiState.Error(
                                                    error.localizedMessage
                                                        ?: resources.getString(R.string.about_storage_scan_failed),
                                                )
                                            },
                                        )
                                    }
                                },
                                enabled = !cleanupState.isBusy,
                            ) {
                                if (cleanupState == StorageCleanupUiState.Scanning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier
                                            .padding(end = 8.dp)
                                            .size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.CleaningServices,
                                        contentDescription = null,
                                        modifier = Modifier.padding(end = 8.dp),
                                    )
                                }
                                Text(stringResource(R.string.action_scan))
                            }
                            if (report?.hasCleanableItems == true) {
                                OutlinedButton(
                                    onClick = { pendingCleanupConfirmation = report },
                                    enabled = !cleanupState.isBusy,
                                ) {
                                    Text(stringResource(R.string.about_clean_up))
                                }
                            }
                        }
                    }
                }
            }
            item {
                AboutCard {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.about_updates),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = aboutUpdateStatus(checkState, actionableRecord).resolve(resources),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        (checkState as? AboutUpdateCheckState.Error)?.let { error ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = error.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Button(
                                onClick = { scope.launch { checkForUpdate() } },
                                enabled = checkState !is AboutUpdateCheckState.Checking,
                            ) {
                                if (checkState is AboutUpdateCheckState.Checking) {
                                    CircularProgressIndicator(
                                        modifier = Modifier
                                            .padding(end = 8.dp)
                                            .size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                                Text(stringResource(R.string.about_check_updates))
                            }
                            val downloadedFile = actionableRecord
                                ?.takeIf { it.status == UpdateDownloadRecordStatus.Downloaded }
                                ?.let { appContainer.updateDownloadManager.updateFile(it.fileName) }
                                ?.takeIf(File::isFile)
                            val availableUpdate = actionableRecord
                                ?.takeIf {
                                    it.status == UpdateDownloadRecordStatus.Available ||
                                        it.status == UpdateDownloadRecordStatus.Skipped ||
                                        it.status == UpdateDownloadRecordStatus.Failed
                                }
                                ?.toAvailableUpdate()
                            if (availableUpdate != null) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            checkState = runCatching {
                                                withContext(Dispatchers.IO) {
                                                    appContainer.updateCheckService.download(availableUpdate)
                                                }
                                            }.fold(
                                                onSuccess = { AboutUpdateCheckState.Result(it) },
                                                onFailure = { error ->
                                                    AboutUpdateCheckState.Error(
                                                        error.localizedMessage
                                                            ?: resources.getString(R.string.about_update_download_failed),
                                                    )
                                                },
                                            )
                                        }
                                    },
                                    enabled = checkState !is AboutUpdateCheckState.Checking,
                                ) {
                                    Text(stringResource(R.string.action_download))
                                }
                            }
                            if (downloadedFile != null) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            openDownloadedUpdate(context, downloadedFile, actionableRecord)?.let { message ->
                                                checkState = AboutUpdateCheckState.Error(message)
                                                appContainer.updateDownloadManager.refresh(actionableRecord.downloadId)
                                            }
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.padding(end = 8.dp),
                                    )
                                    Text(stringResource(R.string.action_install))
                                }
                            }
                        }
                        if (actionableRecord?.status?.isInFlight == true) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedButton(
                                    enabled = !transferBusy,
                                    onClick = {
                                        val update = actionableRecord.toAvailableUpdate() ?: return@OutlinedButton
                                        transferBusy = true
                                        scope.launch {
                                            try {
                                                appContainer.updateDownloadManager.retry(update)
                                                checkState = AboutUpdateCheckState.Idle
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                checkState = AboutUpdateCheckState.Error(resources.getString(R.string.about_update_download_failed))
                                            } finally {
                                                transferBusy = false
                                            }
                                        }
                                    },
                                ) { Text(stringResource(R.string.action_retry)) }
                                TextButton(
                                    enabled = !transferBusy,
                                    onClick = {
                                        val id = actionableRecord.downloadId ?: return@TextButton
                                        transferBusy = true
                                        scope.launch {
                                            try {
                                                appContainer.updateDownloadManager.cancel(id)
                                                checkState = AboutUpdateCheckState.Idle
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                checkState = AboutUpdateCheckState.Error(resources.getString(R.string.about_update_cancel_failed))
                                            } finally {
                                                transferBusy = false
                                            }
                                        }
                                    },
                                ) { Text(stringResource(R.string.action_cancel)) }
                            }
                        }
                        edition?.let { wanted ->
                            VideoEditionCheckbox(
                                edition = wanted,
                                enabled = !transferBusy && checkState !is AboutUpdateCheckState.Checking,
                            ) { chosen ->
                                scope.launch {
                                    val videos = if (BuildConfig.VIDEO_PLAYER && chosen == AppEdition.WithoutVideo) {
                                        appContainer.videoProgress.repository.storedVideos()
                                    } else null
                                    if (videos != null) videosToLeave = videos else chooseEdition(chosen)
                                }
                            }
                        }
                        TextButton(
                            onClick = { context.openPopupExternalLink(UpdateConfig.LATEST_RELEASE_URL) },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            Text(stringResource(R.string.about_latest_release))
                        }
                    }
                }
            }
        }
    }
}

/**
 * One row inside the Credits card: project name + one-sentence description + a tappable
 * link button. Kept compact (no Surface wrapper) so multiple rows stack densely.
 */
@Composable
private fun CreditRow(
    label: String,
    description: String,
    url: String,
    context: android.content.Context,
) {
    Column {
        Text(text = label, style = MaterialTheme.typography.titleSmall)
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
            onClick = {
                context.openPopupExternalLink(url)
            },
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                contentDescription = null,
                modifier = Modifier.size(14.dp).padding(end = 4.dp),
            )
            Text(text = url, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun AboutCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp,
    ) {
        content()
    }
}


private sealed interface StorageCleanupUiState {
    data object Idle : StorageCleanupUiState
    data object Scanning : StorageCleanupUiState
    data class Ready(val report: StorageCleanupReport) : StorageCleanupUiState
    data class Cleaning(val report: StorageCleanupReport) : StorageCleanupUiState
    data class Error(val message: String) : StorageCleanupUiState
}

private val StorageCleanupUiState.isBusy: Boolean
    get() = this == StorageCleanupUiState.Scanning || this is StorageCleanupUiState.Cleaning

private fun StorageCleanupUiState.reportOrNull(): StorageCleanupReport? =
    when (this) {
        is StorageCleanupUiState.Ready -> report
        is StorageCleanupUiState.Cleaning -> report
        else -> null
    }

private fun storageCleanupStatusText(resources: Resources, state: StorageCleanupUiState): String =
    when (state) {
        StorageCleanupUiState.Idle -> resources.getString(R.string.about_storage_cleanup_scan_hint)
        StorageCleanupUiState.Scanning -> resources.getString(R.string.about_storage_scanning)
        is StorageCleanupUiState.Cleaning -> resources.getString(R.string.about_storage_cleaning)
        is StorageCleanupUiState.Error -> state.message
        is StorageCleanupUiState.Ready -> {
            if (state.report.hasCleanableItems) {
                resources.getString(
                    R.string.about_storage_cleanable_format,
                    formatStorageSize(state.report.totalSizeBytes),
                    state.report.categories.size,
                )
            } else {
                resources.getString(R.string.about_storage_no_leftovers)
            }
        }
    }

private fun formatStorageSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB")
    var value = bytes.toDouble() / 1024.0
    units.forEachIndexed { index, unit ->
        val isLast = index == units.lastIndex
        if (value < 1024.0 || isLast) {
            return if (value < 10.0) {
                "%.1f %s".format(Locale.US, value, unit)
            } else {
                "%.0f %s".format(Locale.US, value, unit)
            }
        }
        value /= 1024.0
    }
    return "$bytes B"
}

private fun formatItemCount(resources: Resources, count: Int): String =
    resources.getQuantityString(R.plurals.about_item_count, count, count)

private val StorageCleanupCategoryId.titleRes: Int
    get() = when (this) {
        StorageCleanupCategoryId.AnkiMediaCache -> R.string.about_storage_category_anki_media_cache
        StorageCleanupCategoryId.EpubImportResidue -> R.string.about_storage_category_epub_import_residue
        StorageCleanupCategoryId.BackupRestoreResidue -> R.string.about_storage_category_backup_restore_residue
        StorageCleanupCategoryId.DictionaryImportResidue -> R.string.about_storage_category_dictionary_import_residue
        StorageCleanupCategoryId.LocalAudioImportResidue -> R.string.about_storage_category_local_audio_import_residue
        StorageCleanupCategoryId.OrphanSasayakiAudio -> R.string.about_storage_category_orphan_sasayaki_audio
        StorageCleanupCategoryId.SyncDownloadResidue -> R.string.about_storage_category_sync_download_residue
    }
