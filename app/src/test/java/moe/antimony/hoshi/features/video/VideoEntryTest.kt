package moe.antimony.hoshi.features.video

import java.io.File
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What an upload tells the other devices about a video. */
class VideoEntryTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = ContentAddressedKv()
    private val store by lazy { VideoBookSyncStore(server, temp.newFolder("cache")) }

    private fun movie(title: String): VideoMovie {
        val dir = temp.newFolder()
        val text = "1\n00:00:00,000 --> 00:00:02,000\n"
        val file = File(dir, "movie.mkv").apply { writeText(title) }
        return VideoMovie(VideoFormats.movieId(file), title, file, File(dir, "a.srt").apply { writeText(text + "食べる\n") },
            File(dir, "b.srt").apply { writeText(text + "Eat\n") })
    }

    @Test fun movingAVideoOutOfItsShowReachesTheCopyOnAnotherDevice() = runBlocking {
        val movie = movie("Your Name")
        store.upload(movie.copy(series = VideoSeries("Shinkai", null, 1))) {}
        val other = VideoRepository(temp.newFolder())
        var item = store.list().single()
        store.download(item, {}) { video, source, translation -> other.adopt(item.title, video, source, translation, item.series) }
        assertEquals("Shinkai", other.list().single().series?.show)

        store.upload(movie.copy(series = null)) {}
        item = store.list().single()
        assertEquals("", item.show)
        assertNull(item.series)
        other.organize(item.id, item.series)
        assertNull(other.list().single().series)
    }

    @Test fun anUploadThatNobodyDecidedOnIsReadBesideTheNextOne() = runBlocking {
        store.upload(movie("Harbour 5"), decided = false) {}
        val first = store.list().single()
        assertNull(first.show)
        assertNull(first.series)
        store.upload(movie("Harbour 6"), decided = false) {}
        assertEquals(listOf(5, 6), store.list().map { it.series?.takeIf { series -> series.show == "Harbour" }?.episode })
    }

    @Test fun fileNamesWithInvisibleCharactersCanBeUploaded() = runBlocking {
        for ((name, title) in mapOf(
            "家族👨‍👩‍👧 1話" to "家族👨👩👧 1話",
            "Lesson​ 2" to "Lesson 2",
            "soft­hyphen" to "softhyphen",
            "‎" to "mkv",
        )) {
            val movie = movie(name)
            store.upload(movie) {}
            assertEquals(title, checkNotNull(store.fetch(movie.id)).title)
        }
    }
}
