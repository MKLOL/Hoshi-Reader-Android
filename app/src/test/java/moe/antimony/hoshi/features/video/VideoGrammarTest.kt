package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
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

    /** Optional private data lives outside the source tree and never becomes an APK or test asset. */
    @Test fun externalSidecarMatchesTheNativeSubtitleReader() {
        val path = System.getenv("SEIUN_VIDEO_GRAMMAR_ROOT")
        assumeNotNull(path)
        val root = File(checkNotNull(path))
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
