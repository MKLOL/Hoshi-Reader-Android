package moe.antimony.hoshi.features.anki

import android.content.Intent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiBackendAdapterTest {
    @Test
    fun adapterBuildsFieldsInNoteTypeOrderAndBlocksDuplicatesByDefault() {
        val api = FakeAnkiContentApi(
            fields = mapOf(7L to listOf("Expression", "Sentence", "Frequency")),
            duplicateKeys = setOf("食べる"),
        )
        val backend = AnkiDroidBackendAdapter(api)
        val noteType = AnkiNoteType(
            id = 7L,
            name = "Lapis",
            fields = listOf("Expression", "Sentence", "Frequency"),
        )

        val added = backend.addNote(
            deck = AnkiDeck(id = 3L, name = "Mining"),
            noteType = noteType,
            fieldsByName = mapOf(
                "Frequency" to "1139",
                "Expression" to "食べる",
                "Sentence" to "パンを<b>食べる</b>。",
            ),
            tags = setOf("hoshi", "reader"),
            allowDupes = false,
            duplicateScope = AnkiDuplicateScope.Collection,
            checkDuplicatesAcrossAllModels = false,
        )

        assertFalse(added)
        assertNull(api.addedFields)
        assertEquals(7L, api.lastDuplicateModelId)
        assertEquals(3L, api.lastDuplicateDeckId)
        assertEquals(AnkiDuplicateScope.Collection, api.lastDuplicateScope)
        assertFalse(api.lastDuplicateCheckAllModels)
    }

    @Test
    fun adapterFollowsFieldsMovedOrRenamedInAnkiDroid() {
        fun added(vararg now: String): List<String> {
            val api = FakeAnkiContentApi(fields = mapOf(7L to now.toList()))
            assertTrue(AnkiDroidBackendAdapter(api).addNote(
                deck = AnkiDeck(1L, "Default"),
                noteType = AnkiNoteType(7L, "Lapis", listOf("Expression", "Reading", "Notes")),
                fieldsByName = mapOf("Expression" to "読む", "Reading" to "よむ"),
                tags = emptySet(),
                allowDupes = true,
                duplicateScope = AnkiDuplicateScope.Collection,
                checkDuplicatesAcrossAllModels = false,
            ))
            return api.addedFields!!.toList()
        }
        assertEquals("a field was added in between", listOf("読む", "", "よむ", ""), added("Expression", "Picture", "Reading", "Notes"))
        assertEquals("fields were moved", listOf("よむ", "", "読む"), added("Reading", "Notes", "Expression"))
        assertEquals("a field was renamed", listOf("読む", "よむ", ""), added("Expression", "Kana", "Notes"))
        assertEquals("the fields cannot be read", listOf("読む", "よむ", ""), added())
    }

    @Test
    fun adapterRejectsBlankCurrentFirstFieldAfterReordering() {
        val cached = AnkiNoteType(7L, "Lapis", listOf("Expression", "Reading"))
        for (allowDupes in listOf(true, false)) {
            for (reading in listOf(null, "  ")) {
                val api = FakeAnkiContentApi(fields = mapOf(7L to listOf("Reading", "Expression")))
                val values = mutableMapOf("Expression" to "猫")
                if (reading != null) values["Reading"] = reading
                val added = AnkiDroidBackendAdapter(api).addNote(
                    AnkiDeck(1L, "Default"), cached, values, emptySet(), allowDupes, AnkiDuplicateScope.Collection, false,
                )
                assertFalse(added)
                assertNull(api.addedFields)
                assertNull(api.lastDuplicateModelId)
            }
        }
    }

    @Test
    fun adapterMatchesExactNamesBeforeResolvingOneRenameAcrossPositions() {
        val current = listOf("Notes", "Kana", "Expression")
        val api = FakeAnkiContentApi(fields = mapOf(7L to current))
        val cached = AnkiNoteType(7L, "Lapis", listOf("Expression", "Reading", "Notes"))
        val values = mapOf("Expression" to "読む", "Reading" to "よむ", "Notes" to "read")
        assertTrue(AnkiDroidBackendAdapter(api).addNote(
            AnkiDeck(1L, "Default"), cached, values, emptySet(), false, AnkiDuplicateScope.Collection, false,
        ))
        assertArrayEquals(arrayOf("read", "よむ", "読む"), api.addedFields)
        assertEquals(listOf("Expression", "Reading", "Notes"), cached.fields)
        assertEquals("よむ", values["Reading"])
    }

    @Test
    fun adapterDeclinesAmbiguousOrDeletedMappedFieldsWithoutSaving() {
        val cached = AnkiNoteType(7L, "Lapis", listOf("Expression", "Reading", "Notes"))
        for (current in listOf(
            listOf("Expression", "Kana", "Definition"),
            listOf("Expression", "Notes"),
            listOf("Expression", "Kana", "Pitch", "Notes"),
            listOf("Expression", "Reading", "Reading"),
        )) {
            val api = FakeAnkiContentApi(fields = mapOf(7L to current))
            assertFalse(current.toString(), AnkiDroidBackendAdapter(api).addNote(
                AnkiDeck(1L, "Default"), cached, mapOf("Expression" to "読む", "Reading" to "よむ"),
                emptySet(), true, AnkiDuplicateScope.Collection, false,
            ))
            assertNull(api.addedFields)
        }
    }

    @Test
    fun adapterDefersAChangedFirstFieldToTheRenderedCard() {
        val deck = AnkiDeck(1L, "Default")
        val cached = AnkiNoteType(7L, "Lapis", listOf("Expression", "Reading"))
        val api = FakeAnkiContentApi(
            fields = mapOf(7L to listOf("Kana", "Expression")),
            duplicateKeys = setOf("生", "せい"),
        )
        val backend = AnkiDroidBackendAdapter(api)
        assertFalse(backend.isDuplicate(deck, cached, "生", AnkiDuplicateScope.Collection, false))
        assertNull(api.lastDuplicateModelId)
        fun add(reading: String) = backend.addNote(
            deck, cached, mapOf("Expression" to "生", "Reading" to reading),
            emptySet(), false, AnkiDuplicateScope.Collection, false,
        )
        assertFalse(add("せい"))
        assertNull(api.addedFields)
        assertTrue(add("なま"))
        assertArrayEquals(arrayOf("なま", "生"), api.addedFields)
    }

    @Test
    fun adapterKeepsTheLastKnownOrderWhenTheFieldQueryThrows() {
        val api = FakeAnkiContentApi(nullFieldModelIds = setOf(7L), duplicateKeys = setOf("生"))
        val backend = AnkiDroidBackendAdapter(api)
        val deck = AnkiDeck(1L, "Default")
        val cached = AnkiNoteType(7L, "Lapis", listOf("Expression", "Reading"))
        assertTrue(backend.isDuplicate(deck, cached, "生", AnkiDuplicateScope.Collection, false))
        assertTrue(backend.addNote(
            deck, cached, mapOf("Reading" to "よむ", "Expression" to "読む"),
            emptySet(), false, AnkiDuplicateScope.Collection, false,
        ))
        assertArrayEquals(arrayOf("読む", "よむ"), api.addedFields)
    }

    @Test
    fun adapterAllowsDuplicatesWhenConfigured() {
        val api = FakeAnkiContentApi(
            fields = mapOf(7L to listOf("Expression", "Sentence", "Frequency")),
            duplicateKeys = setOf("食べる"),
        )
        val backend = AnkiDroidBackendAdapter(api)
        val noteType = AnkiNoteType(
            id = 7L,
            name = "Lapis",
            fields = listOf("Expression", "Sentence", "Frequency"),
        )

        val added = backend.addNote(
            deck = AnkiDeck(id = 3L, name = "Mining"),
            noteType = noteType,
            fieldsByName = mapOf(
                "Frequency" to "1139",
                "Expression" to "食べる",
                "Sentence" to "パンを<b>食べる</b>。",
            ),
            tags = setOf("hoshi", "reader"),
            allowDupes = true,
            duplicateScope = AnkiDuplicateScope.Deck,
            checkDuplicatesAcrossAllModels = true,
        )

        assertTrue(added)
        assertArrayEquals(arrayOf("食べる", "パンを<b>食べる</b>。", "1139"), api.addedFields)
        assertEquals(setOf("hoshi", "reader"), api.addedTags)
        assertNull(api.lastDuplicateModelId)
    }

    @Test
    fun adapterExposesDecksModelsAndDuplicateChecks() {
        val api = FakeAnkiContentApi(
            decks = mapOf(1L to "Default", 2L to "Mining"),
            models = mapOf(5L to "Basic", 7L to "Lapis"),
            fields = mapOf(5L to listOf("Front", "Back"), 7L to listOf("Expression", "Sentence")),
            duplicateKeys = setOf("読む"),
        )
        val backend = AnkiDroidBackendAdapter(api)

        assertEquals(listOf(AnkiDeck(1L, "Default"), AnkiDeck(2L, "Mining")), backend.fetchDecks())
        assertEquals(
            listOf(
                AnkiNoteType(5L, "Basic", listOf("Front", "Back")),
                AnkiNoteType(7L, "Lapis", listOf("Expression", "Sentence")),
            ),
            backend.fetchNoteTypes(),
        )
        assertTrue(
            backend.isDuplicate(
                deck = AnkiDeck(2L, "Mining"),
                noteType = AnkiNoteType(7L, "Lapis", listOf("Expression", "Sentence")),
                key = "読む",
                duplicateScope = AnkiDuplicateScope.Collection,
                checkDuplicatesAcrossAllModels = false,
            ),
        )
        assertFalse(
            backend.isDuplicate(
                deck = AnkiDeck(2L, "Mining"),
                noteType = AnkiNoteType(7L, "Lapis", listOf("Expression", "Sentence")),
                key = "書く",
                duplicateScope = AnkiDuplicateScope.Collection,
                checkDuplicatesAcrossAllModels = false,
            ),
        )
    }

    @Test
    fun adapterReportsUnavailableAnkiDroidApi() {
        val backend = AnkiDroidBackendAdapter(
            FakeAnkiContentApi(
                deckFailure = AnkiFetchFailure.ApiUnavailable,
            ),
        )

        val error = assertAnkiFetchFailure(AnkiFetchFailure.ApiUnavailable) {
            backend.fetchDecks()
        }

        assertEquals(
            "AnkiDroid is unavailable. Install AnkiDroid, then try again.",
            error.message,
        )
    }

    @Test
    fun adapterReportsPermissionDeniedWhenProviderRejectsFetch() {
        val backend = AnkiDroidBackendAdapter(
            FakeAnkiContentApi(
                modelFailure = AnkiFetchFailure.PermissionDenied,
            ),
        )

        val error = assertAnkiFetchFailure(AnkiFetchFailure.PermissionDenied) {
            backend.fetchNoteTypes()
        }

        assertEquals(
            "AnkiDroid database access was denied. Grant the permission to fetch decks and note types.",
            error.message,
        )
    }

    @Test
    fun adapterReportsNullDeckAndModelListsSeparately() {
        assertAnkiFetchFailure(AnkiFetchFailure.DeckListUnavailable) {
            AnkiDroidBackendAdapter(FakeAnkiContentApi(decks = null)).fetchDecks()
        }
        assertAnkiFetchFailure(AnkiFetchFailure.ModelListUnavailable) {
            AnkiDroidBackendAdapter(FakeAnkiContentApi(models = null)).fetchNoteTypes()
        }
    }

    @Test
    fun adapterRejectsIncompleteOrAmbiguousCatalogs() {
        for (names in listOf(listOf("Expression", " "), listOf("Expression", "Expression"))) {
            val ids = mapOf(1L to names[0], 2L to names[1])
            assertAnkiFetchFailure(AnkiFetchFailure.ModelFieldsUnavailable) {
                AnkiDroidBackendAdapter(FakeAnkiContentApi(fields = mapOf(7L to names))).fetchNoteTypes()
            }
            assertAnkiFetchFailure(AnkiFetchFailure.DeckListUnavailable) {
                AnkiDroidBackendAdapter(FakeAnkiContentApi(decks = ids)).fetchDecks()
            }
            assertAnkiFetchFailure(AnkiFetchFailure.ModelListUnavailable) {
                AnkiDroidBackendAdapter(FakeAnkiContentApi(models = ids)).fetchNoteTypes()
            }
        }
    }

    @Test
    fun adapterReportsUnreadableModelFieldsAndSkipsUnusableModels() {
        val backend = AnkiDroidBackendAdapter(
            FakeAnkiContentApi(
                models = mapOf(5L to "Basic", 7L to "Lapis"),
                fields = mapOf(7L to listOf("Expression")),
                nullFieldModelIds = setOf(5L),
            ),
        )

        val error = assertAnkiFetchFailure(AnkiFetchFailure.ModelFieldsUnavailable) {
            backend.fetchNoteTypes()
        }

        assertEquals("Unable to read fields for AnkiDroid note type: Basic.", error.message)
    }

    @Test
    fun adapterReportsAllModelFieldsUnavailableWhenNoModelIsUsable() {
        val backend = AnkiDroidBackendAdapter(
            FakeAnkiContentApi(
                models = mapOf(5L to "Basic"),
                fields = emptyMap(),
                nullFieldModelIds = setOf(5L),
            ),
        )

        val error = assertAnkiFetchFailure(AnkiFetchFailure.ModelFieldsUnavailable) {
            backend.fetchNoteTypes()
        }

        assertEquals("Unable to read fields for AnkiDroid note type: Basic.", error.message)
    }

    @Test
    fun adapterPassesDeckScopeAndAllModelsToDuplicateCheck() {
        val api = FakeAnkiContentApi(duplicateKeys = setOf("読む"))
        val backend = AnkiDroidBackendAdapter(api)

        assertTrue(
            backend.isDuplicate(
                deck = AnkiDeck(2L, "Mining"),
                noteType = AnkiNoteType(7L, "Lapis", listOf("Expression")),
                key = "読む",
                duplicateScope = AnkiDuplicateScope.Deck,
                checkDuplicatesAcrossAllModels = true,
            ),
        )

        assertEquals(7L, api.lastDuplicateModelId)
        assertEquals(2L, api.lastDuplicateDeckId)
        assertEquals(AnkiDuplicateScope.Deck, api.lastDuplicateScope)
        assertTrue(api.lastDuplicateCheckAllModels)
    }

    @Test
    fun adapterPassesDeckRootScopeToDuplicateCheck() {
        val api = FakeAnkiContentApi(duplicateKeys = setOf("読む"))
        val backend = AnkiDroidBackendAdapter(api)

        assertTrue(
            backend.isDuplicate(
                deck = AnkiDeck(2L, "Mining"),
                noteType = AnkiNoteType(7L, "Lapis", listOf("Expression")),
                key = "読む",
                duplicateScope = AnkiDuplicateScope.DeckRoot,
                checkDuplicatesAcrossAllModels = false,
            ),
        )

        assertEquals(AnkiDuplicateScope.DeckRoot, api.lastDuplicateScope)
    }

    @Test
    fun adapterDelegatesSyncToAnkiContentApi() {
        val api = FakeAnkiContentApi(syncResult = true)
        val backend = AnkiDroidBackendAdapter(api)

        assertTrue(backend.sync())

        assertEquals(1, api.syncCalls)
    }

    @Test
    fun ankiDroidSyncIntentTargetsDoSyncActivity() {
        val spec = ankiDroidSyncIntentSpec()
        val expectedFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_NO_HISTORY or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        assertEquals("com.ichi2.anki.DO_SYNC", spec.action)
        assertEquals("com.ichi2.anki", spec.packageName)
        assertEquals(setOf(Intent.CATEGORY_DEFAULT), spec.categories)
        assertEquals(expectedFlags, spec.flags)
    }

    private class FakeAnkiContentApi(
        private val decks: Map<Long, String>? = mapOf(1L to "Default"),
        private val models: Map<Long, String>? = mapOf(7L to "Lapis"),
        private val fields: Map<Long, List<String>> = mapOf(7L to listOf("Expression")),
        private val duplicateKeys: Set<String> = emptySet(),
        private val deckFailure: AnkiFetchFailure? = null,
        private val modelFailure: AnkiFetchFailure? = null,
        private val nullFieldModelIds: Set<Long> = emptySet(),
        private val syncResult: Boolean = false,
    ) : AnkiContentApi {
        var addedFields: Array<String>? = null
            private set
        var addedTags: Set<String>? = null
            private set
        var lastDuplicateModelId: Long? = null
            private set
        var lastDuplicateDeckId: Long? = null
            private set
        var lastDuplicateScope: AnkiDuplicateScope? = null
            private set
        var lastDuplicateCheckAllModels: Boolean = false
            private set
        var syncCalls: Int = 0
            private set

        override fun deckList(): Map<Long, String> =
            deckFailure?.let { throw AnkiFetchException(it) } ?: decks
                ?: throw AnkiFetchException(AnkiFetchFailure.DeckListUnavailable)

        override fun modelList(): Map<Long, String> =
            modelFailure?.let { throw AnkiFetchException(it) } ?: models
                ?: throw AnkiFetchException(AnkiFetchFailure.ModelListUnavailable)

        override fun fieldList(modelId: Long): List<String> =
            if (modelId in nullFieldModelIds) {
                throw AnkiFetchException(AnkiFetchFailure.ModelFieldsUnavailable)
            } else {
                fields[modelId].orEmpty()
            }

        override fun findDuplicateNotes(
            deck: AnkiDeck,
            modelId: Long,
            key: String,
            duplicateScope: AnkiDuplicateScope,
            checkAllModels: Boolean,
        ): Boolean {
            lastDuplicateDeckId = deck.id
            lastDuplicateModelId = modelId
            lastDuplicateScope = duplicateScope
            lastDuplicateCheckAllModels = checkAllModels
            return key in duplicateKeys
        }

        override fun addNote(
            modelId: Long,
            deckId: Long,
            fields: Array<String>,
            tags: Set<String>,
        ): Long? {
            addedFields = fields
            addedTags = tags
            return 123L
        }

        override fun sync(): Boolean {
            syncCalls += 1
            return syncResult
        }
    }

    private fun assertAnkiFetchFailure(
        expected: AnkiFetchFailure,
        block: () -> Unit,
    ): AnkiFetchException {
        return try {
            block()
            throw AssertionError("Expected AnkiFetchException.")
        } catch (error: AnkiFetchException) {
            assertEquals(expected, error.failure)
            error
        }
    }
}
