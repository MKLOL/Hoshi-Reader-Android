package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** One video, watched on this device and on a tablet, with and without a connection. */
class VideoHandoffTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = ContentAddressedKv(A)
    private var client: HttpSyncKvTransport? = server
    private val root by lazy { temp.newFolder("library") }
    private val library by lazy { VideoRepository(root) }
    private val sync by lazy { VideoProgressSync(library, { NOW }) { client } }

    private fun offline(account: ContentAddressedKv = server) = object : HttpSyncKvTransport by account {
        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = throw IOException("offline")
        override suspend fun getBounded(key: String, maxBytes: Int) = throw IOException("offline")
        override suspend fun put(key: String, contentType: String, body: ByteArray) = throw IOException("offline")
    }

    private fun files(name: String): Triple<File, File, File> {
        val dir = temp.newFolder()
        val text = "1\n00:00:00,000 --> 00:00:02,000\n"
        return Triple(File(dir, "episode.mkv").apply { writeText(name) },
            File(dir, "a.srt").apply { writeText(text + "食べる\n") }, File(dir, "b.srt").apply { writeText(text + "Eat\n") })
    }

    private suspend fun install(name: String = "Lesson"): VideoMovie {
        val (video, source, translation) = files(name)
        return library.adopt(name, video, source, translation)
    }

    private suspend fun tablet(id: String, positionMs: Long, at: Long, durationMs: Long = LENGTH) {
        server.put("$VIDEO_PROGRESS_PREFIX$id/$TABLET.json", "application/json",
            Json.encodeToString(VideoProgress(positionMs, durationMs, at)).encodeToByteArray())
    }

    /** Watches from where the player opens, or from [seek], until [until]. */
    private suspend fun watch(movie: VideoMovie, until: Long, at: Long, seek: Long? = null): Long = coroutineScope {
        val opened = sync.resume(movie, this)
        val player = VideoCheckpoints(opened)
        if (seek != null) {
            player.seek(seek, at - 1)
            sync.save(movie.id, checkNotNull(player.capture(seek, LENGTH, 0, false, false, true, at - 1)))
        }
        player.active = true
        sync.save(movie.id, checkNotNull(player.capture(until, LENGTH, 0, false, false, true, at)))
        videoResumePosition(opened.movie.positionMs, opened.movie.durationMs)
    }

    private suspend fun everywhere(id: String) = VideoProgressSync(VideoRepository(temp.newFolder()), { NOW }) { server }
        .catalogue(listOf(CloudVideo(id, "Lesson", 6, "mkv", id, id, id, account = A))).single().positionMs

    @Test fun downloadBringsThePositionAlongForOfflineViewing() = runBlocking {
        val (video, source, translation) = files("Lesson")
        val id = VideoFormats.movieId(video)
        tablet(id, 900_000, NOW - HOUR)
        sync.sync(id, A, create = true)
        library.adopt("Lesson", video, source, translation)
        client = offline()
        assertEquals(900_000L, sync.movies().single().positionMs)
        assertEquals(900_000L, watch(sync.movies().single(), 960_000, NOW))
        client = server
        sync.sync()
        assertEquals("Continuing from the saved place counts", 960_000L, everywhere(id))
    }

    @Test fun downloadWithoutAnyPositionStoresNothing() = runBlocking {
        sync.sync("a".repeat(64), A, create = true)
        assertTrue(root.list().orEmpty().isEmpty())
    }

    @Test fun openingAtTheStartOnlyBecauseOfflineCannotLoseTheTabletsPlace() = runBlocking {
        val movie = install()
        tablet(movie.id, 900_000, NOW - HOUR)
        client = offline()
        assertEquals(0L, watch(movie, 4_000, NOW - 10))
        client = server
        // Every way back online: the next pause, returning to the app, and a restart.
        VideoProgressSync(VideoRepository(root), { NOW }) { client }.push(movie.id)
        assertEquals(900_000L, everywhere(movie.id))
        assertEquals(900_000L, sync.movies().single().positionMs)
        assertEquals("The short visit is never sent", setOf("$VIDEO_PROGRESS_PREFIX${movie.id}/$TABLET.json"), server.keys())
    }

    @Test fun watchingPastThePlaceOfflineIsRealProgress() = runBlocking {
        val movie = install()
        tablet(movie.id, 900_000, NOW - HOUR)
        client = offline()
        watch(movie, 1_000_000, NOW - 10, seek = 880_000)
        client = server
        sync.sync()
        assertEquals(1_000_000L, everywhere(movie.id))
        assertEquals(1_000_000L, sync.movies().single().positionMs)
    }

    @Test fun finishedElsewhereStartsOverSoAnOfflineReplayStillCounts() = runBlocking {
        val movie = install()
        tablet(movie.id, LENGTH, NOW - HOUR)
        client = offline()
        watch(movie, 300_000, NOW - 10)
        client = server
        sync.sync()
        assertEquals(300_000L, everywhere(movie.id))
    }

    @Test fun offlineGlanceAtAnOldPlaceKeepsTheTabletsLaterOne() = runBlocking {
        val movie = install()
        tablet(movie.id, 300_000, NOW - 5 * HOUR)
        sync.sync()
        tablet(movie.id, 900_000, NOW - 3 * HOUR)
        client = offline()
        assertEquals(300_000L, watch(movie, 305_000, NOW - HOUR))
        client = server
        sync.sync()
        assertEquals(900_000L, everywhere(movie.id))
    }

    @Test fun offlineRewindFromAPlaceThatWasShownStillWins() = runBlocking {
        val movie = install()
        tablet(movie.id, 900_000, NOW - 3 * HOUR)
        sync.sync()
        client = offline()
        assertEquals(900_000L, watch(movie, 120_000, NOW - HOUR, seek = 100_000))
        client = server
        sync.sync()
        assertEquals(120_000L, everywhere(movie.id))
    }

    @Test fun placeArrivingAfterASlowOpenSurvivesUntilPlaybackPassesIt() = runBlocking {
        val movie = install()
        tablet(movie.id, 900_000, NOW - HOUR)
        val stalled = CompletableDeferred<Unit>()
        client = object : HttpSyncKvTransport by server {
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = run {
                stalled.await()
                server.list(prefix, since, cursor, limit)
            }
        }
        val player = VideoCheckpoints(sync.resume(movie, this)).apply { active = true }
        stalled.complete(Unit)
        sync.sync()
        suspend fun save(position: Long, seek: Boolean = false) {
            if (seek) player.seek(position, NOW)
            sync.save(movie.id, checkNotNull(player.capture(position, LENGTH, 0, false, false, true, NOW)))
        }
        save(5_000)
        assertEquals(900_000L, sync.movies().single().positionMs)
        save(950_000)
        save(400_000, seek = true)
        assertEquals("After that a rewind is a choice", 400_000L, everywhere(movie.id))
    }

    @Test fun openingBeforeASlowServerAnswersKeepsTheOtherDevicesPlace() = runBlocking {
        val movie = install()
        tablet(movie.id, 150_000, NOW - HOUR)
        val answers = CompletableDeferred<Unit>()
        client = object : HttpSyncKvTransport by server {
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = run {
                answers.await()
                server.list(prefix, since, cursor, limit)
            }
        }
        // The check takes longer than the player waits, and playback saves before it ends.
        val player = VideoCheckpoints(sync.resume(movie, this)).apply { active = true }
        val saving = async { sync.save(movie.id, checkNotNull(player.capture(8_556, LENGTH, 0, false, false, true, NOW))) }
        while (library.movie(movie.id)?.positionMs != 8_556L) delay(1)
        assertEquals("It waits for the answer instead of sending", 1, server.keys().size)
        answers.complete(Unit)
        saving.await()
        assertEquals(150_000L, everywhere(movie.id))
        assertEquals(150_000L, sync.movies().single().positionMs)
        sync.save(movie.id, checkNotNull(player.capture(12_000, LENGTH, 0, false, false, true, NOW)))
        assertEquals("The rest of this playback does not change that", 150_000L, everywhere(movie.id))
    }

    @Test fun placeDroppedByTheReleasedVersionComesBackFromTheServer() = runBlocking {
        val movie = install()
        tablet(movie.id, 200_000, NOW - 2 * HOUR)
        watch(movie, 241_998, NOW - HOUR)
        // 1.2.5 kept only the library used last. Its own record on this server is still 241998.
        val index = File(movie.file.parentFile, "movie.json")
        index.writeText(index.readText().replace("241998", "11567").replace("\"$A\"", "\"account-b\""))
        client = offline()
        assertEquals(0L, watch(movie, 8_246, NOW - 10))
        client = server
        sync.sync()
        assertEquals(241_998L, everywhere(movie.id))
        assertEquals(241_998L, sync.movies().single().positionMs)
    }

    @Test fun checkedOpeningFollowsTheLatestActionAsBefore() = runBlocking {
        val movie = install()
        tablet(movie.id, 900_000, NOW - HOUR)
        assertEquals(900_000L, watch(movie, 60_000, NOW, seek = 50_000))
        assertEquals(60_000L, everywhere(movie.id))
        assertEquals("A checked position is sent without another listing", 1, server.lists - 1)
    }

    @Test fun returningToALibraryOfflineShowsThePlaceItAlreadyHas() = runBlocking {
        val movie = install()
        watch(movie, 900_000, NOW - 20)
        val second = ContentAddressedKv("account-b")
        client = second
        assertEquals(0L, sync.movies().single().positionMs)
        assertEquals(0L, watch(movie, 5_000, NOW - 10))
        client = offline()
        assertEquals(900_000L, sync.movies().single().positionMs)
        assertEquals(900_000L, sync.resume(movie, this).movie.positionMs)
        client = server
        server.resetCounts()
        sync.sync()
        assertEquals("The server already has it", 0, server.puts)
        assertNull(library.pending(movie.id, A))
        client = second
        assertEquals(5_000L, sync.movies().single().positionMs)
    }

    @Test fun positionWithoutALengthKeepsTheLengthKnownHere() = runBlocking {
        val movie = install()
        watch(movie, 900_000, NOW - 20)
        tablet(movie.id, 950_000, NOW - 10, durationMs = 0)
        server.resetCounts()
        sync.sync()
        assertEquals(950_000L to LENGTH, library.list().single().let { it.positionMs to it.durationMs })
        sync.sync()
        assertEquals("That is not a new position", 0, server.puts)
        // A length that cannot belong to this position is not kept.
        tablet(movie.id, LENGTH + 1, NOW, durationMs = 0)
        sync.sync()
        assertEquals(LENGTH + 1 to 0L, library.list().single().let { it.positionMs to it.durationMs })
    }

    @Test fun unsentPositionFromTheReleasedVersionKeepsItsOldMeaning() = runBlocking {
        val movie = install()
        tablet(movie.id, 900_000, NOW - HOUR)
        val index = File(movie.file.parentFile, "movie.json")
        index.writeText(index.readText().dropLast(1) +
            ""","positionMs":4000,"durationMs":$LENGTH,"stamp":{"at":${NOW - 10},"account":"$A","pending":true}}""")
        assertEquals(4_000L, sync.movies().single().positionMs)
        assertFalse(library.isUnchecked(movie.id, A))
        sync.sync()
        assertEquals(4_000L, everywhere(movie.id))
    }

    /**
     * The rule of [yieldsTo] as a table. Phone and tablet know 5:00. The tablet moves to [tablet],
     * then the phone plays or seeks through [phone]. [offline] is what remains when the phone could
     * not see the tablet's place, [online] when it could.
     */
    private class Case(val name: String, val tablet: Long, val phone: List<Long>, val offline: Long, val online: Long)

    private val table = listOf(
        Case("behind the unseen place", 900_000, listOf(310_000), 900_000, 310_000),
        Case("ahead of it", 900_000, listOf(950_000), 950_000, 950_000),
        Case("exactly there", 900_000, listOf(900_000), 900_000, 900_000),
        Case("back without passing it", 900_000, listOf(880_000, 100_000), 900_000, 100_000),
        Case("passed it, then back", 900_000, listOf(1_300_000, 700_000), 700_000, 700_000),
        Case("passed it, back, on again", 900_000, listOf(1_300_000, 10_000, 40_000), 40_000, 40_000),
        Case("finished", 900_000, listOf(LENGTH), LENGTH, LENGTH),
        Case("finished, then replayed", 900_000, listOf(LENGTH, 60_000), 60_000, 60_000),
        Case("the tablet went back", 120_000, listOf(310_000), 310_000, 310_000),
        Case("the tablet finished", LENGTH, listOf(310_000), 310_000, 310_000),
    )

    @Test fun laterPlaceWinsUnlessItNeverGotAsFarAsAnUnseenOne() = runBlocking {
        for (case in table) for (connected in listOf(false, true)) for (reopened in listOf(false, true)) {
            val name = "${case.name}, ${if (connected) "online" else "offline"}, ${if (reopened) "reopened" else "in one go"}"
            val movie = install(name)
            client = server
            tablet(movie.id, 300_000, NOW - 5 * HOUR)
            sync.sync(movie.id)
            tablet(movie.id, case.tablet, NOW - 3 * HOUR)
            if (!connected) client = offline()
            // A new instance is what a restarted process sees.
            var phone = VideoProgressSync(VideoRepository(root), { NOW }) { client }
            var player = VideoCheckpoints(phone.resume(movie, this))
            case.phone.forEachIndexed { step, position ->
                if (reopened && step > 0) {
                    phone = VideoProgressSync(VideoRepository(root), { NOW }) { client }
                    player = VideoCheckpoints(phone.resume(movie, this))
                }
                player.seek(position, NOW - HOUR + step)
                phone.save(movie.id, checkNotNull(
                    player.capture(position, LENGTH, 0, false, position == LENGTH, true, NOW - HOUR + step)))
            }
            client = server
            phone.sync()
            val expected = if (connected) case.online else case.offline
            assertEquals(name, expected, library.movie(movie.id, A)?.positionMs)
            assertEquals("$name, elsewhere", expected, everywhere(movie.id))
        }
    }

    @Test fun howFarAnEarlierTripGotSaysNothingAboutTheNextOne() = runBlocking {
        // The first trip ends with this device's place, or with the tablet's.
        for ((first, back) in listOf(1_300_000L to 10_000L, 800_000L to 790_000L)) {
            val movie = install("Reached $first")
            client = server
            tablet(movie.id, 900_000, NOW - 9 * HOUR)
            client = offline()
            watch(movie, first, NOW - 8 * HOUR, seek = first - 1_000)
            watch(movie, back, NOW - 8 * HOUR + 10, seek = back - 1_000)
            client = server
            sync.sync()
            assertEquals(if (first > 900_000) back else 900_000, everywhere(movie.id))
            tablet(movie.id, 700_000, NOW - 7 * HOUR)
            client = offline()
            watch(movie, 25_000, NOW - 6 * HOUR, seek = 20_000)
            client = server
            sync.sync()
            assertEquals("Nobody here saw 700000", 700_000L, everywhere(movie.id))
        }
    }

    @Test fun twoDevicesThatWereBothOfflineAgreeOnOnePlace() = runBlocking {
        // The tablet watches first. Only the phone can find out that it missed something.
        for ((name, tablet, phone, expected) in listOf(
            listOf("behind", listOf(900_000L), listOf(310_000L), 900_000L),
            listOf("passed, then back", listOf(900_000L), listOf(1_300_000L, 700_000L), 700_000L),
            listOf("both passed and went back", listOf(1_200_000L, 500_000L), listOf(1_300_000L, 700_000L), 700_000L),
            listOf("the tablet went back below the phone", listOf(1_200_000L, 100_000L), listOf(310_000L), 310_000L),
            listOf("the tablet finished and started over", listOf(LENGTH, 60_000L), listOf(310_000L), 310_000L),
        )) {
            val movie = install("$name")
            client = server
            tablet(movie.id, 300_000, NOW - 5 * HOUR)
            val other = temp.newFolder()
            files("$name").let { (video, source, translation) -> VideoRepository(other).adopt("Lesson", video, source, translation) }
            val devices = listOf(root to phone, other to tablet).map { (folder, positions) ->
                Triple(VideoProgressSync(VideoRepository(folder), { NOW }) { client }, folder, (positions as List<*>).map { it as Long })
            }
            devices.forEach { it.first.sync(movie.id) }
            client = offline()
            for ((index, device) in devices.withIndex().reversed()) {
                val player = VideoCheckpoints(device.first.resume(movie, this))
                device.third.forEachIndexed { step, position ->
                    val at = NOW - (1 + 2 * index) * HOUR + step
                    player.seek(position, at)
                    device.first.save(movie.id, checkNotNull(player.capture(position, LENGTH, 0, false, position == LENGTH, true, at)))
                }
            }
            client = server
            for (device in devices.reversed() + devices) device.first.sync(movie.id)
            for (device in devices) assertEquals("$name", expected, VideoRepository(device.second).movie(movie.id, A)?.positionMs)
            assertEquals("$name", expected, everywhere(movie.id))
        }
    }

    @Test fun placesFromOtherVersionsAndIosKeepTheirMeaning() = runBlocking {
        val ios = """{"positionMs":900000,"durationMs":$LENGTH,"updatedAtMs":${NOW - 3 * HOUR}}"""
        val old = """"at":${NOW - HOUR},"account":"$A","pending":true"""
        for ((name, remote, stamp, position, expected) in listOf(
            // 1.2.5 and 1.2.6 did not note what they had seen. Their later position wins as it always did.
            listOf("1.2.5, unsent", ios, old, 310_000L, 310_000L),
            listOf("1.2.6, for another library too", ios, """$old,"otherPending":{"b":{"positionMs":1,"durationMs":0,"updatedAtMs":2}}""", 310_000L, 310_000L),
            listOf("1.2.6, sent", ios, old.replace("true", "false").replace("${NOW - HOUR}", "${NOW - 5 * HOUR}"), 310_000L, 900_000L),
            listOf("noted, but not how far it got", ios, """$old,"comparedUntil":{"$A":${NOW - 5 * HOUR}}""", 310_000L, 900_000L),
            listOf("noted and already past it", ios, """$old,"comparedUntil":{"$A":${NOW - 5 * HOUR}}""", 950_000L, 950_000L),
            listOf("iOS without a length", ios.replace("$LENGTH", "0"), """$old,"comparedUntil":{"$A":1},"reached":{"$A":880000}""", 310_000L, 900_000L),
            listOf("iOS at the end without a length", ios.replace("$LENGTH", "0").replace("900000", "$LENGTH"),
                """$old,"comparedUntil":{"$A":1},"reached":{"$A":310000}""", 310_000L, 310_000L),
        ).map { it.map(Any::toString) }) {
            val movie = install(name)
            server.put("$VIDEO_PROGRESS_PREFIX${movie.id}/$TABLET.json", "application/json", remote.encodeToByteArray())
            val index = File(movie.file.parentFile, "movie.json")
            index.writeText(index.readText().dropLast(1) + ""","positionMs":$position,"durationMs":$LENGTH,"stamp":{$stamp}}""")
            sync.sync(movie.id)
            assertEquals(name, expected.toLong(), library.movie(movie.id, A)?.positionMs)
            assertEquals(name, expected.toLong(), everywhere(movie.id))
        }
    }

    @Test fun replayAfterAFinishThatNamesNoLengthIsSaved() = runBlocking {
        val movie = install()
        watch(movie, 100_000, NOW - 5 * HOUR)
        tablet(movie.id, LENGTH, NOW - HOUR, durationMs = 0)
        assertEquals("It starts over", 0L, watch(movie, 600_000, NOW))
        assertEquals(600_000L, everywhere(movie.id))
    }

    private companion object {
        const val A = "account-a"
        const val NOW = 1_798_000_000_000L
        const val HOUR = 3_600_000L
        const val LENGTH = 1_400_000L
        val TABLET = "b".repeat(32)
    }
}
