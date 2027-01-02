package moe.antimony.hoshi.features.update

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.update.AppEdition.WithVideo
import moe.antimony.hoshi.features.update.AppEdition.WithoutVideo
import moe.antimony.hoshi.ui.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** One release carries two APKs of the same version. A device must only ever get the one it asked for. */
class AppEditionTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = "verified APK".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun release(version: String, vararg editions: AppEdition) = GitHubRelease(
        tagName = "v$version", htmlUrl = "https://github.com/example/app/releases/tag/v$version",
        assets = editions.map { it.assetName(version) }.plus("LICENSE").map { name ->
            GitHubReleaseAsset(name, "https://github.com/example/app/$name", "sha256:$hash")
        },
    )

    private fun update(version: String, edition: AppEdition) = requireNotNull(
        release(version, edition).availableUpdateOrNull("0.0.1", edition = edition, installedEdition = edition),
    )

    @Test fun olderInstallsKeepFindingTheirApkUnderItsOriginalName() {
        assertEquals("Hoshi-Manga-v1.3.0.apk", WithVideo.assetName("1.3.0"))
        assertEquals("Hoshi-Manga-v1.3.0-no-video.apk", WithoutVideo.assetName("1.3.0"))
        assertEquals(WithoutVideo, AppEdition.ofAsset("Hoshi-Manga-v1.3.0-no-video.apk"))
        for (name in listOf("Hoshi-Manga-v1.3.0.apk", "Hoshi-Reader-v0.8.0.apk", "Hoshi-Manga-v1.3.0-arm64-v8a.apk",
            "Hoshi-Reader-update.apk")) assertEquals(name, WithVideo, AppEdition.ofAsset(name))
    }

    @Test fun eachDeviceFindsOnlyItsOwnEditionInEitherOrder() {
        for (release in listOf(release("1.3.0", WithVideo, WithoutVideo), release("1.3.0", WithoutVideo, WithVideo))) {
            for (edition in AppEdition.entries) for (installed in AppEdition.entries) {
                assertEquals(
                    edition.assetName("1.3.0"),
                    release.availableUpdateOrNull("1.2.5", edition = edition, installedEdition = installed)?.assetName,
                )
            }
        }
    }

    @Test fun aReleaseWithOnlyTheOtherEditionIsNeverASubstitute() {
        for (edition in AppEdition.entries) {
            val other = AppEdition.entries.single { it != edition }
            // A lone APK is otherwise accepted whatever its name.
            assertNull(release("1.3.0", other).availableUpdateOrNull("1.2.5", edition = edition, installedEdition = edition))
        }
    }

    @Test fun theSameVersionIsOfferedOnlyAsTheOtherEdition() {
        val release = release("1.3.0", WithVideo, WithoutVideo)
        for (installed in AppEdition.entries) for (edition in AppEdition.entries) {
            val offered = release.availableUpdateOrNull("1.3.0", edition = edition, installedEdition = installed)
            assertEquals(edition.assetName("1.3.0").takeIf { edition != installed }, offered?.assetName)
            // Android refuses an older version code, so a newer install is never offered this release.
            assertNull(release.availableUpdateOrNull("1.3.1", edition = edition, installedEdition = installed))
        }
    }

    @Test fun archiveMayKeepTheVersionCodeOnlyWhenItChangesTheEdition() {
        fun accepts(code: Long, changesEdition: Boolean, signers: Set<String> = setOf("key")) =
            isVerifiedUpgrade("hoshi", 10, setOf("key"), "hoshi", code, "1.3.0", "1.3.0", signers, emptySet(), changesEdition)
        assertTrue(accepts(10, changesEdition = true))
        assertTrue(accepts(11, changesEdition = true))
        assertFalse(accepts(10, changesEdition = false))
        assertFalse(accepts(9, changesEdition = true))
        assertFalse(accepts(10, changesEdition = true, signers = setOf("other")))
    }

    @Test fun theChoiceFollowsTheInstalledEditionUntilTheUserMakesOne() = runBlocking {
        val file = File(temp.newFolder(), "state.preferences_pb")
        for (installed in AppEdition.entries) device(installed, file).use { assertEquals(installed, it.store.edition.first()) }
        device(WithVideo, file).use { it.coordinator.chooseEdition(WithoutVideo) }
        for (installed in AppEdition.entries) device(installed, file).use {
            assertEquals(WithoutVideo, it.store.edition.first())
            it.store.clear()
            assertEquals("Clearing a finished update keeps the choice", WithoutVideo, it.store.edition.first())
        }
    }

    @Test fun installingAnApkFromTheWebsiteSupersedesAPreviousCheckboxInBothDirections() = runBlocking {
        for (first in AppEdition.entries) {
            val other = AppEdition.entries.single { it != first }
            val file = File(temp.newFolder(), "state.preferences_pb")
            device(first, file).use { it.coordinator.chooseEdition(other) }
            // A restart before installing anything keeps the user's pending choice.
            device(first, file).use { assertEquals(other, it.store.edition.first()) }
            device(other, file, installation = 2).use { assertEquals(other, it.store.edition.first()) }
            // The user now manually downloads the first edition from the website.
            device(first, file, installation = 3).use { device ->
                assertEquals(first, device.store.edition.first())
                val service = device.service("1.3.0") { release("1.4.0", WithVideo, WithoutVideo) }
                assertEquals(first, (service.check() as UpdateCheckOutcome.Available).update.edition)
            }
        }
    }

    @Test fun changingTheChoiceOffersTheOtherEditionOfTheInstalledVersion() = runBlocking {
        for (installed in AppEdition.entries) device(installed).use { device ->
            val wanted = AppEdition.entries.single { it != installed }
            val service = device.service("1.3.0") { release("1.3.0", WithVideo, WithoutVideo) }
            assertEquals(UpdateCheckOutcome.UpToDate, service.check())
            device.coordinator.chooseEdition(wanted)
            // The background check has no other input than the stored choice.
            assertEquals(wanted, (service.check() as UpdateCheckOutcome.Available).update.edition)
            val record = requireNotNull(device.store.record.first())
            assertEquals(wanted.assetName("1.3.0"), record.assetName)
            assertTrue(record.shouldPromptForAvailable("1.3.0", installed))
            device.coordinator.chooseEdition(installed)
            assertNull(device.store.load())
            assertEquals(UpdateCheckOutcome.UpToDate, service.check())
        }
    }

    @Test fun aReleaseWithoutTheChosenEditionSaysSoAndOffersNothing() = runBlocking {
        for ((latest, installed, wanted) in listOf(
            Triple(release("1.3.0", WithVideo), WithVideo, WithoutVideo), // The same version.
            Triple(release("1.4.0", WithVideo), WithoutVideo, WithoutVideo), // An update for an e-ink device.
            Triple(release("1.4.0", WithoutVideo), WithoutVideo, WithVideo),
        )) device(installed).use { device ->
            device.coordinator.chooseEdition(wanted)
            val outcome = device.service("1.3.0") { latest }.check()
            assertEquals(UpdateCheckOutcome.EditionUnavailable(latest.tagName.drop(1), wanted), outcome)
            assertNull(device.store.load())
            val message = if (wanted == WithVideo) R.string.about_update_no_video_apk else R.string.about_update_no_plain_apk
            assertEquals(UiText.Resource(message, latest.tagName.drop(1)),
                aboutUpdateStatus(AboutUpdateCheckState.Result(outcome), null, installed))
        }
    }

    @Test fun aCheckThatStartedBeforeTheChoiceCannotOfferTheOldEdition() = runBlocking {
        device(WithVideo).use { device ->
            val before = device.store.load()
            device.coordinator.chooseEdition(WithoutVideo)
            device.store.saveAvailableIfUnchanged(update("1.4.0", WithVideo), before)
            assertNull(device.store.load())
            assertTrue(runCatching { device.coordinator.enqueue(update("1.4.0", WithVideo)) }.isFailure)
            assertTrue(device.backend.targets.isEmpty())
        }
    }

    @Test fun changingTheChoiceRemovesARunningOrFinishedDownloadOfTheOtherEdition() = runBlocking {
        for (finished in listOf(false, true)) device(WithVideo).use { device ->
            val id = device.coordinator.enqueue(update("1.4.0", WithVideo))
            if (finished) device.finish(id)
            val file = File(device.verified, requireNotNull(device.store.load()).fileName)
            assertEquals(finished, file.isFile)

            device.coordinator.chooseEdition(WithoutVideo)

            assertNull(device.store.load())
            assertFalse(file.exists())
            assertFalse(id in device.backend.rows)
            // A late completion of the removed transfer changes nothing either.
            assertNull(device.coordinator.refresh(id))
        }
    }

    @Test fun choosingTheSameEditionAgainKeepsItsDownload() = runBlocking {
        device(WithVideo).use { device ->
            val id = device.coordinator.enqueue(update("1.4.0", WithVideo))
            device.finish(id)
            device.coordinator.chooseEdition(WithVideo)
            assertEquals(UpdateDownloadRecordStatus.Downloaded, device.store.record.first()?.status)
        }
    }

    @Test fun aDownloadedSwitchSurvivesRestartsUntilItIsInstalled() = runBlocking {
        val file = File(temp.newFolder(), "state.preferences_pb")
        device(WithVideo, file).use { device ->
            device.coordinator.chooseEdition(WithoutVideo)
            device.finish(device.coordinator.enqueue(update("1.3.0", WithoutVideo)))
            device.coordinator.discardInstalledUpdate("1.3.0")
            val record = requireNotNull(device.store.record.first())
            assertEquals(UpdateDownloadRecordStatus.Downloaded, record.status)
            assertTrue(record.shouldPromptForInstall("1.3.0", WithVideo))
        }
        device(WithoutVideo, file).use { device ->
            assertFalse(requireNotNull(device.store.load()).shouldPromptForInstall("1.3.0", WithoutVideo))
            device.coordinator.discardInstalledUpdate("1.3.0")
            assertNull(device.store.load())
        }
    }

    @Test fun installingTheOtherEditionByHandDropsAnUpdateTheDeviceNoLongerWants() = runBlocking {
        val file = File(temp.newFolder(), "state.preferences_pb")
        device(WithVideo, file).use { it.finish(it.coordinator.enqueue(update("1.4.0", WithVideo))) }
        device(WithoutVideo, file).use { device ->
            assertNull("Not offered even before the startup cleanup ran", device.store.record.first())
            device.coordinator.discardInstalledUpdate("1.3.0")
            assertNull(device.store.load())
        }
    }

    @Test fun cleanupKeepsADownloadedSwitchToTheOtherEditionOfThisVersion() {
        for (installed in AppEdition.entries) for (edition in AppEdition.entries) {
            val archive = UpdateApkArchiveInfo("moe.antimony.hoshi", "1.3.0", edition)
            assertEquals(edition == installed, shouldDeleteUpdateApk(archive, "moe.antimony.hoshi", "1.3.0", installed))
        }
    }

    @Test fun messagesNameTheEditionOnlyWhenItWouldChange() {
        assertEquals(R.string.update_available_message_format, updateAvailableMessage(WithoutVideo, WithoutVideo))
        assertEquals(R.string.update_available_without_video_format, updateAvailableMessage(WithoutVideo, WithVideo))
        val switch = AboutUpdateCheckState.Result(UpdateCheckOutcome.Available(update("1.3.0", WithVideo)))
        assertEquals(UiText.Resource(R.string.update_available_with_video_format, "1.3.0"), aboutUpdateStatus(switch, null, WithoutVideo))
        assertEquals(UiText.Resource(R.string.about_update_available_format, "1.3.0"), aboutUpdateStatus(switch, null, WithVideo))
    }

    private fun device(
        installed: AppEdition, state: File = File(temp.newFolder(), "state.preferences_pb"), installation: Long = 1,
    ): Device {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val store = UpdateDownloadStore(PreferenceDataStoreFactory.create(scope = scope) { state }, installed, installation)
        return Device(store, Backend(), File(state.parentFile, "downloads"), File(state.parentFile, "verified"), scope)
    }

    private inner class Device(
        val store: UpdateDownloadStore, val backend: Backend, downloads: File, val verified: File, val scope: CoroutineScope,
    ) : AutoCloseable {
        val coordinator = UpdateDownloadCoordinator(store, backend, downloads, verified, { _, _ -> true }) { "unavailable" }
        fun service(version: String, latest: () -> GitHubRelease) = UpdateCheckService(
            version, object : ReleaseUpdateRepository { override suspend fun latestRelease() = latest() }, coordinator, store,
        )
        suspend fun finish(id: Long) {
            backend.targets.getValue(id).writeBytes(bytes)
            backend.rows[id] = UpdateTransferSnapshot(UpdateDownloadRecordStatus.Downloaded)
            assertEquals(UpdateDownloadRecordStatus.Downloaded, coordinator.refresh()?.status)
        }
        // DataStore allows one instance per file, so a restart waits for the old one to stop.
        override fun close() = runBlocking { scope.coroutineContext[Job]!!.run { cancel(); join() } }
    }

    private class Backend : UpdateDownloadBackend {
        val rows = mutableMapOf<Long, UpdateTransferSnapshot>()
        val targets = mutableMapOf<Long, File>()
        override fun query(downloadId: Long) = rows[downloadId]
        override fun enqueue(update: AvailableUpdate, url: String, target: File): Long {
            val id = targets.size + 1L
            targets[id] = target
            rows[id] = UpdateTransferSnapshot(UpdateDownloadRecordStatus.Queued)
            return id
        }
        override fun remove(downloadId: Long) {
            rows.remove(downloadId)
            targets[downloadId]?.delete()
        }
    }
}
