package moe.antimony.hoshi.features.anki

import android.content.ContextWrapper
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.activity.enableEdgeToEdge
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import moe.sui.booksync.StudyConflict
import moe.sui.booksync.StudyPending
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import de.manhhao.hoshi.GlossaryEntry
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.dictionary.LookupPopupAndroidStack
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.sync.http.*
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.resolve
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real Android popup, bridge, ViewModel and file storage. No real account, network, TTS or worker. */
class StudyMiningInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun offlinePlusSavesLocallyAndRestartsWithARecoveryRequest() = exercise(stalledNetwork = false)
    @Test fun slowDuplicateCheckAndUnresponsivePronunciationNeverBlockAQueuedCard() = exercise(stalledNetwork = true)

    @Test fun heldWordsExpandForOneAccountAndRetryCannotDoubleSubmit() {
        val state = mutableStateOf(StudyUploadState(
            "first", StudyPending(0, 1, 1, listOf(StudyConflict("local", "橋")), listOf("海")), false,
        ))
        val retries = AtomicInteger()
        compose.setContent {
            HoshiReaderTheme {
                StudyUploadRow(state.value, discard = { error("Unexpected discard") }) {
                    retries.incrementAndGet()
                    state.value = state.value.copy(retrying = true)
                }
            }
        }
        val heading = compose.activity.getString(R.string.study_upload_heading)
        val duplicate = compose.activity.getString(R.string.study_upload_duplicate_words, "橋")
        val failed = compose.activity.getString(R.string.study_upload_failed_words, "海")
        compose.onNodeWithText(duplicate).assertDoesNotExist()
        compose.onNodeWithText(heading).performClick()
        compose.onNodeWithText(duplicate).assertIsDisplayed()
        compose.onNodeWithText(failed).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.action_retry)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.study_upload_retrying)).assertIsNotEnabled()
        assertEquals(1, retries.get())
        compose.runOnUiThread { state.value = state.value.copy(account = "second", retrying = false) }
        compose.onNodeWithText(duplicate).assertDoesNotExist()
        compose.onNodeWithText(failed).assertDoesNotExist()
        compose.runOnUiThread { state.value = state.value.copy(pending = StudyPending()) }
        compose.onNodeWithText(heading).assertDoesNotExist()
    }

    @Test fun discardingOneLocalCopyRequiresExplicitConfirmation() {
        val item = StudyConflict("local", "橋", "橋を渡った。")
        val pending = StudyPending(conflicts = 1, heldDuplicates = listOf(item))
        val state = mutableStateOf(StudyUploadState("first", pending, false))
        val removed = mutableListOf<StudyConflict>()
        compose.setContent {
            HoshiReaderTheme {
                StudyUploadRow(state.value, details = true, discard = { removed.add(it) }) {}
            }
        }
        val open = compose.activity.getString(R.string.study_discard_local, item.word)
        val confirm = compose.activity.getString(R.string.action_discard)
        compose.onNodeWithText(open).performClick()
        compose.onNode(hasText(item.sentence) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.action_cancel)).performClick()
        compose.onNodeWithText(open).performClick()
        compose.runOnIdle { state.value = state.value.copy(account = "second") }
        compose.onNodeWithText(confirm).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<StudyConflict>(), removed) }
        compose.onNodeWithText(open).performClick()
        compose.onNodeWithText(confirm).performClick()
        compose.runOnIdle { assertEquals(listOf(item), removed) }
    }

    private fun exercise(stalledNetwork: Boolean) {
        val activity = compose.activity
        compose.runOnUiThread { activity.enableEdgeToEdge() }
        val folder = activity.noBackupFilesDir.resolve("test-" + UUID.randomUUID()).apply { mkdirs() }
        val context = object : ContextWrapper(activity) { override fun getNoBackupFilesDir(): File = folder }
        val container = (activity.application as HoshiApplication).appContainer
        val stop = CountDownLatch(1)
        val requests = AtomicInteger()
        val recordings = AtomicInteger()
        val scheduled = AtomicInteger()
        val message = AtomicInteger()
        val settings = HttpSyncSettingsRepository(object : DataStore<Preferences> {
            override val data = MutableStateFlow(preferencesOf(
                stringPreferencesKey("syncUsername") to "dragos",
                stringPreferencesKey("bearerToken") to UUID.randomUUID().toString(),
            ))
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        })
        val account = runBlocking { checkNotNull(settings.cardDestination.first().activeAccount) }
        val client = object : HttpSyncKvTransport {
            override val cacheIdentity = account
            override suspend fun get(key: String): HttpSyncKvFetched {
                requests.incrementAndGet()
                awaitCancellation()
            }
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = error("No listing")
            override suspend fun put(key: String, contentType: String, body: ByteArray) = error("No upload")
            override suspend fun delete(key: String) = error("No deletion")
        }
        fun repository() = AnkiRepository(
            context, AnkiDroidBackendAdapter(AndroidAnkiContentApi(context)),
            object : AnkiSettingsRepository {
                override val settings = MutableStateFlow(AnkiSettings())
                override suspend fun update(transform: (AnkiSettings) -> AnkiSettings) = error("No changes")
            },
            bookSync = settings,
            studyClient = { client },
            networkPresent = { stalledNetwork },
            requestStudyFlush = { scheduled.incrementAndGet() },
            loadAudioSettings = { AudioSettings() },
            findWordAudio = { _, _, _ ->
                recordings.incrementAndGet()
                stop.await(15, TimeUnit.SECONDS)
                null
            },
            synthesizeWord = { null },
            showMessage = {
                message.set((it as UiText.Resource).id)
                Toast.makeText(context, it.resolve(context), Toast.LENGTH_LONG).show()
            },
        )
        try {
            val repo = repository()
            val model = compose.runOnUiThread {
                ViewModelProvider(activity, object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>) = AnkiViewModel(repo) as T
                })[AnkiViewModel::class.java]
            }
            compose.waitUntil(5000) { model.uiState.value.studyEnabled }
            val term = TermResult("橋", "はし", "", arrayOf(GlossaryEntry("Japanese", "\"bridge\"", "", "")), emptyArray(), emptyArray())
            val selection = ReaderSelectionData("橋", "川にかかる橋を渡った。", ReaderSelectionRect(172.0, 214.0, 24.0, 24.0), null)
            val popup = requireNotNull(createLookupPopupItem(selection, LookupPopupOptions(isVertical = false), emptyMap()) { _, _, _ ->
                listOf(LookupResult("橋", "橋", emptyArray(), term, 0))
            }).first
            val openSettings = mutableStateOf(false)
            compose.setContent {
                CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                    HoshiReaderTheme {
                        if (openSettings.value) AnkiView(onClose = {})
                        else LookupPopupAndroidStack(listOf(popup), {}, { null }, Modifier.fillMaxSize())
                    }
                }
            }
            fun button() = activity.window.decorView.findViewWithTag<View>("mine-0")
            compose.waitUntil(15000) { compose.runOnUiThread { button()?.isEnabled == true } }
            if (!stalledNetwork) captureStudy("07-dictionary")
            compose.runOnUiThread { assertTrue(button().performClick()) }
            compose.waitUntil(8500) { message.get() != 0 }
            assertEquals(R.string.study_card_queued_missing, message.get())
            assertEquals(1, scheduled.get())
            assertEquals(if (stalledNetwork) 1 else 0, recordings.get())
            if (stalledNetwork) assertTrue(requests.get() >= 2) else assertEquals(0, requests.get())
            compose.waitUntil(5000) { compose.runOnUiThread { button()?.isEnabled == false } }
            val file = folder.walk().single { it.extension == "pending" }
            val saved = JSONObject(file.readText())
            assertEquals("橋", saved.getString("word"))
            assertTrue(saved.getString("meaning").contains("bridge"))
            if (!stalledNetwork) {
                captureStudy("08-queued")
                compose.runOnUiThread { openSettings.value = true }
                val pendingLabel = activity.getString(R.string.study_card_pending, 1, 0, 0)
                compose.waitUntil(5000) {
                    runCatching { compose.onNodeWithText(pendingLabel).assertIsDisplayed() }.isSuccess
                }
                if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("studyScreens") == "true") {
                    android.os.SystemClock.sleep(3250) // allow the normal saved toast to dismiss
                    captureStudy("09-outbox")
                }
            }
            runBlocking {
                val restart = repository()
                assertEquals(1, restart.pendingStudyCards.first().queued)
                val observer = launch(Dispatchers.IO) {
                    restart.recoverStudyCards { throw java.io.IOException("Still offline") }
                }
                withTimeout(5000) { while (scheduled.get() < 2) kotlinx.coroutines.delay(25) }
                observer.cancelAndJoin()
                settings.update { it.copy(bearerToken = UUID.randomUUID().toString()) }
                assertEquals(0, restart.pendingStudyCards.first().queued)
                assertTrue(file.exists())
            }
            if (!stalledNetwork) {
                // The UI must follow the newly selected account and never display the previous queue.
                compose.waitUntil(5000) { model.uiState.value.cardDestination.needsChoice }
            }
        } finally {
            stop.countDown()
            folder.deleteRecursively()
        }
    }
}
