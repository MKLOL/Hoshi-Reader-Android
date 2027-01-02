package moe.antimony.hoshi.features.anki

import android.content.ContextWrapper
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audio.LocalAudioRepository
import moe.antimony.hoshi.ui.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiRepositoryFetchTest {
    @Test
    fun fetchReportsApiUnavailableWithActionableMessage() = runBlocking {
        val repository = repository(backend = FakeAnkiBackend(available = false))

        val result = repository.fetchConfiguration()

        assertEquals(
            AnkiFetchResult.Error(
                UiText.Resource(R.string.anki_fetch_api_unavailable),
                AnkiFetchFailure.ApiUnavailable,
            ),
            result,
        )
    }

    @Test
    fun fetchReportsPermissionDeniedWithActionableMessage() = runBlocking {
        val repository = repository(
            backend = FakeAnkiBackend(fetchDecksError = AnkiFetchException(AnkiFetchFailure.PermissionDenied)),
        )

        val result = repository.fetchConfiguration()

        assertEquals(
            AnkiFetchResult.Error(
                UiText.Resource(R.string.anki_fetch_permission_denied),
                AnkiFetchFailure.PermissionDenied,
            ),
            result,
        )
    }

    @Test
    fun fetchNamesEmptyDeckList() = runBlocking {
        val repository = repository(backend = FakeAnkiBackend(decks = emptyList()))

        val result = repository.fetchConfiguration()

        assertEquals(AnkiFetchResult.Error(UiText.Resource(R.string.anki_fetch_no_ankidroid_decks)), result)
    }

    @Test
    fun fetchNamesEmptyNoteTypeList() = runBlocking {
        val repository = repository(backend = FakeAnkiBackend(noteTypes = emptyList()))

        val result = repository.fetchConfiguration()

        assertEquals(AnkiFetchResult.Error(UiText.Resource(R.string.anki_fetch_no_ankidroid_note_types)), result)
    }

    @Test
    fun fetchKeepsExistingSelectionWhenFetchSucceeds() = runBlocking {
        val settingsRepository = InMemoryAnkiSettingsRepository(
            AnkiSettings(
                selectedDeckId = 2L,
                selectedDeckName = "Mining",
                selectedNoteTypeId = 7L,
                selectedNoteTypeName = "Lapis",
            ),
        )
        val repository = repository(settingsRepository = settingsRepository)

        repository.fetchConfiguration()

        assertEquals(2L, settingsRepository.current.selectedDeckId)
        assertEquals(7L, settingsRepository.current.selectedNoteTypeId)
        assertEquals(emptyMap<String, String>(), settingsRepository.current.fieldMappings)
    }

    @Test
    fun missingDeckKeepsManualFieldsAndRequiresSelectionAfterRelaunch() = runBlocking {
        val fields = mapOf("Front" to "custom {expression}")
        val settings = InMemoryAnkiSettingsRepository(
            AnkiSettings(
                selectedDeckId = 8L,
                selectedDeckName = "Removed",
                selectedNoteTypeId = 5L,
                selectedNoteTypeName = "Basic",
                fieldMappings = fields,
            ),
        )
        repository(settingsRepository = settings).fetchConfiguration()
        assertNull(settings.current.selectedDeckId)
        assertNull(settings.current.selectedDeckName)
        assertTrue(settings.current.needsDeckSelection)
        assertEquals(5L, settings.current.selectedNoteTypeId)
        assertEquals(fields, settings.current.fieldMappings)

        val restored = InMemoryAnkiSettingsRepository(Json.decodeFromString(Json.encodeToString(settings.current)))
        val mining = AnkiDeck(2L, "Mining")
        val backend = FakeAnkiBackend(decks = listOf(mining, AnkiDeck(8L, "Removed")))
        val repo = repository(backend, restored)
        repo.fetchConfiguration()
        assertFalse(AnkiUiState(restored.current).isConfigured)
        suspend fun mine() = repo.mineEntry(
            """{"expression":"猫"}""", AnkiMiningContext("猫"), emptyList(), emptyList(),
        )
        assertFalse(mine())

        restored.update { it.selectDeck(mining) }
        assertFalse(restored.current.needsDeckSelection)
        assertTrue(AnkiUiState(restored.current).isConfigured)
        assertEquals(mining.id, restored.current.selectedDeckId)
        assertEquals(5L, restored.current.selectedNoteTypeId)
        assertEquals(fields, restored.current.fieldMappings)
        assertTrue(mine())
    }

    @Test
    fun legacyAudioAndManualBlanksSurviveReducedFieldsAndProviderRoundTrip() = runBlocking {
        val full = AnkiNoteType(7L, "Lapis", listOf("Expression", "SentenceAudio", "ExpressionAudio", "Sentence"))
        val original = Json.decodeFromString<AnkiSettings>(
            """{"selectedDeckId":2,"selectedDeckName":"Mining","selectedNoteTypeId":7,"selectedNoteTypeName":"Lapis",
               "fieldMappings":{"Expression":"{expression}","SentenceAudio":"clip {sasayaki-audio}","Sentence":"{sentence}"},
               "tags":"personal","allowDupes":true}""",
        )
        for (providerId in listOf(7L, 99L)) {
            val settings = InMemoryAnkiSettingsRepository(original)
            val smaller = full.copy(id = providerId, fields = listOf("Expression", "Sentence"))
            val reduced = repository(FakeAnkiBackend(noteTypes = listOf(smaller)), settings)
            reduced.fetchConfiguration()
            assertEquals(original.fieldMappings - "SentenceAudio", settings.current.fieldMappings)
            assertFalse(AnkiUiState(settings.current).popupSettings.needsSasayakiAudio)
            settings.update { it.editField("Sentence", "") }
            reduced.fetchConfiguration()

            val restored = InMemoryAnkiSettingsRepository(Json.decodeFromString(Json.encodeToString(settings.current)))
            repository(FakeAnkiBackend(noteTypes = listOf(full)), restored).fetchConfiguration()
            assertEquals(original.fieldMappings - "Sentence", restored.current.fieldMappings)
            assertTrue(AnkiUiState(restored.current).popupSettings.needsSasayakiAudio)
            assertFalse(AnkiUiState(restored.current).popupSettings.needsAudio)
            assertEquals(original.tags, restored.current.tags)
            assertTrue(restored.current.allowDupes)
        }
    }

    @Test
    fun lateResponseFromAnotherProviderDoesNotReplaceCurrentConfiguration() = runBlocking {
        val ready = AnkiSettings(
            selectedDeckId = 44L, selectedDeckName = "Custom", selectedNoteTypeId = 88L,
            selectedNoteTypeName = "Custom", fieldMappings = mapOf("Term" to "{expression}"),
        )
        for (next in listOf(ready, ready.copy(backendKind = AnkiBackendKind.AnkiConnect, ankiConnectUrl = "https://new.example.com"))) {
            val settings = InMemoryAnkiSettingsRepository(
                ready.copy(backendKind = AnkiBackendKind.AnkiConnect, ankiConnectUrl = "https://old.example.com"),
            )
            val old = object : AnkiBackend by FakeAnkiBackend() {
                override fun fetchNoteTypes(): List<AnkiNoteType> {
                    runBlocking { settings.update { next } }
                    return listOf(AnkiNoteType(5L, "Basic", listOf("Front")))
                }
            }
            val result = AnkiRepository(
                context = ContextWrapper(null),
                backend = FakeAnkiBackend(),
                settingsRepository = settings,
                localAudioRepository = LocalAudioRepository(Files.createTempDirectory("hoshi-anki-test").toFile()),
                ankiConnectBackendFactory = { old },
            ).fetchConfiguration()
            assertEquals(next, settings.current)
            assertFalse(result is AnkiFetchResult.Success)
        }
    }

    @Test
    fun fetchUsesDeckAffinityThenKeepsManualMappingsWhenTheProviderChangesIds() = runBlocking {
        val settings = InMemoryAnkiSettingsRepository()
        val other = AnkiNoteType(8L, "Lapis", listOf("Expression", "Sentence"))
        val target = AnkiNoteType(9L, "Mining ig Lapis", listOf("Expression", "Sentence", "Picture"))
        fun backend(model: AnkiNoteType) = FakeAnkiBackend(
            decks = listOf(AnkiDeck(4L, "Default"), AnkiDeck(5L, "Mining ig")),
            noteTypes = listOf(other, model),
        )
        repository(backend(target), settings).fetchConfiguration()
        assertEquals(target.id, settings.current.selectedNoteTypeId)
        assertEquals("{expression}", settings.current.fieldMappings["Expression"])
        settings.update { it.editField("Expression", "{reading}").editField("Sentence", "") }
        val changed = target.copy(id = 19L, fields = listOf("Expression", "Sentence", "ExpressionAudio"))
        repository(backend(changed), settings).fetchConfiguration()
        assertEquals(changed.id, settings.current.selectedNoteTypeId)
        assertEquals(mapOf("Expression" to "{reading}"), settings.current.fieldMappings)
    }

    private fun repository(
        backend: AnkiBackend = FakeAnkiBackend(),
        settingsRepository: InMemoryAnkiSettingsRepository = InMemoryAnkiSettingsRepository(),
    ): AnkiRepository =
        AnkiRepository(
            context = ContextWrapper(null),
            backend = backend,
            settingsRepository = settingsRepository,
            localAudioRepository = LocalAudioRepository(Files.createTempDirectory("hoshi-anki-test").toFile()),
        )

    private class InMemoryAnkiSettingsRepository(
        initial: AnkiSettings = AnkiSettings(),
    ) : AnkiSettingsRepository {
        private val state = MutableStateFlow(initial)
        val current: AnkiSettings
            get() = state.value

        override val settings: Flow<AnkiSettings> = state

        override suspend fun update(transform: (AnkiSettings) -> AnkiSettings) {
            state.value = transform(state.value)
        }
    }

    private class FakeAnkiBackend(
        private val available: Boolean = true,
        private val decks: List<AnkiDeck> = listOf(AnkiDeck(1L, "Default"), AnkiDeck(2L, "Mining")),
        private val noteTypes: List<AnkiNoteType> = listOf(
            AnkiNoteType(5L, "Basic", listOf("Front", "Back")),
            AnkiNoteType(7L, "Lapis", listOf("Expression", "MainDefinition")),
        ),
        private val fetchDecksError: Throwable? = null,
        private val fetchNoteTypesError: Throwable? = null,
    ) : AnkiBackend {
        override fun isAvailable(): Boolean = available

        override fun fetchDecks(): List<AnkiDeck> {
            fetchDecksError?.let { throw it }
            return decks
        }

        override fun fetchNoteTypes(): List<AnkiNoteType> {
            fetchNoteTypesError?.let { throw it }
            return noteTypes
        }

        override fun isDuplicate(
            deck: AnkiDeck,
            noteType: AnkiNoteType,
            key: String,
            duplicateScope: AnkiDuplicateScope,
            checkDuplicatesAcrossAllModels: Boolean,
        ): Boolean = false

        override fun addNote(
            deck: AnkiDeck,
            noteType: AnkiNoteType,
            fieldsByName: Map<String, String>,
            tags: Set<String>,
            allowDupes: Boolean,
            duplicateScope: AnkiDuplicateScope,
            checkDuplicatesAcrossAllModels: Boolean,
            beforeWrite: (() -> Unit)?,
        ): Boolean = true

        override fun addMediaFromUri(uriString: String, preferredName: String, mimeType: String): String? = null
    }
}
