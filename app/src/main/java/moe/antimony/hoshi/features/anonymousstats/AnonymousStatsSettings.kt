package moe.antimony.hoshi.features.anonymousstats

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

data class AnonymousStatsSettings(
    val enabled: Boolean = false,
)

// Only this install's usage preference lives here. A damaged file requires fresh consent.
internal val statsConsentCorruptionHandler = ReplaceFileCorruptionHandler<Preferences> { emptyPreferences() }

private val Context.anonymousStatsSettingsDataStore by preferencesDataStore(
    name = "anonymous-stats-settings",
    corruptionHandler = statsConsentCorruptionHandler,
)

fun Context.anonymousStatsSettingsRepository(): AnonymousStatsSettingsRepository =
    AnonymousStatsSettingsRepository(anonymousStatsSettingsDataStore) { packageFirstInstallTime(this) }

class AnonymousStatsSettingsRepository(
    private val dataStore: DataStore<Preferences>,
    firstInstallTime: () -> Long?,
) {
    // A package update keeps this value. A transferred installation must opt in again.
    internal val installedAt by lazy { firstInstallTime()?.takeIf { it > 0 } }

    private val storedConsent: Flow<String?> = dataStore.data.map { preferences ->
        preferences[CONSENT_NONCE]?.takeIf {
            it.isNotBlank() && installedAt != null && preferences[CONSENT_INSTALL] == installedAt
        }
    }.flowOn(Dispatchers.IO)

    // Reporting checks consent once. A read failure cannot authorize a send.
    internal val consentNonce: Flow<String?> = storedConsent.catch { error ->
        if (error !is IOException) throw error
        emit(null)
    }

    // Keep Advanced observing future changes after transient read failures. The
    // cold flow only retries while subscribed, backing off from 0.5 to 16 seconds.
    val settings: Flow<AnonymousStatsSettings> = storedConsent.retryWhen { error, attempt ->
        if (error !is IOException) return@retryWhen false
        emit(null)
        delay(500L shl attempt.coerceAtMost(5).toInt())
        true
    }.map { AnonymousStatsSettings(enabled = it != null) }.distinctUntilChanged()

    internal suspend fun setConsent(nonce: String?) {
        dataStore.edit { preferences ->
            if (nonce == null) {
                preferences.remove(CONSENT_INSTALL)
                preferences.remove(CONSENT_NONCE)
            } else {
                preferences[CONSENT_INSTALL] = checkNotNull(installedAt)
                preferences[CONSENT_NONCE] = nonce
            }
        }
    }

    companion object {
        // Older releases defaulted shareAnonymousUsageStatistics to true. Neither the old
        // default nor a stored Boolean establishes consent to this version of the report.
        private val CONSENT_INSTALL = longPreferencesKey("usageConsentV1InstalledAt")
        private val CONSENT_NONCE = stringPreferencesKey("usageConsentV1Nonce")
    }
}
