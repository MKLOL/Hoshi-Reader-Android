package moe.antimony.hoshi.features.anonymousstats

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.random.Random

internal enum class AnonymousStatsOutcome {
    /** The server accepted the report (2xx). */
    Sent,
    /** The server refused it in a way a retry cannot fix (3xx, or 4xx other than 408/429); counted as sent. */
    Rejected,
    /** Not sent; tried again after [AnonymousStatsReporter.RETRY_INTERVAL_MILLIS]. */
    Failed,
    NotDue,
    Disabled,
    AutomatedRun,
}

/**
 * Only after an explicit opt-in, wait [FIRST_REPORT_DELAY_MILLIS] for the first report.
 * Each foreground check adds a random 60–300 s delay to separate it from any sync request.
 * A process that dies while waiting tries again on the next launch.
 */
internal class AnonymousStatsReporter(
    private val settingsRepository: AnonymousStatsSettingsRepository,
    private val install: AnonymousStatsInstall,
    private val collect: suspend (installId: String) -> AnonymousStatsPayload,
    private val transport: AnonymousStatsTransport,
    private val isAutomatedRun: () -> Boolean,
    private val scope: CoroutineScope,
    private val waitBeforeReport: suspend () -> Unit = { delay(randomStartDelayMillis()) },
    private val now: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    // Guards the setting check, the stored state and the in-flight job, never the request
    // itself, so turning statistics off is not held up by the network.
    private val lock = Mutex()
    private var pending: Job? = null

    /** Called on every background → foreground transition; one report waits at a time. */
    fun onForeground(): Job = synchronized(this) {
        pending?.takeIf { it.isActive }?.let { return it }
        scope.launch(ioDispatcher) {
            reportIfDue(waitForForegroundDelay = true)
        }.also { pending = it }
    }

    suspend fun reportIfDue(waitForForegroundDelay: Boolean = false): AnonymousStatsOutcome = withContext(ioDispatcher) {
        try {
            if (isAutomatedRun()) return@withContext AnonymousStatsOutcome.AutomatedRun
            if (waitForForegroundDelay) {
                // Remove legacy state immediately. Do not schedule work while sharing is off.
                if (lock.withLock { consentedState() } == null) return@withContext AnonymousStatsOutcome.Disabled
                waitBeforeReport()
            }
            val installId = when (val gate = lock.withLock { admit() }) {
                is Gate.Closed -> return@withContext gate.outcome
                is Gate.Open -> gate.installId
            }
            send(installId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Usage statistics were not sent", error)
            AnonymousStatsOutcome.Failed
        }
    }

    /** Take the lock in switch order on Main. Dispatching first can let a delayed enable undo an opt-out. */
    suspend fun setEnabled(enabled: Boolean) {
        try {
            lock.withLock {
                withContext(ioDispatcher) {
                    if (enabled) {
                        val installedAt = settingsRepository.installedAt ?: return@withContext
                        if (consentedState() != null) return@withContext
                        // Replace even a valid old ID before recording consent. A crash between
                        // writes leaves reporting off. Generate the new ID only when it is due.
                        val nonce = UUID.randomUUID().toString()
                        install.write(
                            AnonymousStatsState(
                                installedAt = installedAt,
                                consentNonce = nonce,
                                notBefore = now() + FIRST_REPORT_DELAY_MILLIS,
                            ),
                        )
                        settingsRepository.setConsent(nonce)
                    } else {
                        synchronized(this@AnonymousStatsReporter) { pending?.cancel() }
                        try {
                            settingsRepository.setConsent(null)
                        } finally {
                            install.clear()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not change usage statistics", error)
        }
    }

    /** Under [lock]: the ID to report under now, or why not. */
    private suspend fun admit(): Gate {
        val state = consentedState() ?: return Gate.Closed(AnonymousStatsOutcome.Disabled)
        val now = now()
        // Restart a pending interval after a backwards clock change. An inaccurate clock
        // must never shorten the initial delay or trigger a burst of reports.
        val adjusted = state.copy(
            notBefore = state.notBefore?.coerceAtMost(now + FIRST_REPORT_DELAY_MILLIS),
            lastSentAt = state.lastSentAt?.coerceAtMost(now),
            lastAttemptAt = state.lastAttemptAt?.coerceAtMost(now),
        )
        if (adjusted != state) install.write(adjusted)
        val waiting = adjusted.notBefore?.let { now < it } == true ||
            adjusted.lastSentAt?.let { now - it < SEND_INTERVAL_MILLIS } == true ||
            adjusted.lastAttemptAt?.let { now - it < RETRY_INTERVAL_MILLIS } == true
        if (waiting) return Gate.Closed(AnonymousStatsOutcome.NotDue)
        val installId = state.installId ?: install.newInstallId().also { install.write(state.copy(installId = it)) }
        return Gate.Open(installId)
    }

    private suspend fun send(installId: String): AnonymousStatsOutcome {
        val status = try {
            val body = collect(installId).toJson()
            // Turning statistics off while the report was built withdraws it.
            if (!lock.withLock { consentedState()?.installId == installId }) return AnonymousStatsOutcome.Disabled
            transport.post(ENDPOINT, body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Usage statistics were not sent", error)
            null
        }
        // 2xx, and 3xx/4xx a retry would only repeat, count as handled; the rest backs off.
        val handled = moe.sui.booksync.anonymousReportHandled(status)
        val at = now()
        lock.withLock {
            val state = install.state()
            // Only for the ID that sent it: an opt-out meanwhile left nothing to record.
            if (state?.installId == installId) {
                install.write(
                    if (handled) state.copy(notBefore = null, lastSentAt = at, lastAttemptAt = null) else state.copy(lastAttemptAt = at),
                )
            }
        }
        return when {
            status != null && status in 200..299 -> AnonymousStatsOutcome.Sent
            handled -> AnonymousStatsOutcome.Rejected
            else -> AnonymousStatsOutcome.Failed
        }
    }

    /** Both this install's opt-in and its non-backed-up state must be present. */
    private suspend fun consentedState(): AnonymousStatsState? {
        val nonce = settingsRepository.consentNonce.first()
        if (nonce == null) {
            install.clear()
            return null
        }
        val state = install.state()
        if (state?.consentNonce == nonce && state.installedAt == settingsRepository.installedAt) return state
        settingsRepository.setConsent(null)
        install.clear()
        return null
    }

    private sealed interface Gate {
        data class Open(val installId: String) : Gate
        data class Closed(val outcome: AnonymousStatsOutcome) : Gate
    }

    companion object {
        /** Fixed: reports never follow the HTTP sync server the user configured. */
        const val ENDPOINT = moe.sui.booksync.ANONYMOUS_STATS_ENDPOINT
        const val SEND_INTERVAL_MILLIS = 20L * 60 * 60 * 1000
        const val FIRST_REPORT_DELAY_MILLIS = 20L * 60 * 60 * 1000
        const val RETRY_INTERVAL_MILLIS = 60L * 60 * 1000
        private const val TAG = "AnonymousStats"
    }
}

/** 60–300 s after the app comes to the foreground. */
internal fun randomStartDelayMillis(random: Random = Random.Default): Long = random.nextLong(60_000, 300_001)

internal typealias AnonymousStatsTransport = moe.sui.booksync.AnonymousStatsTransport
internal typealias OkHttpAnonymousStatsTransport = moe.sui.booksync.OkHttpAnonymousStatsTransport
internal fun anonymousStatsHttpClient() = moe.sui.booksync.anonymousStatsHttpClient()

/**
 * Test runs never report: instrumentation (androidTest registers with AndroidX Test), a device in
 * test-harness mode, the monkey, and Firebase Test Lab (which also runs Play pre-launch reports).
 * JVM unit tests never build the app's reporter at all.
 */
internal fun isTestAutomationRun(context: Context): Boolean =
    isInTestHarness() ||
        ActivityManager.isUserAMonkey() ||
        runCatching { Settings.System.getString(context.contentResolver, "firebase.test.lab") == "true" }.getOrDefault(false) ||
        isInstrumented()

/** When this package was first installed on the device; app updates keep it, a reinstall or clone changes it. */
internal fun packageFirstInstallTime(context: Context): Long? =
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.firstInstallTime
    }.getOrNull()

// Android 10 renamed the user-facing mode; the older check still reports `ro.test_harness` devices.
@Suppress("DEPRECATION")
private fun isInTestHarness(): Boolean =
    ActivityManager.isRunningInTestHarness() ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ActivityManager.isRunningInUserTestHarness())

private fun isInstrumented(): Boolean =
    runCatching {
        // Absent from the app's own build; present and registered only under AndroidJUnitRunner.
        Class.forName("androidx.test.platform.app.InstrumentationRegistry")
            .getMethod("getInstrumentation")
            .invoke(null) != null
    }.getOrDefault(false)
