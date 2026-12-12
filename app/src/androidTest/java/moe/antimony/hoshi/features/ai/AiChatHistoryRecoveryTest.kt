package moe.antimony.hoshi.features.ai

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AiChatHistoryRecoveryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun damagedHistoryIsDistinguishedFromNoChats() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val empty = context.getString(R.string.ai_chat_history_empty)
        val warning = context.getString(R.string.ai_chat_history_incomplete)
        val log = mutableStateOf(AiChatLog())
        compose.setContent {
            MaterialTheme {
                AiChatHistoryView(log.value, LookupPopupOptions(isVertical = false), onClose = {})
            }
        }
        compose.onNodeWithText(empty).assertIsDisplayed()
        compose.onNodeWithText(warning).assertDoesNotExist()
        compose.runOnIdle { log.value = AiChatLog(incomplete = true) }
        compose.onNodeWithText(warning).assertIsDisplayed()
        compose.onNodeWithText(empty).assertDoesNotExist()
    }
}
