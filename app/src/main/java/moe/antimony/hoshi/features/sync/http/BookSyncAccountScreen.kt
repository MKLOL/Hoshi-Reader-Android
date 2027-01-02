package moe.antimony.hoshi.features.sync.http

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SeiunWebsite
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold

/** Passwords never enter saved instance state or the persistent settings store. */
internal class BookSyncCredentials {
    var username by mutableStateOf("")
    var password by mutableStateOf("")
    val complete: Boolean get() = username.isNotBlank() && password.isNotEmpty()
}

@Composable
internal fun BookSyncLoginFields(credentials: BookSyncCredentials, enabled: Boolean) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = credentials.username,
        onValueChange = { credentials.username = it },
        label = { Text(stringResource(R.string.http_sync_username)) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = credentials.password,
        onValueChange = { credentials.password = it },
        label = { Text(stringResource(R.string.http_sync_password)) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = stringResource(
                        if (visible) R.string.http_sync_hide_password else R.string.http_sync_show_password,
                    ),
                )
            }
        },
        supportingText = { Text(stringResource(R.string.http_sync_password_hint)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun BookSyncAccountScreen(
    settings: HttpSyncSettings,
    status: SyncStatus,
    onLogin: suspend (String, String) -> Unit,
    onDisconnect: suspend () -> Unit,
    onSync: () -> Unit,
    onStop: () -> Unit,
    onCustom: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val running = status is SyncStatus.Running
    fun perform(action: suspend () -> Unit) {
        if (busy || running) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: BookSyncLoginFailure) {
                error = failure.messageResource
            } catch (_: Exception) {
                error = R.string.http_sync_login_failed
            } finally {
                busy = false
            }
        }
    }
    SettingsDetailScaffold(
        title = stringResource(R.string.http_sync_title),
        onClose = onClose,
        modifier = modifier,
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (settings.isConfigured) {
                Text(
                    settings.username?.let { stringResource(R.string.http_sync_signed_in_as, it) }
                        ?: stringResource(R.string.http_sync_connected),
                    style = MaterialTheme.typography.titleMedium,
                )
                SyncNowButton(!busy && !running, running, onSync)
                if (running) {
                    OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.http_sync_stop))
                    }
                }
                HttpSyncStatusLine(status.forAccount(settings))
                SeiunWebsite.Account.Link(R.string.http_sync_manage_account)
                OutlinedButton(
                    onClick = { perform(onDisconnect) }, enabled = !busy && !running, modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.http_sync_disconnect)) }
            } else {
                val credentials = remember { BookSyncCredentials() }
                Text(stringResource(R.string.http_sync_hosted_description))
                BookSyncLoginFields(credentials, !busy)
                Button(
                    onClick = { perform { onLogin(credentials.username, credentials.password) } },
                    enabled = !busy && !running && credentials.complete,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (busy) R.string.http_sync_signing_in else R.string.http_sync_sign_in)) }
                SeiunWebsite.Account.Link(R.string.http_sync_create_account)
                TextButton(onClick = onCustom, enabled = !busy) { Text(stringResource(R.string.http_sync_custom_server)) }
            }
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        }
    }
}
