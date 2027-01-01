package moe.antimony.hoshi.features.video

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.antimony.hoshi.features.sync.http.isReconcileKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoProgressSyncTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("library") }
    private val library by lazy { VideoRepository(root) }
    private val server = ContentAddressedKv("account-a")
    private var client: HttpSyncKvTransport? = server
    private val sync by lazy { VideoProgressSync(library, { NOW }) { client } }

    private suspend fun install(repository: VideoRepository = library, name: String = "sample"): VideoMovie {
        val dir = temp.newFolder()
        val source = "1\n00:00:01,000 --> 00:00:02,000\n日本語\n"
        return repository.adopt(
            "Lesson", File(dir, "episode.mkv").apply { writeText(name) },
            File(dir, "episode.ja.srt").apply { writeText(source) },
            File(dir, "episode.translated.srt").apply { writeText(source.replace("日本語", "Japanese")) },
        )
    }

    private fun key(movie: VideoMovie, device: String = "b".repeat(32)) =
        "$VIDEO_PROGRESS_PREFIX${movie.id}/$device.json"

    private suspend fun put(movie: VideoMovie, value: VideoProgress, device: String = "b".repeat(32)) {
        server.put(key(movie, device), "application/json", Json.encodeToString(value).encodeToByteArray())
    }

    private suspend fun saved(movie: VideoMovie) =
        Json.decodeFromString<VideoProgress>(server.body(key(movie, library.progressWriter())).decodeToString())

    @Test fun hungDriveDoesNotChangeProgressOrBlockAnotherAttempt() = runBlocking {
        val movie = install()
        val started = CompletableDeferred<Unit>()
        assertFalse(sync.setWatched(movie, true, "account-a", this, metadataTimeoutMs = 100) {
            started.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        })
        assertTrue(started.isCompleted)
        assertEquals(movie, sync.movies().single())
        assertEquals(0L, sync.revision.value)
        assertTrue(sync.setWatched(movie, true, "account-a", this) { 80_000L })
        assertTrue(sync.movies().single().isWatched)
    }

    @Test fun explicitWatchAndResetPersistAndPublishWithoutPlayingOrChangingSubtitleTiming() = runBlocking {
        val initial = install()
        library.save(initial.id, 0, 0, -730, changedAtMs = null)
        val movie = sync.movies().single()
        assertFalse(movie.isWatched)
        coroutineScope {
            assertTrue(sync.setWatched(movie, true, "account-a", this) { 92_500L })
        }
        val finished = VideoRepository(root).list("account-a").single()
        assertTrue(finished.isWatched)
        assertEquals(-730L, finished.delayMs)
        assertEquals(VideoProgress(92_500, 92_500, NOW), saved(movie))
        assertNull(videoContinueWatching(listOf(finished)))
        assertFalse(sync.setWatched(finished, true, "account-a", this) { error("Already marked") })
        coroutineScope {
            assertTrue(sync.setWatched(finished, false, "account-a", this) { error("Duration is known") })
        }
        val reset = sync.movies().single()
        assertFalse(reset.isWatched)
        assertEquals(VideoProgress(0, 92_500, NOW + 1), saved(movie))
        assertEquals(finished.copy(positionMs = 0, watchedAtMs = NOW + 1), reset)
        assertEquals(2L, sync.revision.value)
        assertEquals(2, server.puts)
    }

    @Test fun staleOrUnavailableMetadataCannotOverwriteAnotherLibraryOrASeek() = runBlocking {
        val movie = install()
        for (invalid in listOf(null, 0L, -5L, Int.MAX_VALUE.toLong() + 1)) {
            assertFalse(sync.setWatched(movie, true, "account-a", this) { invalid })
        }
        assertFalse(sync.setWatched(movie.copy(playable = false), true, "account-a", this) { error("Damaged") })
        val oldInstall = movie.copy(installedAtMs = movie.installedAtMs - 1)
        assertFalse(sync.setWatched(oldInstall, true, "account-a", this) { 42_000L })
        assertFalse(sync.setWatched(movie, true, "account-a", this) {
            client = ContentAddressedKv("account-b")
            42_000L
        })
        client = server
        assertEquals(movie, library.movie(movie.id))
        assertFalse(sync.setWatched(movie, true, "account-a", this) {
            library.save(movie.id, 12_000, 42_000, 500, "account-a", NOW)
            42_000L
        })
        val updated = sync.movies().single()
        assertEquals(12_000L, updated.positionMs)
        assertEquals(500L, updated.delayMs)
        assertTrue(sync.setWatched(updated, true, "account-a", this) {
            error("Known duration must not require opening the drive")
        })
        assertEquals(42_000L, sync.movies().single().positionMs)
    }

    @Test fun offlineResetSurvivesRemovalAndPushesOnlyToItsOriginalAccount() = runBlocking {
        val movie = install()
        library.save(movie.id, 39_500, 40_000, 50, "account-a", NOW)
        val nearlyDone = sync.movies().single()
        assertTrue(nearlyDone.isWatched)
        client = object : HttpSyncKvTransport by server {
            override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse =
                throw java.io.IOException("Offline")
        }
        coroutineScope {
            assertTrue(sync.setWatched(nearlyDone, false, "account-a", this) { error("Already watched") })
        }
        library.remove(movie.id)
        val other = ContentAddressedKv("account-b")
        client = other
        val restarted = VideoProgressSync(VideoRepository(root), { NOW }) { client }
        restarted.push(movie.id)
        assertEquals(0, other.puts)
        assertEquals(VideoProgress(0, 40_000, NOW + 1), library.pending(movie.id, "account-a"))
        client = server
        restarted.push(movie.id)
        assertNull(library.pending(movie.id, "account-a"))
        assertEquals(VideoProgress(0, 40_000, NOW + 1), saved(movie))
    }

    @Test fun downloadedEpisodeUsesPublishedViewerSaveWithoutEchoingOrResettingOnStartup() = runBlocking {
        val movie = install()
        server.put(key(movie), "application/json",
            """{"positionMs":783599,"durationMs":1470143,"updatedAtMs":1794096417000}""".encodeToByteArray())
        server.resetCounts()
        sync.sync(movie.id)
        val loaded = sync.resume(movie, this).movie
        assertEquals(783599L, loaded.positionMs)
        assertEquals(1470143L, loaded.durationMs)
        val checks = VideoCheckpoints(VideoResume(loaded, "account-a"))
        val stopped = checkNotNull(checks.capture(0, 0, -110, failed = false, ended = false, force = true))
        assertNull(stopped.changedAtMs)
        library.save(movie.id, stopped.positionMs, stopped.durationMs, stopped.delayMs, stopped.account, stopped.changedAtMs)
        sync.push(movie.id)
        sync.sync()
        assertEquals(0, server.puts)
        assertEquals(1, server.gets)
        assertEquals(loaded.copy(delayMs = -110), library.list().single())
        assertFalse(isReconcileKey(key(movie)))
    }

    @Test fun failedCatalogueReadDoesNotCacheOldProgressUnderNewEtag() = runBlocking {
        val movie = install()
        val entry = CloudVideo(movie.id, "A-e1", 10, "mp4", movie.id, movie.id, movie.id, account = "account-a")
        put(movie, VideoProgress(9000, 12000, NOW - 100))
        assertEquals(9000L, sync.catalogue(listOf(entry)).single().positionMs)

        put(movie, VideoProgress(700, 12000, NOW))
        client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? =
                throw java.io.IOException("Offline")
        }
        val stale = sync.catalogue(listOf(entry))
        assertEquals(9000L, stale.single().positionMs)
        assertNull(suggestedEpisode(stale, emptyList()))

        client = server
        assertEquals(700L, sync.resume(movie, this).movie.positionMs)
        assertEquals(700L, sync.catalogue(listOf(entry)).single().positionMs)
        assertEquals(2, server.gets)
    }

    @Test fun oneUnreadablePositionOnlyWithholdsItsOwnShow() = runBlocking {
        val movie = install()
        val other = install(name = "another")
        fun entry(item: VideoMovie, title: String) =
            CloudVideo(item.id, title, 10, "mp4", item.id, item.id, item.id, account = "account-a")
        val a = listOf(entry(movie, "A-e5"), entry(movie, "A-e6").copy(id = "1".repeat(64)))
        val b = listOf(entry(other, "B-e1"), entry(other, "B-e2").copy(id = "2".repeat(64)))
        put(movie, VideoProgress(12000, 12000, NOW))
        put(other, VideoProgress(12000, 12000, NOW))
        client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? =
                if (key == key(movie)) throw java.io.IOException("Offline") else server.getBounded(key, maxBytes)
        }
        val rows = sync.catalogue(a + b)
        assertNull(suggestedEpisode(rows.take(2), emptyList()))
        assertEquals(b[1], suggestedEpisode(rows.drop(2), emptyList()))
        client = server
        assertEquals(a[1], suggestedEpisode(sync.catalogue(a), emptyList()))
    }

    @Test fun unsavablePositionIsReportedOncePerPlaybackAndOtherSavesStillReport() = runBlocking {
        val movie = install()
        val reports = mutableListOf<Exception>()
        val saver = VideoSaveReporter(sync::save, reports::add)
        fun point(position: Long) = VideoCheckpoint(position, 9000, 0, "account-a", NOW + position, false)
        saver.begin()
        saver.save(movie.id, point(1000))
        assertTrue(reports.isEmpty())
        val folder = checkNotNull(movie.file.parentFile)
        assertTrue(folder.setWritable(false)) // Like full storage, no new file can be written.
        try {
            for (position in 2000L..6000L step 1000) saver.save(movie.id, point(position))
            assertEquals(VideoProblem.STORAGE, (reports.single() as VideoException).problem)
            saver.begin()
            saver.save(movie.id, point(7000))
            assertEquals(2, reports.size)
        } finally {
            folder.setWritable(true)
        }
        saver.save(movie.id, point(8000))
        assertEquals(8000L, library.list().single().positionMs)
    }

    @Test fun unavailableHistoryDoesNotRecommendStartingOverAndRecoversOnRetry() = runBlocking {
        val movie = install()
        val current = CloudVideo(movie.id, "Show-e13", 10, "mp4", movie.id, movie.id, movie.id, account = "account-a")
        val first = current.copy(id = "a".repeat(64), title = "Show-e1")
        val other = current.copy(id = "b".repeat(64), title = "Another-e1")
        val rows = listOf(first, current, other)
        put(movie, VideoProgress(5000, 12000, NOW))
        client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? =
                throw java.io.IOException("Offline")
        }
        val partial = sync.catalogue(rows)
        assertNull(suggestedEpisode(partial.take(2), emptyList()))
        assertEquals(other, suggestedEpisode(partial.takeLast(1), emptyList()))
        client = object : HttpSyncKvTransport by server {
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): Nothing =
                throw java.io.IOException("Offline")
        }
        val unavailable = sync.catalogue(rows)
        assertEquals(rows.map { it.id }, unavailable.map { it.id })
        assertNull(suggestedEpisode(unavailable.take(2), emptyList()))
        client = server
        assertEquals(current.id, suggestedEpisode(sync.catalogue(rows).take(2), emptyList())?.id)
    }

    @Test fun newestSeekWinsEvenWhenAnOlderDeviceReconnectsLast() = runBlocking {
        val a = install()
        val bRepo = VideoRepository(temp.newFolder())
        val b = install(bRepo)
        val bSync = VideoProgressSync(bRepo, { NOW }) { server }
        library.save(a.id, 8000, 10000, -55, "account-a", NOW - 10)
        bRepo.save(b.id, 1500, 10000, 80, "account-a", NOW - 2)
        bSync.push(b.id)
        sync.push(a.id)
        sync.sync()
        bSync.sync()
        assertEquals(a.copy(positionMs = 1500, durationMs = 10000, delayMs = -55, watchedAtMs = NOW - 2), library.movie(a.id))
        assertEquals(b.copy(positionMs = 1500, durationMs = 10000, delayMs = 80, watchedAtMs = NOW - 2), bRepo.movie(b.id))
        assertEquals(2, server.puts)
        library.save(a.id, 0, 10000, -55, "account-a", NOW)
        sync.push(a.id)
        bSync.sync()
        assertEquals(0L, bRepo.list().single().positionMs)
        assertEquals(VideoProgress(0, 10000, NOW), saved(a))
    }

    @Test fun offlineExitSurvivesRemovalRestartAndRedownload() = runBlocking {
        val movie = install()
        library.save(movie.id, 2000, 5000, 15, "account-a", NOW - 5)
        server.failPuts = { true }
        retryVideoSyncLater { sync.push(movie.id) }
        library.remove(movie.id)
        assertTrue(server.keys().isEmpty())
        server.failPuts = { false }
        val restarted = VideoProgressSync(VideoRepository(root), { NOW }) { server }
        restarted.sync()
        assertEquals(VideoProgress(2000, 5000, NOW - 5), saved(movie))
        put(movie, VideoProgress(0, 5000, NOW))
        restarted.sync()
        val reinstalled = install()
        assertTrue(reinstalled.installedAtMs >= movie.installedAtMs)
        assertEquals(movie.copy(durationMs = 5000, delayMs = 15, watchedAtMs = NOW,
            installedAtMs = reinstalled.installedAtMs), reinstalled)
        assertNull(library.pending(movie.id, "account-a"))
    }

    @Test fun latePutAckCannotClearNewerSeekAndFlushWithoutMotionRetriesIt() = runBlocking {
        val movie = install()
        val sent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : HttpSyncKvTransport by server {
            override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse {
                sent.complete(Unit)
                release.await()
                return server.put(key, contentType, body)
            }
        }
        client = slow
        library.save(movie.id, 3000, 6000, 0, "account-a", NOW - 20)
        val sending = async { sync.push(movie.id) }
        sent.await()
        library.save(movie.id, 1000, 6000, 0, "account-a", NOW - 10)
        release.complete(Unit)
        sending.await()
        library.save(movie.id, 0, 0, 35, "account-a", null)
        sync.push(movie.id)
        assertEquals(2, server.puts)
        assertEquals(VideoProgress(1000, 6000, NOW - 10), saved(movie))
        assertEquals(35L, library.list().single().delayMs)
        sync.push(movie.id)
        assertEquals(2, server.puts)
    }

    @Test fun pendingAndCacheNeverCrossAccounts() = runBlocking {
        val movie = install()
        library.save(movie.id, 3000, 6000, 0, "account-a", NOW)
        val second = ContentAddressedKv("account-b")
        client = second
        sync.push(movie.id)
        sync.sync()
        assertEquals(0, second.puts)
        second.put(key(movie), "application/json", Json.encodeToString(VideoProgress(800, 6000, NOW - 200)).encodeToByteArray())
        sync.sync()
        assertEquals(800L, library.list().single().positionMs)
        assertEquals(1, second.puts)
        client = null
        sync.sync()
        assertTrue(server.keys().isEmpty())
        client = server
        val restarted = VideoProgressSync(VideoRepository(root), { NOW }) { server }
        restarted.sync()
        assertEquals(3000L, library.list().single().positionMs)
        assertEquals(3000L, saved(movie).positionMs)
        assertEquals(1, second.puts)
    }

    @Test fun emptyAccountNeverStartsAtAnotherAccountsPositionOrUploadsItOnPause() = runBlocking {
        val movie = install()
        put(movie, VideoProgress(5000, 12000, NOW - 200))
        val a = sync.resume(movie, this)
        assertEquals(5000L, a.movie.positionMs)
        val second = ContentAddressedKv("account-b")
        client = second
        assertEquals(0L, sync.movies().single().positionMs)
        val b = sync.resume(a.movie, this)
        assertEquals(0L, b.movie.positionMs)
        assertEquals("account-b", b.account)
        val stopped = checkNotNull(VideoCheckpoints(b).capture(0, 12000, 50, false, false, true, NOW))
        sync.save(movie.id, stopped)
        assertTrue(second.keys().isEmpty())
        client = server
        assertEquals(5000L, sync.movies().single().positionMs)
        val restored = sync.resume(b.movie, this)
        assertEquals(5000L, restored.movie.positionMs)
        assertEquals(50L, restored.movie.delayMs)
        assertEquals(1, server.puts)
    }

    @Test fun emptyAccountCanSaveTheSameTimeAsAPreviousAccountWithoutDroppingTheOtherSave() = runBlocking {
        val movie = install()
        library.save(movie.id, 3000, 12000, 0, "account-a", NOW - 5)
        val second = ContentAddressedKv("account-b")
        client = second
        val b = sync.resume(movie, this)
        assertEquals(0L, b.movie.positionMs)
        val playback = VideoCheckpoints(b).apply { active = true }
        val checkpoint = checkNotNull(playback.capture(3000, 12000, 0, false, false, true, NOW))
        sync.save(movie.id, checkpoint)
        val sent = Json.decodeFromString<VideoProgress>(second.body(key(movie, library.progressWriter())).decodeToString())
        assertEquals(VideoProgress(3000, 12000, NOW), sent)
        assertTrue(server.keys().isEmpty())
        client = server
        assertEquals(3000L, sync.movies().single().positionMs)
        sync.sync()
        assertEquals(VideoProgress(3000, 12000, NOW - 5), saved(movie))
    }

    @Test fun malformedKeysBodiesAndFarFutureStampsCannotMaskAValidWriter() = runBlocking {
        val movie = install()
        val valid = VideoProgress(900, 2000, NOW - 999)
        put(movie, valid)
        put(movie, VideoProgress(100, 2000, NOW), "../other")
        put(movie, VideoProgress(900, 100, NOW), "1".repeat(32))
        put(movie, VideoProgress(100, 2000, NOW + 86_400_001), "2".repeat(32))
        put(movie, VideoProgress(-1, 2000, NOW), "3".repeat(32))
        put(movie, VideoProgress(1, Int.MAX_VALUE.toLong() + 1, NOW), "4".repeat(32))
        server.put(key(movie, "5".repeat(32)), "application/json", ByteArray(4097))
        server.put(key(movie, "6".repeat(32)), "application/json", "not-json".encodeToByteArray())
        server.put(key(movie, "7".repeat(32)), "application/json",
            """{"positionMs":"111","durationMs":3000,"updatedAtMs":1798000000000}""".encodeToByteArray())
        server.resetCounts()
        sync.sync()
        assertEquals(900L, library.list().single().positionMs)
        assertEquals(7, server.gets)
        assertEquals(0, server.puts)
    }

    @Test fun equalTimestampsPreferPositionThenDurationAndUnknownDurationIsAccepted() = runBlocking {
        val movie = install()
        put(movie, VideoProgress(3000, 0, NOW))
        sync.sync()
        assertEquals(3000L, library.list().single().positionMs)
        put(movie, VideoProgress(2500, 8000, NOW), "c".repeat(32))
        put(movie, VideoProgress(3000, 6000, NOW), "d".repeat(32))
        sync.sync()
        assertEquals(movie.copy(positionMs = 3000, durationMs = 6000, watchedAtMs = NOW), library.movie(movie.id))
    }

    @Test fun untimestampedOlderInstallNeverOverridesActualPlayback() = runBlocking {
        val movie = install()
        val index = File(movie.file.parentFile, "movie.json")
        index.writeText(index.readText().replaceFirst("{", """{"positionMs":900,"durationMs":3000,"""))
        put(movie, VideoProgress(250, 4000, NOW - 4000))
        server.resetCounts()
        sync.sync()
        assertEquals(250L, library.list().single().positionMs)
        assertEquals(0, server.puts)
    }

    @Test fun failedResumeAndPausedStaleExitLeaveRemoteRewindIntact() = runBlocking {
        val movie = install()
        val active = VideoCheckpoints(VideoResume(movie, "account-a"))
        active.active = true
        val moved = checkNotNull(active.capture(9000, 12000, 0, false, false, false, NOW - 10))
        library.save(movie.id, moved.positionMs, moved.durationMs, 0, moved.account, moved.changedAtMs)
        put(movie, VideoProgress(700, 12000, NOW))
        sync.sync()
        val stale = checkNotNull(active.capture(9000, 12000, 100, false, false, true))
        assertNull(stale.changedAtMs)
        library.save(movie.id, stale.positionMs, stale.durationMs, 100, stale.account, stale.changedAtMs)
        assertEquals(700L, library.list().single().positionMs)
        val failed = checkNotNull(active.capture(0, 12000, 0, true, true, true))
        assertNull(failed.changedAtMs)
        val nearEnd = checkNotNull(active.capture(11000, 12000, 0, false, false, true, NOW))
        assertEquals(11000L, nearEnd.positionMs)
        assertEquals(0L, videoResumePosition(nearEnd.positionMs, nearEnd.durationMs))
        assertEquals(NOW, nearEnd.changedAtMs)
    }

    @Test fun finishingAdvancesSuggestionOnFreshDeviceButReplayingStartsAtZero() = runBlocking {
        val movie = install()
        val session = VideoCheckpoints(VideoResume(movie, "account-a")).apply { active = true }
        val end = checkNotNull(session.capture(11900, 12000, 0, false, true, true, NOW))
        sync.save(movie.id, end)
        assertEquals(12000L, saved(movie).positionMs)
        val other = VideoProgressSync(VideoRepository(temp.newFolder()), { NOW }) { server }
        val first = CloudVideo(movie.id, "A-e1", 10, "mp4", movie.id, movie.id, movie.id, account = "account-a")
        val next = first.copy(id = "1".repeat(64), title = "A-e2")
        val entries = other.catalogue(listOf(first, next))
        assertEquals(next, suggestedEpisode(entries, emptyList()))
        assertEquals(0L, videoResumePosition(entries.first().positionMs, entries.first().durationMs))
        session.seek(0, NOW + 5)
        val rewind = checkNotNull(session.capture(0, 12000, 0, false, false, true, NOW + 5))
        sync.save(movie.id, rewind)
        assertEquals(first.id, suggestedEpisode(other.catalogue(listOf(first, next)), emptyList())?.id)
    }

    @Test fun delayedClockAndImmediateRewindStillAdvanceTheRevision() = runBlocking {
        val movie = install()
        put(movie, VideoProgress(7000, 9000, NOW + 30_000))
        sync.sync()
        sync.save(movie.id, VideoCheckpoint(1000, 9000, 0, "account-a", NOW, true))
        assertEquals(VideoProgress(1000, 9000, NOW + 30_001), saved(movie))
        sync.save(movie.id, VideoCheckpoint(0, 9000, 0, "account-a", NOW, true))
        assertEquals(VideoProgress(0, 9000, NOW + 30_002), saved(movie))
    }

    @Test fun openingCurrentEpisodeBypassesUnrelatedStalledDownload() = runBlocking {
        val old = install()
        val movie = install(name = "another")
        put(old, VideoProgress(6000, 9000, NOW))
        put(movie, VideoProgress(2300, 9000, NOW))
        val stalled = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                if (key == key(old)) {
                    stalled.complete(Unit)
                    release.await()
                }
                return server.getBounded(key, maxBytes)
            }
        }
        val bulk = async { sync.sync() }
        stalled.await()
        val result = try { sync.resume(movie, this) } finally { release.complete(Unit) }
        bulk.await()
        assertEquals(2300L, result.movie.positionMs)
    }

    @Test fun changingAccountsAfterOfflinePlaybackDoesNotTransferAPrivatePosition() = runBlocking {
        val movie = install()
        put(movie, VideoProgress(6000, 9000, NOW - 100))
        sync.sync()
        client = null
        sync.save(movie.id, VideoCheckpoint(1500, 9000, 5, null, NOW, true))
        val other = ContentAddressedKv("other-account")
        client = other
        sync.sync()
        assertTrue(other.keys().isEmpty())
        client = server
        sync.sync()
        assertEquals(1500L, saved(movie).positionMs)
    }

    @Test fun zeroDecoderClockNeedsASeekOrAnEndBeforeClearingARealPosition() = runBlocking {
        val movie = install().copy(positionMs = 4000, durationMs = 9000)
        val live = VideoCheckpoints(VideoResume(movie, "account-a"))
        live.active = true
        val initialZero = checkNotNull(live.capture(0, 9000, 0, false, false, true, NOW))
        assertEquals(4000L, initialZero.positionMs)
        assertNull(initialZero.changedAtMs)
        live.seek(0, NOW)
        val deliberate = checkNotNull(live.capture(0, 9000, 0, false, false, true, NOW))
        assertEquals(0L, deliberate.positionMs)
        assertEquals(NOW, deliberate.changedAtMs)
    }

    @Test fun retryStillUploadsOtherEpisodesWhenOneRemoteReadFails() = runBlocking {
        val old = install()
        val movie = install(name = "another")
        put(old, VideoProgress(6000, 9000, NOW))
        library.save(movie.id, 3500, 6200, 5, "account-a", NOW - 100)
        client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                throw java.io.IOException("Offline")
            }
        }
        assertTrue(runCatching { sync.sync() }.isFailure)
        assertEquals(3500L, saved(movie).positionMs)
    }

    @Test fun writerIsStableForARestartAndUniquePerInstallation() = runBlocking {
        val writer = library.progressWriter()
        assertTrue(Regex("[a-f0-9]{32}").matches(writer))
        assertEquals(writer, VideoRepository(root).progressWriter())
        assertFalse(writer == VideoRepository(temp.newFolder()).progressWriter())
    }

    private companion object { const val NOW = 1_798_000_000_000L }
}
