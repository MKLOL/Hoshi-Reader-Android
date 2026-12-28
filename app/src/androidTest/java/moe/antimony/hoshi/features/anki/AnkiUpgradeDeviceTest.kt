package moe.antimony.hoshi.features.anki

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AnkiUpgradeDeviceTest {
    @Test
    fun legacyLapisSurvivesProviderToggleAndReopeningPreferences() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("anki-upgrade-", ".preferences_pb", cache)
        val legacy = """
            {
              "selectedDeckId":42, "selectedDeckName":"Mining ig",
              "selectedNoteTypeId":7, "selectedNoteTypeName":"Lapis",
              "availableDecks":[{"id":42,"name":"Mining ig"}],
              "availableNoteTypes":[{"id":7,"name":"Lapis","fields":["Expression","SentenceAudio","ExpressionAudio","Hint"]}],
              "fieldMappings":{"Expression":"{expression}","SentenceAudio":"clip {sasayaki-audio}","Hint":" <b>custom</b> "},
              "allowDupes":true, "tags":"my tags", "duplicateScope":"DeckRoot", "ankiDroidForceSync":true
            }
        """.trimIndent()
        suspend fun open(seed: Boolean = false, check: suspend (AnkiSettingsRepository) -> Unit) {
            val job = SupervisorJob()
            try {
                val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
                if (seed) store.edit { it[stringPreferencesKey("ankiSettings")] = legacy }
                check(DataStoreAnkiSettingsRepository(store))
            } finally {
                job.cancelAndJoin()
            }
        }
        val address = "https://anki.example.com"
        try {
            open(seed = true) { repo ->
                assertTrue(AnkiUiState(repo.settings.first()).isConfigured)
                repo.update { it.withProvider(AnkiBackendKind.AnkiConnect, address) }
            }
            open { repo ->
                val pending = AnkiUiState(repo.settings.first())
                assertFalse(pending.isConfigured)
                assertTrue(pending.availableDecks.isEmpty())
                repo.update { it.withProvider(AnkiBackendKind.AnkiDroid) }
            }
            open { repo ->
                val saved = repo.settings.first()
                assertEquals(42L, saved.selectedDeckId)
                assertEquals(7L, saved.selectedNoteTypeId)
                assertEquals("Mining ig", saved.availableDecks.single().name)
                assertEquals(" <b>custom</b> ", saved.fieldMappings["Hint"])
                assertEquals("clip {sasayaki-audio}", saved.fieldMappings["SentenceAudio"])
                assertFalse(saved.fieldMappings.containsKey("ExpressionAudio"))
                assertTrue(saved.allowDupes && saved.ankiDroidForceSync)
                assertEquals("my tags", saved.tags)
                assertEquals(AnkiDuplicateScope.DeckRoot, saved.duplicateScope)
                val popup = AnkiUiState(saved).popupSettings
                assertTrue(popup.isConfigured && popup.needsSasayakiAudio)
                assertFalse(popup.needsAudio)
            }
        } finally {
            file.delete()
        }
    }
}
