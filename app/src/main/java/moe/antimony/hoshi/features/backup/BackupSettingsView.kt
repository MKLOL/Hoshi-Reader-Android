package moe.antimony.hoshi.features.backup

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold
import moe.antimony.hoshi.importing.FileImportContent
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.importMessageResource
import moe.antimony.hoshi.importing.validateImportFile
import moe.antimony.hoshi.ui.HoshiBlockingProgressOverlay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupSettingsView(
    onClose: () -> Unit,
    onBooksRestored: () -> Unit,
    modifier: Modifier = Modifier,
    repository: HoshiBackupRepository = LocalHoshiAppContainer.current.backupRepository,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var operation by remember { mutableStateOf<BackupOperation?>(null) }
    // While the library is still the old one: a large file or a slow import can take a while.
    var cancelRestore by remember { mutableStateOf<(() -> Unit)?>(null) }
    // Kept across a rotation: the question belongs to the file the user has already picked.
    var pendingRestore by rememberSaveable(stateSaver = PendingRestore.Saver) { mutableStateOf<PendingRestore?>(null) }
    val booksBackupSaved = stringResource(R.string.backup_books_saved)
    val booksBackupSaveFailed = stringResource(R.string.backup_books_save_failed)
    val dictionariesBackupSaved = stringResource(R.string.backup_dictionaries_saved)
    val dictionariesBackupSaveFailed = stringResource(R.string.backup_dictionaries_save_failed)
    val backupSavedUnchecked = stringResource(R.string.backup_saved_unchecked)
    val booksExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null || operation != null) return@rememberLauncherForActivityResult
        operation = BackupOperation.Exporting
        scope.launch {
            val result = runCatching {
                repository.exportBooks(context.contentResolver, uri)
            }
            operation = null
            snackbarHostState.showSnackbar(
                when (result.getOrNull()) {
                    true -> booksBackupSaved
                    false -> backupSavedUnchecked
                    null -> result.exceptionOrNull().saveFailure(context, booksBackupSaveFailed)
                },
            )
        }
    }
    val dictionariesExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null || operation != null) return@rememberLauncherForActivityResult
        operation = BackupOperation.Exporting
        scope.launch {
            val result = runCatching {
                repository.exportDictionaries(context.contentResolver, uri)
            }
            operation = null
            snackbarHostState.showSnackbar(
                when (result.getOrNull()) {
                    true -> dictionariesBackupSaved
                    false -> backupSavedUnchecked
                    null -> result.exceptionOrNull().saveFailure(context, dictionariesBackupSaveFailed)
                },
            )
        }
    }
    /** Restoring replaces everything of its kind, so a picked file is only asked about. */
    fun askToRestore(collection: BackupCollection, uri: Uri?) {
        if (uri == null || operation != null) return
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { context.contentResolver.validateImportFile(uri, ImportFileType.HoshiBackup) }
            }.onSuccess { name ->
                pendingRestore = PendingRestore(collection, uri, name.ifBlank { uri.lastPathSegment.orEmpty() })
            }.onFailure { snackbarHostState.showSnackbar(it.restoreFailure(context, collection)) }
        }
    }
    fun restore(request: PendingRestore) {
        pendingRestore = null
        operation = BackupOperation.Restoring
        scope.launch {
            val job = coroutineContext.job
            cancelRestore = {
                // Still drawn until the next frame, when the library may be the new one already.
                if (cancelRestore != null) {
                    cancelRestore = null
                    job.cancel()
                }
            }
            // On the thread of the button, so a tap either comes first or finds it gone.
            val beforeReplacing: suspend () -> Unit = { withContext(Dispatchers.Main.immediate) { cancelRestore = null } }
            val result = runCatching {
                when (request.collection) {
                    BackupCollection.Books -> repository.restoreBooks(context.contentResolver, request.uri, beforeReplacing)
                    BackupCollection.Dictionaries -> repository.restoreDictionaries(context.contentResolver, request.uri, beforeReplacing)
                }
            }
            cancelRestore = null
            operation = null
            // Cancelled: nothing was replaced, and the user knows why.
            if (result.isFailure && !isActive) return@launch
            if (result.isSuccess && request.collection == BackupCollection.Books) onBooksRestored()
            result.onSuccess { snackbarHostState.showRestored(context, request.collection, it) }
                .onFailure { snackbarHostState.showSnackbar(it.restoreFailure(context, request.collection)) }
        }
    }
    val booksImporter = rememberLauncherForActivityResult(FileImportContent()) { askToRestore(BackupCollection.Books, it) }
    val dictionariesImporter = rememberLauncherForActivityResult(FileImportContent()) { askToRestore(BackupCollection.Dictionaries, it) }

    pendingRestore?.let { request ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text(stringResource(request.collection.question)) },
            text = { Text(stringResource(request.collection.consequence, request.fileName)) },
            confirmButton = {
                TextButton(onClick = { restore(request) }) {
                    Text(stringResource(R.string.backup_action_restore), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    SettingsDetailScaffold(
        title = stringResource(R.string.settings_backup),
        onClose = {
            if (operation == null) {
                onClose()
            }
        },
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                item {
                    BackupSection(
                        title = stringResource(R.string.backup_books),
                        footer = null,
                        onBackup = { booksExporter.launch(booksBackupFileName()) },
                        onRestore = { booksImporter.launch(ImportFileType.HoshiBackup.mimeTypes) },
                        enabled = operation == null,
                    )
                }
                item {
                    BackupSection(
                        title = stringResource(R.string.backup_dictionaries),
                        footer = stringResource(R.string.backup_restore_overwrites),
                        onBackup = { dictionariesExporter.launch(dictionariesBackupFileName()) },
                        onRestore = { dictionariesImporter.launch(ImportFileType.HoshiBackup.mimeTypes) },
                        enabled = operation == null,
                    )
                }
            }
            operation?.let { current ->
                HoshiBlockingProgressOverlay(
                    stringResource(current.labelRes),
                    modifier = Modifier.fillMaxSize(),
                    onCancel = cancelRestore,
                )
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

private enum class BackupCollection(
    @param:StringRes val question: Int,
    @param:StringRes val consequence: Int,
    @param:StringRes val restored: Int,
    @param:StringRes val restoreFailed: Int,
) {
    Books(
        R.string.backup_replace_books_title, R.string.backup_replace_books_message,
        R.string.backup_books_restored, R.string.backup_books_restore_failed,
    ),
    Dictionaries(
        R.string.backup_replace_dictionaries_title, R.string.backup_replace_dictionaries_message,
        R.string.backup_dictionaries_restored, R.string.backup_dictionaries_restore_failed,
    ),
}

/** A picked backup the user has not agreed to yet. */
private data class PendingRestore(val collection: BackupCollection, val uri: Uri, val fileName: String) {
    companion object {
        val Saver = listSaver<PendingRestore?, String>(
            save = { request -> request?.let { listOf(it.collection.name, it.uri.toString(), it.fileName) }.orEmpty() },
            restore = { saved -> saved.takeIf { it.size == 3 }?.let { PendingRestore(BackupCollection.valueOf(it[0]), Uri.parse(it[1]), it[2]) } },
        )
    }
}

/** The app's own words or a general sentence, never a library's English message. */
private fun Throwable.restoreFailure(context: Context, collection: BackupCollection): String =
    context.getString(importMessageResource ?: collection.restoreFailed)

/** [CorruptBackupException] speaks about a file the user picked, which a backup being made is not. */
private fun Throwable?.saveFailure(context: Context, general: String): String =
    this?.takeIf { it !is CorruptBackupException }?.importMessageResource?.let(context::getString) ?: general

/** That it is done, and what was damaged in the backup, which stays until the user has read it. */
private suspend fun SnackbarHostState.showRestored(context: Context, collection: BackupCollection, report: BackupRestoreReport) {
    val done = context.getString(collection.restored)
    val damaged = listOfNotNull(
        report.kept.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.backup_restored_kept, it.joinToString()) },
        report.lost.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.backup_restored_lost, it.joinToString()) },
    )
    if (damaged.isEmpty()) showSnackbar(done)
    else showSnackbar((listOf(done) + damaged).joinToString("\n"), withDismissAction = true, duration = SnackbarDuration.Indefinite)
}

@Composable
private fun BackupSection(
    title: String,
    footer: String?,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    enabled: Boolean,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
    BackupGroupCard {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Icon(Icons.Rounded.Upload, contentDescription = null) },
            headlineContent = { Text(stringResource(R.string.backup_action_backup)) },
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onBackup),
        )
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Icon(Icons.Rounded.Download, contentDescription = null) },
            headlineContent = { Text(stringResource(R.string.backup_action_restore)) },
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onRestore),
        )
    }
    footer?.let { text ->
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun BackupGroupCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp,
    ) {
        Column(content = { content() })
    }
}

private enum class BackupOperation(val labelRes: Int) {
    Exporting(R.string.backup_archiving),
    Restoring(R.string.backup_restoring),
}
