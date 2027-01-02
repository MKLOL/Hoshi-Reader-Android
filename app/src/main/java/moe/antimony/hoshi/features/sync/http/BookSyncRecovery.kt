package moe.antimony.hoshi.features.sync.http

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/** Only listen while a visible, token-only hosted connection still needs its identity. */
internal suspend fun HttpSyncSettingsRepository.recoverIdentity(
    foreground: Flow<Boolean>,
    connectivity: Flow<Boolean>,
    login: BookSyncLogin = BookSyncLogin.hosted,
) {
    foreground.distinctUntilChanged().collectLatest { visible ->
        if (!visible) return@collectLatest
        settings.map { saved ->
            if (saved.isConfigured && saved.baseUrl == HttpSyncSettings.DEFAULT_BASE_URL &&
                saved.username.isNullOrBlank()) saved.account else null
        }.distinctUntilChanged().catch { error ->
            // Leave the existing account alone. Reopen preferences on the next foreground.
            if (error !is IOException) throw error
        }.collectLatest { account ->
            if (account != null) connectivity.distinctUntilChanged().filter { it }.collect { recoverUsername(login) }
        }
    }
}

internal fun Context.bookSyncConnectivity() = callbackFlow {
    val manager = getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }
        override fun onLost(network: Network) { trySend(false) }
    }
    if (manager == null || runCatching { manager.registerDefaultNetworkCallback(callback) }.isFailure) {
        // Preserve foreground recovery even on devices that restrict connectivity callbacks.
        trySend(true)
        close()
    } else {
        awaitClose { runCatching { manager.unregisterNetworkCallback(callback) } }
    }
}
