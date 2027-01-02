package moe.antimony.hoshi.features.sync.http

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SeiunWebsite
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.network.HttpEndpoints

/**
 * Hosted sign-in keeps the token private. The advanced editor remains available for custom servers.
 * Lives under Settings → Advanced → Book Sync alongside (but independent of) the
 * iOS-shared Google Drive sync.
 */
@Composable
fun HttpSyncSettingsView(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val appContainer = LocalHoshiAppContainer.current
    val repository = appContainer.httpSyncSettingsRepository
    val manualSync = appContainer.httpSyncManualSync
    val scope = appContainer.appScope
    val settings by repository.settings.collectAsStateWithLifecycle(initialValue = null)

    val status by manualSync.status.collectAsStateWithLifecycle()

    val saved = settings ?: return
    var custom by rememberSaveable(saved.baseUrl, saved.isConfigured) {
        mutableStateOf(saved.baseUrl != HttpSyncSettings.DEFAULT_BASE_URL && saved.baseUrl.isNotBlank())
    }
    if (!custom) {
        BookSyncAccountScreen(
            settings = saved,
            status = status,
            onLogin = { name, password ->
                repository.signIn(name, password)
                manualSync.start()
            },
            onDisconnect = { repository.update { it.copy(bearerToken = "") } },
            onSync = { manualSync.start() },
            onStop = manualSync::cancel,
            onCustom = { custom = true },
            onClose = onClose,
            modifier = modifier,
        )
        return
    }
    HttpSyncSettingsScreen(
        settings = saved,
        onUseSeiun = { custom = false },
        status = status,
        onSave = { baseUrl, token ->
            scope.launch { repository.update { it.copy(baseUrl = baseUrl, bearerToken = token) } }
        },
        onSync = { baseUrl, token ->
            scope.launch {
                // Persist the text visible at the tap before sync reads its settings.
                repository.update { it.copy(baseUrl = baseUrl, bearerToken = token) }
                manualSync.start()
            }
        },
        onStop = manualSync::cancel,
        onClose = onClose,
        modifier = modifier,
    )
}

/** Other settings are saved as they change. These wait for Save, so leaving with a change asks first. */
@Composable
internal fun HttpSyncSettingsScreen(
    settings: HttpSyncSettings?,
    status: SyncStatus,
    onSave: (String, String) -> Unit,
    onSync: (String, String) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onUseSeiun: (() -> Unit)? = null,
) {
    val draft = settings?.let { rememberHttpSyncDraft(it) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    SettingsDetailScaffold(
        title = stringResource(R.string.http_sync_title),
        onClose = { if (settings != null && draft?.differsFrom(settings) == true) leaving = true else onClose() },
        modifier = modifier,
    ) { innerPadding ->
        if (settings == null || draft == null) return@SettingsDetailScaffold
        HttpSyncSettingsContent(settings, status, onSave, onSync, onStop, innerPadding, draft, onUseSeiun)
        if (leaving) AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text(stringResource(R.string.http_sync_unsaved_title)) },
            text = { Text(stringResource(R.string.http_sync_unsaved_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        leaving = false
                        onSave(draft.baseUrl, draft.token)
                        onClose()
                    },
                    enabled = draft.canBeSaved(settings),
                ) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = {
                TextButton(onClick = { leaving = false; onClose() }) { Text(stringResource(R.string.action_discard)) }
            },
        )
    }
}

/**
 * The address and token as typed. They stay private to this screen until a deliberate Save or Sync
 * now. In particular, never send an existing token to a newly typed origin.
 */
internal class HttpSyncDraft(baseUrl: String, token: String) {
    var baseUrl by mutableStateOf(baseUrl)
        private set
    var token by mutableStateOf(token)

    fun editUrl(value: String) {
        token = tokenForEditedUrl(baseUrl, value, token)
        baseUrl = value
    }

    val server: String get() = baseUrl.migratedBookSyncUrl().trim().trimEnd('/')

    fun differsFrom(settings: HttpSyncSettings): Boolean =
        server != settings.baseUrl || token.trim() != settings.bearerToken

    fun isComplete(settings: HttpSyncSettings): Boolean = settings.copy(baseUrl = baseUrl, bearerToken = token).isConfigured

    fun canBeSaved(settings: HttpSyncSettings): Boolean = isComplete(settings) || token.isBlank()

    companion object {
        val Saver = listSaver<HttpSyncDraft, String>({ listOf(it.baseUrl, it.token) }, { HttpSyncDraft(it[0], it[1]) })
    }
}

@Composable
internal fun rememberHttpSyncDraft(settings: HttpSyncSettings): HttpSyncDraft =
    rememberSaveable(saver = HttpSyncDraft.Saver) { HttpSyncDraft(settings.baseUrl, settings.bearerToken) }

internal fun tokenForEditedUrl(oldUrl: String, newUrl: String, token: String): String =
    if (HttpEndpoints.sameOrigin(oldUrl.migratedBookSyncUrl().trim(), newUrl.migratedBookSyncUrl().trim())) token else ""

@Composable
internal fun HttpSyncSettingsContent(
    settings: HttpSyncSettings,
    status: SyncStatus,
    onSave: (String, String) -> Unit,
    onSync: (String, String) -> Unit,
    onStop: () -> Unit,
    innerPadding: PaddingValues = PaddingValues(),
    draft: HttpSyncDraft = rememberHttpSyncDraft(settings),
    onUseSeiun: (() -> Unit)? = null,
) {
    var tokenVisible by remember { mutableStateOf(false) }
    val changed = draft.differsFrom(settings)
    val configured = draft.isComplete(settings)
    Column(
        modifier = Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.http_sync_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = draft.baseUrl,
            onValueChange = draft::editUrl,
            label = { Text(stringResource(R.string.http_sync_base_url)) },
            placeholder = { Text(HttpSyncSettings.DEFAULT_BASE_URL) },
            singleLine = true,
            supportingText = { Text(stringResource(R.string.http_sync_base_url_hint, HttpSyncSettings.DEFAULT_BASE_URL)) },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = draft.token,
            onValueChange = { draft.token = it },
            label = { Text(stringResource(R.string.http_sync_bearer_token)) },
            singleLine = true,
            visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                    Icon(
                        imageVector = if (tokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = stringResource(
                            if (tokenVisible) R.string.http_sync_hide_token else R.string.http_sync_show_token,
                        ),
                    )
                }
            },
            supportingText = { Text(stringResource(R.string.http_sync_token_hint)) },
            modifier = Modifier.fillMaxWidth(),
        )
        if (!settings.isConfigured && onUseSeiun != null) {
            TextButton(onClick = onUseSeiun) { Text(stringResource(R.string.http_sync_use_seiun)) }
        } else if (draft.server == HttpSyncSettings.DEFAULT_BASE_URL) {
            SeiunWebsite.Account.Link(
                if (draft.token.isBlank()) R.string.http_sync_get_token else R.string.http_sync_manage_account,
            )
        }
        if (changed) {
            OutlinedButton(
                onClick = { onSave(draft.baseUrl, draft.token) },
                enabled = draft.canBeSaved(settings),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        }
        SyncNowButton(
            enabled = configured && status !is SyncStatus.Running,
            running = status is SyncStatus.Running,
            onClick = { onSync(draft.baseUrl, draft.token) },
        )
        if (status is SyncStatus.Running) {
            OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.http_sync_stop))
            }
        }
        if (status !is SyncStatus.Done || !changed) {
            HttpSyncStatusLine(status.forAccount(settings))
        }
    }
}

@Composable
internal fun SyncNowButton(
    enabled: Boolean,
    running: Boolean,
    onClick: () -> Unit,
) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        if (running) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.size(12.dp))
            Text(stringResource(R.string.http_sync_running))
        } else {
            Text(stringResource(R.string.http_sync_now))
        }
    }
}

@Composable
internal fun HttpSyncStatusLine(status: SyncStatus) {
    if (status is SyncStatus.Running) {
        val progress = status.progress
        if (progress == null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.http_sync_starting))
            }
        } else {
            SyncProgressView(progress)
        }
        return
    }
    val (text, color) = when (status) {
        SyncStatus.Idle -> "" to MaterialTheme.colorScheme.onSurfaceVariant
        is SyncStatus.Running -> "" to MaterialTheme.colorScheme.onSurfaceVariant
        is SyncStatus.Done -> {
            val errors = status.result.errors.map { error ->
                val localized = status.result.localizedErrors[error] ?: return@map error
                val text = stringResource(localized.messageResource)
                if (localized.book.isNullOrEmpty()) text else "${localized.book}: $text"
            } + status.result.readerSettingsErrors.map { stringResource(it.messageResource) }
            status.result.onPacksShown?.let { acknowledge ->
                LaunchedEffect(acknowledge) { withContext(Dispatchers.IO) { acknowledge() } }
            }
            val packs = status.result.mangaPacks
            val summaryParts = status.result.summaryParts(includePacks = false).toMutableList()
            val changes = buildList {
                if (packs.translations.isNotEmpty()) add(stringResource(
                    R.string.http_sync_pack_titles, packs.translations.values.joinToString(),
                ))
                if (packs.epubTranslations.isNotEmpty()) add(stringResource(
                    R.string.http_sync_epub_pack_titles, packs.epubTranslations.values.joinToString(),
                ))
                if (packs.mokuro.isNotEmpty()) add(stringResource(
                    R.string.http_sync_mokuro_titles, packs.mokuro.values.joinToString(),
                ))
            }
            if (status.result.uploadedReaderSettings) summaryParts += stringResource(R.string.http_sync_reader_settings_up)
            if (status.result.downloadedReaderSettings) summaryParts += stringResource(R.string.http_sync_reader_settings_down)
            val summary = summaryParts.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: status.result.summary()
            val errorBullets = errors.joinToString("\n") { " • $it" }
            val cloudLine = status.result.newCloudBooks.takeIf { it > 0 }?.let { count ->
                pluralStringResource(R.plurals.http_sync_new_cloud_books, count, count)
            }
            val nothingMoved = summaryParts.isEmpty()
            val unavailable = status.result.unavailableBooks.size
            // New manga, missing books or the errors are the news when nothing else moved:
            // "nothing to sync" would contradict them.
            val text = when {
                nothingMoved && changes.isNotEmpty() -> cloudLine
                cloudLine != null && nothingMoved -> cloudLine
                nothingMoved && (errors.isNotEmpty() || unavailable > 0) -> null
                else -> stringResource(R.string.http_sync_complete_format, summary) +
                    cloudLine?.let { "\n" + it }.orEmpty()
            }
            val unavailableLine = unavailable.takeIf { it > 0 }?.let { count ->
                pluralStringResource(R.plurals.http_sync_unavailable_books, count, count)
            }
            val report = (listOfNotNull(text) + changes + listOfNotNull(unavailableLine)).joinToString("\n")
            val errorText = when {
                errors.isEmpty() -> ""
                report.isEmpty() -> stringResource(R.string.http_sync_finished_with_errors) + "\n" + errorBullets
                else -> "\n" + stringResource(R.string.http_sync_errors) + "\n" + errorBullets
            }
            report + errorText to MaterialTheme.colorScheme.onSurface
        }
        is SyncStatus.Failed -> stringResource(
            R.string.http_sync_failed_format,
            status.messageResource?.let { stringResource(it) }
                ?: status.message ?: stringResource(R.string.http_sync_unknown_error),
        ) to MaterialTheme.colorScheme.error
    }
    if (text.isNotEmpty()) {
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

@Composable
private fun SyncProgressView(progress: HttpSyncProgress) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val fraction = progress.fraction
        if (fraction == null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Text(
            text = progress.messageResource?.let { stringResource(it) } ?: progress.message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        progress.detail?.takeIf { it.isNotBlank() }?.let { detail ->
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        progress.transfer?.let { transfer ->
            Text(transfer.volumeText().asString(), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(transfer.speedText().asString(), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
