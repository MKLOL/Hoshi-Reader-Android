package moe.antimony.hoshi.features.anonymousstats

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

data class AnonymousStatsSettings(
    val enabled: Boolean = false,
)

private val Context.anonymousStatsSettingsDataStore by preferencesDataStore(name = "anonymous-stats-settings")

fun Context.anonymousStatsSettingsRepository(): AnonymousStatsSettingsRepository =
    AnonymousStatsSettingsRepository(anonymousStatsSettingsDataStore) { packageFirstInstallTime(this) }

class AnonymousStatsSettingsRepository(
    private val dataStore: DataStore<Preferences>,
    firstInstallTime: () -> Long?,
) {
    // A package update keeps this value. A transferred installation must opt in again.
    internal val installedAt by lazy { firstInstallTime()?.takeIf { it > 0 } }

    internal val consentNonce: Flow<String?> = dataStore.data.map { preferences ->
        preferences[CONSENT_NONCE]?.takeIf {
            it.isNotBlank() && installedAt != null && preferences[CONSENT_INSTALL] == installedAt
        }
    }.flowOn(Dispatchers.IO)

    val settings: Flow<AnonymousStatsSettings> = consentNonce.map { AnonymousStatsSettings(enabled = it != null) }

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
