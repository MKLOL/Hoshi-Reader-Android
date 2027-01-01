package moe.antimony.hoshi.features.video

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.features.sync.http.HttpSyncKvList
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoLibraryInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun softwareOnlyContainerHasARealLengthBeforePlayback() = runBlocking<Unit> {
        val file = File.createTempFile("video-library-", ".wmv", context.cacheDir)
        try {
            instrumentation.context.assets.open("video/wide.wmv").use { file.outputStream().use(it::copyTo) }
            val movie = VideoMovie(VideoFormats.movieId(file), "Wide", file)
            val length = videoLibraryDuration(context, movie)
            assertTrue("Expected the six-second WMV fixture, got $length ms", length != null && length in 5_800L..6_300L)
        } finally {
            file.delete()
        }
    }

    @Test fun documentLinkChecksTheActualMovieWithoutCopyingItOrFollowingASwappedFile() = runBlocking<Unit> {
        val area = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        val root = Files.createTempDirectory(area.toPath(), "test-drive-").toFile()
        try {
            val movie = File(root, "external.mkv")
            instrumentation.context.assets.open("video/dub.mkv").use { movie.outputStream().use(it::copyTo) }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", movie)
            val library = VideoRepository(File(root, "library"))
            val drive = VideoDrive(context, library)
            val linked = drive.link(uri)
            assertEquals(VideoFormats.movieId(movie), linked.id)
            assertEquals(uri, linked.playbackUri())
            assertFalse(linked.file.exists())
            assertTrue(drive.verify(library.list().single()))
            val local = videoLibraryDuration(context, linked.copy(externalUri = null, file = movie))
            assertTrue(local != null && local > 0L)
            val sync = VideoProgressSync(library) { null }
            assertTrue(sync.setWatched(linked, true, null, this) { videoLibraryDuration(context, linked) })
            val marked = library.list().single()
            assertEquals(local, marked.positionMs)
            assertEquals(marked.durationMs, marked.positionMs)
            assertTrue(marked.isWatched)
            assertFalse(marked.file.exists())
            movie.writeText("different episode")
            assertFalse(drive.verify(linked))
            val problem = runCatching { drive.link(uri, reconnectId = linked.id) }.exceptionOrNull()
            assertTrue(problem is VideoDriveUnavailable && problem.changed)
            library.remove(linked.id)
            assertEquals("different episode", movie.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    private class Covers : HttpSyncKvTransport {
        override val cacheIdentity = "test-artwork"
        val requests = mutableListOf<String>()
        lateinit var cover: HttpSyncKvFetched
        lateinit var meta: HttpSyncKvKeyMeta
        override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse {
            requests += "put " + key
            val etag = "sha256:" + MessageDigest.getInstance("SHA-256").digest(body).toHexString()
            cover = HttpSyncKvFetched(body, contentType, "", etag)
            meta = HttpSyncKvKeyMeta(key, "", etag, body.size.toLong(), contentType)
            return HttpSyncKvWriteResponse(key, "", etag, meta.size, contentType)
        }
        override suspend fun get(key: String): HttpSyncKvFetched {
            requests += "get " + key
            return cover
        }
        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
            requests += "list " + prefix
            return HttpSyncKvList(listOf(meta), false)
        }
        override suspend fun delete(key: String) = error("Removing a private cover must never delete shared art")
    }

    @Test fun privateArtworkPersistsAndPublishesOnlySanitizedPixelsToTheSelectedAccount() = runBlocking<Unit> {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "test-artwork-").toFile()
        try {
            val app = object : ContextWrapper(context) {
                override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(root, "private").apply { mkdirs() }
            }
            val server = Covers()
            fun session() = VideoShowArtwork(app) { server }.apply { switchAccount(server.cacheIdentity) }
            val key = videoArtworkKey("CAFÉ")
            val file = File(root, "original.png")
            val pixels = Bitmap.createBitmap(800, 1600, Bitmap.Config.ARGB_8888)
            file.outputStream().use { pixels.compress(Bitmap.CompressFormat.PNG, 90, it) }
            session().choose("CAFÉ", Uri.fromFile(file))
            file.delete()
            val art = session()
            assertTrue(art.hasLocal("café"))
            assertEquals(256, art.cover("café", art.state.value).first().height)
            assertTrue(server.requests.isEmpty())
            art.upload("CAFÉ", server.cacheIdentity)
            assertEquals(listOf("put " + key), server.requests)
            assertEquals("image/jpeg", server.cover.contentType)
            val bytes = server.cover.body
            assertEquals(768, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).height)
            art.remove("CAFÉ")
            assertFalse(art.hasLocal("café"))
            assertEquals(1, art.cover("café", art.state.value).toList().size)
            assertEquals(1, server.requests.size)
            app.cacheDir.deleteRecursively()
            val other = session()
            other.refresh()
            assertTrue(other.cover("private show", other.state.value).toList().isEmpty())
            assertEquals(256, other.cover("café", other.state.value).first().height)
            assertEquals(listOf("put " + key, "list videos/v1/artwork/", "get " + key), server.requests)
            other.switchAccount("different")
            assertTrue(other.cover("café", other.state.value).toList().isEmpty())
            assertTrue(runCatching { other.upload("café", server.cacheIdentity) }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }
}
