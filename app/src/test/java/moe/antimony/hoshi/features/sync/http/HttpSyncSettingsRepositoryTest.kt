package moe.antimony.hoshi.features.sync.http

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.RestoredInstallMarker
import moe.antimony.hoshi.features.podcasts.PodcastApi
import moe.antimony.hoshi.features.podcasts.podcastAccount
import moe.antimony.hoshi.features.report.acceptsReports
import moe.antimony.hoshi.features.report.supportLog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpSyncSettingsRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun interruptedFirstPromptRemainsPendingAfterTheInstallationIsUpdated() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = temp.newFolder().resolve("interrupted.preferences_pb")
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val firstLaunch = HttpSyncSettingsRepository(store, isFreshInstall = true)
            assertFalse(firstLaunch.settings.first().hasCompletedOnboarding)
            assertFalse(firstLaunch.settings.first().hasCompletedDictionaryOnboarding)
            // No choice was made before process death. A later launch sees prior app files.
            val afterUpdate = HttpSyncSettingsRepository(store, isFreshInstall = false)
            assertFalse(afterUpdate.settings.first().hasCompletedOnboarding)
            assertFalse(afterUpdate.settings.first().hasCompletedDictionaryOnboarding)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun urlDraftNeverReusesTokenForANewOrigin() {
        val url = "https://example.invalid"
        assertEquals("token", tokenForEditedUrl(url, url + "/api/", "token"))
        for (other in listOf("", "https://other.invalid", "http://example.invalid", url + ":8080")) {
            assertEquals("", tokenForEditedUrl(url, other, "token"))
        }
    }

    @Test
    fun obsoleteTransportRejectsTheRequestBeforeOpeningAConnection() = withRepository { repository ->
        for (changeHost in listOf(false, true)) {
            repository.update { it.copy(baseUrl = "https://example.invalid", bearerToken = "old") }
            val old = repository.transportFor(repository.settings.first())
            repository.update { settings ->
                if (changeHost) settings.copy(baseUrl = "https://other.invalid", bearerToken = "new")
                else settings.copy(bearerToken = "")
            }
            val error = runCatching { old.put("books/book/metadata", "application/json", byteArrayOf()) }.exceptionOrNull()
            assertTrue(error.toString(), error is IllegalStateException)
            assertEquals("Sync account changed", error?.message)
        }
    }

    @Test
    fun defaultsDoNotEnableSyncWithoutAToken() = withRepository { repository ->
        val settings = repository.settings.first()
        assertEquals("https://seiun.moe/api/book_sync", settings.baseUrl)
        assertFalse(settings.isConfigured)
        assertTrue(settings.useV3Sync)
        assertNull(settings.lastSyncedAt)
        assertFalse(settings.hasCompletedOnboarding)
    }

    @Test
    fun hostedUpgradeKeepsPendingWorkAndCachesButUsesTheNewOrigin() = runBlocking {
        val store = HttpSyncAppSettingsTestSupport.inMemoryPreferencesDataStore()
        val url = stringPreferencesKey("baseUrl")
        val cursor = "2026-09-30T00:00:00Z"
        val oldUrl = "https://dragos.games/api/book_sync"
        // Pre-upgrade account key for the fixture below, independent of the current hash implementation.
        val account = "e024d793db8d0641a6285b5697cf8f3c8aba1e7e9242c39c72e1d90d68013587"
        val pending = HttpSyncDeletedBookStateStore(Json)
        val book = HttpSyncDeletedBookRecord("Book", HttpSyncContentType.Epub, cursor)
        pending.recordDeletedBook(temp.root, account, "book", book)
        store.edit {
            it[url] = oldUrl
            it[stringPreferencesKey("bearerToken")] = "fixture"
            it[stringPreferencesKey("lastSyncedAt")] = cursor
            it[booleanPreferencesKey("useV3Sync")] = false
        }

        val repo = HttpSyncSettingsRepository(store, isFreshInstall = false)
        // A background worker can run before the first launch of the upgraded app.
        assertEquals(account, repo.currentTransport()?.cacheIdentity)
        val settings = repo.settings.first()
        assertEquals("https://seiun.moe/api/book_sync", settings.baseUrl)
        assertEquals(settings.baseUrl, store.data.first()[url])
        assertEquals("fixture", settings.bearerToken)
        assertEquals(cursor, settings.lastSyncedAt)
        assertFalse(settings.useV3Sync)
        assertTrue(settings.acceptsReports)
        assertEquals(account, settings.account)
        assertEquals(book, pending.load(temp.root, settings.account)["book"])
        assertEquals(account, podcastAccount(settings))
        val request = PodcastApi().request(settings, "/access")
        assertEquals("https://seiun.moe/api/book_sync/v1/podcasts/access", request.url.toString())

        repo.update { it.copy(baseUrl = " $oldUrl/ ") }
        assertEquals(settings, repo.settings.first())
        repo.update { it.copy(bearerToken = "other") }
        val changed = repo.settings.first()
        assertNull(changed.lastSyncedAt)
        assertTrue(pending.load(temp.root, changed.account).isEmpty())
    }

    @Test
    fun customServersAndBlankSettingsNeverMigrateToTheHostedAccount() = runBlocking {
        val url = stringPreferencesKey("baseUrl")
        val hosted = HttpSyncSettings(bearerToken = "fixture")
        val legacy = "https://dragos.games/api/book_sync"
        for (custom in listOf(
            "", "https://example.org/api/book_sync", "http://dragos.games/api/book_sync",
            "https://dragos.games:8443/api/book_sync", "https://dragos.games.example.org/api/book_sync",
            "https://user@dragos.games/api/book_sync", "$legacy/other", "$legacy?query", "$legacy#section",
            "https://seiun.moe/api/book_sync/other",
        )) {
            val store = HttpSyncAppSettingsTestSupport.inMemoryPreferencesDataStore()
            store.edit {
                it[url] = custom
                it[stringPreferencesKey("bearerToken")] = hosted.bearerToken
            }
            val settings = HttpSyncSettingsRepository(store, isFreshInstall = false).settings.first()
            assertEquals(custom, store.data.first()[url])
            assertEquals(custom, settings.baseUrl)
            assertNotEquals(hosted.account, settings.account)
            assertFalse(settings.acceptsReports)
        }
        assertEquals("", tokenForEditedUrl("$legacy/other", legacy, "fixture"))
        assertEquals("", tokenForEditedUrl(legacy, "$legacy/other", "fixture"))
    }

    @Test
    fun recoveryIsArmedForExistingAccountsAndFollowsConfigurationChanges() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = temp.newFolder().resolve("recovery.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            // Credentials from a release predating the periodic recovery job.
            store.edit { it[stringPreferencesKey("bearerToken")] = "existing" }
            val configured = mutableListOf<Boolean>()
            val repository = HttpSyncSettingsRepository(store, configureBookmarkRecovery = { configured.add(it) })
            repository.initializeOnboarding()
            repository.initializeOnboarding()
            repository.update { it.copy(bearerToken = "changed") }
            assertEquals(listOf(true), configured)
            // The restored settings say the job exists, but WorkManager's database was lost.
            repository.initializeOnboarding(verifyBookmarkRecovery = true)
            repository.settings.first()
            assertEquals(listOf(true, true), configured)
            repository.update { it.copy(bearerToken = "") }
            repository.update { it.copy(bearerToken = "restored") }
            assertEquals(listOf(true, true, false, true), configured)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun existingInstallationDoesNotShowNewInstallOnboarding() = withRepository(isFreshInstall = false) { repository ->
        assertTrue(repository.settings.first().hasCompletedOnboarding)
        assertFalse(repository.settings.first().isConfigured)
    }

    @Test
    fun onboardingCompletionSurvivesCredentialAndCursorEdits() = withRepository { repository ->
        repository.update { it.copy(hasCompletedOnboarding = true) }
        repository.update { it.copy(bearerToken = "friend-token", lastSyncedAt = "2026-10-24T00:00:00Z") }
        assertTrue(repository.settings.first().hasCompletedOnboarding)
        repository.update { it.copy(bearerToken = "") }
        assertTrue(repository.settings.first().hasCompletedOnboarding)
    }

    @Test
    fun changingOrDisconnectingAnAccountInvalidatesOldReportLogs() = withRepository { repository ->
        repository.update { it.copy(bearerToken = "first") }
        val first = supportLog.snapshot()
        repository.update { it.copy(bearerToken = " first ") }
        assertTrue(first.current)
        repository.update { it.copy(bearerToken = "second") }
        assertFalse(first.current)
        val second = supportLog.snapshot()
        repository.update { it.copy(bearerToken = "") }
        assertFalse(second.current)
    }

    @Test
    fun changingServerOrTokenResetsThePreviousAccountsCursor() = withRepository { repository ->
        repository.update { it.copy(baseUrl = "https://first.test", bearerToken = "first") }
        repository.update { it.copy(lastSyncedAt = "2026-09-30T00:00:00Z") }
        repository.update { it.copy(baseUrl = "https://second.test") }
        assertNull(repository.settings.first().lastSyncedAt)
        repository.update { it.copy(lastSyncedAt = "2026-09-30T00:00:00Z") }
        repository.update { it.copy(bearerToken = "second") }
        assertNull(repository.settings.first().lastSyncedAt)
    }

    @Test
    fun lateOldAccountCompletionCannotReplaceTheNewAccountsCursor() = withRepository { repository ->
        repository.update { it.copy(baseUrl = "https://example.test", bearerToken = "first") }
        val firstAccount = repository.settings.first()
        repository.update { it.copy(bearerToken = "second") }
        val secondAccount = repository.settings.first()
        repository.recordSyncCursor(secondAccount, "2026-09-29T00:00:00Z")

        repository.recordSyncCursor(firstAccount, "2026-09-30T00:00:00Z")

        assertEquals("2026-09-29T00:00:00Z", repository.settings.first().lastSyncedAt)
        repository.update { it.copy(baseUrl = "https://other.test") }
        repository.recordSyncCursor(secondAccount, "2026-09-30T00:00:00Z")
        assertNull(repository.settings.first().lastSyncedAt)
    }

    @Test
    fun cosmeticEditsKeepTheCursorAndNormalizeOnlyPersistedCredentials() = withRepository { repository ->
        repository.update { it.copy(baseUrl = "https://example.test", bearerToken = "token") }
        repository.update { it.copy(lastSyncedAt = "2026-09-30T00:00:00Z") }
        repository.update { it.copy(baseUrl = " https://example.test/// ", bearerToken = " token ") }
        val settings = repository.settings.first()
        assertEquals("https://example.test", settings.baseUrl)
        assertEquals("token", settings.bearerToken)
        assertEquals("2026-09-30T00:00:00Z", settings.lastSyncedAt)
    }

    @Test
    fun clearingCredentialsRemainsEmptyAfterReloadAndDisablesSync() = withRepository { repository ->
        repository.update { it.copy(bearerToken = "token", baseUrl = "") }
        assertEquals("", repository.settings.first().baseUrl)
        assertFalse(repository.settings.first().isConfigured)
        repository.update { it.copy(baseUrl = HttpSyncSettings.DEFAULT_BASE_URL, bearerToken = " ") }
        assertFalse(repository.settings.first().isConfigured)
    }

    @Test
    fun cursorUpdatesPreserveCredentialsAndEngineChoice() = withRepository { repository ->
        repository.update { it.copy(baseUrl = "https://example.test", bearerToken = "token", useV3Sync = false) }
        repository.update { it.copy(lastSyncedAt = " 2026-09-30T00:00:00Z ") }
        val settings = repository.settings.first()
        assertEquals("https://example.test", settings.baseUrl)
        assertEquals("token", settings.bearerToken)
        assertFalse(settings.useV3Sync)
        assertEquals("2026-09-30T00:00:00Z", settings.lastSyncedAt)
    }

    @Test
    fun aRestoreThatBroughtTheTokenAndADictionaryNeverPromptsAndLetsItsMarkerGo() =
        withRestoredInstall(restoredToken = "restored", hasTermDictionary = true) { launch, marker ->
            launch().initializeOnboarding()
            val settings = launch().settings.first()
            assertTrue(settings.hasCompletedOnboarding)
            assertTrue(settings.hasCompletedDictionaryOnboarding)
            assertFalse(marker.isPresent)
        }

    @Test
    fun aRestoreWithoutATokenAsksOnlyForItUntilTheStepIsResolved() =
        withRestoredInstall(hasTermDictionary = true) { launch, marker ->
            launch().initializeOnboarding()
            // Not answered before the app was closed: the next launch asks again.
            val next = launch()
            next.initializeOnboarding()
            assertFalse(next.settings.first().hasCompletedOnboarding)
            assertTrue(next.settings.first().hasCompletedDictionaryOnboarding)
            assertTrue(marker.isPresent)

            next.update { it.copy(hasCompletedOnboarding = true) }
            assertFalse(marker.isPresent)
            val later = launch()
            later.initializeOnboarding()
            assertTrue(later.settings.first().hasCompletedOnboarding)
            assertTrue(later.settings.first().hasCompletedDictionaryOnboarding)
        }

    @Test
    fun aRestoreWithoutTermDictionariesOffersOnlyTheDictionaryStep() =
        withRestoredInstall(restoredToken = "restored", hasTermDictionary = false) { launch, marker ->
            val repository = launch()
            repository.initializeOnboarding()
            assertTrue(repository.settings.first().hasCompletedOnboarding)
            assertFalse(repository.settings.first().hasCompletedDictionaryOnboarding)
            assertTrue(marker.isPresent)

            repository.update { it.copy(hasCompletedDictionaryOnboarding = true) }
            assertFalse(marker.isPresent)
        }

    @Test
    fun aRestoreMissingBothKeepsItsMarkerUntilBothStepsAreResolved() =
        withRestoredInstall(hasTermDictionary = false) { launch, marker ->
            val repository = launch()
            assertFalse(repository.settings.first().hasCompletedOnboarding)
            assertFalse(repository.settings.first().hasCompletedDictionaryOnboarding)

            repository.update { it.copy(hasCompletedOnboarding = true) }
            assertTrue(marker.isPresent)
            repository.update { it.copy(hasCompletedDictionaryOnboarding = true) }
            assertFalse(marker.isPresent)

            val next = launch()
            next.initializeOnboarding()
            assertTrue(next.settings.first().hasCompletedOnboarding)
            assertTrue(next.settings.first().hasCompletedDictionaryOnboarding)
        }

    @Test
    fun upgradesAndFreshInstallsWithoutARestoreMarkerKeepTheirSetup() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val absentMarker = RestoredInstallMarker.inDirectory(temp.newFolder("no_backup"))
        try {
            listOf(false, true).forEach { isFreshInstall ->
                val file = temp.newFolder().resolve("sync.preferences_pb")
                val store = PreferenceDataStoreFactory.create(scope = scope) { file }
                val repository = HttpSyncSettingsRepository(
                    store, isFreshInstall, absentMarker,
                    hasTermDictionary = { error("Only a restore looks for restored dictionaries") },
                )
                repository.initializeOnboarding()
                assertEquals(!isFreshInstall, repository.settings.first().hasCompletedOnboarding)
                assertEquals(!isFreshInstall, repository.settings.first().hasCompletedDictionaryOnboarding)
                assertFalse(absentMarker.isPresent)
            }
        } finally {
            scope.cancel()
        }
    }

    /** Each `launch()` is one app launch after a restore: a new repository over the restored storage. */
    private fun withRestoredInstall(
        restoredToken: String? = null,
        hasTermDictionary: Boolean,
        block: suspend (launch: () -> HttpSyncSettingsRepository, marker: RestoredInstallMarker) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = temp.newFolder().resolve("restored.preferences_pb")
        val marker = RestoredInstallMarker.inDirectory(temp.newFolder("no_backup")).apply { record() }
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            restoredToken?.let { token -> store.edit { it[stringPreferencesKey("bearerToken")] = token } }
            block(
                {
                    HttpSyncSettingsRepository(
                        store, isFreshInstall = false, restoredInstall = marker,
                        hasTermDictionary = { hasTermDictionary },
                    )
                },
                marker,
            )
        } finally {
            scope.cancel()
        }
    }

    private fun withRepository(isFreshInstall: Boolean = true, block: suspend (HttpSyncSettingsRepository) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = temp.newFolder().resolve("sync.preferences_pb")
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            block(HttpSyncSettingsRepository(store, isFreshInstall))
        } finally {
            scope.cancel()
        }
    }
}
