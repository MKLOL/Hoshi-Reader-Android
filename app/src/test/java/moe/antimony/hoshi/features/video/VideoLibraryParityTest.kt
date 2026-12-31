package moe.antimony.hoshi.features.video

import android.os.CancellationSignal
import java.io.File
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoLibraryParityTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("library") }
    private val repository by lazy { VideoRepository(root) }
    private val episode by lazy { temp.newFile("Show-e1.mkv").apply { writeText("episode") } }
    private val id by lazy { VideoFormats.movieId(episode) }
    private val uri = "content://drive/episode"
    private val time = "1\n00:00:01,000 --> 00:00:02,000\n"
    private val source = Pick("Show-e1.ja.srt", time + "食べる\n")
    private val notes = Pick("Show-e1.translated.srt", time + "Eat\n")

    private class Pick(private val name: String, private val text: String) : VideoPick {
        override fun describe(signal: CancellationSignal) = name to text.encodeToByteArray().size.toLong()
        override fun open(signal: CancellationSignal) = text.byteInputStream()
    }

    @Test fun folderMatchesJapaneseAndTranslationWithoutLeakingAcrossEpisodeNumbers() {
        val docs = listOf("Show-e10.mkv", "Show-e1.en.srt", "Show-e1.translated.srt", "Show-e1.MP4",
            "Cover.jpg", "Show-e10.ja.srt", "Show-e1.ja.srt", "Show-e11.mp4", "Show-e11.en.srt")
        val result = videoFolderSelections(docs) { it }.associateBy { it.movie }
        assertEquals(3, result.size)
        assertEquals("Show-e1.ja.srt", result.getValue("Show-e1.MP4").source)
        assertEquals("Show-e1.translated.srt", result.getValue("Show-e1.MP4").translation)
        assertEquals("Show-e10.ja.srt", result.getValue("Show-e10.mkv").source)
        assertNull(result.getValue("Show-e10.mkv").translation)
        assertNull(result.getValue("Show-e11.mp4").source)
    }

    @Test fun duplicateNamesRequireSeparateFolderGrantsOrExplicitPairing() {
        val a = listOf("a/01.mp4", "a/01.ja.srt", "a/01.translated.srt")
        val b = listOf("b/01.mp4", "b/01.ja.srt", "b/01.translated.srt")
        fun batch(items: List<String>) = videoFolderSelections(items) { it.substringAfterLast('/') }
        for (folder in listOf(a, b)) {
            val selection = batch(folder).single()
            assertFalse(selection.ambiguous)
            assertEquals(folder[1], selection.source)
            assertEquals(folder[2], selection.translation)
        }
        // Multi-select gives display names and opaque URIs with no reliable parent directory.
        for (items in listOf(a + b, a + b.first(), a + b[1])) {
            val matches = batch(items + listOf("02.mp4", "02.ja.srt"))
            assertEquals("02.ja.srt", matches.last().source)
            matches.dropLast(1).forEach {
                assertTrue(it.ambiguous)
                assertNull(it.source)
                assertNull(it.translation)
            }
        }
    }

    @Test fun folderRescanDoesNotReplaceExistingSubtitlesOrTranslations() = runBlocking {
        val movie = repository.link(uri, id, episode.name, null, null)
        repository.attachDiscovered(id, source, notes)
        repository.attachDiscovered(id, source, notes)
        val bad = Pick("Show-e1.ja.srt", time + "飲む\n")
        val error = runCatching { repository.attachDiscovered(id, bad, null) }.exceptionOrNull()
        assertEquals(VideoProblem.KEPT, (error as? VideoException)?.problem)
        val saved = repository.list().single()
        assertEquals(movie.id, saved.id)
        val line = VideoSubtitles.read(checkNotNull(saved.source), saved.translation).single()
        assertEquals("食べる", line.text)
        assertEquals("Eat", line.translation)
    }

    @Test fun linkedEpisodeReconnectChecksIdentityAndKeepsProgressSubtitlesAndDriveFile() = runBlocking {
        val linked = repository.link(uri, id, episode.name, source, notes)
        assertFalse(linked.file.exists())
        repository.save(id, 4_000, 10_000, 315, changedAtMs = 1234)
        val moved = "content://other/episode"
        val wrong = runCatching { repository.link(moved, "0".repeat(64), episode.name, null, null, id) }
        assertTrue(wrong.isFailure)
        val restarted = VideoRepository(root)
        assertEquals(uri, restarted.list().single().externalUri)
        restarted.link(moved, id, "renamed.mkv", null, null, id)
        val saved = restarted.list().single()
        assertTrue(saved.playable)
        assertEquals(moved, saved.externalUri)
        assertEquals(linked.title, saved.title)
        assertEquals(linked.source, saved.source)
        assertEquals(linked.translation, saved.translation)
        assertEquals(4_000L, saved.positionMs)
        assertEquals(315L, saved.delayMs)
        assertEquals(1234L, saved.watchedAtMs)
        restarted.remove(id)
        assertTrue(runCatching { restarted.link(moved, id, episode.name, null, null, id) }.isFailure)
        assertTrue(restarted.list().isEmpty())
        assertEquals("episode", episode.readText())
        assertEquals(4_000L, restarted.link(uri, id, episode.name, null, null).positionMs)
    }

    @Test fun explicitCopyReplacesDriveDependencyAndLinkingAgainNeverDiscardsLocalCopy() = runBlocking {
        val linked = repository.link(uri, id, episode.name, source, notes)
        repository.save(id, 5_000, 10_000, 0, changedAtMs = 1111)
        val copy = repository.add(Pick(episode.name, episode.readText()), null, null)
        assertNull(copy.externalUri)
        assertTrue(copy.file.isFile)
        assertEquals(linked.source, copy.source)
        assertEquals(linked.translation, copy.translation)
        assertEquals(5_000L, copy.positionMs)
        assertEquals(copy, repository.link(uri, id, episode.name, null, null))
        assertEquals(copy, VideoRepository(root).list().single())
    }

    @Test fun linkedUploadUsesRealStreamAndNeverPublishesChangedMediaOrDriveUri() = runBlocking {
        val linked = repository.link(uri, id, episode.name, source, notes)
        val server = ContentAddressedKv()
        val store = VideoBookSyncStore(server, temp.newFolder(), openExternal = {
            assertEquals(uri, it)
            episode.inputStream()
        })
        episode.writeText("swapped")
        assertTrue(runCatching { store.upload(linked) {} }.isFailure)
        assertTrue(server.putKeys.isEmpty())
        episode.writeText("episode")
        store.upload(linked) {}
        val remote = store.list().single()
        assertEquals(id, remote.id)
        assertFalse(server.body(remote.key).decodeToString().contains("content://"))
        store.download(remote, {}) { file, _, _ -> assertEquals("episode", file.readText()) }
        assertFalse(linked.file.exists())
    }

    @Test fun driveReplacedDuringHashingNeverUploadsASinglePart() = runBlocking {
        val linked = repository.link(uri, id, episode.name, source, notes)
        val server = ContentAddressedKv()
        val swapped = temp.newFile().apply { writeText("swapped") }
        for (changeAt in 2..3) {
            var opens = 0
            val store = VideoBookSyncStore(server, temp.newFolder(), openExternal = {
                if (++opens < changeAt) episode.inputStream() else swapped.inputStream()
            })
            assertTrue(runCatching { store.upload(linked) {} }.isFailure)
            assertTrue(server.putKeys.isEmpty())
        }
    }

    @Test fun continueUsesMostRecentRewindButNeverFinishedOrMissingEpisodesOrAnotherAccount() = runBlocking {
        val first = repository.link(uri, id, episode.name, null, null)
        val second = repository.link("content://drive/second", "b".repeat(64), "Show-e2.mkv", null, null)
        repository.save(first.id, 4_000, 10_000, 0, "one", 1_000)
        repository.save(second.id, 7_000, 10_000, 0, "one", 2_000)
        assertEquals(second.id, videoContinueWatching(repository.list("one"))?.id)
        repository.save(first.id, 1_000, 10_000, 0, "one", 3_000)
        val movies = repository.list("one")
        assertEquals(first.id, videoContinueWatching(movies)?.id)
        assertNull(videoContinueWatching(repository.list("two")))
        assertNull(videoContinueWatching(movies.map { it.copy(playable = false) }))
        assertNull(videoContinueWatching(movies.map { it.copy(positionMs = it.durationMs) }))
    }

    @Test fun artworkUsesNormalizedIosKeyAndNoRawShowName() {
        // Same fixture as VideoShowArtworkTests on iOS.
        assertEquals("videos/v1/artwork/850f7dc43910ff890f8879c0ed26fe697c93a067ad93a7d50f466a7028a9bf4e/cover.jpg",
            videoArtworkKey("CAFÉ"))
        assertEquals(videoArtworkKey("CAFÉ"), videoArtworkKey("cafe\u0301"))
        assertNotEquals(videoArtworkKey("Show"), videoArtworkKey("Show 2"))
        assertFalse(videoArtworkKey("私のショー").contains("ショー"))
    }
}
