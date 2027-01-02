package moe.antimony.hoshi.features.sync.http

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.asString

@Composable
internal fun HttpSyncOnboarding() {
    val container = LocalHoshiAppContainer.current
    val model: HttpSyncOnboardingViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                HttpSyncOnboardingViewModel(
                    container.httpSyncSettingsRepository,
                    container.httpSyncManualSync::start,
                    container.defaultDictionaryDownload,
                    syncStatus = container.httpSyncManualSync.status,
                ) as T
        },
    )
    val state by model.state.collectAsStateWithLifecycle()
    val status by container.httpSyncManualSync.status.collectAsStateWithLifecycle()
    HttpSyncOnboardingContent(
        state = state,
        status = status,
        onUseToken = model::useToken,
        onLogin = model::signIn,
        onWithoutToken = model::withoutToken,
        onFinishLater = model::finishLater,
        onDismissStatus = model::dismissStatus,
        onEditToken = model::editToken,
        onStop = {
            container.httpSyncManualSync.cancel()
            model.dismissStatus()
        },
        onDownloadDictionaries = model::downloadDictionaries,
        onSkipDictionaries = model::skipDictionaries,
    )
}

@Composable
internal fun HttpSyncOnboardingContent(
    state: HttpSyncOnboardingUiState,
    status: SyncStatus,
    onUseToken: (String) -> Unit,
    onLogin: (String, String) -> Unit,
    onWithoutToken: () -> Unit,
    onFinishLater: () -> Unit,
    onDismissStatus: () -> Unit,
    onEditToken: () -> Unit,
    onStop: () -> Unit,
    onDownloadDictionaries: () -> Unit = {},
    onSkipDictionaries: () -> Unit = {},
) {
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    // Drop the password as soon as the login step is no longer on screen.
    val credentials = remember(state.step) { BookSyncCredentials() }
    when (state.step) {
        HttpSyncOnboardingStep.Token -> AlertDialog(
            onDismissRequest = { if (!state.saving) onWithoutToken() },
            title = { Text(stringResource(
                if (state.customServer) R.string.http_sync_custom_title else R.string.http_sync_onboarding_title,
            )) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.customServer) {
                        Text(stringResource(R.string.http_sync_token_hint))
                        OutlinedTextField(
                            value = token,
                            onValueChange = { token = it },
                            enabled = !state.saving,
                            label = { Text(stringResource(R.string.http_sync_bearer_token)) },
                            singleLine = true,
                            visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                    Icon(
                                        if (tokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = stringResource(
                                            if (tokenVisible) R.string.http_sync_hide_token else R.string.http_sync_show_token,
                                        ),
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(stringResource(R.string.http_sync_onboarding_description))
                        BookSyncLoginFields(credentials, !state.saving)
                        state.loginError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                    }
                    if (state.saveFailed) OnboardingSaveError()
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (state.customServer) onUseToken(token) else onLogin(credentials.username, credentials.password)
                    },
                    enabled = !state.saving && (if (state.customServer) token.isNotBlank() else credentials.complete),
                ) {
                    Text(stringResource(when {
                        state.customServer -> R.string.http_sync_now
                        state.saving -> R.string.http_sync_signing_in
                        else -> R.string.http_sync_sign_in
                    }))
                }
            },
            dismissButton = {
                TextButton(onClick = onWithoutToken, enabled = !state.saving) {
                    Text(stringResource(R.string.http_sync_onboarding_without_token))
                }
            },
        )
        HttpSyncOnboardingStep.Later -> AlertDialog(
            onDismissRequest = { if (!state.saving) onFinishLater() },
            title = { Text(stringResource(R.string.http_sync_onboarding_later_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.http_sync_onboarding_later_description))
                    if (state.saveFailed) OnboardingSaveError()
                }
            },
            confirmButton = {
                TextButton(onClick = onFinishLater, enabled = !state.saving) {
                    Text(stringResource(R.string.action_done))
                }
            },
        )
        HttpSyncOnboardingStep.Status -> HttpSyncStatusDialog(
            status, onDismissStatus, onStop,
            // Only a token the server refused: a sync that ran with some errors kept a working one.
            onEditToken = onEditToken.takeIf { status.rejectsToken },
        )
        HttpSyncOnboardingStep.Dictionaries -> AlertDialog(
            onDismissRequest = { if (!state.installingDictionaries && !state.saving) onSkipDictionaries() },
            title = { Text(stringResource(R.string.onboarding_dictionaries_title)) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(stringResource(R.string.onboarding_dictionaries_description))
                    if (state.installingDictionaries) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.dictionaryProgress?.asString() ?: stringResource(R.string.dictionary_importing_default))
                    }
                    if (state.dictionaryInstallFailed) {
                        Text(stringResource(R.string.onboarding_dictionaries_failed), color = MaterialTheme.colorScheme.error)
                    }
                    if (state.saveFailed) OnboardingSaveError()
                    if (status is SyncStatus.Running) HttpSyncStatusLine(status)
                }
            },
            confirmButton = {
                TextButton(onClick = onDownloadDictionaries, enabled = !state.installingDictionaries && !state.saving) {
                    Text(stringResource(R.string.onboarding_dictionaries_download))
                }
            },
            dismissButton = {
                TextButton(onClick = onSkipDictionaries, enabled = !state.installingDictionaries && !state.saving) {
                    Text(stringResource(R.string.onboarding_dictionaries_skip))
                }
            },
        )
        HttpSyncOnboardingStep.Loading, HttpSyncOnboardingStep.Hidden -> Unit
    }
}

@Composable
private fun OnboardingSaveError() {
    Text(stringResource(R.string.http_sync_onboarding_save_failed), color = MaterialTheme.colorScheme.error)
}
