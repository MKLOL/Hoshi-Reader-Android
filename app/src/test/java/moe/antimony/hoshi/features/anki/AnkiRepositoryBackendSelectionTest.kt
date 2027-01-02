package moe.antimony.hoshi.features.anki

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.sui.booksync.BookSyncMining
import moe.sui.booksync.StudyOutbox
import moe.antimony.hoshi.features.sasayaki.launchSasayakiMining
import moe.antimony.hoshi.features.sync.http.HttpSyncAppSettingsTestSupport
import moe.antimony.hoshi.features.sync.http.HttpSyncSettingsRepository
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import android.content.ContextWrapper
import java.nio.file.Files
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.AudioSource
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.features.audio.LocalAudioRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiRepositoryBackendSelectionTest {
    @get:Rule val appFiles = TemporaryFolder()
    @get:Rule val audioServer = MockWebServer()

    @Test fun startupAndAccountSwitchDrainOnlyCurrentCardsDespiteWorkerBackoff() = runBlocking {
        val preferences = HttpSyncAppSettingsTestSupport.inMemoryPreferencesDataStore()
        val token = stringPreferencesKey("bearerToken")
        val sync = HttpSyncSettingsRepository(preferences)
        suspend fun connect(name: String): String {
            preferences.edit { it[token] = name }
            return checkNotNull(sync.cardDestination.first().account)
        }
        val second = ContentAddressedKv(connect("second"))
        val first = ContentAddressedKv(connect("first"))
        val queue = StudyOutbox(appFiles.root.resolve("study-outbox"), BookSyncMining())
        for ((server, word) in listOf(first to "橋", second to "川")) {
            val card = studyNote(AnkiMiningPayload(word), AnkiMiningContext(word), AnkiSettings(), null, null, null, null)
            assertFalse(queue.add(server, card, tryNow = false))
        }
        var scheduled = 0
        val repo = AnkiRepository(
            context = object : ContextWrapper(null) { override fun getNoBackupFilesDir() = appFiles.root },
            backend = RecordingBackend(), settingsRepository = InMemoryAnkiSettingsRepository(),
            localAudioRepository = LocalAudioRepository(appFiles.root),
            bookSync = sync, networkPresent = { true }, requestStudyFlush = { scheduled++ },
        )
        val observer = launch {
            repo.recoverStudyCards {
                if (sync.cardDestination.first().account == first.cacheIdentity) first else second
            }
        }
        try {
            withTimeout(5000) { while (first.puts == 0) delay(10) }
            assertEquals(0, second.puts)
            assertEquals(1, queue.status(checkNotNull(second.cacheIdentity)).queued)
            connect("second")
            withTimeout(5000) { while (second.puts == 0) delay(10) }
            assertEquals(0, scheduled)
            for (server in listOf(first, second)) {
                assertEquals(1, server.puts)
                assertEquals(0, queue.status(checkNotNull(server.cacheIdentity)).queued)
            }
        } finally { observer.cancelAndJoin() }
    }

    private fun trackUrl(name: String, data: ByteArray): String {
        audioServer.enqueue(MockResponse().setBody(Buffer().write(data)))
        return audioServer.url("/$name").toString()
    }

    @Test
    fun malformedAnkiConnectFetchKeepsSavedConfigurationAndShowsLocalizedFailure() = runBlocking {
        val saved = AnkiSettings(
            backendKind = AnkiBackendKind.AnkiConnect,
            ankiConnectUrl = "https://anki.example.com",
            selectedDeckId = 10L,
            selectedDeckName = "Mining",
            availableDecks = listOf(AnkiDeck(10L, "Mining")),
        )
        val settings = InMemoryAnkiSettingsRepository(saved)
        val responses = ArrayDeque(listOf("""{"result":6,"error":null}""", "{}"))
        val repository = repository(
            settingsRepository = settings,
            ankiConnectBackendFactory = { endpoint ->
                AnkiConnectBackend(endpoint, AnkiConnectTransport { _, _, _ -> responses.removeFirst() })
            },
        )

        assertEquals(
            AnkiFetchResult.Error(
                UiText.Resource(R.string.anki_fetch_ankiconnect_provider_failure),
                AnkiFetchFailure.ProviderFailure,
            ),
            repository.fetchConfiguration(),
        )
        assertEquals(saved, settings.current)
    }

    @Test
    fun brokenAnkiConnectFieldListsNeverReplaceAnExistingMapping() = runBlocking {
        val selected = AnkiNoteType(7L, "Lapis", listOf("Expression", "Sentence"))
        val saved = AnkiSettings(
            backendKind = AnkiBackendKind.AnkiConnect,
            ankiConnectUrl = "https://anki.example.com",
            availableDecks = listOf(AnkiDeck(1L, "Mining")),
        ).selectNoteType(selected).editField("Expression", "{reading}")
        for (fields in listOf("[]", """["Expression"," "]""", """["Expression","Expression"]""", """["Expression",null]""")) {
            val settings = InMemoryAnkiSettingsRepository(saved)
            val responses = ArrayDeque(
                listOf("6", """["Mining"]""", """["Basic","Lapis"]""", """["Front","Back"]""", fields),
            )
            val repository = repository(
                settingsRepository = settings,
                ankiConnectBackendFactory = { endpoint ->
                    AnkiConnectBackend(endpoint, AnkiConnectTransport { _, _, _ ->
                        """{"result":${responses.removeFirst()},"error":null}"""
                    })
                },
            )
            assertEquals(
                AnkiFetchResult.Error(
                    UiText.Resource(R.string.anki_fetch_ankiconnect_provider_failure),
                    AnkiFetchFailure.ProviderFailure,
                ),
                repository.fetchConfiguration(),
            )
            assertEquals(saved, settings.current)
        }
    }

    @Test
    fun missingFirstFieldStopsMiningBeforeUploadingMedia() = runBlocking {
        val deck = AnkiDeck(7L, "Mining")
        val model = AnkiNoteType(5L, "Custom", listOf("Sort Key", "SentenceAudio"))
        val backend = RecordingBackend(decks = listOf(deck), noteTypes = listOf(model))
        val saved = AnkiSettings(
            backendKind = AnkiBackendKind.AnkiConnect,
            ankiConnectUrl = "https://anki.example.com",
            availableNoteTypes = listOf(model),
        ).selectDeck(deck).fillEmptyFields()
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(saved),
            ankiConnectBackendFactory = { backend },
        )
        val sentence = appFiles.newFile("sample.m4a").apply { writeBytes(byteArrayOf(1)) }
        assertFalse(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。", sasayakiAudioPath = sentence.path),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )
        assertEquals(0, backend.addMediaFromBytesCalls)
        assertFalse(backend.addNoteCalled)
    }

    @Test
    fun newConnectionCannotUseStaleFieldsForMiningOrDuplicateChecksUntilExplicitFetch() = runBlocking {
        val deck = AnkiDeck(7L, "Mining")
        val type = AnkiNoteType(8L, "Lapis", listOf("Expression", "SentenceAudio"))
        val original = AnkiSettings(availableNoteTypes = listOf(type)).selectDeck(deck)
        val pending = original.withProvider(AnkiBackendKind.AnkiConnect, "https://anki.example.com")
        val settings = InMemoryAnkiSettingsRepository(pending)
        val backend = RecordingBackend(decks = listOf(deck), noteTypes = listOf(type))
        val repo = repository(settingsRepository = settings, ankiConnectBackendFactory = { backend })
        suspend fun mine() = repo.mineEntry(
            """{"expression":"猫"}""", AnkiMiningContext("猫"), listOf(deck), listOf(type),
        )
        assertFalse(mine())
        assertFalse(repo.isDuplicate("猫", listOf(deck), listOf(type)))
        assertFalse(backend.addNoteCalled)
        assertEquals(0, backend.duplicateCalls)
        assertEquals(0, backend.fetchDecksCalls)
        assertTrue(repo.fetchConfiguration() is AnkiFetchResult.Success)
        assertTrue(AnkiUiState(repo.settings.first()).isConfigured)
        assertTrue(AnkiUiState(repo.settings.first()).popupSettings.needsSasayakiAudio)
        assertTrue(mine())
    }

    @Test
    fun emptyRenderedFirstFieldNeverSendsAnEmptyCardOrForcesSync() = runBlocking {
        val deck = AnkiDeck(1L, "Default")
        val model = AnkiNoteType(2L, "Basic", listOf("Front", "Back"))
        for (kind in AnkiBackendKind.entries) {
            val backend = RecordingBackend(decks = listOf(deck), noteTypes = listOf(model))
            val saved = AnkiSettings(
                backendKind = kind,
                ankiConnectUrl = "https://anki.example.com",
                ankiConnectForceSync = true, ankiDroidForceSync = true,
                availableNoteTypes = listOf(model),
                allowDupes = true,
            ).selectDeck(deck).editField("Front", "{reading}").editField("Back", "{expression}")
            val repo = repository(
                backend = backend,
                settingsRepository = InMemoryAnkiSettingsRepository(saved),
                ankiConnectBackendFactory = { backend },
            )
            assertFalse(repo.mineEntry("""{"expression":"猫"}""", AnkiMiningContext("猫"), emptyList(), emptyList()))
            assertFalse(backend.addNoteCalled)
            assertEquals(0, backend.syncCalls)
            assertTrue(repo.mineEntry("""{"expression":"猫","reading":"ねこ"}""", AnkiMiningContext("猫"), emptyList(), emptyList()))
            assertEquals(mapOf("Front" to "ねこ", "Back" to "猫"), backend.lastFields)
            assertEquals(1, backend.syncCalls)
        }
    }

    @Test
    fun fetchConfigurationUsesAnkiConnectBackendWhenSelected() = runBlocking {
        val settingsRepository = InMemoryAnkiSettingsRepository(
            AnkiSettings(
                backendKind = AnkiBackendKind.AnkiConnect,
                ankiConnectUrl = "https://anki.example.com",
            ),
        )
        val ankiDroid = RecordingBackend(available = false)
        val ankiConnect = RecordingBackend(
            decks = listOf(AnkiDeck(10L, "Mining")),
            noteTypes = listOf(AnkiNoteType(20L, "Lapis", listOf("Expression"))),
        )
        val repository = repository(
            backend = ankiDroid,
            settingsRepository = settingsRepository,
            ankiConnectBackendFactory = { endpoint ->
                assertEquals("https://anki.example.com", endpoint)
                ankiConnect
            },
        )

        assertEquals(
            AnkiFetchResult.Success(
                decks = listOf(AnkiDeck(10L, "Mining")),
                noteTypes = listOf(AnkiNoteType(20L, "Lapis", listOf("Expression"))),
            ),
            repository.fetchConfiguration(),
        )
        assertEquals(0, ankiDroid.fetchDecksCalls)
        assertEquals(1, ankiConnect.fetchDecksCalls)
        assertEquals(10L, settingsRepository.current.selectedDeckId)
        assertEquals(20L, settingsRepository.current.selectedNoteTypeId)
    }

    @Test
    fun fetchConfigurationRejectsPublicHttpAnkiConnectUrlBeforeNetworkRequests() = runBlocking {
        val ankiConnect = RecordingBackend()
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "http://anki.example.com:8765",
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertEquals(
            AnkiFetchResult.Error(UiText.Literal("Public AnkiConnect HTTP URLs are blocked. Use HTTPS for internet hosts.")),
            repository.fetchConfiguration(),
        )
        assertEquals(0, ankiConnect.fetchDecksCalls)
    }

    @Test
    fun mineEntryUsesActiveAnkiConnectBackendAndForceSyncsAfterSuccessfulAdd() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression"))
        val ankiDroid = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val repository = repository(
            backend = ankiDroid,
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    ankiConnectForceSync = true,
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。"),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertFalse(ankiDroid.addNoteCalled)
        assertTrue(ankiConnect.addNoteCalled)
        assertEquals(1, ankiConnect.syncCalls)
    }

    @Test
    fun mineEntryForceSyncsAnkiDroidAfterSuccessfulAddWhenEnabled() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression"))
        val ankiDroid = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val repository = repository(
            backend = ankiDroid,
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiDroid,
                    ankiDroidForceSync = true,
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。"),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertTrue(ankiDroid.addNoteCalled)
        assertEquals(1, ankiDroid.syncCalls)
    }

    @Test
    fun mineEntryDoesNotForceSyncAnkiDroidWhenDisabled() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression"))
        val ankiDroid = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val repository = repository(
            backend = ankiDroid,
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiDroid,
                    ankiDroidForceSync = false,
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。"),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertTrue(ankiDroid.addNoteCalled)
        assertEquals(0, ankiDroid.syncCalls)
    }

    @Test
    fun mineEntryDoesNotForceSyncAnkiDroidAfterFailedAdd() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression"))
        val ankiDroid = RecordingBackend(
            decks = listOf(deck),
            noteTypes = listOf(noteType),
            addNoteResult = false,
        )
        val repository = repository(
            backend = ankiDroid,
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiDroid,
                    ankiDroidForceSync = true,
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
        )

        assertFalse(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。"),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertTrue(ankiDroid.addNoteCalled)
        assertEquals(0, ankiDroid.syncCalls)
    }

    @Test
    fun duplicateCheckUsesActiveAnkiConnectBackend() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression"))
        val ankiDroid = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val ankiConnect = RecordingBackend(
            decks = listOf(deck),
            noteTypes = listOf(noteType),
            duplicate = true,
        )
        val repository = repository(
            backend = ankiDroid,
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(repository.isDuplicate("食べる", decks = emptyList(), noteTypes = emptyList()))

        assertEquals(0, ankiDroid.duplicateCalls)
        assertEquals(1, ankiConnect.duplicateCalls)
    }

    @Test
    fun duplicateCheckResolvesSavedNoteTypeByNameWhenItsIdChanged() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression"))
        val backend = RecordingBackend(
            decks = listOf(deck),
            noteTypes = listOf(noteType),
            duplicate = true,
        )
        val repository = repository(
            backend = backend,
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = 99L,
                    selectedNoteTypeName = noteType.name,
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
        )

        assertTrue(repository.isDuplicate("食べる", decks = emptyList(), noteTypes = emptyList()))
        assertEquals(1, backend.duplicateCalls)
    }

    @Test
    fun duplicateCheckUsesAppliedDefaultsButNeverAssumesAClearedFieldIsMapped() = runBlocking {
        val deck = AnkiDeck(1L, "Mining")
        val type = AnkiNoteType(2L, "Basic", listOf("Front", "Back"))
        val defaults = AnkiSettings(availableNoteTypes = listOf(type)).selectDeck(deck)
        val settings = InMemoryAnkiSettingsRepository(defaults)
        val backend = RecordingBackend(duplicate = true)
        val repo = repository(backend, settings)
        suspend fun check(model: AnkiNoteType) = repo.isDuplicate("生", listOf(deck), listOf(model))

        assertTrue(check(type))
        assertFalse(check(type.copy(fields = listOf("Back", "Front"))))
        assertFalse(check(type.copy(fields = emptyList())))
        val cleared = defaults.editField("Front", "")
        settings.update { cleared }
        assertFalse(check(type))
        assertEquals(cleared, settings.current)
        assertEquals(1, backend.duplicateCalls)
        settings.update { it.fillEmptyFields() }
        assertTrue(check(type))
        assertEquals(2, backend.duplicateCalls)
    }

    @Test
    fun restoredCustomFirstFieldDefersDuplicateCheckToTheRenderedCard() = runBlocking {
        val deck = AnkiDeck(1L, "Mining")
        val type = AnkiNoteType(2L, "Basic", listOf("Front", "Back"))
        val other = AnkiNoteType(3L, "Lapis", listOf("Expression", "MainDefinition"))
        val configured = AnkiSettings(
            backendKind = AnkiBackendKind.AnkiConnect,
            ankiConnectUrl = "https://anki.example.com",
        ).selectDeck(deck).selectNoteType(type).editField("Back", "{expression}")
        val settings = InMemoryAnkiSettingsRepository(configured)
        val backend = RecordingBackend(duplicate = true)
        val repo = repository(settingsRepository = settings, ankiConnectBackendFactory = { backend })
        for (template in listOf("{sentence}", "{expression} [{reading}]", "<b>{expression}</b>", "{reading}")) {
            val saved = configured.editField("Front", template).selectNoteType(other).selectNoteType(type)
            settings.update { saved }
            assertFalse(template, repo.isDuplicate("生", listOf(deck), listOf(type)))
            assertEquals(saved, settings.current)
        }
        assertEquals(0, backend.duplicateCalls)
        assertTrue(repo.mineEntry(
            """{"expression":"生","reading":"せい"}""", AnkiMiningContext("生"), listOf(deck), listOf(type),
        ))
        assertEquals(mapOf("Front" to "せい", "Back" to "生"), backend.lastFields)
    }

    @Test
    fun mineEntryStoresLocalMediaThroughActiveAnkiConnectBackend() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Lapis", listOf("Expression", "Cover"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val cover = Files.createTempFile(appFiles.root.toPath(), "hoshi-cover", ".png").also { Files.write(it, byteArrayOf(1, 2, 3)) }
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf(
                        "Expression" to "{expression}",
                        "Cover" to "{book-cover}",
                    ),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる"}""",
                context = AnkiMiningContext(
                    sentence = "パンを食べる。",
                    coverPath = cover.toString(),
                ),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertEquals(1, ankiConnect.addMediaFromBytesCalls)
        assertEquals(byteArrayOf(1, 2, 3).toList(), ankiConnect.lastMediaBytes.toList())
        val firstCoverTag = "<img src=\"hoshi_cover_7037807198c22a7d2b0807371d763779a84fdfcf.png\">"
        assertEquals(firstCoverTag, ankiConnect.lastFields["Cover"])

        // Different books commonly reuse cover.png; replacing the bytes must not replace
        // the image referenced by an already mined card.
        Files.write(cover, byteArrayOf(4, 5, 6))
        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"読む"}""",
                context = AnkiMiningContext(sentence = "本を読む。", coverPath = cover.toString()),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )
        assertEquals(2, ankiConnect.addMediaFromBytesCalls)
        assertEquals(byteArrayOf(4, 5, 6).toList(), ankiConnect.lastMediaBytes.toList())
        assertFalse(firstCoverTag == ankiConnect.lastFields["Cover"])
    }

    @Test
    fun mineEntryDoesNotStoreUnreferencedHandlebarMedia() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Expression"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val cover = Files.createTempFile(appFiles.root.toPath(), "hoshi-cover", ".png").also { Files.write(it, byteArrayOf(1)) }
        val sasayaki = Files.createTempFile(appFiles.root.toPath(), "hoshi-sasayaki", ".m4a").also { Files.write(it, byteArrayOf(2)) }
        val wordAudio = trackUrl("word.mp3", byteArrayOf(3))
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Expression" to "{expression}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる","audio":"$wordAudio"}""",
                context = AnkiMiningContext(
                    sentence = "パンを食べる。",
                    coverPath = cover.toString(),
                    sasayakiAudioPath = sasayaki.toString(),
                ),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertEquals(0, ankiConnect.addMediaFromBytesCalls)
        assertEquals(mapOf("Expression" to "食べる"), ankiConnect.lastFields)
    }

    @Test
    fun aNoteSentBeforeItsRecordingWasFoundStillGetsTheAudio() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Audio"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val track = audioServer.url("/taberu.mp3")
        audioServer.enqueue(MockResponse().setBody("""{"type":"audioSourceList","audioSources":[{"name":"Test","url":"$track"}]}"""))
        audioServer.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(7))))
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Audio" to "{audio}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる","reading":"たべる","audio":""}""",
                context = AnkiMiningContext(sentence = "パンを食べる。"),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertEquals(listOf<Byte>(7), ankiConnect.lastMediaBytes.toList())
        assertEquals(ankiConnect.lastMediaName, ankiConnect.lastFields["Audio"])
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aNoteThatCannotBeAddedSaysWhy() {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Front"))
        val configured = AnkiSettings(
            selectedDeckId = deck.id, selectedNoteTypeId = noteType.id,
            availableDecks = listOf(deck), availableNoteTypes = listOf(noteType), fieldMappings = mapOf("Front" to "{expression}"),
        )
        val connect = configured.copy(backendKind = AnkiBackendKind.AnkiConnect, ankiConnectUrl = "https://anki.example.com")
        fun backend(available: Boolean = true, added: Boolean = true) =
            RecordingBackend(available = available, decks = listOf(deck), noteTypes = listOf(noteType), addNoteResult = added)
        val denied = object : AnkiBackend by backend() {
            override fun fetchDecks(): List<AnkiDeck> = throw AnkiFetchException(AnkiFetchFailure.PermissionDenied)
        }
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            for ((case, expected) in listOf(
                Triple("AnkiDroid is not installed", AnkiSettings(), backend(available = false)) to R.string.anki_fetch_api_unavailable,
                Triple("Anki is not set up", AnkiSettings(), backend()) to R.string.anki_not_set_up,
                Triple("no access", AnkiSettings(), denied) to R.string.anki_fetch_permission_denied,
                Triple("AnkiConnect is away", connect, backend(available = false, added = false)) to R.string.anki_fetch_connect_ankiconnect_failed,
                Triple("no address", connect.copy(ankiConnectUrl = ""), backend()) to R.string.anki_fetch_connect_ankiconnect_failed,
                Triple("refused", configured, backend(added = false)) to R.string.anki_add_failed,
                Triple("added", configured, backend()) to null,
            )) {
                val (name, settings, ankiBackend) = case
                val messages = java.util.concurrent.LinkedBlockingQueue<UiText>()
                val replies = java.util.concurrent.LinkedBlockingQueue<Boolean>()
                var open = 0 // the video's lookup waits while a card is being made
                val video = object : AnkiVideoSource {
                    override fun attempted() { open++ }
                    override fun finished() { open-- }
                    override suspend fun isCurrent() = true
                    override fun fields() = AnkiVideoFields("", "", "", "")
                    override suspend fun frameJpeg(): ByteArray? = null
                    override suspend fun sentenceAudio(context: android.content.Context): ByteArray? = null
                    override suspend fun didMine() = Unit
                }
                val viewModel = AnkiViewModel(repository(
                    backend = ankiBackend, settingsRepository = InMemoryAnkiSettingsRepository(settings),
                    ankiConnectBackendFactory = { ankiBackend }, showMessage = messages::add,
                ))
                viewModel.mineEntryAsync("""{"expression":"食べる"}""", AnkiMiningContext(sentence = "", videoMining = video)) {
                    assertEquals(name, 0, open)
                    replies.add(it)
                }
                assertEquals(name, expected == null, replies.poll(10, TimeUnit.SECONDS))
                if (expected == null) assertNull(name, messages.poll(200, TimeUnit.MILLISECONDS))
                else assertEquals(name, UiText.Resource(expected), messages.poll(10, TimeUnit.SECONDS))
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun switchingToAnkiDuringSasayakiExportCannotRedirectTheStudyCard() = runBlocking {
        val store = HttpSyncAppSettingsTestSupport.inMemoryPreferencesDataStore()
        store.edit {
            it[stringPreferencesKey("syncUsername")] = "dragos"
            it[stringPreferencesKey("bearerToken")] = "fixture"
        }
        val sync = HttpSyncSettingsRepository(store)
        val backend = RecordingBackend()
        val settings = AnkiSettings(
            selectedDeckId = 1L, selectedNoteTypeId = 2L,
            availableDecks = listOf(AnkiDeck(1L, "Default")),
            availableNoteTypes = listOf(AnkiNoteType(2L, "Basic", listOf("Front"))),
            fieldMappings = mapOf("Front" to "{expression}"),
        )
        val result = CompletableDeferred<Boolean>()
        val message = CompletableDeferred<UiText>()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val model = AnkiViewModel(repository(
            backend = backend, settingsRepository = InMemoryAnkiSettingsRepository(settings),
            bookSync = sync, showMessage = { message.complete(it) },
        ))
        try {
            withTimeout(5_000) {
                val owner = checkNotNull(model.uiState.first { it.studyEnabled }.cardDestination.activeAccount)
                val submit = model.prepareMining("""{"expression":"橋"}""")
                launchSasayakiMining(
                    scope = this,
                    exportCueAudio = {
                        sync.setCardDestination(owner, false)
                        model.uiState.first { !it.studyEnabled && it.isConfigured }
                        null
                    },
                    mine = { path, reply -> submit(AnkiMiningContext("橋", sasayakiAudioPath = path), reply) },
                    onResult = { result.complete(it) },
                )
                assertFalse(result.await())
                assertEquals(UiText.Resource(R.string.study_card_destination_changed), message.await())
                assertFalse(backend.addNoteCalled)
            }
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun closingTheScreenDoesNotDropANoteThatIsBeingAdded() {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Audio"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val lookingForAudio = CountDownLatch(1)
        val closed = CompletableDeferred<Unit>()
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedNoteTypeId = noteType.id,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Audio" to "{expression}{audio}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
            loadAudioSettings = {
                lookingForAudio.countDown()
                closed.await()
                AudioSettings(audioSources = emptyList())
            },
        )
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val viewModel = AnkiViewModel(repository)
            viewModel.mineEntryAsync("""{"expression":"食べる"}""", AnkiMiningContext(sentence = "")) {}
            assertTrue(lookingForAudio.await(10, TimeUnit.SECONDS))
            viewModel.viewModelScope.cancel()
            closed.complete(Unit)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!ankiConnect.addNoteCalled && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(ankiConnect.addNoteCalled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun initialMiningDeckFetchExportsSeparateWordAndSentenceAudioWithNoManualMapping() = runBlocking {
        val deck = AnkiDeck(10L, "Mining ig")
        val lapis = AnkiNoteType(
            20L, "Mining ig Lapis",
            listOf("Expression", "SentenceAudio", "ExpressionAudio", "MainDefinition", "IsWordAndSentenceCard"),
        )
        val backend = RecordingBackend(decks = listOf(deck), noteTypes = listOf(lapis))
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(backendKind = AnkiBackendKind.AnkiConnect, ankiConnectUrl = "https://anki.example.com"),
            ),
            ankiConnectBackendFactory = { backend },
        )
        val sentence = appFiles.newFile("sentence.m4a").apply { writeBytes(byteArrayOf(1, 2)) }
        val audio = trackUrl("word.mp3", byteArrayOf(3, 4))
        assertTrue(repository.fetchConfiguration() is AnkiFetchResult.Success)
        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる","audio":"$audio","glossaryFirst":"eat"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。", sasayakiAudioPath = sentence.path),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )
        assertEquals("食べる", backend.lastFields["Expression"])
        assertEquals("eat", backend.lastFields["MainDefinition"])
        assertEquals("x", backend.lastFields["IsWordAndSentenceCard"])
        assertEquals(2, backend.addMediaFromBytesCalls)
        assertTrue(backend.lastFields.getValue("ExpressionAudio").contains("hoshi_audio_"))
        assertTrue(backend.lastFields.getValue("SentenceAudio").contains("hoshi_sasayaki_"))
    }

    @Test
    fun mineEntryStoresAudioMediaReferencedInsideFieldTemplates() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Media"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val sasayaki = Files.createTempFile(appFiles.root.toPath(), "hoshi-sasayaki", ".m4a").also { Files.write(it, byteArrayOf(2)) }
        val wordAudio = trackUrl("word.mp3", byteArrayOf(3))
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Media" to "{audio} {sasayaki-audio}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる","audio":"$wordAudio"}""",
                context = AnkiMiningContext(
                    sentence = "パンを食べる。",
                    sasayakiAudioPath = sasayaki.toString(),
                ),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertEquals(2, ankiConnect.addMediaFromBytesCalls)
        assertTrue(ankiConnect.lastFields.getValue("Media").contains("hoshi_audio_"))
        assertTrue(ankiConnect.lastFields.getValue("Media").contains("hoshi_sasayaki_c4ea21bb365bbeeaf5f2c654883e56d11e43c44e.m4a"))
    }

    @Test
    fun mineEntryStoresOpusAudioMediaWithOpusNameAndMimeType() = runBlocking {
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Media"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val wordAudio = trackUrl("word.opus", byteArrayOf(3, 4, 5))
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedDeckName = deck.name,
                    selectedNoteTypeId = noteType.id,
                    selectedNoteTypeName = noteType.name,
                    availableDecks = listOf(deck),
                    availableNoteTypes = listOf(noteType),
                    fieldMappings = mapOf("Media" to "{audio}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
        )

        assertTrue(
            repository.mineEntry(
                rawPayload = """{"expression":"食べる","audio":"$wordAudio"}""",
                context = AnkiMiningContext(sentence = "パンを食べる。"),
                decks = emptyList(),
                noteTypes = emptyList(),
            ),
        )

        assertEquals(1, ankiConnect.addMediaFromBytesCalls)
        assertTrue(ankiConnect.lastMediaName.endsWith(".opus"))
        assertEquals("audio/ogg", ankiConnect.lastMediaMimeType)
        assertTrue(ankiConnect.lastFields.getValue("Media").contains(".opus"))
    }

    @Test
    fun dictionaryMediaWithCollidingLegacyHashesKeepsSeparateGlossaryImages() = runBlocking {
        val firstImage = byteArrayOf(0, 31)
        val secondImage = byteArrayOf(1, 0)
        assertEquals(firstImage.contentHashCode(), secondImage.contentHashCode())
        val deck = AnkiDeck(10L, "Mining")
        val noteType = AnkiNoteType(20L, "Basic", listOf("Definition"))
        val ankiConnect = RecordingBackend(decks = listOf(deck), noteTypes = listOf(noteType))
        val repository = repository(
            settingsRepository = InMemoryAnkiSettingsRepository(
                AnkiSettings(
                    backendKind = AnkiBackendKind.AnkiConnect,
                    ankiConnectUrl = "https://anki.example.com",
                    selectedDeckId = deck.id,
                    selectedNoteTypeId = noteType.id,
                    fieldMappings = mapOf("Definition" to "{glossary}"),
                ),
            ),
            ankiConnectBackendFactory = { ankiConnect },
            loadDictionaryMedia = { media ->
                assertEquals("Images", media.dictionary)
                when (media.path) {
                    "first.png" -> firstImage
                    "second.png" -> secondImage
                    else -> throw AssertionError("Unexpected dictionary media ${media.path}")
                }
            },
        )

        val exportedNames = listOf("first.png", "second.png").map { path ->
            assertTrue(
                repository.mineEntry(
                    rawPayload = """{"expression":"食べる","glossary":"<img src=\"placeholder\">","dictionaryMedia":"[{\"dictionary\":\"Images\",\"path\":\"$path\",\"filename\":\"placeholder\"}]"}""",
                    context = AnkiMiningContext(sentence = "食べる。"),
                    decks = emptyList(),
                    noteTypes = emptyList(),
                ),
            )
            assertEquals("<img src=\"${ankiConnect.lastMediaName}\">", ankiConnect.lastFields["Definition"])
            ankiConnect.lastMediaName
        }
        assertEquals(2, ankiConnect.addMediaFromBytesCalls)
        assertEquals(2, exportedNames.toSet().size)
    }

    private class TestVideoSource : AnkiVideoSource {
        var current = true
        var invalidateAfterClip = false
        var picture: ByteArray? = byteArrayOf(10)
        var frames = 0
        var clips = 0
        var sent = 0
        override suspend fun isCurrent() = current
        override fun fields() = AnkiVideoFields(
            sentence = "僕と僕<犬>", sourceTitle = "Episode · 1:05",
            readings = "<ruby>僕<rt>ぼく</rt></ruby>", translation = "Me and me",
        )
        override suspend fun frameJpeg(): ByteArray? { frames++; return picture }
        override suspend fun sentenceAudio(context: android.content.Context): ByteArray {
            clips++
            if (invalidateAfterClip) current = false
            return byteArrayOf(20)
        }
        override suspend fun didMine() { sent++ }
    }

    private val videoType = AnkiNoteType(
        5L, "Lapis",
        listOf("Expression", "ExpressionAudio", "Sentence", "SentenceAudio", "Picture", "SentenceFurigana",
            "SentenceTranslation", "MiscInfo"),
    )

    private fun videoSettings(mappings: Map<String, String> = videoType.defaultMappings()) =
        InMemoryAnkiSettingsRepository(AnkiSettings(
            backendKind = AnkiBackendKind.AnkiConnect, ankiConnectUrl = "https://anki.example.com",
            selectedDeckId = 1L, selectedNoteTypeId = videoType.id, fieldMappings = mappings,
        ))

    private suspend fun AnkiRepository.mineTestVideo(source: TestVideoSource, audio: String = "") =
        mineEntry(
            """{"expression":"僕","reading":"ぼく","matched":"僕","audio":"$audio"}""",
            AnkiMiningContext("別の文", sentenceOffset = 2, videoMining = source),
            listOf(AnkiDeck(1L, "Mining")), listOf(videoType),
        )

    @Test fun videoLapisExportsOneFrameAndBothClipsWithReadingsAndOriginalSentence() = runBlocking {
        val source = TestVideoSource()
        val settings = videoSettings()
        val before = settings.current
        val backend = RecordingBackend()
        var spoken = ""
        val repo = repository(
            settingsRepository = settings, ankiConnectBackendFactory = { backend },
            loadAudioSettings = { AudioSettings(audioSources = emptyList()) },
            synthesizeWord = { spoken = it; byteArrayOf(50) },
        )
        assertTrue(repo.mineTestVideo(source))
        assertEquals("ぼく", spoken)
        assertEquals(3, backend.addMediaFromBytesCalls)
        assertEquals(1, source.frames)
        assertEquals(1, source.clips)
        assertEquals(1, source.sent)
        assertEquals(before, settings.current)
        with(backend.lastFields) {
            assertEquals("僕と<b>僕</b>&lt;犬&gt;", get("Sentence"))
            assertEquals("Me and me", get("SentenceTranslation"))
            assertEquals(source.fields().readings, get("SentenceFurigana"))
            assertEquals("Episode · 1:05", get("MiscInfo"))
            assertTrue(getValue("Picture").startsWith("<img src=\"seiun_frame_"))
            assertTrue(getValue("SentenceAudio").endsWith(".m4a"))
            assertTrue(getValue("ExpressionAudio").endsWith(".wav"))
        }
    }

    @Test fun htmlInPlaceOfAnMp3NeverReachesAnkiAndUsesTheNextRecording() = runBlocking {
        val bad = trackUrl("broken.mp3", "<html>Error</html>".toByteArray())
        val track = audioServer.url("/good.mp3")
        audioServer.enqueue(MockResponse().setBody("""{"audioSources":[{"url":"$bad"}]}"""))
        audioServer.enqueue(MockResponse().setBody("""{"audioSources":[{"url":"$track"}]}"""))
        audioServer.enqueue(MockResponse().setBody("good"))
        val backend = RecordingBackend()
        val repo = repository(
            settingsRepository = videoSettings(mapOf("Expression" to "{expression}", "ExpressionAudio" to "{audio}")),
            ankiConnectBackendFactory = { backend },
            loadAudioSettings = { AudioSettings(audioSources = listOf("a", "b").map { AudioSource(it, audioServer.url("/$it").toString()) }) },
            validRecording = { it.decodeToString() == "good" },
            synthesizeWord = { error("A second recording was available") },
        )
        assertTrue(repo.mineTestVideo(TestVideoSource(), bad))
        assertEquals(1, backend.addMediaFromBytesCalls)
        assertEquals("good", backend.lastMediaBytes.decodeToString())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun missingExportWarnsOnlyWhenAnAudiobookCueWasRequested() = runBlocking {
        val backend = RecordingBackend()
        val messages = mutableListOf<UiText>()
        val repo = repository(
            settingsRepository = videoSettings(mapOf("Expression" to "{expression}", "SentenceAudio" to "[sound:{sasayaki-audio}]")),
            ankiConnectBackendFactory = { backend },
            showMessage = { messages += it },
        )
        suspend fun mine(context: AnkiMiningContext) = repo.mineEntry(
            """{"expression":"僕"}""", context, listOf(AnkiDeck(1L, "Mining")), listOf(videoType),
        )
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val book = AnkiMiningContext("僕と私")
            assertTrue(mine(book))
            assertTrue(messages.isEmpty())
            assertTrue(mine(book.copy(sasayakiAudioRequested = true)))
            assertEquals(mapOf("Expression" to "僕"), backend.lastFields)
            assertEquals(0, backend.addMediaFromBytesCalls)
            assertEquals(listOf(UiText.Resource(R.string.anki_video_audio_missing)), messages)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun unavailableAudioSettingsKeepTheTextAndWarnWithoutContactingAProvider() = runBlocking {
        val backend = RecordingBackend()
        val messages = mutableListOf<UiText>()
        val repo = repository(
            settingsRepository = videoSettings(mapOf("Expression" to "{expression}", "ExpressionAudio" to "[sound:{audio}]")),
            ankiConnectBackendFactory = { backend },
            loadAudioSettings = { throw java.io.IOException("unavailable") },
            showMessage = { messages += it },
        )
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            assertTrue(repo.mineTestVideo(TestVideoSource(), audioServer.url("/word.mp3").toString()))
            assertEquals(mapOf("Expression" to "僕"), backend.lastFields)
            assertEquals(0, audioServer.requestCount)
            assertEquals(listOf(UiText.Resource(R.string.anki_video_audio_missing)), messages)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun emptyHttpRecordingUsesJapaneseSpeechInsteadOfUploadingAnEmptyFile() = runBlocking {
        val backend = RecordingBackend()
        var spoken = ""
        val repo = repository(
            settingsRepository = videoSettings(mapOf("Expression" to "{expression}", "ExpressionAudio" to "{audio}")),
            ankiConnectBackendFactory = { backend },
            synthesizeWord = { spoken = it; byteArrayOf(42) },
        )
        assertTrue(repo.mineTestVideo(TestVideoSource(), trackUrl("empty.mp3", byteArrayOf())))
        assertEquals("ぼく", spoken)
        assertEquals(1, backend.addMediaFromBytesCalls)
        assertTrue(backend.lastFields.getValue("ExpressionAudio").endsWith(".wav"))
        assertTrue(backend.lastMediaBytes.contentEquals(byteArrayOf(42)))
    }

    @Test fun videoUsesExistingPronunciationAndDoesNotTouchCustomOrClearedFields() = runBlocking {
        val source = TestVideoSource()
        val backend = RecordingBackend()
        val repo = repository(
            settingsRepository = videoSettings(mapOf("Expression" to "word {expression}", "ExpressionAudio" to "{audio}")),
            ankiConnectBackendFactory = { backend }, synthesizeWord = { error("Recording is available") },
        )
        assertTrue(repo.mineTestVideo(source, trackUrl("word.mp3", byteArrayOf(1, 2))))
        assertEquals(1, backend.addMediaFromBytesCalls)
        assertEquals(setOf("Expression", "ExpressionAudio"), backend.lastFields.keys)
        assertEquals("word 僕", backend.lastFields["Expression"])
        assertEquals(0, source.frames)
        assertEquals(0, source.clips)
    }

    @Test fun videoRefusesAnOldLookupOrASeekDuringExportBeforeUploadingAnything() = runBlocking {
        val source = TestVideoSource()
        val backend = RecordingBackend()
        val repo = repository(settingsRepository = videoSettings(), ankiConnectBackendFactory = { backend })
        source.current = false
        assertFalse(repo.mineTestVideo(source))
        assertEquals(0, source.frames)
        source.current = true
        source.invalidateAfterClip = true
        assertFalse(repo.mineTestVideo(source))
        assertEquals(1, source.frames)
        assertEquals(1, source.clips)
        assertEquals(0, backend.addMediaFromBytesCalls)
        assertFalse(backend.addNoteCalled)
        assertEquals(0, source.sent)
    }

    @Test fun anUnavailableRequestedFrameDoesNotSilentlyProduceAnIncompleteCard() = runBlocking {
        val source = TestVideoSource().apply { picture = null }
        val backend = RecordingBackend()
        val repo = repository(settingsRepository = videoSettings(), ankiConnectBackendFactory = { backend })
        val result = runCatching { repo.mineTestVideo(source) }
        assertTrue(result.isFailure)
        assertFalse(backend.addNoteCalled)
        assertEquals(0, source.sent)
    }

    @Test fun aPictureThatAnkiRefusesIsNotReportedAsAFailedFrame() = runBlocking {
        val source = TestVideoSource()
        val backend = RecordingBackend(refusesMedia = true)
        val repo = repository(settingsRepository = videoSettings(), ankiConnectBackendFactory = { backend })
        assertFalse(repo.mineTestVideo(source))
        assertEquals(1, source.frames)
        assertFalse(backend.addNoteCalled)
        assertEquals(0, source.sent)
    }

    @Test fun videoSpeechFallbackDoesNotChangeBookCardsOrRequestVideoMedia() = runBlocking {
        val backend = RecordingBackend()
        val repo = repository(
            settingsRepository = videoSettings(), ankiConnectBackendFactory = { backend },
            loadAudioSettings = { AudioSettings(audioSources = emptyList()) },
            synthesizeWord = { error("A book card must not trigger video speech") },
        )
        assertTrue(repo.mineEntry(
            """{"expression":"僕","reading":"ぼく"}""", AnkiMiningContext("僕と私"),
            listOf(AnkiDeck(1L, "Mining")), listOf(videoType),
        ))
        assertEquals("僕と私", backend.lastFields["SentenceFurigana"])
        assertEquals(0, backend.addMediaFromBytesCalls)
    }

    @Test fun videoDoesNotAdvertiseFailedAnkiWritesAsMined() = runBlocking {
        val source = TestVideoSource()
        val backend = RecordingBackend(addNoteResult = false)
        val repo = repository(
            settingsRepository = videoSettings(mapOf("Expression" to "{expression}")),
            ankiConnectBackendFactory = { backend },
        )
        assertFalse(repo.mineTestVideo(source))
        assertTrue(backend.addNoteCalled)
        assertEquals(0, source.sent)
        assertEquals(0, backend.addMediaFromBytesCalls)
    }

    private fun repository(
        backend: AnkiBackend = RecordingBackend(),
        settingsRepository: InMemoryAnkiSettingsRepository = InMemoryAnkiSettingsRepository(),
        ankiConnectBackendFactory: (String) -> AnkiBackend = { RecordingBackend() },
        loadDictionaryMedia: (DictionaryMedia) -> ByteArray? = { throw AssertionError("Unexpected dictionary media lookup") },
        loadAudioSettings: suspend () -> AudioSettings = {
            AudioSettings(audioSources = listOf(AudioSource("Test audio", audioServer.url("/list").toString())))
        },
        synthesizeWord: suspend (String) -> ByteArray? = { null },
        // Unit-test media bodies are one-byte stand-ins. AnkiRecordingInstrumentedTest runs the real extractor.
        validRecording: (ByteArray) -> Boolean = { it.isNotEmpty() },
        bookSync: HttpSyncSettingsRepository? = null,
        showMessage: (UiText) -> Unit = {},
    ): AnkiRepository {
        val cacheDir = Files.createTempDirectory("hoshi-anki-cache").toFile()
        return AnkiRepository(
            context = object : ContextWrapper(null) {
                override fun getCacheDir() = cacheDir
                override fun getFilesDir() = appFiles.root
            },
            backend = backend,
            settingsRepository = settingsRepository,
            localAudioRepository = LocalAudioRepository(Files.createTempDirectory("hoshi-anki-test").toFile()),
            ankiConnectBackendFactory = ankiConnectBackendFactory,
            loadDictionaryMedia = loadDictionaryMedia,
            loadAudioSettings = loadAudioSettings,
            synthesizeWord = synthesizeWord,
            validRecording = validRecording,
            bookSync = bookSync,
            showMessage = showMessage,
        )
    }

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

    private class RecordingBackend(
        private val available: Boolean = true,
        private val decks: List<AnkiDeck> = listOf(AnkiDeck(1L, "Default")),
        private val noteTypes: List<AnkiNoteType> = listOf(AnkiNoteType(2L, "Basic", listOf("Front"))),
        private val duplicate: Boolean = false,
        private val addNoteResult: Boolean = true,
        private val refusesMedia: Boolean = false,
    ) : AnkiBackend {
        var fetchDecksCalls = 0
            private set
        var addNoteCalled = false
            private set
        var duplicateCalls = 0
            private set
        var addMediaFromBytesCalls = 0
            private set
        var syncCalls = 0
            private set
        var lastMediaBytes: ByteArray = byteArrayOf()
            private set
        var lastMediaName: String = ""
            private set
        var lastMediaMimeType: String = ""
            private set
        var lastFields: Map<String, String> = emptyMap()
            private set

        override fun isAvailable(): Boolean = available

        override fun fetchDecks(): List<AnkiDeck> {
            fetchDecksCalls += 1
            return decks
        }

        override fun fetchNoteTypes(): List<AnkiNoteType> = noteTypes

        override fun isDuplicate(
            deck: AnkiDeck,
            noteType: AnkiNoteType,
            key: String,
            duplicateScope: AnkiDuplicateScope,
            checkDuplicatesAcrossAllModels: Boolean,
        ): Boolean {
            duplicateCalls += 1
            return duplicate
        }

        override fun addNote(
            deck: AnkiDeck,
            noteType: AnkiNoteType,
            fieldsByName: Map<String, String>,
            tags: Set<String>,
            allowDupes: Boolean,
            duplicateScope: AnkiDuplicateScope,
            checkDuplicatesAcrossAllModels: Boolean,
            beforeWrite: (() -> Unit)?,
        ): Boolean {
            beforeWrite?.invoke()
            addNoteCalled = true
            lastFields = fieldsByName
            return addNoteResult
        }

        override fun addMediaFromUri(uriString: String, preferredName: String, mimeType: String): String? = null

        override fun addMediaFromBytes(bytes: ByteArray, preferredName: String, mimeType: String): String? {
            addMediaFromBytesCalls += 1
            lastMediaBytes = bytes
            lastMediaName = preferredName
            lastMediaMimeType = mimeType
            if (refusesMedia) return null
            return if (mimeType.startsWith("image/")) {
                """<img src="$preferredName">"""
            } else {
                preferredName
            }
        }

        override fun sync(): Boolean {
            syncCalls += 1
            return true
        }
    }
}
