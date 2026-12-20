package moe.antimony.hoshi.features.video

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun restoresWholeBundleAndProgressAcrossReopensAndRemovesAllThreeFiles() = runBlocking {
        val movie = install()
        assertEquals("sample", movie.file.readText())
        val source = checkNotNull(movie.source)
        assertEquals("Japanese", VideoSubtitles.read(source, movie.translation).single().translation)
        repository.save(movie.id, 1690, 3500, -80)
        val reopened = VideoRepository(root)
        assertEquals(
            movie.copy(positionMs = 1690, durationMs = 3500, delayMs = -80),
            reopened.list().single(),
        )
        reopened.remove(movie.id)
        repository.save(movie.id, 3400, 3500, 0)
        assertTrue(repository.list().isEmpty())
        assertFalse(movie.file.exists())
        assertFalse(source.exists())
        assertFalse(movie.translation!!.exists())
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
        assertEquals(listOf(other), repository.list())
        assertFalse(staging.exists())
        assertTrue(invalid.exists())
        assertTrue(first.file.exists())
        assertTrue(runCatching { repository.remove("../") }.isFailure)
        assertTrue(other.file.exists())
    }
}
