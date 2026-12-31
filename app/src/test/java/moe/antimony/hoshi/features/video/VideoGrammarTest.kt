package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.features.ai.PRETRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.ai.Pretranslation
import moe.antimony.hoshi.features.ai.PretranslationStore
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncBatchState
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoGrammarTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = ContentAddressedKv()
    private val library = """{"version":1,"lessons":[{"id":7,"title":"Example","markdown":"**Example**"}]}"""
    private val libraryHash = grammarDigest(library.encodeToByteArray())
    private val libraryKey = "study/grammar/libraries/v1/$libraryHash/lessons.json"
    private val directory by lazy { temp.newFolder("library") }
    private val body = "abが\n|a|b|\nDetails"
    private val line = videoGrammarLine(body)

    private fun movie(id: String): VideoMovie {
        val root = temp.newFolder(id)
        return VideoMovie(id, id, File(root, "video.mkv"), File(root, "source.srt").apply { writeText("source-$id") },
            File(root, "translation.srt").apply { writeText("translation-$id") })
    }

    private fun VideoMovie.sourceDigest() = grammarDigest(source!!.readBytes())
    private fun VideoMovie.translationDigest() = grammarDigest(translation!!.readBytes())
    private fun VideoMovie.key() = "study/grammar/video/v1/${translationDigest()}/notes.json"
    private fun VideoMovie.index() =
        """{"version":1,"translated":"${translationDigest()}","japanese":"${sourceDigest()}","library":"$libraryHash","lines":{"$line":[{"id":7,"note":"Context"}]}}"""

    private fun VideoMovie.entry() = CloudVideo(id, title, 1, "mkv", "0".repeat(64), sourceDigest(), translationDigest(), "test")
    private fun store(connection: suspend () -> HttpSyncKvTransport? = { server }) = VideoGrammarRepository(directory, connection)
    private suspend fun publish(movie: VideoMovie) {
        server.put(movie.key(), "application/json", movie.index().encodeToByteArray())
        server.put(libraryKey, "application/json", library.encodeToByteArray())
        server.resetCounts()
    }

    @Test fun exactBodyMatchesAcrossNfcAndOnlySpecifiedWhitespace() {
        val m = movie("one")
        val index = VideoGrammarIndex(m.index().encodeToByteArray(), m.sourceDigest(), m.translationDigest())
        val notes = index.bind(VideoLessonLibrary(libraryHash, library.encodeToByteArray()))
        val match = notes.links("\tabか\u3099\r\n|a| b|　Details").single()
        assertEquals("Context", match.note)
        assertEquals("Example", match.lesson.title)
        assertTrue(notes.links("abが").isEmpty())
        assertTrue(notes.links(body + "。").isEmpty())
        assertTrue(notes.links(body + "\u00a0").isEmpty())
    }

    @Test fun twoConcurrentDownloadsShareOneLibraryAndOfflineRestartNeedsNoGet() = runBlocking {
        val episodes = listOf(movie("1"), movie("2"))
        episodes.forEach { publish(it) }
        val repo = store()
        val links = episodes.map { ep ->
            async { repo.notes("test", ep, ep.entry()).single().links(body).single() }
        }.awaitAll()
        assertSame(links.first().lesson, links.last().lesson)
        assertEquals(3, server.gets)
        assertEquals(0, server.lists)
        assertEquals(1, directory.walk().count { it.isFile })
        val offline = store { throw IOException() }
        episodes.forEach { assertEquals(7, offline.notes("test", it).single().links(body).single().lesson.id) }
        assertNull(offline.notes("another", episodes.first()).firstOrNull())
        assertEquals(0, server.puts)
    }

    @Test fun verifiedRepairKeepsLocalLineEndingsAndGrammarOnlyForTheSameSubtitlePairAndLibrary() = runBlocking {
        val video = temp.newFile("movie.mkv").apply { writeText("sample") }
        val ja = "1\n00:00:01,000 --> 00:00:02,000\n食べる\n"
        val episode = VideoMovie(VideoFormats.movieId(video), "movie", video,
            temp.newFile("ja.srt").apply { writeText(ja) },
            temp.newFile("translation.srt").apply { writeText(ja.replace("食べる", "Eat")) })
        val remote = VideoBookSyncStore(server, temp.newFolder())
        remote.upload(episode) {}
        val sync = VideoBookSync { remote }
        val item = sync.list().single()
        val root = temp.newFolder()
        val repository = VideoRepository(root)
        suspend fun download() = sync.download(item, repository, temp.newFolder()) {}
        val first = download()
        publish(first)
        val local = ja.replace("\n", "\r\n")
        first.source!!.writeText(local)
        assertNull(store().notes("test", first, item).firstOrNull()) // No evidence before repair.
        assertTrue(first.file.delete())
        val repaired = download()
        assertEquals(local, repaired.source!!.readText())
        assertEquals("Context", store().notes("test", repaired, item).single().links(body).single().note)
        val restored = VideoRepository(root).list().single()
        val offline = store { null }
        assertEquals("Context", offline.notes("test", restored).single().links(body).single().note)
        assertNull(offline.notes("other", restored).firstOrNull())
        assertNull(store().notes("test", restored, item.copy(id = "0".repeat(64))).firstOrNull())
        val translation = restored.translation!!
        val english = translation.readText()
        translation.writeText(english + " ")
        assertNull(offline.notes("test", restored).firstOrNull())
        translation.writeText(english)
        for (changed in listOf(local.replace("食べる", "見る"), local.replace("02,000", "02,001"))) {
            restored.source!!.writeText(changed)
            assertNull(offline.notes("test", restored).firstOrNull())
            assertNull(store().notes("test", restored, item).firstOrNull())
        }
    }

    @Test fun findsAnOlderDownloadWithoutSendingUnknownTrackDigests() = runBlocking {
        val episode = movie("old")
        publish(episode)
        val repo = store()
        assertTrue(repo.notes("test", movie("private")).toList().isEmpty())
        assertEquals(0, server.gets)
        assertEquals(1, repo.notes("test", episode).single().links(body).size)
        assertEquals(2, server.gets)
        assertEquals(1, server.lists)
        assertEquals(1, store().notes("test", episode).single().links(body).size)
        assertEquals(2, server.gets)
        episode.source!!.writeText("new")
        assertTrue(store().notes("test", episode).toList().isEmpty())
    }

    @Test fun failedRefreshDoesNotReplaceGoodNotesAndUpdatedReferencesReuseTheLibrary() = runBlocking {
        val episode = movie("same")
        publish(episode)
        val key = episode.key()
        val notes = episode.index()
        store().notes("test", episode).single()
        for (bad in listOf("bad", notes.replace("7,", "9,"), notes.replace(episode.translationDigest(), "wrong"))) {
            server.put(key, "application/json", bad.encodeToByteArray())
            assertEquals("Context", store().notes("test", episode).single().links(body).single().note)
        }
        server.put(key, "application/json", notes.replace("Context", "Updated").encodeToByteArray())
        server.resetCounts()
        val refreshed = store().notes("test", episode).toList()
        assertEquals(listOf("Context", "Updated"), refreshed.map { it.links(body).single().note })
        assertEquals(1, server.gets)
        assertEquals("Updated", store { null }.notes("test", episode).single().links(body).single().note)
    }

    @Test fun missingOrMismatchedFilesAndAccountSwitchCannotPublish() = runBlocking {
        val episode = movie("three")
        assertTrue(store().notes("test", episode, episode.entry()).toList().isEmpty())
        publish(episode)
        val switched = store { if (server.gets == 0) server else ContentAddressedKv("changed") }
        assertTrue(switched.notes("test", episode, episode.entry()).toList().isEmpty())
        server.put(libraryKey, "application/json", library.replace("Example", "Other").encodeToByteArray())
        assertTrue(store().notes("test", episode, episode.entry()).toList().isEmpty())
        assertTrue(store { null }.notes("test", episode).toList().isEmpty())
        assertEquals(0, directory.walk().count { it.isFile })
    }

    @Test fun invalidVersionsOversizeUnknownReferencesAndExternalContentAreRejected() {
        fun rejected(candidate: String) {
            val bytes = candidate.encodeToByteArray()
            assertTrue(runCatching { VideoLessonLibrary(grammarDigest(bytes), bytes) }.isFailure)
        }
        for (unsafe in listOf("![remote](file.png)", "[example](relative)", "https://invalid.test", "x > y",
            "x < y", " ".repeat(3), "a".repeat(48_001))) rejected(library.replace("**Example**", unsafe))
        rejected(library.replace(":1,", ":2,"))
        rejected(library.replace(":7,", ":0,"))
        rejected(library.replace("Example", "x".repeat(161)))
        val m = movie("invalid")
        val lib = VideoLessonLibrary(libraryHash, library.encodeToByteArray())
        for (invalid in listOf(m.index().replace(":7,", ":8,"), m.index().replace(line, "x"),
            m.index().replace("Context", "x".repeat(501)), "x".repeat(VIDEO_NOTES_LIMIT + 1))) {
            assertTrue(runCatching {
                VideoGrammarIndex(invalid.encodeToByteArray(), m.sourceDigest(), m.translationDigest()).bind(lib)
            }.isFailure)
        }
    }

    @Test fun rejectsDuplicateReferencesOnOneCue() {
        val episode = movie("duplicate")
        val bytes = episode.index().replace("]}", """,{"id":7,"note":"Duplicate"}]}""").encodeToByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            VideoGrammarIndex(bytes, episode.sourceDigest(), episode.translationDigest())
        }
    }

    @Test fun playerOpeningDuringDownloadUsesTheFinishedCacheEvenIfTheNetworkDrops() = runBlocking<Unit> {
        val episode = movie("race")
        publish(episode)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val network = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                if (key == episode.key()) {
                    if (!started.complete(Unit)) throw IOException("Disconnected")
                    resume.await()
                }
                return server.getBounded(key, maxBytes)
            }
        }
        val repo = store { network }
        val prefetch = async { repo.notes("test", episode, episode.entry()).single() }
        withTimeout(5000) { started.await() }
        val player = async { repo.notes("test", episode).toList() }
        delay(200)
        resume.complete(Unit)
        prefetch.await()
        assertEquals(1, player.await().size)
        assertEquals(2, server.gets)
    }

    @Test fun cachedLessonDoesNotWaitForANewLibraryToDownload() = runBlocking<Unit> {
        val cached = movie("cached")
        val remote = movie("remote")
        publish(cached)
        publish(remote)
        val other = library.replace("Example", "Another").encodeToByteArray()
        val hash = grammarDigest(other)
        server.put(libraryKey.replace(libraryHash, hash), "application/json", other)
        server.put(remote.key(), "application/json", remote.index().replace(libraryHash, hash).encodeToByteArray())
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val network = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                if (key.endsWith("/lessons.json") && hash in key) {
                    started.complete(Unit)
                    resume.await()
                }
                return server.getBounded(key, maxBytes)
            }
        }
        val repo = store { network }
        repo.notes("test", cached, cached.entry()).single()
        val prefetch = async { repo.notes("test", remote, remote.entry()).single() }
        withTimeout(5000) { started.await() }
        try {
            val first = withTimeout(1500) { repo.notes("test", cached).firstOrNull() }
            assertEquals("Example", first!!.links(body).single().lesson.title)
        } finally {
            resume.complete(Unit)
        }
        prefetch.await()
    }

    private val mangaId = "001_synthetic"
    private val mangaKey = "study/grammar/manga/v1/$mangaId/notes.json"
    private val mangaIndex =
        """{"version":1,"syncId":"$mangaId","library":"$libraryHash","lines":{"$line":[{"id":7,"note":"Bubble note"}]}}"""

    @Test fun mangaUsesFullBubbleTextSharesTheVideoLibraryAndRestartsOfflineOnlyForItsOwner() = runBlocking {
        val episode = movie("shared")
        publish(episode)
        server.put(mangaKey, "application/json", mangaIndex.encodeToByteArray())
        server.resetCounts()
        val repo = store()
        val subtitle = repo.notes("test", episode, episode.entry()).single().links(body).single()
        val response = Pretranslation("駅", "abが", "|a|b|\nDetails", "Test")
        assertNull(repo.manga("test", "private").firstOrNull())
        val volume = repo.manga("test", mangaId).single()
        val bubble = volume.links(response.markdownResponse).single()
        assertSame(subtitle.lesson, bubble.lesson)
        assertEquals("Bubble note", bubble.note)
        assertTrue(volume.links(response.translation).isEmpty())
        assertTrue(volume.links(response.markdownResponse + "!").isEmpty())
        assertEquals(3, server.gets)
        assertEquals(1, server.lists)
        assertEquals(2, directory.walk().count { it.isFile })
        val offline = store { null }
        assertEquals(7, offline.manga("test", mangaId).single().links(body).single().lesson.id)
        assertNull(offline.manga("wrong", mangaId).firstOrNull())
        assertEquals(0, server.puts)
    }

    @Test fun unchangedMapSyncRecoversFailedLocalMangaLessonsWithoutAnotherListing() = runBlocking {
        val books = BookRepository(temp.newFolder())
        val volume = SyncCorpus.importManga(books, mangaId, 2)
        SyncCorpus.importManga(books, "no_local_translation", 2)
        server.put(mangaKey, "application/json", mangaIndex.encodeToByteArray())
        for (other in listOf("only_on_server", "no_local_translation")) {
            server.put(mangaKey.replace(mangaId, other), "application/json",
                mangaIndex.replace(mangaId, other).encodeToByteArray())
        }
        server.put(libraryKey, "application/json", library.encodeToByteArray())
        val reads = mutableListOf<String>()
        var fail = true
        val client = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                reads += key
                if (fail) throw IOException("Lost connection")
                return server.getBounded(key, maxBytes)
            }
        }
        val grammar = store { client }
        var backfill: (suspend () -> Unit)? = null
        val state = HttpSyncBatchState(books, onLibraryListed = { account, listing, entries, manual ->
            backfill = { grammar.backfillManga(account, listing, entries, manual) }
        })
        state.publishMaps(server)
        suspend fun sync(manual: Boolean) {
            backfill = null
            state.syncMaps(server, manual = manual)
            val listings = server.lists
            checkNotNull(backfill).invoke()
            assertEquals(listings, server.lists)
        }
        sync(true)
        assertTrue(reads.isEmpty())
        volume.resolve(PRETRANSLATIONS_FILENAME).writeText("{}")
        sync(true)
        assertEquals(listOf(mangaKey), reads)
        fail = false
        sync(false) // A five-second poll does not repeatedly request a failing companion.
        assertEquals(listOf(mangaKey), reads)
        sync(true)
        assertEquals(listOf(mangaKey, mangaKey, libraryKey), reads)
        assertEquals("Bubble note", store { null }.manga("test", mangaId).single().links(body).single().note)
        reads.clear()
        sync(true)
        assertTrue(reads.isEmpty())
        assertTrue(directory.walk().single { it.name == "$libraryHash.json" }.delete())
        sync(true)
        assertEquals("Bubble note", store { null }.manga("test", mangaId).single().links(body).single().note)
        assertNull(store { null }.manga("other", mangaId).firstOrNull())
    }

    @Test fun mangaRejectsMalformedIndicesAndWrongVolume() = runBlocking {
        val bad = listOf(mangaIndex.replace(mangaId, "other"), mangaIndex.replace(":1,", ":2,"),
            mangaIndex.replace("]}", """,{"id":7,"note":"duplicate"}]}"""),
            mangaIndex.replace("Bubble note", "<html>"), mangaIndex.replace(line, "bad"),
            mangaIndex.replace("Bubble note", "a".repeat(501)), "a".repeat(VIDEO_NOTES_LIMIT + 1))
        bad.forEach {
            assertThrows(IllegalArgumentException::class.java) { VideoGrammarIndex.manga(it.encodeToByteArray(), mangaId) }
        }
        assertNull(store().manga("test", "../outside").firstOrNull())
        assertEquals(0, server.lists)
    }

    @Test fun disconnectedReaderRetriesTheCurrentVolumeInPlace() = runBlocking {
        server.put(mangaKey, "application/json", mangaIndex.encodeToByteArray())
        server.put(libraryKey, "application/json", library.encodeToByteArray())
        var disconnected = true
        val repo = store {
            if (disconnected) {
                disconnected = false
                throw HttpSyncException("offline").also { it.connectionLost = true }
            }
            server
        }
        val recovered = withTimeout(8000) { repo.manga("test", mangaId, watching = true).single() }
        assertEquals("Bubble note", recovered.links(body).single().note)
        assertEquals(2, server.gets)
    }

    // Exercise both native readers in the release suite, even without a private corpus.
    private fun sidecars(variable: String, fixture: File.() -> Unit): File {
        System.getenv(variable)?.let { return File(it) }
        return temp.newFolder("sidecars").apply {
            resolve("lessons.json").writeText(library)
            fixture()
        }
    }

    @Test fun externalMangaSidecarsMatchTheNativeBubbleReader() {
        val root = sidecars("SEIUN_MANGA_GRAMMAR_ROOT") {
            val bubble = """{"text":"駅","hash":"${PretranslationStore.textHash("駅")}","translation":"abが","explanation":"|a|b|\nDetails"}"""
            resolve("manga").mkdir()
            resolve("manga/$mangaId.json").writeText("""{"version":1,"syncId":"$mangaId","entries":{"p0b0":$bubble}}""")
            resolve("manga-indices").mkdir()
            resolve("manga-indices/$mangaId.json").writeText(mangaIndex)
        }
        val lessons = root.resolve("lessons.json").readBytes()
        val library = VideoLessonLibrary(grammarDigest(lessons), lessons)
        val volumes = root.resolve("manga").listFiles().orEmpty().filter { it.extension == "json" }
        assertTrue(volumes.isNotEmpty())
        val book = temp.newFolder("manga")
        var total = 0
        var linked = 0
        var references = 0
        for (volume in volumes) {
            val sidecar = root.resolve("manga-indices/${volume.name}")
            val id = volume.nameWithoutExtension
            val index = VideoGrammarIndex.manga(sidecar.readBytes(), id)
            val resolved = index.bind(library)
            val lines = Json.parseToJsonElement(sidecar.readText()).jsonObject.getValue("lines").jsonObject
            val expected = lines.filterValues { it.jsonArray.isNotEmpty() }.keys
            val matched = mutableSetOf<String>()
            val entries = Json.parseToJsonElement(volume.readText()).jsonObject.getValue("entries").jsonObject
            volume.copyTo(File(book, PRETRANSLATIONS_FILENAME), overwrite = true)
            try {
                for ((blockId, entry) in entries) {
                    total++
                    val text = entry.jsonObject.getValue("text").jsonPrimitive.content
                    val response = PretranslationStore.lookup(book, blockId, text)?.markdownResponse ?: continue
                    val links = resolved.links(response)
                    if (links.isEmpty()) continue
                    matched += videoGrammarLine(response)
                    linked++
                    references += links.size
                }
                assertEquals(volume.name, expected, matched)
            } finally {
                PretranslationStore.invalidate(book)
            }
        }
        println("Volumes ${volumes.size}, bubbles $total, matched bubbles $linked, references $references")
    }

    /** Optional private data lives outside the source tree and never becomes an APK or test asset. */
    @Test fun externalSidecarMatchesTheNativeSubtitleReader() {
        val root = sidecars("SEIUN_VIDEO_GRAMMAR_ROOT") {
            val episode = movie("fixture")
            val cue = "1\n00:00:01,000 --> 00:00:02,000\n"
            val tracks = resolve("tracks").apply { mkdir() }
            val source = requireNotNull(episode.source)
            val translation = requireNotNull(episode.translation)
            source.writeText(cue + "駅\n")
            translation.writeText(cue + body + "\n")
            source.copyTo(tracks.resolve(episode.sourceDigest()))
            translation.copyTo(tracks.resolve(episode.translationDigest()))
            resolve("indices").mkdir()
            resolve("indices/fixture.json").writeText(episode.index())
        }
        val lessons = root.resolve("lessons.json").readBytes()
        val library = VideoLessonLibrary(grammarDigest(lessons), lessons)
        val episodes = root.resolve("indices").listFiles().orEmpty().filter { it.extension == "json" }
        assertTrue(episodes.isNotEmpty())
        var total = 0
        var linked = 0
        var references = 0
        for (file in episodes) {
            val index = Json.parseToJsonElement(file.readText()).jsonObject
            fun track(field: String): File {
                val hash = index.getValue(field).jsonPrimitive.content
                require(hash.matches(Regex("[0-9a-f]{64}")))
                return root.resolve("tracks/$hash").copyTo(File(temp.root, "$field.srt"), overwrite = true)
            }
            val source = track("japanese")
            val translation = track("translated")
            val notes = VideoGrammarIndex(file.readBytes(), grammarDigest(source.readBytes()), grammarDigest(translation.readBytes()))
            val resolved = notes.bind(library)
            val cues = VideoSubtitles.read(source, translation)
            val matched = mutableSetOf<String>()
            val expected = index.getValue("lines").jsonObject.filterValues { it.jsonArray.isNotEmpty() }
            for (cue in cues) {
                val body = cue.translation ?: continue
                val links = resolved.links(body)
                if (links.isEmpty()) continue
                matched += videoGrammarLine(body)
                linked++
                references += links.size
            }
            assertEquals(file.name, expected.keys, matched)
            total += cues.size
        }
        println("Episodes ${episodes.size}, cues $total, matched cues $linked, references $references")
    }
}
