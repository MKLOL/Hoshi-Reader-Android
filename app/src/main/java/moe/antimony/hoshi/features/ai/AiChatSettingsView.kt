package moe.antimony.hoshi.features.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.ai.offline.OfflineTranslationSection
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold

/**
 * Settings for the manga translation feature: pick a model from a dropdown spanning multiple
 * providers (OpenAI, Anthropic, and cheaper / Chinese OpenAI-compatible providers — DeepSeek, Qwen,
 * Moonshot/Kimi), or enter a custom id. The API key is stored per provider (never synced). Only the
 * model-id string syncs (the provider is derived from it), so the sync wire shape is unchanged from
 * the original free-text model field.
 */
@Composable
fun AiChatSettingsScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = LocalHoshiAppContainer.current
    val repository = container.aiChatSettingsRepository
    val appScope = container.appScope
    val settings by repository.settings.collectAsStateWithLifecycle(initialValue = null)

    SettingsDetailScaffold(
        title = stringResource(R.string.ai_settings_translation_model),
        onClose = onClose,
        modifier = modifier,
    ) { innerPadding ->
        val loaded = settings ?: return@SettingsDetailScaffold
        AiChatSettingsContent(
            settings = loaded,
            repository = repository,
            writeScope = appScope,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        )
    }
}

private const val CUSTOM_MODEL_TAG = "__custom__"

@Composable
internal fun AiChatSettingsContent(
    settings: AiChatSettings,
    repository: AiChatSettingsRepository,
    writeScope: CoroutineScope,
    modifier: Modifier = Modifier,
) {
    // Picker selection: a known model id, or CUSTOM_MODEL_TAG when entering a custom id.
    var selectedModelId by rememberSaveable {
        mutableStateOf(
            if (ChatModelCatalog.isKnownModel(settings.model)) settings.model else CUSTOM_MODEL_TAG,
        )
    }
    var customModel by rememberSaveable {
        mutableStateOf(if (ChatModelCatalog.isKnownModel(settings.model)) "" else settings.model)
    }
    var promptText by rememberSaveable { mutableStateOf(settings.promptText) }
    var imagePromptText by rememberSaveable { mutableStateOf(settings.imagePromptText) }
    var apiKeyVisible by rememberSaveable { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }

    val effectiveModel = if (selectedModelId == CUSTOM_MODEL_TAG) customModel else selectedModelId
    val provider = ChatModelCatalog.providerForModelId(effectiveModel)

    val keyDrafts = remember { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    LaunchedEffect(provider) {
        val stored = repository.apiKey(provider)
        if (provider.id !in keyDrafts) keyDrafts[provider.id] = stored
    }

    // Submit every committed model/prompt draft, including a model-only selection.
    // API keys are persisted separately and never enter this flow.
    val editor = remember(repository, writeScope) { AiSettingsEditor(repository, writeScope, settings) }
    SideEffect { editor.edit(effectiveModel, promptText, imagePromptText) }
    DisposableEffect(editor) { onDispose { editor.flush() } }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.ai_settings_model_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Model picker
        Box {
            OutlinedButton(
                onClick = { modelMenuExpanded = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = currentModelLabel(
                        selectedModelId,
                        customModel,
                        stringResource(R.string.ai_settings_custom_model),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Icon(Icons.Rounded.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(
                expanded = modelMenuExpanded,
                onDismissRequest = { modelMenuExpanded = false },
            ) {
                ChatModelCatalog.providers.forEach { p ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                p.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = {},
                        enabled = false,
                    )
                    ChatModelCatalog.models.filter { it.provider == p }.forEach { m ->
                        DropdownMenuItem(
                            text = { Text(modelOptionLabel(m)) },
                            onClick = {
                                modelMenuExpanded = false
                                selectedModelId = m.id
                            },
                        )
                    }
                }
                // No "Custom…" entry: the model id field below is always editable, so picking a
                // pseudo-entry that blanks it would only lose the current value.
            }
        }

        // Always editable, not just after choosing "Custom…": the catalog is a shortcut, not a
        // restriction. Providers ship new model ids faster than this list is updated, so typing
        // one in must never require a new app build.
        OutlinedTextField(
            value = effectiveModel,
            onValueChange = { typed ->
                customModel = typed
                // A typed id that happens to be in the catalog snaps back to the catalog entry so
                // the dropdown label and the provider stay in agreement.
                selectedModelId = if (ChatModelCatalog.isKnownModel(typed)) typed else CUSTOM_MODEL_TAG
            },
            label = { Text(stringResource(R.string.ai_settings_model_id)) },
            singleLine = true,
            supportingText = {
                Text(
                    if (ChatModelCatalog.isKnownModel(effectiveModel)) {
                        stringResource(R.string.ai_settings_model_routes_format, provider.displayName)
                    } else if (provider.id == ChatModelCatalog.openAI.id) {
                        stringResource(R.string.ai_settings_model_any_openai)
                    } else {
                        stringResource(R.string.ai_settings_model_any_routes_format, provider.displayName)
                    },
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = keyDrafts[provider.id].orEmpty(),
            onValueChange = { value ->
                keyDrafts[provider.id] = value
                writeScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { repository.setApiKey(provider, value) }
            },
            label = { Text(stringResource(R.string.ai_settings_provider_api_key_format, provider.displayName)) },
            singleLine = true,
            supportingText = {
                Text(stringResource(R.string.ai_settings_api_key_help_format, provider.keysUrl))
            },
            visualTransformation = if (apiKeyVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                    Icon(
                        imageVector = if (apiKeyVisible) {
                            Icons.Rounded.VisibilityOff
                        } else {
                            Icons.Rounded.Visibility
                        },
                        contentDescription = if (apiKeyVisible) {
                            stringResource(R.string.ai_settings_hide_api_key)
                        } else {
                            stringResource(R.string.ai_settings_show_api_key)
                        },
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = promptText,
            onValueChange = { value -> promptText = value },
            label = { Text(stringResource(R.string.ai_settings_bubble_prompt)) },
            supportingText = { Text(stringResource(R.string.ai_settings_bubble_prompt_supporting)) },
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = imagePromptText,
            onValueChange = { value -> imagePromptText = value },
            label = { Text(stringResource(R.string.ai_settings_image_prompt)) },
            supportingText = { Text(stringResource(R.string.ai_settings_image_prompt_supporting)) },
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        HorizontalDivider()
        OfflineTranslationSection()
    }
}

private fun currentModelLabel(
    selectedModelId: String,
    customModel: String,
    customPlaceholder: String,
): String =
    if (selectedModelId == CUSTOM_MODEL_TAG) {
        if (customModel.isBlank()) customPlaceholder else customModel
    } else {
        ChatModelCatalog.optionForModelId(selectedModelId)?.displayName ?: selectedModelId
    }

private fun modelOptionLabel(option: ChatModelOption): String =
    option.note?.let { "${option.displayName} · $it" } ?: option.displayName

private data class EditedSyncedFields(
    val model: String,
    val promptText: String,
    val imagePromptText: String,
)

/** Confined to the UI scope. A newer draft cancels only the debounce, never a DataStore write. */
internal class AiSettingsEditor(
    private val repository: AiChatSettingsRepository,
    private val scope: CoroutineScope,
    initial: AiChatSettings,
) {
    private var submitted = EditedSyncedFields(initial.model, initial.promptText, initial.imagePromptText)
    private var draft = submitted
    private var pending: Job? = null

    fun edit(model: String, promptText: String, imagePromptText: String) {
        val next = EditedSyncedFields(model, promptText, imagePromptText)
        if (draft == next) return
        draft = next
        pending?.cancel()
        pending = scope.launch {
            delay(400)
            submit()
        }
    }

    fun flush() {
        pending?.cancel()
        submit()
    }

    private fun submit() {
        val fields = draft
        if (fields == submitted) return
        submitted = fields
        scope.launch {
            repository.update { current ->
                current.copy(
                    model = fields.model.trim().ifBlank { current.model },
                    promptText = fields.promptText,
                    imagePromptText = fields.imagePromptText,
                )
            }
        }
    }
}
