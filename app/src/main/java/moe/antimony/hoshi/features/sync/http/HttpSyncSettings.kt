package moe.antimony.hoshi.features.sync.http

import moe.antimony.hoshi.network.HttpEndpoints
import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.R
import moe.antimony.hoshi.RestoredInstallMarker
import moe.antimony.hoshi.features.report.supportLog
import moe.antimony.hoshi.hasInstalledTermDictionary
import moe.antimony.hoshi.hasPriorAppUse
import moe.antimony.hoshi.onboardingSeed
import moe.sui.booksync.HOSTED_BOOK_SYNC_BASE_URL
import moe.sui.booksync.LEGACY_BOOK_SYNC_BASE_URL
import java.io.IOException

/**
 * Settings + runtime cursor for the v2 KV HTTP sync (see [HttpSyncReconciler] and
 * `docs/HTTP_SYNC_KV.md`):
 *
 *  - [baseUrl] and [bearerToken] — the saved connection. Sync (including the
 *    reader-side auto-push hooks, [HttpSyncReaderHooks]) is active whenever both are set.
 *  - [lastSyncedAt] — RFC 3339 cursor for the inbound `list?since=` filter. Managed by
 *    [HttpSyncReconciler], not the UI; persisted with the connection settings and reset
 *    when the server or account changes.
 */
data class HttpSyncSettings(
    /** Base URL of the sync server, e.g. `https://seiun.moe/api/book_sync`. No trailing slash. */
    val baseUrl: String = DEFAULT_BASE_URL,
    /** Bearer token sent in the `Authorization` header on every request. */
    val bearerToken: String = "",
    /**
     * Highest `lastModified` (RFC 3339 UTC) the client has observed from the server. The
     * inbound `GET /v1/kv?since=...` filter uses this so we never re-fetch unchanged keys.
     * `null` until the first successful [HttpSyncReconciler.syncOnce].
     */
    val lastSyncedAt: String? = null,
    /**
     * Selects the "Sync now" backend. `true` (default) runs the v3 engine
     * ([moe.antimony.hoshi.features.sync.v3.V3SyncEngine]); `false` falls back to the
     * legacy [HttpSyncReconciler] (kept as a rollback path).
     *
     * Both engines write the same on-disk and remote state (shared sidecar files + KV
     * keys), so the flag can be flipped at any time without data migration. There is no
     * UI to flip it yet; flip via dev tools / debug menu / an `adb` DataStore write if
     * you need to roll back to v2 on a specific device.
     *
     * Reader-side fire-and-forget pushes ([HttpSyncReaderHooks] / [HttpSyncPusher]) DO
     * NOT consult this flag — they always use the v2 push path. See
     * [moe.antimony.hoshi.features.sync.http.HttpSyncEngineDispatcher] for the rationale
     * and a TODO if/when we want page-turn pushes to honor the flag too.
     */
    val useV3Sync: Boolean = true,
    /**
     * Whether a full reconcile still reads and writes the per-book `books/{id}/bookmark` keys.
     * Only the bootstrap of an account that has no bookmark maps yet needs them: afterwards the
     * maps carry every position, and re-applying or re-writing the per-book keys only counted
     * phantom bookmark downloads and made devices start full reconciles at each other.
     * Decided per pass by the map preflight; never persisted.
     */
    val exchangeLegacyBookmarks: Boolean = true,
    /** This installation has finished or skipped the first-launch token setup. */
    val hasCompletedOnboarding: Boolean = false,
    /** Independent from token setup: people without sync can still add the defaults. */
    val hasCompletedDictionaryOnboarding: Boolean = false,
    /** Authenticated display name and initial card preference. Server/token still identify the library. */
    val username: String? = null,
) {
    val isConfigured: Boolean
        get() = bearerToken.isNotBlank() && HttpEndpoints.configured(baseUrl.trim()) != null

    /** Names this account in files on the device without storing its token. */
    val account: String
        get() = httpSyncCacheIdentity(baseUrl, bearerToken)

    override fun toString(): String = "HttpSyncSettings(configured=$isConfigured, useV3Sync=$useV3Sync)"

    companion object {
        const val DEFAULT_BASE_URL: String = HOSTED_BOOK_SYNC_BASE_URL
    }
}

/** Only the former hosted mount moves. Never carry a custom server’s credentials to Seiun. */
internal fun String.migratedBookSyncUrl(): String =
    if (trim().trimEnd('/') == LEGACY_BOOK_SYNC_BASE_URL) HOSTED_BOOK_SYNC_BASE_URL else this

private val Context.httpSyncSettingsDataStore by preferencesDataStore(name = "http-sync-settings")

fun Context.httpSyncSettingsRepository(): HttpSyncSettingsRepository {
    val previouslyUsed = (applicationContext as? HoshiApplication)?.hadPreviousAppUse ?: hasPriorAppUse(filesDir)
    val appFilesDir = filesDir
    val app = applicationContext
    return HttpSyncSettingsRepository(
        httpSyncSettingsDataStore,
        isFreshInstall = !previouslyUsed,
        restoredInstall = RestoredInstallMarker.inDirectory(noBackupFilesDir),
        // Startup reads this; an unreadable library offers the dictionaries instead of crashing.
        hasTermDictionary = { runCatching { hasInstalledTermDictionary(appFilesDir) }.getOrDefault(false) },
        configureBookmarkRecovery = { enabled -> HttpSyncStatisticsFlushWorker.configureBookmarkRecovery(app, enabled) },
    )
}

internal class UnresolvedCardDestination : Exception()

data class CardDestination(val account: String? = null, val useBookSync: Boolean = false, val needsChoice: Boolean = false) {
    val activeAccount: String? get() = account?.takeIf { useBookSync }
}

private fun destinationKey(account: String) = booleanPreferencesKey("mineIntoStudy.$account")

class HttpSyncSettingsRepository(
    private val dataStore: DataStore<Preferences>,
    private val isFreshInstall: Boolean = true,
    /** Present after Android restored or transferred this app's data; see [onboardingSeed]. */
    private val restoredInstall: RestoredInstallMarker? = null,
    /** Read only while seeding a restored install's dictionary step. */
    private val hasTermDictionary: () -> Boolean = { false },
    private val configureBookmarkRecovery: suspend (Boolean) -> Unit = {},
) {
    val settings: Flow<HttpSyncSettings> = dataStore.data
        .onStart { initializeOnboarding() }
        .map { it.toHttpSyncSettings() }

    /** A restore's data cannot gain a marker later in the same process, so absence is remembered. */
    @Volatile private var restorePending: Boolean? = null

    /**
     * Seed both steps once; a later launch's storage evidence cannot complete a pending step. A
     * restore's marker is let go once both steps it re-offered are completed or skipped.
     */
    suspend fun initializeOnboarding(verifyBookmarkRecovery: Boolean = false) {
        try {
            releaseResolvedRestore(dataStore.edit { preferences ->
                preferences.seedOnboarding()
                preferences[KEY_BASE_URL]?.let { preferences[KEY_BASE_URL] = it.migratedBookSyncUrl() }
                val configured = preferences.toHttpSyncSettings().isConfigured
                // A restore or OS cleanup can lose WorkManager's database independently of
                // these preferences. KEEP verifies registration once on each process start.
                if (verifyBookmarkRecovery && configured) preferences.remove(KEY_BOOKMARK_RECOVERY_ENABLED)
                preferences.ensureBookmarkRecovery(configured)
            })
        } catch (_: IOException) {
            // Startup runs this, so a full disk must not crash every launch. Until a later
            // attempt persists it, the unseeded defaults in toHttpSyncSettings decide.
        }
    }

    private fun MutablePreferences.seedOnboarding() {
        val tokenStep = this[KEY_ONBOARDING_COMPLETED]
        val dictionaryStep = this[KEY_DICTIONARY_ONBOARDING_COMPLETED]
        if (tokenStep != null && dictionaryStep != null) return
        val seed = onboardingSeed(
            isFreshInstall = isFreshInstall,
            restored = isRestorePending(),
            hasToken = this[KEY_TOKEN].orEmpty().isNotBlank(),
            hasTermDictionary = hasTermDictionary,
        )
        if (tokenStep == null) this[KEY_ONBOARDING_COMPLETED] = seed.tokenCompleted
        if (dictionaryStep == null) this[KEY_DICTIONARY_ONBOARDING_COMPLETED] = seed.dictionariesCompleted
    }

    /**
     * Complete WorkManager registration before making a configured connection visible. A killed
     * process repeats an interrupted transition. Both calls are idempotent, and the DataStore
     * transaction orders overlapping settings changes. Normal settings reads check the flag.
     */
    private suspend fun MutablePreferences.ensureBookmarkRecovery(enabled: Boolean) {
        if ((this[KEY_BOOKMARK_RECOVERY_ENABLED] == true) == enabled) return
        try {
            configureBookmarkRecovery(enabled)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A broken/full WorkManager database must not make the reader unopenable. Keep
            // the mismatch so the next settings read tries again.
            Log.w("HttpSync", "Could not update bookmark recovery work", error)
            return
        }
        if (enabled) this[KEY_BOOKMARK_RECOVERY_ENABLED] = true else remove(KEY_BOOKMARK_RECOVERY_ENABLED)
    }

    private fun isRestorePending(): Boolean =
        restorePending ?: (restoredInstall?.isPresent == true).also { restorePending = it }

    private fun releaseResolvedRestore(preferences: Preferences) {
        if (!isRestorePending()) return
        if (preferences[KEY_ONBOARDING_COMPLETED] == true && preferences[KEY_DICTIONARY_ONBOARDING_COMPLETED] == true) {
            restoredInstall?.consume()
            restorePending = false
        }
    }

    // Local to this device and login. Never export the destination in the Anki field mappings.
    private fun Preferences.cardDestination(settings: HttpSyncSettings): CardDestination {
        if (!settings.isConfigured) return CardDestination()
        val account = settings.account
        this[destinationKey(account)]?.let { return CardDestination(account, it) }
        if (settings.baseUrl != HttpSyncSettings.DEFAULT_BASE_URL) return CardDestination(account)
        return CardDestination(account, settings.username == "dragos", needsChoice = settings.username.isNullOrBlank())
    }

    // Keep the confirmation label and account identity from the same preferences snapshot.
    internal val namedCardDestination = dataStore.data.map {
        val settings = it.toHttpSyncSettings()
        it.cardDestination(settings) to settings.username?.takeIf { name -> name.isNotBlank() }
    }.distinctUntilChanged()
    internal val cardDestination = namedCardDestination.map { it.first }.distinctUntilChanged()

    internal suspend fun setCardDestination(account: String, useBookSync: Boolean) {
        dataStore.edit { current ->
            val settings = current.toHttpSyncSettings()
            if (settings.isConfigured && settings.account == account) current[destinationKey(account)] = useBookSync
        }
    }

    internal suspend fun currentStudyTransport(): HttpSyncKvClient? {
        val snapshot = dataStore.data.first()
        val settings = snapshot.toHttpSyncSettings()
        val destination = snapshot.cardDestination(settings)
        // A migrated login can still be waiting for /me. Never send that tap to the other app.
        if (destination.needsChoice) throw UnresolvedCardDestination()
        return if (destination.useBookSync) transportFor(settings) else null
    }

    /** Frequent per-episode checks must not run onboarding edits each time. */
    internal suspend fun currentTransport(): HttpSyncKvClient? =
        dataStore.data.first().toHttpSyncSettings().takeIf { it.isConfigured }?.let(::transportFor)

    /** Check the saved pair directly. Reading settings through onStart here would repeat
     * onboarding and recovery registration for every upload part. */
    internal fun transportFor(account: HttpSyncSettings): HttpSyncKvClient =
        HttpSyncKvClient(account.baseUrl, account.bearerToken, requireCurrentAccount = {
            val current = dataStore.data.first().toHttpSyncSettings()
            check(current.isConfigured && current.baseUrl == account.baseUrl &&
                current.bearerToken == account.bearerToken) { "Sync account changed" }
        })

    /** A pass started on another server/account cannot advance this connection's cursor. */
    suspend fun recordSyncCursor(startedWith: HttpSyncSettings, cursor: String) = update { current ->
        if (current.baseUrl == startedWith.baseUrl && current.bearerToken == startedWith.bearerToken) {
            current.copy(lastSyncedAt = cursor)
        } else current
    }

    private val usernameLookup = Mutex()

    /** A failed or interrupted lookup leaves the working library untouched. Retry on next foreground. */
    internal suspend fun recoverUsername(login: BookSyncLogin = BookSyncLogin.hosted) {
        if (!usernameLookup.tryLock()) return
        try {
            val snapshot = dataStore.data.first()
            val saved = snapshot.toHttpSyncSettings()
            if (!saved.username.isNullOrBlank() || !saved.isConfigured || saved.baseUrl != HttpSyncSettings.DEFAULT_BASE_URL) return
            val name = login.username(saved.bearerToken)
            dataStore.edit { current ->
                if (current.sameConnection(snapshot) && current[KEY_USERNAME].isNullOrBlank()) current[KEY_USERNAME] = name
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // No authentication failure or offline launch should disconnect an existing user.
        } finally {
            usernameLookup.unlock()
        }
    }

    internal suspend fun signIn(name: String, password: String, login: BookSyncLogin = BookSyncLogin.hosted) {
        val snapshot = dataStore.data.first()
        val session = login.signIn(name, password)
        save(snapshot, session.username) {
            it.copy(baseUrl = HttpSyncSettings.DEFAULT_BASE_URL, bearerToken = session.token, hasCompletedOnboarding = true)
        }
    }

    // Check the generation too. Signing out and reconnecting the same token invalidates old replies.
    private fun Preferences.sameConnection(previous: Preferences): Boolean =
        this[KEY_CONNECTION_REVISION] == previous[KEY_CONNECTION_REVISION] &&
            this[KEY_BASE_URL] == previous[KEY_BASE_URL] && this[KEY_TOKEN] == previous[KEY_TOKEN]

    suspend fun update(transform: (HttpSyncSettings) -> HttpSyncSettings) = save(null, null, transform)

    private suspend fun save(
        expected: Preferences?,
        authenticatedUsername: String?,
        transform: (HttpSyncSettings) -> HttpSyncSettings,
    ) {
        val saved = dataStore.edit { preferences ->
            if (expected != null && !preferences.sameConnection(expected)) {
                throw BookSyncLoginFailure(R.string.http_sync_login_changed)
            }
            // A step must start from its seed, not from toHttpSyncSettings' unseeded fallback.
            preferences.seedOnboarding()
            val current = preferences.toHttpSyncSettings()
            val edited = transform(current)
            val next = edited.copy(
                baseUrl = edited.baseUrl.migratedBookSyncUrl().trim().trimEnd('/'),
                bearerToken = edited.bearerToken.trim(),
            )
            if (next.isConfigured) {
                // A previous disable may have been interrupted after cancelling the work.
                if (!current.isConfigured) preferences.remove(KEY_BOOKMARK_RECOVERY_ENABLED)
                preferences.ensureBookmarkRecovery(true)
            }
            preferences[KEY_BASE_URL] = next.baseUrl
            preferences[KEY_TOKEN] = next.bearerToken
            preferences[KEY_USE_V3_SYNC] = next.useV3Sync
            preferences[KEY_ONBOARDING_COMPLETED] = next.hasCompletedOnboarding
            preferences[KEY_DICTIONARY_ONBOARDING_COMPLETED] = next.hasCompletedDictionaryOnboarding
            val sameAccount = current.baseUrl == next.baseUrl && current.bearerToken == next.bearerToken
            if (!sameAccount) {
                preferences[KEY_CONNECTION_REVISION] = (preferences[KEY_CONNECTION_REVISION] ?: 0L) + 1
                preferences.remove(KEY_USERNAME)
                supportLog.connectionChanged()
            }
            if (authenticatedUsername != null) preferences[KEY_USERNAME] = authenticatedUsername
            val cursor = next.lastSyncedAt?.trim()?.takeIf { sameAccount }
            if (cursor.isNullOrEmpty()) {
                preferences.remove(KEY_LAST_SYNCED_AT)
            } else {
                preferences[KEY_LAST_SYNCED_AT] = cursor
            }
        }
        releaseResolvedRestore(saved)
        if (saved[KEY_BOOKMARK_RECOVERY_ENABLED] == true && !saved.toHttpSyncSettings().isConfigured) {
            // Cancel only after disabling is durable. A concurrent re-enable may already
            // have committed, so check again inside the serialized transaction.
            dataStore.edit { current ->
                if (!current.toHttpSyncSettings().isConfigured) current.ensureBookmarkRecovery(false)
            }
        }
    }

    private fun Preferences.toHttpSyncSettings(): HttpSyncSettings =
        HttpSyncSettings(
            // Workers can read before startup persists the migration. An explicit blank stays blank.
            baseUrl = this[KEY_BASE_URL]?.migratedBookSyncUrl() ?: HttpSyncSettings.DEFAULT_BASE_URL,
            bearerToken = this[KEY_TOKEN].orEmpty(),
            username = this[KEY_USERNAME],
            lastSyncedAt = this[KEY_LAST_SYNCED_AT],
            // Default = v3 (the production engine). Devices that pinned v2 will keep that
            // setting; everyone else gets v3 on next launch. Flip back to v2 only as a
            // device-local rollback if v3 misbehaves.
            useV3Sync = this[KEY_USE_V3_SYNC] ?: true,
            hasCompletedOnboarding = this[KEY_ONBOARDING_COMPLETED] ?: !isFreshInstall,
            hasCompletedDictionaryOnboarding = this[KEY_DICTIONARY_ONBOARDING_COMPLETED] ?: !isFreshInstall,
        )

    private companion object {
        val KEY_BASE_URL = stringPreferencesKey("baseUrl")
        val KEY_TOKEN = stringPreferencesKey("bearerToken")
        val KEY_USERNAME = stringPreferencesKey("syncUsername")
        val KEY_CONNECTION_REVISION = longPreferencesKey("syncConnectionRevision")
        val KEY_BOOKMARK_RECOVERY_ENABLED = booleanPreferencesKey("bookmarkRecoveryEnabled")
        val KEY_LAST_SYNCED_AT = stringPreferencesKey("lastSyncedAt")
        val KEY_USE_V3_SYNC = booleanPreferencesKey("useV3Sync")
        val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("hasCompletedOnboarding")
        val KEY_DICTIONARY_ONBOARDING_COMPLETED = booleanPreferencesKey("hasCompletedDictionaryOnboarding")
    }
}
