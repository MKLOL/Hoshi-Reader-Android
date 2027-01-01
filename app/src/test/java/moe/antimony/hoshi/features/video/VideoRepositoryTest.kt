package moe.antimony.hoshi.features.video

import android.os.CancellationSignal
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.antimony.hoshi.storage.writeSidecarAtomically
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("library") }
    private val repository by lazy { VideoRepository(root) }

    private suspend fun install(movie: String = "sample", shift: Boolean = false): VideoMovie {
        val dir = temp.newFolder()
        val source = "1\n00:00:01,000 --> 00:00:02,000\n日本語\n"
        val translated = source.replace("日本語", "Japanese")
        return repository.adopt(
            "Lesson",
            File(dir, "episode.mp4").apply { writeText(movie) },
            File(dir, "episode.ja.srt").apply { writeText(source) },
            File(dir, "episode.translated.srt").apply {
                writeText(if (shift) translated.replace("02,000", "02,001") else translated)
            },
        )
    }

    private class FilePick(private val name: String, private val text: String) : VideoPick {
        override fun describe(signal: CancellationSignal) = name to text.encodeToByteArray().size.toLong()
        override fun open(signal: CancellationSignal): InputStream = text.byteInputStream()
    }

    private val video = FilePick("Show-e1.mkv", "sample")
    private fun srt(vararg lines: String, end: String = "900") = lines.mapIndexed { i, text ->
        "${i + 1}\n00:00:0${i + 1},000 --> 00:00:0${i + 1},$end\n$text\n"
    }.joinToString("\n")
    private fun japanese(vararg lines: String, end: String = "900") = FilePick("lesson.ja.srt", srt(*lines, end = end))
    private fun translated(vararg lines: String, end: String = "900") =
        FilePick("lesson.translated.srt", srt(*lines, end = end))
    private fun VideoMovie.notes() = VideoSubtitles.read(checkNotNull(source), translation).map { it.translation }

    @Test fun aTranslationChosenAsTheJapaneseFileIsStillATranslation() = runBlocking {
        val movie = repository.add(video, japanese("食べる", "飲む"), null)
        assertEquals(listOf("Eat", "Drink"), repository.attach(movie.id, translated("Eat", "Drink"), null).notes())
        // Both chosen the wrong way round.
        val other = repository.add(FilePick("Other.mkv", "other"), translated("Eat", "Drink"), japanese("食べる", "飲む"))
        assertEquals(listOf("Eat", "Drink"), other.notes())
        val both = runCatching { repository.attach(movie.id, translated("Eat"), translated("Drink")) }.exceptionOrNull()
        assertEquals(VideoProblem.SOURCE, (both as? VideoException)?.problem)
    }

    @Test fun subtitlesOpenedAloneFindTheirVideo() = runBlocking {
        val movie = repository.add(video, null, null)
        repository.add(FilePick("Show-e10.mkv", "other"), null, null)
        fun named(name: String, pick: String) = name to FilePick(name, srt(pick))
        val files = listOf(named("Show-e1.en.srt", "Eat"), named("show-e1.translated.srt", "Eat"), named("Show-e1.ja.srt", "食べる"))
        val attached = repository.attachByName(files).attached.single()
        assertEquals(movie.id, attached.id)
        assertEquals(listOf("食べる" to "Eat"), VideoSubtitles.read(checkNotNull(attached.source), attached.translation).map { it.text to it.translation })
        for ((file, problem) in listOf("Show-e2.srt" to VideoProblem.UNMATCHED, "Show-e10.en.srt" to VideoProblem.LANGUAGE)) {
            val failure = runCatching { repository.attachByName(listOf(named(file, "食べる"))) }.exceptionOrNull()
            assertEquals(problem, (failure as? VideoException)?.problem)
        }
    }

    @Test fun looseSubtitlesNeedOneOwnerBeforeEitherTrackIsAttached() = runBlocking {
        val a = repository.add(FilePick("01.mp4", "show A"), japanese("食べる"), translated("Eat"))
        val b = repository.add(FilePick("01.mkv", "show B"), null, null)
        val other = repository.add(FilePick("02.mp4", "other"), null, null)
        fun named(name: String, line: String) = name to FilePick(name, srt(line))
        val ja = named("01.ja.srt", "飲む")
        val en = named("01.translated.srt", "Drink")
        for (selection in listOf(listOf(ja), listOf(en), listOf(ja, en))) {
            val result = repository.attachByName(selection)
            assertTrue(result.attached.isEmpty())
            assertEquals(setOf(a.id, b.id), result.failed.map { it.first.id }.toSet())
            assertTrue(result.failed.all { it.second.problem == VideoProblem.AMBIGUOUS })
        }
        val mixed = repository.attachByName(listOf(ja, en, named("02.srt", "次")))
        assertEquals(other.id, mixed.attached.single().id)
        assertEquals(listOf("Eat"), repository.list().single { it.id == a.id }.notes())
        assertNull(repository.list().single { it.id == b.id }.source)
        assertEquals(listOf("Drink"), repository.attach(b.id, ja.second, en.second).notes())
    }

    @Test fun oneUnreadableSubtitleFileDoesNotKeepTheOthersFromTheirVideos() = runBlocking {
        val first = repository.add(video, null, null)
        val second = repository.add(FilePick("Show-e10.mkv", "other"), null, null)
        val broken = object : VideoPick by FilePick("Show-e1.srt", srt("食べる")) {
            override fun open(signal: CancellationSignal): InputStream = throw IOException("The provider is gone")
        }
        val result = repository.attachByName(listOf("Show-e1.srt" to broken, "Show-e10.srt" to FilePick("Show-e10.srt", srt("飲む"))))
        assertEquals(second.id, result.attached.single().id)
        assertEquals(first.id to VideoProblem.STORAGE, result.failed.single().let { (movie, reason) -> movie.id to reason.problem })
    }

    @Test fun subtitlesOpenedAloneNeverReplaceWhatAVideoShows() = runBlocking {
        val movie = repository.add(video, japanese("食べる", "飲む", "寝る"), FilePick("a.translated.srt", srt("Eat\nMy note", "Drink")))
        val other = repository.add(FilePick("Show-e10.mkv", "other"), null, null)
        val folder = File(root, movie.id)
        fun files() = folder.listFiles().orEmpty().associate { it.name to it.readText() }
        val before = files()
        suspend fun open(vararg picks: Pair<String, String>) = repository.attachByName(picks.map { (name, text) -> name to FilePick(name, text) })
        val whole = srt("食べる", "飲む", "寝る")
        val japanese = "Show-e1.ja.srt"
        val translated = "Show-e1.translated.srt"
        for (picks in listOf(
            listOf(japanese to srt("別の行")),
            listOf(japanese to srt("別の行"), translated to srt("Another line")),
            listOf(translated to srt("Eat", "Drink")),
            listOf(japanese to whole, translated to srt("Eat")),
        )) {
            val result = open(*picks.toTypedArray())
            assertTrue(result.attached.isEmpty())
            assertEquals(movie.id to VideoProblem.KEPT, result.failed.single().let { (video, reason) -> video.id to reason.problem })
            assertEquals(before, files())
        }
        // The same content is no replacement, and neither is a file that adds nothing.
        for (picks in listOf(listOf(japanese to "\uFEFF$whole"), listOf(translated to srt("Eat\nMy note")))) {
            assertEquals(movie.id, open(*picks.toTypedArray()).attached.single().id)
            assertEquals(before, files())
        }
        // One video that keeps its subtitles does not stop the others.
        val mixed = open(japanese to srt("別の行"), "Show-e10.ja.srt" to srt("猫"))
        assertEquals(listOf(other.id), mixed.attached.map { it.id })
        assertEquals(listOf(movie.id), mixed.failed.map { it.first.id })
        assertEquals(before, files())
        // Lines that have no translation yet can be added.
        val third = "3\n00:00:03,000 --> 00:00:03,900\nSleep\n"
        assertEquals(listOf("Eat\nMy note", "Drink", "Sleep"), open(translated to third).attached.single().notes())
    }

    /** Two lines are on screen together and the file is out of order, so "2" can mean either of them. */
    @Test fun firstImportRefusesATranslationThatFitsTwoLines() = runBlocking {
        fun cue(number: Int, start: Int, end: Int, text: String) = "$number\n00:00:0$start,000 --> 00:00:0$end,000\n$text\n"
        val source = FilePick("lesson.ja.srt", listOf(cue(1, 5, 6, "後"), cue(2, 1, 4, "甲"), cue(3, 1, 4, "乙")).joinToString("\n"))
        val failure = runCatching {
            repository.add(video, source, FilePick("lesson.translated.srt", cue(2, 1, 4, "First")))
        }.exceptionOrNull() as? VideoException
        assertEquals(VideoProblem.TRANSLATION, failure?.problem)
        assertTrue(repository.list().isEmpty())

        val whole = listOf(cue(1, 5, 6, "Later"), cue(2, 1, 4, "First"), cue(3, 1, 4, "Second")).joinToString("\n")
        val movie = repository.add(video, source, FilePick("lesson.translated.srt", whole))
        assertEquals(listOf("First", "Second", "Later"), movie.notes())
    }

    @Test fun replacedTrackKeepsItsTranslationAndNotesUntilTheVideoIsRemoved() = runBlocking {
        val movie = repository.add(video, japanese("食べる", "飲む"), translated("Eat\nMy note", "Drink"))
        val revised = repository.attach(movie.id, japanese("食べる。", "飲む"), null)
        assertNull(revised.translation)
        assertEquals("食べる。", VideoSubtitles.read(revised.source!!).first().text)
        // Study the revised track too, then go back and forth across a restart.
        repository.attach(movie.id, null, translated("Eat.", "Drink."))
        val again = VideoRepository(root)
        assertEquals(listOf("Eat\nMy note", "Drink"), again.attach(movie.id, japanese("食べる", "飲む"), null).notes())
        assertEquals(listOf("Eat.", "Drink."), again.attach(movie.id, japanese("食べる。", "飲む"), null).notes())
        // Opening the same video with a different track is a replacement as well.
        assertNull(again.add(video, japanese("別の字幕"), null).translation)
        assertEquals(listOf("Eat\nMy note", "Drink"), again.add(video, japanese("食べる", "飲む"), null).notes())
        assertEquals(again.list().single().notes(), listOf("Eat\nMy note", "Drink"))
        again.remove(movie.id)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun returningToAnEarlierTrackMergesASelectedTranslationIntoItsNotes() = runBlocking {
        val movie = repository.add(video, japanese("食べる", "飲む"), translated("Eat\nMy note", "Drink"))
        repository.attach(movie.id, japanese("食べる", "飲む", end = "800"), null)
        val partial = FilePick("fix.srt", "2\n00:00:02,000 --> 00:00:02,900\nTo drink\n")
        val merged = repository.add(video, japanese("食べる", "飲む"), partial)
        assertEquals(listOf("Eat\nMy note", "To drink"), merged.notes())
        repository.attach(movie.id, japanese("食べる", "飲む", end = "800"), null)
        assertEquals(merged.notes(), repository.attach(movie.id, japanese("食べる", "飲む"), null).notes())
    }

    @Test fun rejectedReplacementChangesNothing() = runBlocking {
        val movie = repository.add(video, japanese("食べる"), translated("Eat"))
        val failure = runCatching { repository.attach(movie.id, japanese("飲む"), translated("Drink", end = "800")) }
        assertEquals(VideoProblem.TRANSLATION, (failure.exceptionOrNull() as VideoException).problem)
        assertEquals(movie, repository.list().single())
        assertEquals(listOf("Eat"), repository.list().single().notes())
    }

    @Test fun indexesFromEarlierReleasesLoadAndTheirFormatIsUnchanged() = runBlocking {
        val movie = repository.add(video, japanese("食べる"), translated("Eat"))
        val index = File(movie.file.parentFile, "movie.json")
        val files = """"media":"${movie.file.name}","source":"${movie.source!!.name}","translation":"${movie.translation!!.name}""""
        for (text in listOf(
            """{"title":"Show-e1",$files,"positionMs":900,"durationMs":3000,"delayMs":-50,"added":5}""", // 1.2.0
            """{"title":"Show-e1",$files,"positionMs":900,"durationMs":3000,"delayMs":-50,"added":5,"show":"Show","season":1,""" +
                """"episode":1,"stamp":{"at":7,"account":"a","pending":true}}""", // 1.2.5
        )) {
            index.writeText(text)
            val loaded = repository.list().single()
            assertEquals(listOf(900L, 3000L, -50L), listOf(loaded.positionMs, loaded.durationMs, loaded.delayMs))
            assertEquals(listOf("Eat"), loaded.notes())
        }
        // Earlier releases drop index fields they do not know, so kept notes are listed elsewhere.
        repository.attach(movie.id, japanese("別の字幕"), null)
        val known = setOf("title", "media", "source", "translation", "positionMs", "durationMs", "delayMs", "added",
            "show", "season", "episode", "stamp")
        val keys = (kotlinx.serialization.json.Json.parseToJsonElement(index.readText()) as Map<*, *>).keys
        assertTrue(known.containsAll(keys))
    }

    /** Opening an episode from the Files app again copied all of it once more. */
    @Test fun aVideoAlreadyInTheLibraryIsNotCopiedAgain() = runBlocking {
        val bytes = ByteArray(3_500_000) { (it * 31 / 7).toByte() }
        var copies = 0
        var samples = 0
        fun pick(name: String, content: ByteArray = bytes) = object : VideoPick {
            private val file = temp.newFile().apply { writeBytes(content) }
            override fun describe(signal: CancellationSignal) = name to file.length()
            override fun open(signal: CancellationSignal): InputStream { copies++; return file.inputStream() }
            override fun movieId(signal: CancellationSignal): String {
                samples++
                return file.inputStream().use { VideoFormats.movieId(it.channel) }
            }
        }
        val movie = repository.add(pick("Show-e1.mkv"), null, null)
        assertEquals("a new file is opened only once", 0, samples)
        assertEquals("the name kept by the copy is the name found in place", VideoFormats.movieId(movie.file), movie.id)
        repository.save(movie.id, 900, 3_000, 0)
        assertEquals(1, copies)

        val again = repository.add(pick("Another name.mkv"), null, null)
        assertEquals(movie.id to 900L, again.id to again.positionMs)
        assertEquals(1, copies)
        // Subtitles opened with it are still attached.
        assertEquals("字幕", VideoSubtitles.read(checkNotNull(repository.add(pick("Show-e1.mkv"), japanese("字幕"), null).source)).single().text)
        assertEquals(1, copies)

        // The same name and size are not enough: one sampled byte differs.
        val other = repository.add(pick("Show-e1.mkv", bytes.copyOf().also { it[0]++ }), null, null)
        assertTrue(other.id != movie.id)
        assertEquals(2, copies)
        // A copy whose media is gone is imported again, and one that was removed as well.
        assertTrue(movie.file.delete())
        assertTrue(repository.add(pick("Show-e1.mkv"), null, null).file.isFile)
        assertEquals(3, copies)
        repository.remove(movie.id)
        repository.add(pick("Show-e1.mkv"), null, null)
        assertEquals(4, copies)
    }

    @Test fun stalledProviderNeitherLocksTheLibraryNorOutlivesCancel() = runBlocking {
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stalled = object : VideoPick by video {
            override fun open(signal: CancellationSignal): InputStream {
                opened.countDown()
                release.await() // Ignores the signal, like some providers.
                return video.open(signal)
            }
        }
        try {
            val importing = launch(Dispatchers.Default) { repository.add(stalled, japanese("食べる"), null) }
            opened.await()
            val stage = root.listFiles()!!.single()
            withTimeout(5_000) {
                assertTrue(repository.list().isEmpty())
                assertEquals(1, stage.listFiles()!!.size) // Listing leaves the running import alone.
                importing.cancel()
                importing.join()
            }
            assertTrue(root.listFiles()!!.isEmpty())
        } finally {
            release.countDown()
        }
        assertTrue(repository.list().isEmpty())
        assertEquals("sample", repository.add(video, null, null).file.readText())
    }

    @Test fun twoImportsOfOneVideoPublishItOnce() = runBlocking {
        val first = async(Dispatchers.Default) { repository.add(video, japanese("食べる"), translated("Eat")) }
        val second = async(Dispatchers.Default) { repository.add(video, japanese("食べる"), translated("Eat")) }
        assertEquals(first.await().id, second.await().id)
        assertEquals(listOf("Eat"), repository.list().single().notes())
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun damagedVideoCanBeAddedAgainWithItsNotes() = runBlocking {
        val movie = repository.add(video, japanese("食べる"), translated("Eat\nMy note"))
        val index = File(movie.file.parentFile, "movie.json").apply { writeText("{") }
        val damaged = repository.list().single()
        assertEquals(movie.id, damaged.id)
        assertFalse(damaged.playable)
        repository.organize(movie.id, VideoSeries("Show")) // A catalogue refresh must not trip over it.
        repository.checkDownload(movie.id)

        val failure = runCatching { repository.add(video, null, translated("Drink")) }.exceptionOrNull()
        assertEquals(VideoProblem.SOURCE, (failure as VideoException).problem)
        assertEquals("sample", movie.file.readText())
        assertTrue(movie.translation!!.readText().contains("My note"))
        assertEquals("{", index.readText())

        val restored = repository.add(video, japanese("食べる"), null)
        assertEquals("Show-e1", restored.title)
        assertEquals("sample", restored.file.readText())
        assertEquals(listOf("Eat\nMy note"), restored.notes())
        assertEquals(restored, repository.list().single())
        assertFalse(movie.file.exists())
    }

    @Test fun damagedVideoCanBeDownloadedAgainOrRemoved() = runBlocking {
        val movie = install()
        movie.translation!!.writeText(movie.translation.readText().replace("Japanese", "My note"))
        File(movie.file.parentFile, "movie.json").delete()
        val restored = install()
        assertEquals("Lesson", restored.title)
        assertEquals(listOf("My note"), restored.notes())
        assertEquals(restored, repository.list().single())
        File(restored.file.parentFile, "movie.json").writeText("null")
        repository.remove(movie.id)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun watchedVideoCanBeRemovedFromFullStorageWithoutLosingItsPlace() = runBlocking {
        val movie = install()
        repository.save(movie.id, 1690, 3500, -80, changedAtMs = 1234)
        val full = VideoRepository(root) { file, text ->
            if (movie.file.exists()) throw IOException("No space left on device")
            writeSidecarAtomically(file, text)
        }
        full.remove(movie.id)
        assertTrue(repository.list().isEmpty())
        assertFalse(movie.file.exists())
        val restored = install()
        assertTrue(restored.installedAtMs >= movie.installedAtMs)
        assertEquals(movie.copy(positionMs = 1690, durationMs = 3500, delayMs = -80, watchedAtMs = 1234,
            installedAtMs = restored.installedAtMs), restored)
    }

    @Test fun restoresWholeBundleAndProgressAcrossReopensAndRemovesAllThreeFiles() = runBlocking {
        val movie = install()
        assertEquals("sample", movie.file.readText())
        val source = checkNotNull(movie.source)
        assertEquals("Japanese", VideoSubtitles.read(source, movie.translation).single().translation)
        repository.save(movie.id, 1690, 3500, -80, changedAtMs = 1234)
        val reopened = VideoRepository(root)
        assertEquals(
            movie.copy(positionMs = 1690, durationMs = 3500, delayMs = -80, watchedAtMs = 1234),
            reopened.list().single(),
        )
        reopened.remove(movie.id)
        repository.save(movie.id, 3400, 3500, 0)
        assertTrue(repository.list().isEmpty())
        assertFalse(movie.file.exists())
        assertFalse(source.exists())
        assertFalse(movie.translation!!.exists())
    }

    @Test fun storedVideosCountTheMediaAndSubtitlesThatStayBehind() = runBlocking {
        assertEquals(null, repository.storedVideos())
        val movies = listOf(install(), install("another episode"))
        val files = movies.flatMap { listOfNotNull(it.file, it.source, it.translation) }
        assertEquals(StoredVideos(2, files.sumOf { it.length() }), repository.storedVideos())
        movies.forEach { repository.remove(it.id) }
        assertEquals("Kept positions are not videos", null, repository.storedVideos())
    }

    @Test fun removedMoviesRestoreOnlyTheirOwnProgressAfterReinstall() = runBlocking {
        val movie = install()
        repository.save(movie.id, 1690, 3500, -80, changedAtMs = 1234)
        repository.remove(movie.id)
        repository.save(movie.id, 0, 0, 0) // A late player callback cannot erase a bookmark.
        val other = install("different episode")
        assertEquals(0L, other.positionMs)
        assertTrue(runCatching { install(shift = true) }.isFailure)
        val restored = install()
        assertTrue(restored.installedAtMs >= movie.installedAtMs)
        assertEquals(movie.copy(positionMs = 1690, durationMs = 3500, delayMs = -80, watchedAtMs = 1234,
            installedAtMs = restored.installedAtMs), restored)
        assertEquals(restored, VideoRepository(root).list().single { it.id == movie.id })
    }

    @Test fun catalogueExcludesLocalIdsAndRechecksASelectionBeforeTransfer() = runBlocking {
        val first = install()
        val second = install("other movie")
        fun item(movie: VideoMovie) = CloudVideo(movie.id, movie.title, movie.file.length(),
            "mp4", movie.id, movie.id, movie.id)
        val remote = listOf(item(first), item(second))
        assertTrue(repository.availableDownloads(remote).isEmpty())
        repository.remove(first.id)
        assertEquals(listOf(remote.first()), repository.availableDownloads(remote))
        repository.checkDownload(first.id)
        install() // A different import completed while the catalogue was visible.
        val stale = runCatching { repository.checkDownload(first.id) }.exceptionOrNull()
        assertEquals(VideoProblem.DUPLICATE, (stale as VideoException).problem)
    }

    @Test fun missingMovieCanBeDownloadedAgainWithoutLosingLocalNotesOrProgress() = runBlocking {
        val movie = install()
        repository.save(movie.id, 1420, 3500, -75)
        val notes = checkNotNull(movie.translation)
        notes.writeText(notes.readText().replace("Japanese", "My notes"))
        val item = CloudVideo(movie.id, movie.title, movie.file.length(), "mp4", movie.id, movie.id, movie.id)
        assertTrue(movie.file.delete())
        assertEquals(listOf(item), repository.availableDownloads(listOf(item)))
        repository.checkDownload(movie.id)
        assertTrue(runCatching { install(shift = true) }.isFailure)
        assertTrue(notes.readText().contains("My notes"))
        assertFalse(movie.file.exists())
        val restored = install()
        assertEquals("sample", restored.file.readText())
        assertEquals(1420L, restored.positionMs)
        assertEquals(-75L, restored.delayMs)
        assertEquals(notes, restored.translation)
        assertEquals("My notes", VideoSubtitles.read(restored.source!!, restored.translation).single().translation)
        assertEquals(restored, repository.list().single())
        assertTrue(repository.availableDownloads(listOf(item)).isEmpty())
    }

    @Test fun equivalentJapaneseTrackKeepsNotesButChangedTextOrTimingDoesNotMatch() = runBlocking {
        val original = checkNotNull(install().source)
        val selected = temp.newFile("matching.srt")
        selected.writeText("\uFEFF" + original.readText().replace("\n", "\r\n"))
        assertTrue(repository.sameTrack(original, selected))
        selected.writeText(original.readText().replace("日本語", "英語"))
        assertFalse(repository.sameTrack(original, selected))
        selected.writeText(original.readText().replace("02,000", "02,001"))
        assertFalse(repository.sameTrack(original, selected))
    }

    @Test fun adoptsDownloadedMovieByRenameWithNoSecondVideoCopy() = runBlocking {
        val media = temp.newFile("episode.mkv").apply { writeText("movie data") }
        val subtitle = temp.newFile("source.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\n猫") }
        val translated = temp.newFile("translated.srt").apply { writeText(subtitle.readText().replace("猫", "Cat")) }
        fun fileKey(file: File) = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()
        val before = fileKey(media)
        val installed = repository.adopt("Episode", media, subtitle, translated)
        assertFalse(media.exists())
        assertEquals(before, fileKey(installed.file))
        assertEquals("movie data", installed.file.readText())
    }

    @Test fun badTranslationPublishesNothingAndDuplicateCannotOverwriteLocalProgress() = runBlocking {
        val mismatch = runCatching { install(shift = true) }.exceptionOrNull()
        assertEquals(VideoProblem.TRANSLATION, (mismatch as VideoException).problem)
        assertTrue(root.listFiles()!!.isEmpty())
        val movie = install()
        repository.save(movie.id, 3400, 3500, 123)
        val duplicate = runCatching { install() }.exceptionOrNull()
        assertEquals(VideoProblem.DUPLICATE, (duplicate as VideoException).problem)
        assertEquals(3400L, repository.list().single().positionMs)
        assertEquals("sample", movie.file.readText())
    }

    @Test fun interruptedAndInvalidEntriesNeverHideOrRemoveHealthyMovies() = runBlocking {
        val first = install()
        val other = install("movie two")
        val invalid = File(root, first.id).resolve("movie.json").apply { writeText("{") }
        val staging = File(root, ".staging-interrupted").apply { mkdir() }
        val listed = repository.list()
        assertEquals(setOf(first.id, other.id), listed.map { it.id }.toSet())
        assertEquals(listOf(other), listed.filter { it.playable })
        assertFalse(staging.exists())
        assertTrue(invalid.exists())
        assertTrue(first.file.exists())
        assertTrue(runCatching { repository.remove("../") }.isFailure)
        assertTrue(other.file.exists())
    }
}
