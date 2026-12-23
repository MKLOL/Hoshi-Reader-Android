package moe.antimony.hoshi.features.video

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoSeriesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun episode(number: Int, season: Int = 1, name: String = "Frieren"): CloudVideo {
        val id = (season * 10000 + number).toString().padStart(64, '0')
        return CloudVideo(id, "$name-e$number", 100, "mp4", id, id, id,
            account = "account-a", show = name, season = season, episode = number)
    }

    private fun local(item: CloudVideo) = VideoMovie(item.id, item.title, File("copy.mkv"), series = item.series)

    @Test fun legacyNamesAndStandaloneOptOut() {
        assertEquals(VideoSeries("Frieren", episode = 13), videoSeries("Frieren-e13"))
        assertEquals(VideoSeries("Show", 2, 3), videoSeries("Show S02E03 - Picnic"))
        assertEquals(VideoSeries("Detective Conan", episode = 6), videoSeries("Detective Conan - 006"))
        assertNull(videoSeries("Frieren-e13", ""))
        assertNull(videoSeries("A Film 2025"))
        assertNull(videoSeries("Movie"))
        assertEquals(VideoSeries("My series", episode = 50), videoSeries("Frieren-e13", "My series", episode = 50))
    }

    @Test fun numberInsideTheShowNameIsNotTheEpisode() {
        assertEquals(VideoSeries("Series 42", episode = 4), videoSeries("Series 42 Episode 4 - Title"))
        assertEquals(VideoSeries("Mob Psycho 100", 1, 1), videoSeries("Mob Psycho 100 - S01E01"))
        assertEquals(VideoSeries("Mob Psycho 100", 1, 12), videoSeries("Mob Psycho 100 - S01E12 - Finale 2"))
        assertEquals(VideoSeries("Kaiju No. 8", 1, 2), videoSeries("Kaiju No. 8 - S01E02"))
        assertEquals(VideoSeries("Steins;Gate 0", 1, 1), videoSeries("Steins;Gate 0 - S01E01"))
        assertEquals(VideoSeries("Zom 100 - Bucket List of the Dead", 1, 3),
            videoSeries("Zom 100 - Bucket List of the Dead - S01E03"))
        assertEquals(VideoSeries("Mob Psycho 100", episode = 5), videoSeries("Mob Psycho 100 - 05 [1080p]"))
        assertEquals(VideoSeries("Show", episode = 7), videoSeries("Show 07"))
        assertEquals(VideoSeries("Show", episode = 7), videoSeries("Show_07_1080p"))
    }

    @Test fun numbersThatCanBelongToAFilmNeedANeighbour() = runBlocking {
        val repository = VideoRepository(temp.newFolder())
        val dir = temp.newFolder()
        val cue = "1\n00:00:01,000 --> 00:00:02,000\n"
        suspend fun add(title: String) = repository.adopt(title, File(dir, "episode.mp4").apply { writeText(title) },
            File(dir, "a.srt").apply { writeText(cue + "猫") }, File(dir, "b.srt").apply { writeText(cue + "Cat") }, videoSeries(title), named = false).id
        suspend fun series() = repository.list().associate { it.title to it.series }
        add("Paper Moon 3")
        val first = add("Harbour 9")
        assertEquals(mapOf("Paper Moon 3" to null, "Harbour 9" to null), series())
        add("Harbour 10")
        assertEquals(
            mapOf("Paper Moon 3" to null, "Harbour 9" to VideoSeries("Harbour", episode = 9), "Harbour 10" to VideoSeries("Harbour", episode = 10)),
            series(),
        )
        // What the user or Book Sync said about one of them also counts, and is never replaced by a guess.
        repository.organize(first, VideoSeries("Harbour", 2, 1))
        add("Harbour 11")
        assertEquals(VideoSeries("Harbour", 2, 1), series()["Harbour 9"])
        assertEquals(VideoSeries("Harbour", episode = 11), series()["Harbour 11"])
        repository.organize(first, null)
        assertNull(series()["Harbour 9"])
    }

    @Test fun uploadOfASingleEpisodeSuggestsTheShowThatIsKnown() {
        val catalogue = (1..11).map { episode(it, name = "Harbour").copy(title = "Harbour $it") }
        val movie = VideoMovie("a".repeat(64), "Harbour 12", File("copy.mkv"))
        fun suggest(movie: VideoMovie, entries: List<CloudVideo> = emptyList(), movies: List<VideoMovie> = listOf(movie)) =
            uploadSuggestion(movie, entries, movies).let { it.series to it.decided }
        val twelfth = VideoSeries("Harbour", episode = 12) to true
        assertNull(movie.series)
        assertEquals(twelfth, suggest(movie, catalogue))
        // One neighbour is enough, in Book Sync or on this device, also one that has only a title.
        val untitled = catalogue[10].copy(show = null, season = null, episode = null)
        assertEquals(twelfth, suggest(movie, listOf(untitled)))
        assertEquals(twelfth, suggest(movie, movies = listOf(movie, movie.copy(id = "b".repeat(64), title = "Harbour 11"))))
        // Nothing known is not the same as a decision that it stands alone.
        assertEquals(null to false, suggest(movie))
        assertEquals(null to false, suggest(movie.copy(title = "Paper Moon 3"), catalogue))
        assertEquals(null to true, suggest(movie.copy(standalone = true), catalogue))
        assertEquals(null to true, suggest(movie, catalogue + untitled.copy(id = movie.id, show = "")))
        assertEquals(VideoSeries("Harbour", episode = 12), VideoNames.likely("Harbour 12"))
    }

    @Test fun catalogueEntriesWithOnlyATitleReadTheirNeighbours() = runBlocking {
        val server = ContentAddressedKv("account-a")
        fun row(number: Int, title: String) = episode(number).copy(title = title, show = null, season = null, episode = null)
        val rows = listOf(row(1, "Harbour 11"), row(2, "Harbour 12"), row(3, "Paper Moon 3"), row(4, "Tower 4").copy(show = ""))
        for (item in rows) server.put(item.key, "application/json", Json.encodeToString(item).encodeToByteArray())
        val listed = VideoBookSyncStore(server, temp.newFolder()).list().associate { it.title to it.series }
        assertEquals(mapOf("Harbour 11" to VideoSeries("Harbour", episode = 11), "Harbour 12" to VideoSeries("Harbour", episode = 12),
            "Paper Moon 3" to null, "Tower 4" to null), listed)
    }

    @Test fun bonusClipsFollowAllSeasonsAndCannotAdvanceOrInterruptTheShow() {
        val finale = episode(25).copy(positionMs = 10000, durationMs = 10000)
        val next = episode(1, 2)
        val clip = episode(99).copy(title = "Opening", season = null, episode = null)
        val watched = clip.copy(positionMs = 7500, durationMs = 9000)
        val rows = listOf(clip, next, finale)
        assertEquals(listOf(finale, next, clip), videoFolders(rows) { it.series }.single().episodes)
        assertEquals(next, suggestedEpisode(rows, emptyList()))
        assertEquals(next, suggestedEpisode(listOf(watched.copy(historyKnown = false), next, finale), emptyList()))
        val start = episode(1)
        assertEquals(start, suggestedEpisode(listOf(watched, next, start), emptyList()))
        assertNull(suggestedEpisode(rows, listOf(local(next))))
    }

    @Test fun showsWithoutNumbersStillSuggestTheNextFile() {
        val opening = episode(1).copy(title = "First", episode = null, season = null)
        val other = episode(2).copy(title = "Second", episode = null, season = null)
        val rows = listOf(opening, other)
        assertEquals(opening, suggestedEpisode(rows, emptyList()))
        assertEquals(other, suggestedEpisode(rows, listOf(local(opening))))
    }

    @Test fun foldersMergeCaseAndOrderNumericallyAcrossSeasons() {
        val first = episode(2)
        val tenth = episode(10, name = "FRIEREN")
        val next = episode(1, 2)
        val standalone = first.copy(show = "", season = null, episode = null)
        val folders = videoFolders(listOf(next, standalone, tenth, first)) { it.series }
        assertEquals(listOf(first, tenth, next), folders.first().episodes)
        assertEquals(listOf(standalone), folders.last().episodes)
        assertNull(folders.last().name)
    }

    @Test fun foldersAreSortedByNameHoweverTheyWereAdded() {
        val rows = listOf("Yuru Camp", "Show 10", "angel beats", "Show 2").mapIndexed { i, name -> episode(i + 1, name = name) }
        val loose = episode(9).copy(show = "", season = null, episode = null)
        assertEquals(listOf("angel beats", "Show 2", "Show 10", "Yuru Camp", null), videoFolders(listOf(loose) + rows) { it.series }.map { it.name })
    }

    /** A tab can keep showing a request that was already handled. It must not import the file again. */
    @Test fun videoOpenedFromAnotherAppIsImportedOnce() {
        val incoming = IncomingVideo<String>()
        assertNull(incoming.take("a", busy = true))
        assertTrue(incoming.isWaiting("a"))
        assertEquals("a", incoming.take("a", busy = false))
        repeat(3) { assertNull(incoming.take("a", busy = false)) }
        assertFalse(incoming.isWaiting("a"))
        assertEquals("b", incoming.take("b", busy = false))
        assertNull(incoming.take(null, busy = false))
        assertEquals("b", incoming.take("b", busy = false))
    }

    @Test fun progressIsNotTheSameAsAlreadyDownloaded() {
        val episodes = (12..16).map { episode(it) }
        val current = episodes[1]
        val watching = current.copy(positionMs = 783599, durationMs = 1470143, updatedAtMs = 100)
        val rows = episodes.map { if (it == current) watching else it }
        assertEquals(episodes.first(), suggestedEpisode(episodes, emptyList()))
        assertEquals(watching, suggestedEpisode(rows, emptyList()))
        assertEquals(episodes[2], suggestedEpisode(rows, listOf(local(current), local(episodes.last()))))
        assertEquals(watching, suggestedEpisode(rows, listOf(local(current).copy(playable = false))))
        assertEquals(episodes[2], suggestedEpisode(rows.map {
            if (it.id == current.id) it.copy(positionMs = 1469000) else it
        }, emptyList()))
        assertNull(suggestedEpisode(rows, rows.map(::local)))
    }

    @Test fun specialsFollowTheSeasonsButAStartedOneIsResumed() {
        val special = episode(1, season = 0)
        val second = episode(2, season = 0)
        val show = listOf(episode(2), special, episode(1), second)
        fun CloudVideo.at(position: Long) = copy(positionMs = position, durationMs = 100_000, updatedAtMs = 5)
        assertEquals(episode(1), suggestedEpisode(show, emptyList()))
        assertEquals(episode(1), suggestedEpisode(show.map { if (it == special) it.at(100_000) else it }, emptyList()))
        assertEquals(special.at(30_000), suggestedEpisode(show.map { if (it == special) it.at(30_000) else it }, emptyList()))
        val finished = show.map { if (it.season == 1) it.at(100_000) else it }
        assertEquals(special, suggestedEpisode(finished, emptyList()))
        assertEquals(second, suggestedEpisode(finished.map { if (it == special) it.at(100_000) else it }, emptyList()))
    }

    @Test fun searchIgnoresHowAnAccentedKanaIsStored() {
        assertTrue(videoMatches("カ\u3099ンタ\u3099ム 01", "ガンダム"))
        assertTrue(videoMatches("ガンダム 01", "カ\u3099ンタ\u3099ム"))
        assertTrue(videoMatches("Frieren", "FRI"))
        assertFalse(videoMatches("カンタム", "ガンダム"))
    }

    /** Some programs cut a long name in the middle of an emoji. */
    @Test fun nameWithHalfAnEmojiCanBeReadAndImported() = runBlocking {
        val half = "\uD83C"
        assertEquals(VideoSeries("Harbour ?", episode = 5), videoSeries("Harbour $half - 05"))
        assertTrue(VideoFormats.isTranslation("Harbour $half.translated.srt"))
        assertEquals(0, VideoNames.subtitleFiles(listOf("Harbour $half"), listOf("Harbour $half.srt")).single().japanese)
        val repository = VideoRepository(temp.newFolder())
        val dir = temp.newFolder()
        val cue = "1\n00:00:01,000 --> 00:00:02,000\n"
        repository.adopt("Harbour $half", File(dir, "episode.mp4").apply { writeText("clip") },
            File(dir, "a.srt").apply { writeText(cue + "猫") }, File(dir, "b.srt").apply { writeText(cue + "Cat") })
        assertEquals(1, repository.list().size)
    }

    @Test fun looseTitlesSortByNumber() {
        val titles = listOf("Yuru Camp [10]", "yuru camp [2]", "Yuru Camp [01]", "Movie 1080", "Movie 720", "Zoo")
        assertEquals(listOf("Movie 720", "Movie 1080", "Yuru Camp [01]", "yuru camp [2]", "Yuru Camp [10]", "Zoo"),
            titles.sortedWith(videoTitleOrder { it }))
    }

    @Test fun videoTypesUploadedFromIosAreListedAndInstalled() = runBlocking {
        val server = ContentAddressedKv("account-a")
        val rows = listOf("mp4", "mts", "vob", "qt", "rmvb").mapIndexed { i, type -> episode(i + 1).copy(container = type) }
        for (item in rows + episode(9).copy(container = "txt")) {
            server.put(item.key, "application/json", Json.encodeToString(item).encodeToByteArray())
        }
        assertEquals(rows, VideoBookSyncStore(server, temp.newFolder()).list())
        val dir = temp.newFolder()
        val cue = "1\n00:00:01,000 --> 00:00:02,000\n"
        val repository = VideoRepository(temp.newFolder())
        val movie = repository.adopt("Clip", File(dir, "episode.vob").apply { writeText("clip") },
            File(dir, "a.srt").apply { writeText(cue + "猫") }, File(dir, "b.srt").apply { writeText(cue + "Cat") })
        assertEquals(movie, repository.list().single())
    }

    @Test fun failedDownloadDoesNotTakeOverTheShow() {
        val episodes = (1..5).map { episode(it) }
        val entries = episodes.map { LibraryEntry(if (it.episode == 2) local(it) else null, it) }
        fun shortcut(pinned: String?, vararg downloads: Pair<CloudVideo, VideoDownload>) =
            showShortcut(entries, pinned, downloads.associate { it.first.id to it.second }, episodes[4])?.remote
        assertEquals(episodes[4], shortcut(null))
        assertEquals(episodes[4], shortcut(null, episodes[1] to VideoDownload(error = 1)))
        assertEquals(episodes[3], shortcut(null, episodes[1] to VideoDownload(error = 1), episodes[3] to VideoDownload(0.5f)))
        assertEquals(episodes[2], shortcut(null, episodes[2] to VideoDownload()))
        // The user pressed this one, so its Retry button stays where the finger is.
        assertEquals(episodes[0], shortcut(episodes[0].id, episodes[0] to VideoDownload(error = 1)))
    }

    @Test fun rowsAppearBeforeHistoryAndUnreadHistorySuggestsNothing() = runBlocking {
        val episodes = (1..3).map { episode(it) }
        val shown = mutableListOf<Pair<List<CloudVideo>, Boolean>>()
        val watched = episodes.map { if (it.episode == 1) it.copy(positionMs = 100, durationMs = 100, updatedAtMs = 5) else it }
        loadVideoCatalogue(episodes, null, {
            assertEquals(episodes.map { row -> row.id }, shown.single().first.map { row -> row.id })
            watched
        }) { rows, failed -> shown += rows to failed }
        assertNull(suggestedEpisode(shown.first().first, emptyList()))
        assertEquals(watched to false, shown.last())
        assertEquals(episodes[1], suggestedEpisode(shown.last().first, emptyList()))

        // A failed refresh keeps the positions on the rows, but they may be stale, so nothing is suggested.
        val stale = watched.map { it.copy(historyKnown = false) }
        val failures = listOf<suspend (List<CloudVideo>) -> List<CloudVideo>>(
            { throw java.io.IOException("Offline") }, { rows -> rows.map { it.copy(historyKnown = false) } },
        )
        for (history in failures) {
            shown.clear()
            loadVideoCatalogue(episodes, watched, history) { rows, failed -> shown += rows to failed }
            assertEquals(listOf(stale to false, stale to true), shown)
            assertNull(suggestedEpisode(stale, emptyList()))
        }
        shown.clear()
        loadVideoCatalogue(episodes, null, { throw java.io.IOException("Offline") }) { rows, failed -> shown += rows to failed }
        assertTrue(shown.last().second)
        assertEquals(3, shown.last().first.size)
        assertNull(suggestedEpisode(shown.last().first, emptyList()))
    }

    @Test fun catalogueKeepsCurrentPositionOfUninstalledMovieWithoutCreatingMedia() = runBlocking {
        val root = temp.newFolder()
        val server = ContentAddressedKv("account-a")
        val entry = episode(13)
        val sync = VideoProgressSync(VideoRepository(root)) { server }
        suspend fun put(writer: String, position: Long, time: Long) {
            server.put("$VIDEO_PROGRESS_PREFIX${entry.id}/${writer.repeat(32)}.json", "application/json",
                Json.encodeToString(VideoProgress(position, 100000, time)).encodeToByteArray())
        }
        put("a", 99000, 1000)
        put("b", 50000, 2000)
        val progress = sync.catalogue(listOf(entry, episode(14)))
        assertEquals(50000L, progress.first().positionMs)
        assertEquals(2, server.gets)
        assertEquals(progress, sync.catalogue(listOf(entry, episode(14))))
        assertEquals(2, server.gets)
        assertEquals("Only what was read is remembered", listOf(".progress-records.json"), root.list()!!.toList())
        assertTrue(runCatching { sync.catalogue(listOf(entry.copy(account = "b"))) }.isFailure)
    }

    @Test fun onlyChangedCatalogueEntriesAreReadAgainAndSingleFetchIsIsolated() = runBlocking {
        val server = ContentAddressedKv("account-a")
        val store = VideoBookSyncStore(server, temp.newFolder())
        suspend fun publish(item: CloudVideo) {
            server.put(item.key, "application/json", Json.encodeToString(item).encodeToByteArray())
        }
        for (n in 1..250) publish(episode(n))
        assertEquals(250, store.list().size)
        assertEquals(250, server.gets)
        assertEquals(250, store.list().size)
        assertEquals(250, server.gets)
        val changed = episode(2).copy(show = "Another show")
        publish(changed)
        assertEquals(changed, store.list().single { it.id == changed.id })
        assertEquals(251, server.gets)
        server.resetCounts()
        val previousLists = server.lists
        assertEquals(changed, store.fetch(changed.id))
        assertNull(store.fetch("../bad"))
        assertEquals(previousLists, server.lists)
        assertEquals(1, server.gets)
    }

    @Test fun coldOpenUsesOnePackedIndexButIgnoresDeletedAndStaleRows() = runBlocking {
        val server = ContentAddressedKv("account-a")
        val rows = (1..250).map { episode(it) }
        val packed = rows.associate { it.id to Json.encodeToString(it) }
        val key = "videos/v1/index/catalogue.json"
        for (item in rows) server.put(item.key, "application/json", packed.getValue(item.id).encodeToByteArray())
        server.put(key, "application/json", Json.encodeToString(packed).encodeToByteArray())
        val store = VideoBookSyncStore(server, temp.newFolder())
        assertEquals(rows.toSet(), store.list().toSet())
        assertEquals(1, server.gets)
        server.delete(rows.first().key)
        val replacement = rows[1].copy(show = "New name")
        server.put(replacement.key, "application/json", Json.encodeToString(replacement).encodeToByteArray())
        server.resetCounts()
        val result = VideoBookSyncStore(server, temp.newFolder()).list()
        assertEquals(249, result.size)
        assertTrue(replacement in result)
        assertTrue(rows.first() !in result)
        assertEquals(2, server.gets)
        server.put(key, "application/json", "{".encodeToByteArray())
        assertEquals(result, VideoBookSyncStore(server, temp.newFolder()).list())
    }

    @Test fun invalidShowMetadataIsRejected() {
        val row = episode(1)
        assertFalse(row.copy(show = "a\nb").isValid())
        assertFalse(row.copy(show = "春".repeat(86)).isValid())
        assertFalse(row.copy(show = " ").isValid())
        assertFalse(row.copy(season = -1).isValid())
        assertFalse(row.copy(episode = 10000).isValid())
        assertFalse(row.copy(show = "").isValid())
        assertTrue(row.copy(show = "", season = null, episode = null).isValid())
    }
}
