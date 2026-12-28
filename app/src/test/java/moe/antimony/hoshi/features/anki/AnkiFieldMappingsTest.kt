package moe.antimony.hoshi.features.anki

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiFieldMappingsTest {
    private val deck = AnkiDeck(1L, "日本語::Mining ig")
    private val basic = AnkiNoteType(2L, "Basic", listOf("Front", "Back"))
    private val lapis = AnkiNoteType(
        3L, "Mining ig Lapis",
        listOf(
            "Expression", "ExpressionAudio", "MainDefinition", "SentenceAudio", "SentenceDisplay",
            "WordTranslation", "IsWordAndSentenceCard", "SentenceTranslation", "Unknown",
        ),
    )
    private val fresh = AnkiSettings(availableNoteTypes = listOf(basic, lapis))
    private val oldBasic = """{"selectedNoteTypeId":2,"selectedNoteTypeName":"Basic","fieldMappings":{}}"""

    @Test
    fun deckAffinityFollowsAutomaticSelectionUntilUserPicksOrEditsAModel() {
        val automatic = fresh.selectDeck(AnkiDeck(8L, "Basic"))
        assertEquals(basic.id, automatic.selectedNoteTypeId)
        val selected = automatic.selectDeck(deck)
        assertEquals(lapis.id, selected.selectedNoteTypeId)
        assertEquals(
            mapOf(
                "Expression" to "{expression}",
                "ExpressionAudio" to "{audio}",
                "MainDefinition" to "{glossary-first}",
                "SentenceAudio" to "{sasayaki-audio}",
                "SentenceDisplay" to "{sentence}",
                "WordTranslation" to "{glossary-first}",
                "IsWordAndSentenceCard" to "x",
            ),
            selected.fieldMappings,
        )
        val popup = AnkiUiState(settings = selected).popupSettings
        assertTrue(popup.needsAudio)
        assertTrue(popup.needsSasayakiAudio)
        assertEquals(basic.id, automatic.selectNoteType(basic).selectDeck(deck).selectedNoteTypeId)
        val edited = automatic.editField("Back", "").selectDeck(deck)
        assertEquals(basic.id, edited.selectedNoteTypeId)
        assertEquals(mapOf("Front" to "{expression}"), edited.fieldMappings)
    }

    @Test
    fun providerChangesInvalidateOnlyTheCatalogAndRecoverActiveAndInactiveMappings() {
        val original = fresh.selectNoteType(basic).editField("Back", "mine")
            .selectNoteType(lapis).selectDeck(deck).editField("SentenceAudio", "clip {sasayaki-audio}")
        assertEquals(original, original.withProvider(AnkiBackendKind.AnkiDroid))
        val changed = original.withProvider(AnkiBackendKind.AnkiConnect, "https://anki.example.com")
        assertTrue(changed.availableDecks.isEmpty() && changed.availableNoteTypes.isEmpty())
        assertFalse(AnkiUiState(changed).isConfigured)
        assertEquals(original.selectedDeckName, changed.selectedDeckName)
        assertEquals(original.fieldMappings, changed.fieldMappings)
        val restarted = Json.decodeFromString<AnkiSettings>(Json.encodeToString(changed))
        assertEquals(original.copy(ankiConnectUrl = changed.ankiConnectUrl), restarted.withProvider(AnkiBackendKind.AnkiDroid))
        val reduced = lapis.copy(id = 99L, fields = listOf("Expression"))
        val reloaded = changed.copy(availableNoteTypes = listOf(reduced, basic), catalogBeforeSwitch = null).selectDeck(deck)
        assertEquals(reloaded, reloaded.withProvider(AnkiBackendKind.AnkiConnect))
        val alternate = reloaded.selectNoteType(basic)
        assertEquals("mine", alternate.fieldMappings["Back"])
        assertTrue(alternate.unavailableFieldMappings.isEmpty())
        val back = alternate.withProvider(AnkiBackendKind.AnkiConnect, "https://new.example.com")
        assertTrue(back.availableNoteTypes.isEmpty())
        val recovered = back.withProvider(AnkiBackendKind.AnkiConnect, changed.ankiConnectUrl)
        assertEquals(alternate, recovered)
        // A new fetch replaces the previous catalog. Never present two different IDs
        // with the same name as if they were available on the same provider.
        val refreshed = recovered.copy(availableNoteTypes = listOf(basic, lapis))
        assertEquals(original.fieldMappings, refreshed.selectNoteType(lapis).fieldMappings)
    }

    @Test
    fun legacyEmptySettingsStayEmptyUntilExplicitFill() {
        val legacy = Json.decodeFromString<AnkiSettings>(oldBasic).copy(availableNoteTypes = listOf(basic, lapis))
        val selected = legacy.selectDeck(deck).selectNoteType(basic)
        assertEquals(basic.id, selected.selectedNoteTypeId)
        assertTrue(selected.fieldMappings.isEmpty())
        assertEquals(
            mapOf("Front" to "{expression}", "Back" to "{reading}<br>{glossary}"),
            selected.fillEmptyFields().fieldMappings,
        )
    }

    @Test
    fun manualFillOnlyPopulatesRecognizedGapsAndLeavesCustomTemplatesVerbatim() {
        val custom = " <b>{single-glossary-Custom}</b> "
        val updated = fresh.selectNoteType(lapis)
            .editField("Unknown", "user text")
            .editField("MainDefinition", custom)
            .editField("SentenceAudio", "")
        assertFalse(AnkiUiState(updated).popupSettings.needsSasayakiAudio)
        val filled = updated.fillEmptyFields()
        assertEquals(updated.fieldMappings + ("SentenceAudio" to "{sasayaki-audio}"), filled.fieldMappings)
        assertEquals(filled, filled.fillEmptyFields())
    }

    @Test
    fun partialAndEmptyMappingsSurviveSwitchesAndRestartWithoutDuplicatingProfiles() {
        val first = fresh.selectNoteType(lapis)
            .editField("MainDefinition", "{selected-glossary}").editField("ExpressionAudio", "")
        val second = first.selectNoteType(basic).editField("Front", "").editField("Back", "")
        val restored = Json.decodeFromString<AnkiSettings>(Json.encodeToString(second))
        val again = restored.selectNoteType(lapis).selectNoteType(lapis)
        assertEquals(first.fieldMappings, again.fieldMappings)
        assertEquals(1, again.inactiveNoteMappings.size)
        assertTrue(again.selectNoteType(basic).fieldMappings.isEmpty())
        assertFalse(AnkiUiState(again).popupSettings.needsAudio)
    }

    @Test
    fun idTakesPriorityWhenTheOldNameWasReusedAndNameRecoversStaleIds() {
        val settings = fresh.selectNoteType(basic).editField("Front", "{reading}").selectNoteType(lapis)
        val renamed = basic.copy(name = "Renamed")
        val reused = basic.copy(id = 20L)
        val fetched = settings.copy(availableNoteTypes = listOf(reused, renamed, lapis))
        assertEquals("{expression}", fetched.selectNoteType(reused).fieldMappings["Front"])
        assertEquals("{reading}", fetched.selectNoteType(reused).selectNoteType(renamed).fieldMappings["Front"])
        val providerChanged = fetched.copy(availableNoteTypes = listOf(reused, lapis))
        assertEquals("{reading}", providerChanged.selectNoteType(reused).fieldMappings["Front"])
    }

    @Test
    fun missingModelStaysUnconfirmedUntilExplicitSelectionOrFillAndArchivesOriginal() {
        val configured = fresh.selectDeck(deck).editField("Expression", "{reading}")
        val missing = configured.copy(availableNoteTypes = listOf(basic)).selectDeck(deck)
        val restored = Json.decodeFromString<AnkiSettings>(Json.encodeToString(missing)).selectDeck(deck)
        assertTrue(restored.needsNoteTypeConfirmation)
        assertFalse(AnkiUiState(restored).isConfigured)
        assertTrue(restored.fieldMappings.isEmpty())
        assertEquals(1, restored.inactiveNoteMappings.size)
        assertEquals(configured.fieldMappings, restored.selectNoteType(lapis).fieldMappings)
        assertEquals("{expression}", restored.selectNoteType(basic).fieldMappings["Front"])
        assertEquals("{expression}", restored.fillEmptyFields().fieldMappings["Front"])
        assertFalse(restored.fillEmptyFields().needsNoteTypeConfirmation)
        assertEquals(mapOf("Back" to "custom"), restored.editField("Back", "custom").fieldMappings)
    }

    @Test
    fun unfamiliarFirstFieldRequiresExplicitMappingBeforeMining() {
        val type = AnkiNoteType(10L, "Custom", listOf("Sort Key", "Expression", "SentenceAudio"))
        val selected = fresh.selectDeck(deck).selectNoteType(type)
        assertTrue(selected.fieldMappings.isEmpty())
        val filled = selected.fillEmptyFields()
        assertEquals("{expression}", filled.fieldMappings["Expression"])
        assertFalse(AnkiUiState(filled).isConfigured)
        assertTrue(AnkiUiState(filled.editField("Sort Key", "{reading}")).isConfigured)
    }

    @Test
    fun freshSetupRecognizesEnglishDefinitionAndWaitsForAManualChoiceOnUnknownAnswers() {
        val known = AnkiNoteType(11L, "Vocabulary", listOf("Word", "English Definition"))
        val unknown = AnkiNoteType(12L, "Custom", listOf("Word", "My answer"))
        val freshSetup = AnkiSettings(availableNoteTypes = listOf(known, unknown))
        val knownDeck = AnkiDeck(2L, known.name)
        val mapped = freshSetup.selectDeck(knownDeck)
        assertTrue(AnkiUiState(mapped).isConfigured)
        assertFalse(mapped.shouldSuggestAnswer(known))
        assertEquals(mapOf("Word" to "{expression}", "English Definition" to "{glossary}"), mapped.fieldMappings)

        val pending = mapped.selectDeck(AnkiDeck(3L, unknown.name))
        assertEquals(unknown.id, pending.selectedNoteTypeId)
        assertFalse(AnkiUiState(pending).isConfigured)
        assertTrue(pending.shouldSuggestAnswer(unknown))
        val explicit = pending.editField("Word", "{expression}")
        assertTrue(AnkiUiState(explicit).isConfigured)
        assertTrue(explicit.shouldSuggestAnswer(unknown))
        assertTrue(explicit.editField("My answer", "{document-title}").shouldSuggestAnswer(unknown))
        assertFalse(explicit.editField("My answer", "{reading}").shouldSuggestAnswer(unknown))
        val restored = Json.decodeFromString<AnkiSettings>(Json.encodeToString(explicit)).selectNoteType(unknown)
        assertEquals(mapOf("Word" to "{expression}"), restored.fieldMappings)
        assertTrue(AnkiUiState(restored).isConfigured)
        val manual = mapped.editField("English Definition", "").selectNoteType(unknown).selectNoteType(known)
        assertEquals(mapOf("Word" to "{expression}"), manual.fieldMappings)
        assertTrue(manual.shouldSuggestAnswer(known))
        assertEquals(mapped.fieldMappings, manual.fillEmptyFields().fieldMappings)
    }

    @Test
    fun genericModelsUseSharedAliasesAndKeepOriginalSpelling() {
        val custom = AnkiNoteType(11L, "Japanese Cards", listOf("見出し語", "Word_Reading", "mystery"))
        assertEquals(
            mapOf("見出し語" to "{expression}", "Word_Reading" to "{reading}"),
            fresh.selectNoteType(custom).fieldMappings,
        )
    }
}
