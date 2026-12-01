package moe.antimony.hoshi.features.ai

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.v3.InMemoryPreferencesDataStore
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AiChatReviewRegressionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun tableInsideQuoteCanBeMeasuredAndRead() {
        compose.setContent {
            MaterialTheme { MarkdownText("> | From | To |\n> | --- | --- |\n> | Osaka | Kyoto |") }
        }
        compose.onNodeWithText("Kyoto").assertIsDisplayed()
    }

    @Test
    fun editingAcrossProvidersThenClosingKeepsEachProvidersOwnKey() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as HoshiApplication).appContainer
        val repo = AiChatSettingsRepository(InMemoryPreferencesDataStore(), "Test prompt")
        val settings = runBlocking {
            repo.setApiKey(ChatModelCatalog.anthropic, "second-original")
            repo.settings.first()
        }
        val open = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                if (open.value) AiChatSettingsContent(settings, repo, container.appScope)
            }
        }
        fun keyField(provider: ChatProvider) = compose.onNode(
            hasSetTextAction() and hasText(context.getString(R.string.ai_settings_provider_api_key_format, provider.displayName)),
        )
        keyField(ChatModelCatalog.openAI).performTextReplacement("first-edited")
        compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.ai_settings_model_id)))
            .performTextReplacement("claude-sonnet-4-6")
        keyField(ChatModelCatalog.anthropic).performTextReplacement("second-edited")
        compose.runOnIdle { open.value = false }
        compose.waitUntil(5_000) {
            runBlocking { repo.apiKey(ChatModelCatalog.anthropic) == "second-edited" }
        }
        runBlocking {
            assertEquals("first-edited", repo.apiKey(ChatModelCatalog.openAI))
        }
    }
}
