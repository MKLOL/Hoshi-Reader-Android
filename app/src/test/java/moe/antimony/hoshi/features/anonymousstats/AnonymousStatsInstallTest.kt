package moe.antimony.hoshi.features.anonymousstats

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsOutcome.Disabled
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsOutcome.NotDue
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsOutcome.Sent
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsReporter.Companion.FIRST_REPORT_DELAY_MILLIS
import moe.antimony.hoshi.features.anonymousstats.AnonymousStatsReporter.Companion.SEND_INTERVAL_MILLIS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.coroutines.CoroutineContext

class AnonymousStatsInstallTest {
    @get:Rule val temp = TemporaryFolder()

    private val installs = mutableListOf<StatsInstall>()

    @Test
    fun freshInstallNeverCollectsSchedulesOrSendsWithoutConsent() = runBlocking {
        val app = install("fresh")
        val transport = ScriptedTransport()
        var waits = 0
        val reporter = app.reporter(transport, waitBeforeReport = { waits++ })

        repeat(3) {
            reporter.onForeground().join()
            assertEquals(Disabled, reporter.reportIfDue())
            app.clock += SEND_INTERVAL_MILLIS
        }
        assertFalse(app.settings.settings.first().enabled)
        assertEquals(0, waits)
        assertEquals(0, app.collected)
        assertTrue(app.storedFiles().isEmpty())
        assertTrue(transport.bodies.isEmpty())
    }

    @Test
    fun upgradesIgnoreLegacyDefaultsAndExplicitBooleansAndNeverReuseAnId() = runBlocking {
        for (legacy in listOf(null, true, false)) {
            val app = install("previous-$legacy")
            if (legacy != null) app.seedLegacyPreference(legacy)
            val oldId = app.install.newInstallId()
            app.install.write(AnonymousStatsState(installId = oldId, installedAt = app.installedAt))
            val transport = ScriptedTransport()
            val reporter = app.reporter(transport)

            assertFalse(app.settings.settings.first().enabled)
            assertEquals(Disabled, reporter.reportIfDue())
            assertEquals(0, app.collected)
            assertTrue(app.storedFiles().isEmpty())
            assertTrue(transport.bodies.isEmpty())

            // A user can also opt in before the first foreground check has cleared old state.
            app.install.write(AnonymousStatsState(installId = oldId, installedAt = app.installedAt))
            app.passFirstDay(reporter)
            assertNull(app.install.installId())
            assertEquals(Sent, reporter.reportIfDue())
            assertFalse(transport.bodies.single().contains(oldId))
            assertNotEquals(oldId, app.install.installId())
        }
    }

    @Test
    fun unknownInstallationCannotOptIn() = runBlocking {
        val app = install("unknown")
        app.installedAt = null
        val reporter = app.reporter(ScriptedTransport())
        reporter.setEnabled(true)
        assertFalse(app.settings.settings.first().enabled)
        assertEquals(Disabled, reporter.reportIfDue())
        assertTrue(app.storedFiles().isEmpty())
    }

    @Test
    fun missingPrivateStateDoesNotRestoreConsentFromPreferencesAlone() = runBlocking {
        val app = install("incomplete")
        val reporter = app.reporter(ScriptedTransport())
        app.passFirstDay(reporter)
        app.install.clear()
        assertEquals(Disabled, reporter.reportIfDue())
        assertFalse(app.settings.settings.first().enabled)
        assertEquals(0, app.collected)
    }

    @Test
    fun oldStateReturningAfterReconsentCannotReviveThePreviousId() = runBlocking {
        val app = install("stale")
        val transport = ScriptedTransport()
        val reporter = app.reporter(transport)
        app.passFirstDay(reporter)
        assertEquals(Sent, reporter.reportIfDue())
        val old = checkNotNull(app.install.state())
        val oldNonce = checkNotNull(old.consentNonce)
        assertFalse(transport.bodies.single().contains(oldNonce))
        reporter.setEnabled(false)
        app.passFirstDay(reporter)
        val fresh = checkNotNull(app.install.state())
        assertNotEquals(oldNonce, checkNotNull(fresh.consentNonce))

        // Same package install time. A restored pre-withdrawal file is otherwise due.
        app.install.write(old)
        assertEquals(Disabled, reporter.reportIfDue())
        assertFalse(app.settings.settings.first().enabled)
        assertTrue(app.storedFiles().isEmpty())
        assertEquals(1, app.collected)
        assertEquals(1, transport.bodies.size)

        // Returning the newer file alone cannot bring the revoked consent back either.
        app.install.write(fresh)
        assertEquals(Disabled, reporter.reportIfDue())
        app.passFirstDay(reporter)
        assertEquals(Sent, reporter.reportIfDue())
        assertNotEquals(old.installId, app.install.installId())
    }

    @Test
    fun withdrawalCancelsAPendingWaitAndPreventsLaterReports() = runBlocking {
        val app = install("waiting")
        val started = CompletableDeferred<Unit>()
        val transport = ScriptedTransport()
        val reporter = app.reporter(transport, waitBeforeReport = {
            started.complete(Unit)
            CompletableDeferred<Unit>().await()
        })
        app.passFirstDay(reporter)
        val task = reporter.onForeground()
        withTimeout(10_000) { started.await() }
        reporter.setEnabled(false)
        withTimeout(10_000) { task.join() }
        assertTrue(task.isCancelled)
        assertEquals(Disabled, reporter.reportIfDue())
        assertEquals(0, app.collected)
        assertTrue(transport.bodies.isEmpty())
        assertTrue(app.storedFiles().isEmpty())
    }

    @After
    fun closeInstalls() {
        installs.forEach(StatsInstall::close)
    }

    @Test
    fun theIdIsCreatedOnceAndKeptAcrossLaunchesAndUpdates() = runBlocking {
        val app = install("data")
        val transport = ScriptedTransport()
        app.passFirstDay(app.reporter(transport))
        app.reporter(transport).reportIfDue()
        val id = app.install.installId()!!

        // A later launch of an updated app: same package install time, same ID.
        app.clock += SEND_INTERVAL_MILLIS
        assertEquals(Sent, app.reporter(transport).reportIfDue())

        assertTrue(id.matches(UUID_V4))
        assertEquals(listOf(id, id), transport.bodies.map { Json.parseToJsonElement(it).jsonObject.getValue("installId").jsonPrimitive.content })
    }

    @Test
    fun turningStatisticsOffDeletesTheIdAndTurningThemOnMakesANewOne() = runBlocking {
        val app = install("data")
        val reporter = app.reporter(ScriptedTransport())
        app.passFirstDay(reporter)
        reporter.reportIfDue()
        val first = app.install.installId()!!

        reporter.setEnabled(false)

        assertFalse(app.settings.settings.first().enabled)
        assertTrue(app.storedFiles().isEmpty())

        reporter.setEnabled(true)

        assertNull(app.install.installId())
        assertEquals(NotDue, reporter.reportIfDue())
        app.clock += FIRST_REPORT_DELAY_MILLIS
        assertEquals(Sent, reporter.reportIfDue())
        val second = app.install.installId()!!
        assertTrue(app.settings.settings.first().enabled)
        assertNotEquals(first, second)
        assertTrue(second.matches(UUID_V4))
    }

    @Test
    fun turningStatisticsOffWhileTheReportIsBuiltSendsNothing() = runBlocking {
        val app = install("data")
        val transport = ScriptedTransport()
        lateinit var reporter: AnonymousStatsReporter
        reporter = app.reporter(transport, collect = { id ->
            reporter.setEnabled(false)
            anonymousStatsPayload(id, fullDevice(), fullLibrary(), fullFlags())
        })
        app.passFirstDay(reporter)

        assertEquals(Disabled, reporter.reportIfDue())

        assertTrue(transport.bodies.isEmpty())
        assertTrue(app.storedFiles().isEmpty())
    }

    @Test
    fun turningStatisticsOffDuringASendKeepsNoTrace() = runBlocking {
        val app = install("data")
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val delivered = mutableListOf<String>()
        val serverAnswer = CompletableDeferred<Int>()
        // A request the server has not answered yet: it counts as delivered only if it completes.
        val transport = AnonymousStatsTransport { _, json ->
            started.complete(Unit)
            try {
                serverAnswer.await().also { delivered += json }
            } finally {
                stopped.complete(Unit)
            }
        }
        val reporter = app.reporter(transport)
        app.passFirstDay(reporter)
        val job = reporter.onForeground()
        withTimeout(10_000) { started.await() }

        reporter.setEnabled(false)
        withTimeout(10_000) { job.join() }

        assertTrue(job.isCancelled)
        assertTrue(stopped.isCompleted)
        assertTrue(delivered.isEmpty())
        assertFalse(app.settings.settings.first().enabled)
        assertTrue(app.storedFiles().isEmpty())
    }

    @Test
    fun delayedEnableCannotOvertakeANewerOptOut() = runBlocking {
        val app = install("delayed-enable")
        val transport = ScriptedTransport()
        val arrivals = mutableListOf<Runnable>()
        var capture = true
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (capture) arrivals += block else Dispatchers.IO.dispatch(context, block)
            }
        }
        val reporter = app.reporter(transport, ioDispatcher = dispatcher)
        // Two taps while the switch still shows off, followed by a withdrawal.
        // Hold the first IO dispatch and let any later dispatched writes finish first.
        val changes = listOf(true, true, false).map { enabled ->
            launch(start = CoroutineStart.UNDISPATCHED) { reporter.setEnabled(enabled) }
        }
        capture = false
        withTimeout(10_000) {
            for (index in 1 until arrivals.size) {
                arrivals[index].run()
                changes[index].join()
            }
            arrivals.first().run()
            changes.joinAll()
        }
        assertFalse(app.settings.settings.first().enabled)
        assertTrue(app.storedFiles().isEmpty())
        app.clock += FIRST_REPORT_DELAY_MILLIS
        assertEquals(Disabled, reporter.reportIfDue())
        assertTrue(transport.bodies.isEmpty())
    }

    @Test
    fun corruptedPreferencesDisableReportingAndAllowFreshConsent() = runBlocking {
        val app = install("damaged")
        val prefs = app.filesDir.resolve("datastore/anonymous-stats-settings.preferences_pb")
        prefs.parentFile!!.mkdirs()
        prefs.writeBytes(byteArrayOf(0x0a, 0x7f, 0x12)) // Truncated protobuf field.
        val transport = ScriptedTransport()
        val reporter = app.reporter(transport)
        assertFalse(app.settings.settings.first().enabled)
        assertEquals(Disabled, reporter.reportIfDue())
        reporter.setEnabled(true)
        assertTrue(app.settings.settings.first().enabled)
        assertEquals(NotDue, reporter.reportIfDue())
        assertTrue(transport.bodies.isEmpty())
    }

    @Test
    fun unreadablePreferencesShowSharingOffAndCannotAuthorizeReports() = runBlocking {
        val unreadable = object : DataStore<Preferences> {
            override val data = flow<Preferences> { throw IOException("Read failed") }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("No write expected")
        }
        val settings = AnonymousStatsSettingsRepository(unreadable) { StatsInstall.INSTALLED_AT }
        assertFalse(settings.settings.first().enabled)
        assertNull(settings.consentNonce.first())
    }

    @Test
    fun oneSubscriberRecoversAfterAnUnreadablePreference() = runBlocking {
        val app = install("transient")
        val reporter = app.reporter(ScriptedTransport())
        var attempts = 0
        val flaky = object : DataStore<Preferences> by app.dataStore {
            override val data = flow {
                if (++attempts == 1) throw IOException("Transient read failure")
                emitAll(app.dataStore.data)
            }
        }
        val settings = AnonymousStatsSettingsRepository(flaky) { StatsInstall.INSTALLED_AT }
        val observations = withTimeout(10_000) {
            settings.settings.onEach { value ->
                // The user turns sharing on while the same screen is still open.
                if (!value.enabled) reporter.setEnabled(true)
            }.take(2).toList()
        }
        assertEquals(listOf(false, true), observations.map { it.enabled })
        assertEquals(2, attempts)
    }

    @Test
    fun quickTogglingEndsWithTheSavedSetting() = runBlocking {
        val app = install("data")
        val reporter = app.reporter(ScriptedTransport())

        repeat(40) { round ->
            List(4) { index ->
                launch(Dispatchers.IO) { reporter.setEnabled((round + index) % 2 == 0) }
            }.joinAll()

            val enabled = app.settings.settings.first().enabled
            assertEquals("round $round", enabled, app.install.state()?.notBefore != null)
        }
    }

    @Test
    fun restoredPreferencesCannotRestoreConsentOrTheId() = runBlocking {
        val original = install("original")
        val reporter = original.reporter(ScriptedTransport())
        original.passFirstDay(reporter)
        reporter.reportIfDue()
        val originalId = original.install.installId()!!

        // Even a non-standard transfer copying excluded settings has no ID in the file.
        val backedUp = original.dataDir.walk().filter { it.isFile && !it.startsWith(original.noBackup) }.toList()
        assertTrue(backedUp.any { it.name == "anonymous-stats-settings.preferences_pb" })
        assertTrue(backedUp.none { it.readBytes().toString(Charsets.ISO_8859_1).contains(originalId) })
        assertTrue(original.storedFiles().any { it.readText().contains(originalId) })

        val restored = original.restoreOnto(temp.newFolder("restored"), installedAt = StatsInstall.INSTALLED_AT + 1).also(installs::add)
        val restoredReporter = restored.reporter(ScriptedTransport())

        assertNull(restored.install.installId())
        assertFalse(restored.settings.settings.first().enabled)
        assertEquals(Disabled, restoredReporter.reportIfDue())
        restored.passFirstDay(restoredReporter)
        assertEquals(Sent, restoredReporter.reportIfDue())
        assertNotEquals(originalId, restored.install.installId())
    }

    @Test
    fun aRestoredOptOutStaysOff() = runBlocking {
        val original = install("original")
        original.reporter(ScriptedTransport()).setEnabled(false)

        val restored = original.restoreOnto(temp.newFolder("restored"), installedAt = StatsInstall.INSTALLED_AT + 1).also(installs::add)

        assertEquals(Disabled, restored.reporter(ScriptedTransport()).reportIfDue())
        assertTrue(restored.storedFiles().isEmpty())
    }

    @Test
    fun aCloneThatCopiesNoBackupFilesStillRequiresFreshConsent() = runBlocking {
        val original = install("original")
        val reporter = original.reporter(ScriptedTransport())
        original.passFirstDay(reporter)
        reporter.reportIfDue()
        val originalId = original.install.installId()!!

        // Clone tools copy the whole data folder, no_backup included, onto a fresh install.
        val cloneDir = temp.newFolder("clone")
        original.dataDir.copyRecursively(cloneDir, overwrite = true)
        val clone = StatsInstall(cloneDir, installedAt = StatsInstall.INSTALLED_AT + 86_400_000).also(installs::add)
        clone.clock = original.clock + SEND_INTERVAL_MILLIS
        val transport = ScriptedTransport()
        val cloneReporter = clone.reporter(transport)

        assertEquals(originalId, clone.install.installId())
        assertFalse(clone.settings.settings.first().enabled)
        assertEquals(Disabled, cloneReporter.reportIfDue())
        assertNull(clone.install.installId())
        assertEquals(0, clone.collected)
        clone.passFirstDay(cloneReporter)
        assertEquals(Sent, cloneReporter.reportIfDue())
        assertNotEquals(originalId, clone.install.installId())
        assertFalse(transport.bodies.single().contains(originalId))
    }

    private fun install(name: String) = StatsInstall(temp.newFolder(name)).also(installs::add)
}
