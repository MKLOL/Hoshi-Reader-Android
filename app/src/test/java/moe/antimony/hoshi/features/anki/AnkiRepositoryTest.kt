package moe.antimony.hoshi.features.anki

import moe.antimony.hoshi.features.audio.LocalAudioResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiRepositoryTest {
    @Test
    fun collidingByteArrayHashesDoNotOverwriteAnotherAudioExport() {
        val first = byteArrayOf(0, 31)
        val second = byteArrayOf(1, 0)
        assertEquals(first.contentHashCode(), second.contentHashCode())

        assertNotEquals(
            ankiAudioMediaFile("https://example.com/word.mp3", first).preferredName,
            ankiAudioMediaFile("https://example.com/word.mp3", second).preferredName,
        )
    }

    @Test
    fun identicalAudioBytesReuseAStableNameAcrossSourceUrls() {
        val bytes = byteArrayOf(1, 2, 3)
        val first = ankiAudioMediaFile("https://example.com/first.mp3?token=one", bytes)
        val second = ankiAudioMediaFile("https://other.example.com/second.mp3?token=two", bytes)

        assertEquals(first, second)
        assertEquals("hoshi_audio_7037807198c22a7d2b0807371d763779a84fdfcf.mp3", first.preferredName)
        assertEquals("audio/mpeg", first.mimeType)
    }

    @Test
    fun dictionaryMediaUsesFilenameInsideExistingGlossaryHtml() {
        assertEquals(
            "hoshi_dict_123.svg",
            ankiInlineMediaReference("""<img src="hoshi_dict_123.svg" />"""),
        )
    }

    @Test
    fun directAudioMediaKeepsSoundFilenameForInlineReplacementFallback() {
        assertEquals(
            "hoshi_sasayaki_123.aac",
            ankiInlineMediaReference("[sound:hoshi_sasayaki_123.aac]"),
        )
    }

    @Test
    fun ankiAudioReadsLocalAudioUrlsFromDatabaseLoader() {
        val localUrl = LocalAudioResolver.audioUrl("nhk16", "taberu.mp3")
        val localAudio = byteArrayOf(1, 2, 3, 4)
        var remoteReads = 0

        val result = readAnkiAudioBytes(
            url = localUrl,
            readLocalAudio = { file ->
                assertEquals("nhk16", file.source)
                assertEquals("taberu.mp3", file.file)
                localAudio
            },
            readRemoteAudio = {
                remoteReads += 1
                null
            },
        )

        assertTrue(localAudio.contentEquals(result))
        assertEquals(0, remoteReads)
    }

    @Test
    fun exportedGaijiDictionaryImagesStayInlineInAnkiFields() {
        val html = normalizeAnkiDictionaryHtml(
            """<span data-sc-img data-sc-class="gaiji"><span class="gloss-image-container"><img class="gloss-image" src="hoshi_dict_123.svg"></span></span>""",
        )

        assertTrue(html.contains("""[data-sc-img][data-sc-class="gaiji"] .gloss-image-container"""))
        assertTrue(html.contains("width:1em!important"))
        assertTrue(html.contains("position:static!important"))
    }

    @Test
    fun firstFetchAppliesLapisDefaultsWhenNoAnkiSettingsExist() {
        val noteType = AnkiNoteType(
            id = 7L,
            name = "Lapis",
            fields = listOf("Expression", "MainDefinition", "Sentence", "Picture"),
        )

        assertEquals(
            mapOf(
                "Expression" to "{expression}",
                "MainDefinition" to "{glossary-first}",
                "Sentence" to "{sentence}",
                "Picture" to "{book-cover}",
            ),
            AnkiSettings().selectNoteType(noteType).fieldMappings,
        )
    }

    @Test
    fun fetchDoesNotApplyLapisDefaultsWhenUserAlreadyHasAnkiSettings() {
        val noteType = AnkiNoteType(
            id = 7L,
            name = "Lapis",
            fields = listOf("Expression", "MainDefinition", "Sentence", "Picture"),
        )
        val current = AnkiSettings(
            selectedNoteTypeId = 7L,
            selectedNoteTypeName = "Lapis",
            fieldMappings = mapOf("Expression" to "{expression}"),
        )

        assertEquals(
            mapOf("Expression" to "{expression}"),
            current.selectNoteType(noteType).fieldMappings,
        )
    }

    @Test
    fun explicitSwitchFromNonLapisToLapisAppliesLapisDefaults() {
        val noteType = AnkiNoteType(
            id = 7L,
            name = "Lapis",
            fields = listOf("Expression", "MainDefinition", "Sentence", "Picture"),
        )
        val current = AnkiSettings(
            selectedNoteTypeId = 5L,
            selectedNoteTypeName = "Basic",
            availableNoteTypes = listOf(AnkiNoteType(5L, "Basic", listOf("Front", "Back"))),
            fieldMappings = mapOf("Front" to "{expression}", "Back" to "{glossary}"),
        )

        assertEquals(
            mapOf(
                "Expression" to "{expression}",
                "MainDefinition" to "{glossary-first}",
                "Sentence" to "{sentence}",
                "Picture" to "{book-cover}",
            ),
            current.selectNoteType(noteType).fieldMappings,
        )
    }

    @Test
    fun fetchClearsMappingsWhenTheSelectedNoteTypeWasRemoved() {
        val current = AnkiSettings(
            selectedNoteTypeId = 7L,
            selectedNoteTypeName = "Lapis",
            fieldMappings = mapOf("Expression" to "{expression}", "MainDefinition" to "{glossary}"),
        )

        val basic = AnkiNoteType(5L, "Basic", listOf("Front", "Back"))
        val updated = current.copy(availableNoteTypes = listOf(basic)).selectDeck(AnkiDeck(2L, "Mining"))
        assertEquals(emptyMap<String, String>(), updated.fieldMappings)
        assertEquals(current.fieldMappings, updated.inactiveNoteMappings.single().fields)
    }

    @Test
    fun fetchDropsRemovedFieldsAndKeepsMappingsForTheSameNoteType() {
        val current = AnkiSettings(
            selectedNoteTypeId = 5L,
            selectedNoteTypeName = "Basic",
            fieldMappings = mapOf("Front" to "{expression}", "Back" to "{glossary}"),
        )

        assertEquals(
            mapOf("Front" to "{expression}"),
            current.selectNoteType(AnkiNoteType(5L, "Basic", listOf("Front", "Definition"))).fieldMappings,
        )
    }

    @Test
    fun explicitSwitchBetweenDifferentLapisNoteTypesGetsFreshMappings() {
        val current = AnkiSettings(
            selectedNoteTypeId = 7L,
            selectedNoteTypeName = "Old Lapis",
            fieldMappings = mapOf("Expression" to "{reading}"),
        )

        assertEquals(
            mapOf("Expression" to "{expression}", "MainDefinition" to "{glossary-first}"),
            current.selectNoteType(
                AnkiNoteType(8L, "New Lapis", listOf("Expression", "MainDefinition")),
            ).fieldMappings,
        )
    }

    @Test
    fun fetchSelectionKeepsCurrentDeckAndNoteTypeWhenStillAvailable() {
        val current = AnkiSettings(
            selectedDeckId = 2L,
            selectedDeckName = "Mining",
            selectedNoteTypeId = 7L,
            selectedNoteTypeName = "Custom Lapis",
        )
        val decks = listOf(AnkiDeck(1L, "Default"), AnkiDeck(2L, "Mining"))
        val noteTypes = listOf(
            AnkiNoteType(5L, "Basic", listOf("Front", "Back")),
            AnkiNoteType(7L, "Custom Lapis", listOf("Expression", "MainDefinition", "Sentence")),
        )

        assertEquals(AnkiDeck(2L, "Mining"), selectDeckAfterFetch(decks, current))
        assertEquals(AnkiNoteType(7L, "Custom Lapis", listOf("Expression", "MainDefinition", "Sentence")), selectNoteTypeAfterFetch(noteTypes, current))
    }

    @Test
    fun fetchUsesDefaultDeckOnlyForFreshSetup() {
        val current = AnkiSettings(
            selectedDeckId = 99L,
            selectedDeckName = "Old Deck",
            selectedNoteTypeId = 99L,
            selectedNoteTypeName = "Old Model",
        )
        val decks = listOf(AnkiDeck(1L, "Default"), AnkiDeck(2L, "Mining"))
        val noteTypes = listOf(
            AnkiNoteType(5L, "Basic", listOf("Front", "Back")),
            AnkiNoteType(7L, "Lapis", listOf("Expression", "MainDefinition", "Sentence")),
        )

        assertNull(selectDeckAfterFetch(decks, current))
        assertEquals(AnkiDeck(2L, "Mining"), selectDeckAfterFetch(decks, AnkiSettings()))
        assertEquals(AnkiDeck(2L, "Mining"), selectDeckAfterFetch(decks, current.copy(selectedDeckName = "Mining")))
        assertEquals(AnkiNoteType(7L, "Lapis", listOf("Expression", "MainDefinition", "Sentence")), selectNoteTypeAfterFetch(noteTypes, current))
    }
}
