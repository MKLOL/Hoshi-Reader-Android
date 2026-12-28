package moe.antimony.hoshi.features.anki

import android.content.Context
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in only on an empty, disposable emulator with -e disposableAnkiGate true. */
@RunWith(AndroidJUnit4::class)
class AnkiFieldMappingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun fillPreservesCustomTemplatesAndSwitchingModelsRestoresThem() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableAnkiGate") == "true")
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = HoshiAppContainer(context)
        val repository = app.ankiSettingsRepository
        fun settings() = runBlocking { repository.settings.first() }
        val original = settings()
        assumeTrue(original == AnkiSettings())
        val deck = AnkiDeck(4L, "Mining ig")
        val lapis = AnkiNoteType(7L, "Lapis", listOf("Expression", "MainDefinition", "SentenceAudio"))
        val basic = AnkiNoteType(9L, "Basic", listOf("Front", "Back"))
        val vocabulary = AnkiNoteType(10L, "Vocabulary", listOf("Word", "English Definition"))
        val customAnswer = AnkiNoteType(11L, "Custom answer", listOf("Word", "My Definition", "Source"))
        val custom = "{single-glossary-Custom}"
        try {
            runBlocking {
                repository.update {
                    original.copy(
                        availableDecks = listOf(deck),
                        availableNoteTypes = listOf(lapis, basic, vocabulary, customAnswer),
                        selectedDeckId = deck.id,
                        selectedDeckName = deck.name,
                        selectedNoteTypeId = lapis.id,
                        selectedNoteTypeName = lapis.name,
                        fieldMappings = mapOf("MainDefinition" to custom),
                    )
                }
            }
            compose.setContent {
                CompositionLocalProvider(LocalHoshiAppContainer provides app) {
                    MaterialTheme { AnkiView(onClose = {}) }
                }
            }
            val menu = compose.onNode(hasScrollToIndexAction())
            val fill = context.getString(R.string.anki_fill_empty_fields)
            menu.performScrollToNode(hasText(fill))
            compose.onNodeWithText(fill).assertIsEnabled().performClick()
            compose.waitUntil(5_000) { settings().fieldMappings["SentenceAudio"] == "{sasayaki-audio}" }
            val filled = settings().fieldMappings
            assertEquals(custom, filled["MainDefinition"])
            assertEquals("{expression}", filled["Expression"])

            fun select(type: AnkiNoteType) {
                menu.performScrollToIndex(0)
                compose.onAllNodesWithText(context.getString(R.string.action_choose))[1].performClick()
                compose.onNodeWithText(type.name).performClick()
                compose.waitUntil(5_000) { settings().selectedNoteTypeId == type.id }
            }
            select(basic)
            assertEquals("{reading}<br>{glossary}", settings().fieldMappings["Back"])
            select(vocabulary)
            assertEquals("{glossary}", settings().fieldMappings["English Definition"])
            select(customAnswer)
            assertEquals(emptyMap<String, String>(), settings().fieldMappings)
            val hint = context.getString(R.string.anki_answer_hint)
            menu.performScrollToNode(hasText(hint))
            compose.onNodeWithText(hint).assertExists()
            select(lapis)
            assertEquals(filled, settings().fieldMappings)
        } finally {
            runBlocking { repository.update { original } }
        }
    }
}
