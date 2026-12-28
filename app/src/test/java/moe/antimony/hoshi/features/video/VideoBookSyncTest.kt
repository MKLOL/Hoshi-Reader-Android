package moe.antimony.hoshi.features.video

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncException
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFileFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvList
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.sui.booksync.HttpSyncKvStorage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoBookSyncTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = ContentAddressedKv()
    private val cache by lazy { temp.newFolder("cache") }
    private val store by lazy { VideoBookSyncStore(server, cache) }
    private val movie by lazy {
        VideoMovie(
            ID, "食べる", temp.newFile("lesson.mkv").apply { writeText("movie") },
            temp.newFile("lesson.ja.srt").apply { writeText(JAPANESE) },
            temp.newFile("lesson.translated.srt").apply { writeText(TRANSLATED) },
        )
    }

    /** One key per page, with the server's account totals only on page one. */
    private fun limited(storage: HttpSyncKvStorage) = VideoBookSyncStore(object : HttpSyncKvTransport by server {
        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
            assertEquals("videos/v1/files/$ID/", prefix)
            val remaining = server.list(prefix, since, cursor, limit).keys.filter { cursor == null || it.key > cursor }
            return HttpSyncKvList(
                keys = remaining.take(1),
                truncated = remaining.size > 1,
                nextCursor = remaining.firstOrNull()?.key?.takeIf { remaining.size > 1 },
                storage = storage.takeIf { cursor == null },
            )
        }
    }, cache)

    @Test fun listingWithNoQuotaIsCompatibleButMalformedAccountTotalsFailClosed() {
        fun decode(storage: String) = Json.decodeFromString(HttpSyncKvList.serializer(),
            """{"keys":[],"truncated":false$storage}""").storage
        assertEquals(null, decode(""))
        val fields = ""","storage":{"usedBytes":500,"limitBytes":1024,"usedFiles":4,"limitFiles":5}"""
        assertEquals(HttpSyncKvStorage(500, 1024, 4, 5), decode(fields))
        for (bad in listOf(
            fields.replace("500", "-1"), fields.replace("1024", "-1"),
            fields.replace(":4,", ":-1,"), fields.replace(":5}", ":-1}"),
            fields.replace("usedFiles", "missing"), fields.replace("}", ""","entryBytes":-1}"""),
        )) assertTrue(runCatching { decode(bad) }.isFailure)
    }

    @Test fun rejectsTheWholeUploadBeforeAnyPutIncludingBothSubtitlesAndTheExactEntry() = runBlocking {
        store.upload(movie) {}
        val bytes = server.listing().sumOf { it.size }
        server.keys().forEach { server.delete(it) }
        server.resetCounts()
        for (quota in listOf(
            HttpSyncKvStorage(0, movie.file.length() - 1, 0, 4),
            HttpSyncKvStorage(100, 100 + bytes - 1, 1, 5),
            HttpSyncKvStorage(0, bytes, 0, 3),
            HttpSyncKvStorage(Long.MAX_VALUE, Long.MAX_VALUE, 1, 5),
        )) {
            val error = runCatching { limited(quota).upload(movie) {} }.exceptionOrNull()
            assertTrue(error is VideoUploadQuotaExceeded)
            assertEquals(0, server.puts)
            assertTrue(cache.listFiles()!!.isEmpty())
        }
        limited(HttpSyncKvStorage(100, 100 + bytes, 1, 5)).upload(movie) {}
        assertEquals(4, server.puts)
        assertEquals(KEY, server.putKeys.last())
    }

    @Test fun resumedPartsAndReplacedIndexGetCreditWithoutSpendingFutureSavings() = runBlocking {
        store.upload(movie) {}
        val entryBytes = server.body(KEY).size.toLong()
        val total = server.listing().sumOf { it.size }
        server.delete(KEY)
        server.resetCounts()
        val missing = HttpSyncKvStorage(total - entryBytes, total, 3, 4)
        val failure = runCatching { limited(missing.copy(limitBytes = total - 1)).upload(movie) {} }.exceptionOrNull()
        assertTrue(failure is VideoUploadQuotaExceeded)
        assertEquals(0, server.puts)
        limited(missing).upload(movie) {}
        assertEquals(listOf(KEY), server.putKeys)
        val full = HttpSyncKvStorage(total, total, 4, 4, entryBytes)
        limited(full).upload(movie) {}
        val old = server.body(KEY)
        server.resetCounts()
        val longer = movie.copy(title = movie.title + "!")
        assertTrue(runCatching { limited(full).upload(longer) {} }.exceptionOrNull() is VideoUploadQuotaExceeded)
        // Shrinking the index at publication cannot pay for an earlier PUT.
        movie.translation!!.writeText(TRANSLATED.replace("Eat", "To eat"))
        val short = movie.copy(title = "A")
        val newSubtitleBytes = movie.translation!!.length()
        val almost = full.copy(limitFiles = 5, limitBytes = total + newSubtitleBytes - 1)
        assertTrue(runCatching { limited(almost).upload(short) {} }.exceptionOrNull() is VideoUploadQuotaExceeded)
        assertArrayEquals(old, server.body(KEY))
        assertEquals(0, server.puts)
        limited(almost.copy(limitBytes = total + newSubtitleBytes)).upload(short) {}
        assertFalse(old.contentEquals(server.body(KEY)))
    }

    @Test fun inconsistentListingCannotClaimAnUnownedPartAsReplacementCredit() = runBlocking {
        server.put("videos/v1/files/$ID/$VIDEO/0.part", "application/octet-stream", "movie".encodeToByteArray())
        server.resetCounts()
        for (quota in listOf(
            HttpSyncKvStorage(4, 2048, 1, 10),
            HttpSyncKvStorage(5, 2048, 0, 10),
            HttpSyncKvStorage(5, 2048, 1, 10, entryBytes = 0),
        )) {
            val error = runCatching { limited(quota).upload(movie) {} }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(0, server.puts)
        }
    }

    @Test fun firstTransferCleansOnlyAbandonedVideoFilesAndPreservesConcurrentStores() = runBlocking {
        val stale = Files.createTempDirectory(cache.toPath(), "video-transfer-").toFile()
        for (name in listOf("episode.mkv", "segment", "segment.resume", "source.ja.srt", "translation.translated.srt")) {
            File(stale, name).writeText("partial")
        }
        val other = temp.newFolder("outside")
        val original = File(other, "episode.mkv").apply { writeText("original") }
        Files.createSymbolicLink(File(cache, "video-transfer-123").toPath(), other.toPath())
        val mixed = File(cache, "video-transfer-456").apply { mkdir() }
        val keep = File(mixed, "notes.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(mixed, "segment").toPath(), original.toPath())
        store.upload(movie) {}
        assertFalse(stale.exists())
        assertEquals("original", original.readText())
        assertEquals("keep", keep.readText())
        assertTrue(Files.isSymbolicLink(File(mixed, "segment").toPath()))
        store.download(store.list().single(), {}) { video, source, translation ->
            VideoBookSyncStore(server, cache).upload(movie) {}
            assertEquals("movie", video.readText())
            assertEquals(JAPANESE, source.readText())
            assertEquals(TRANSLATED, translation.readText())
        }
    }

    @Test fun catalogueUsesIosKeysAndOnlyDownloadsMetadata() = runBlocking {
        val progress = mutableListOf<Float>()
        store.upload(movie) { progress += it }
        assertEquals(
            listOf(
                "videos/v1/files/$ID/$VIDEO/0.part",
                "videos/v1/files/$ID/$SOURCE/source.ja.srt",
                "videos/v1/files/$ID/$TRANSLATION/translation.translated.srt",
                KEY,
            ),
            server.putKeys,
        )
        // An upload always says where the video belongs. An empty name means standalone, as on iOS.
        assertEquals(Json.parseToJsonElement(ENTRY.dropLast(1) + ""","show":""}"""),
            Json.parseToJsonElement(server.body(KEY).decodeToString()))
        assertEquals(1f, progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(0, server.gets)
        val item = store.list().single()
        assertEquals(1, server.gets)
        assertEquals(ID, item.id)
        assertEquals("食べる", item.title)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun acceptsIosRecordAndRestoresAllThreeFilesTogether() = runBlocking {
        server.put(KEY, "application/json", ENTRY.encodeToByteArray())
        server.put("videos/v1/files/$ID/$SOURCE/source.ja.srt", "application/x-subrip", JAPANESE.encodeToByteArray())
        server.put("videos/v1/files/$ID/$TRANSLATION/translation.translated.srt", "application/x-subrip", TRANSLATED.encodeToByteArray())
        server.put("videos/v1/files/$ID/$VIDEO/0.part", "application/octet-stream", "movie".encodeToByteArray())
        val progress = mutableListOf<Float>()
        val installed = store.download(store.list().single(), { progress += it }) { video, source, translation ->
            assertEquals("mkv", video.extension)
            assertEquals("movie", video.readText())
            assertEquals(JAPANESE, source.readText())
            assertEquals(TRANSLATED, translation.readText())
            true
        }
        assertTrue(installed)
        assertEquals(1f, progress.last())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun uploadAndInstallPreserveTheChosenShowAcrossRestartsWithoutRenamingTheVideo() = runBlocking {
        val series = VideoSeries("フリーレン", 1, 13)
        store.upload(movie.copy(series = series)) {}
        val entry = store.list().single()
        assertEquals(series, entry.series)
        val root = temp.newFolder("local")
        val installed = store.download(entry, {}) { file, source, translation ->
            VideoRepository(root).adopt(entry.title, file, source, translation, entry.series)
        }
        assertEquals(ID, installed.id)
        assertEquals(series, VideoRepository(root).list().single().series)
        VideoRepository(root).organize(ID, null)
        assertEquals(null, VideoRepository(root).list().single().series)
        assertEquals("movie", installed.file.readText())
    }

    @Test fun parallelDownloadsLeaveRoomForEachOther() = runBlocking {
        store.upload(movie) {}
        val item = store.list().single()
        // Each needs room for its five bytes twice: the part being received and the whole file.
        val space = VideoTransferSpace { 15 }
        val second = VideoBookSyncStore(server, cache, space = space)
        var problem: VideoProblem? = null
        val busy = object : HttpSyncKvTransport by server {
            override suspend fun downloadToFile(
                key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?,
            ): HttpSyncKvFileFetched? {
                if (key.endsWith(".part")) problem = (runCatching { second.download(item, {}) { _, _, _ -> } }
                    .exceptionOrNull() as? VideoException)?.problem
                return server.downloadToFile(key, targetFile, onByteProgress)
            }
        }
        VideoBookSyncStore(busy, cache, space = space).download(item, {}) { video, _, _ ->
            assertEquals("movie", video.readText())
        }
        assertEquals(VideoProblem.STORAGE, problem)
        // The finished transfer no longer holds a reservation.
        assertEquals(5L, second.download(item, {}) { video, _, _ -> video.length() })
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun diskThatFillsUpDuringADownloadIsNotReportedAsAConnectionProblem() = runBlocking {
        store.upload(movie) {}
        val item = store.list().single()
        var free = 100L
        val space = VideoTransferSpace { free }
        val offline = object : HttpSyncKvTransport by server {
            override suspend fun downloadToFile(
                key: String, targetFile: File, onByteProgress: ((Long, Long) -> Unit)?,
            ) = if (key.endsWith(".part")) throw HttpSyncException("write failed") else server.downloadToFile(key, targetFile, onByteProgress)
        }
        val transfer = VideoBookSyncStore(offline, cache, space = space)
        assertTrue(runCatching { transfer.download(item, {}) { _, _, _ -> } }.exceptionOrNull() is HttpSyncException)
        free = 100L
        val filling = VideoBookSyncStore(offline, cache, space = VideoTransferSpace { free.also { free = 0 } })
        val failure = runCatching { filling.download(item, {}) { _, _, _ -> } }.exceptionOrNull()
        assertEquals(VideoProblem.STORAGE, (failure as VideoException).problem)
    }

    @Test fun invalidIndexRecordsAreSkippedWithoutDereferencingTheirPaths() = runBlocking {
        server.put(KEY, "application/json", ENTRY.encodeToByteArray())
        val invalid = listOf(
            ENTRY, // id does not match the key
            ENTRY.replace("mkv", "../mkv"),
            ENTRY.replace(SOURCE, "not-a-hash"),
            ENTRY.replace("食べる", "unsafe\\u0000title"),
            ENTRY.replace("\"bytes\":5", "\"bytes\":-1"),
            "{",
            "x".repeat(16 * 1024 + 1),
        )
        invalid.forEachIndexed { index, body ->
            val id = index.toString().repeat(64)
            val json = if (index == 0) body else body.replace(ID, id)
            server.put(KEY.replace(ID, id), "application/json", json.encodeToByteArray())
        }
        server.put("videos/v1/index/unrelated", "text/plain", byteArrayOf(1))
        assertEquals(listOf(ID), store.list().map { it.id })
        assertEquals(invalid.size, server.gets)
    }

    @Test fun failureBeforePublishingKeepsThePreviousCopyAndRetryReusesThePart() = runBlocking {
        store.upload(movie) {}
        val old = server.body(KEY)
        server.resetCounts()
        movie.translation!!.writeText(TRANSLATED.replace("Eat", "To eat"))
        server.failPuts = { it.endsWith(".translated.srt") }
        val failure = runCatching { store.upload(movie) {} }.exceptionOrNull()
        assertTrue(failure is HttpSyncException)
        assertArrayEquals(old, server.body(KEY))
        assertFalse(server.putKeys.any { it.endsWith(".part") || it == KEY })
        store.download(store.list().single(), {}) { _, _, translated -> assertEquals(TRANSLATED, translated.readText()) }
        server.failPuts = { false }
        store.upload(movie) {}
        assertFalse(server.putKeys.any { it.endsWith(".part") })
        assertFalse(old.contentEquals(server.body(KEY)))
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun invalidOrMissingSubtitleNeverWritesAnything() = runBlocking {
        val missing = runCatching { store.upload(movie.copy(translation = null)) {} }.exceptionOrNull()
        assertEquals(VideoProblem.TRANSLATION, (missing as VideoException).problem)
        movie.translation!!.writeText(TRANSLATED.replace("02,000", "02,001"))
        val shifted = runCatching { store.upload(movie) {} }.exceptionOrNull()
        assertEquals(VideoProblem.TRANSLATION, (shifted as VideoException).problem)
        assertEquals(0, server.puts)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun wrongRemoteHashesOrChangedAccountCannotInstall() = runBlocking {
        store.upload(movie) {}
        val item = store.list().single()
        for (key in listOf(item.translationKey, item.sourceKey, item.partKey(0))) {
            val original = server.body(key)
            server.put(key, "application/octet-stream", original.copyOf().apply { this[0] = 0 })
            val failure = runCatching {
                store.download(item, {}) { _, _, _ -> error("Corrupt payload installed") }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            server.put(key, "application/octet-stream", original)
        }
        val another = ContentAddressedKv(cacheIdentity = "other")
        val failure = runCatching {
            VideoBookSyncStore(another, cache).download(item, {}) { _, _, _ -> error("Wrong account") }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(0, another.gets)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun cancellationAfterVideoUploadCannotPublishTheEntry() = runBlocking {
        val failure = runCatching {
            coroutineScope {
                store.upload(movie) { if (it > 0.9f) cancel() }
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(KEY in server.keys())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun webVttRubyAndPartialTranslationRoundTripThroughSrt() = runBlocking {
        val source = File(temp.root, "lesson.vtt").apply {
            writeText("WEBVTT\n\n00:00.000 --> 00:01.000\n<ruby>食<rt>た</rt></ruby>べる\n\n00:01.000 --> 00:02.000\n飲む\n")
        }
        val translated = File(temp.root, "english.srt").apply {
            writeText("2\n00:00:01,000 --> 00:00:02,000\nDrink\n")
        }
        store.upload(movie.copy(source = source, translation = translated)) {}
        store.download(store.list().single(), {}) { _, japanese, english ->
            assertEquals("srt", japanese.extension)
            assertEquals(VideoSubtitles.read(source, translated), VideoSubtitles.read(japanese, english))
            assertEquals(translated.readText(), english.readText())
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun assLineWithABlankLineCanBeUploadedAndReadBack() = runBlocking {
        val source = File(temp.root, "lesson.ass").apply {
            writeText("[Events]\nFormat: Start, End, Text\nDialogue: 0:00:00.00,0:00:01.00,一行目\\N\\N三行目\nDialogue: 0:00:01.00,0:00:02.00,次\n")
        }
        val translated = File(temp.root, "english.srt").apply {
            writeText("1\n00:00:00,000 --> 00:00:01,000\nLines\n\n2\n00:00:01,000 --> 00:00:02,000\nNext\n")
        }
        store.upload(movie.copy(source = source, translation = translated)) {}
        store.download(store.list().single(), {}) { _, japanese, english ->
            assertEquals(listOf("一行目\n三行目" to "Lines", "次" to "Next"),
                VideoSubtitles.read(japanese, english).map { it.text to it.translation })
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    // A Japanese SRT is sent as it is, so its translation must keep counting a line that is now hidden.
    @Test fun hiddenLineKeepsTheNumbersOtherVersionsExpectInBookSync() = runBlocking {
        val source = File(temp.root, "tags.srt").apply {
            writeText("1\n00:00:00,000 --> 00:00:01,000\n{\\an8}\n\n2\n00:00:01,000 --> 00:00:02,000\n{\\an8}飲む\n")
        }
        val translated = File(temp.root, "english.srt").apply { writeText("2\n00:00:01,000 --> 00:00:02,000\nDrink\n") }
        store.upload(movie.copy(source = source, translation = translated)) {}
        store.download(store.list().single(), {}) { _, japanese, english ->
            assertEquals(source.readText(), japanese.readText())
            assertEquals(translated.readText(), english.readText())
            assertEquals(listOf("飲む" to "Drink"), VideoSubtitles.read(japanese, english).map { it.text to it.translation })
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun anEditBetweenPassesCannotOverwriteAPublishedPart() = runBlocking {
        val failure = runCatching {
            store.upload(movie) { if (it >= 0.1f) movie.file.writeText("other") }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(0, server.puts)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun streamingHandlesASecondPartWithAShortTail() = runBlocking {
        val first = 32L * 1024 * 1024
        RandomAccessFile(movie.file, "rw").use { it.seek(first); it.write("tail".encodeToByteArray()) }
        store.upload(movie.copy(id = VideoFormats.movieId(movie.file))) {}
        val item = store.list().single()
        assertEquals(first + 4, item.bytes)
        assertEquals(first, server.body(item.partKey(0)).size.toLong())
        assertEquals("tail", server.body(item.partKey(1)).decodeToString())
        store.download(item, {}) { video, _, _ ->
            assertEquals(movie.file.length(), video.length())
            RandomAccessFile(video, "r").use { it.seek(first); assertEquals("tail", it.readLine()) }
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    private companion object {
        const val JAPANESE = "1\n00:00:00,000 --> 00:00:02,000\n食べる\n"
        const val TRANSLATED = "1\n00:00:00,000 --> 00:00:02,000\nEat\n"
        const val ID = "646eb2ce2840da096ffa3acf014e56194cb0d6ed79e44badd5fa0d3223485aa5"
        const val VIDEO = "8a6ba32c9bed6ce703f999f9af6ec23686d44e144e4da572d94c8daca4a9cbab"
        const val SOURCE = "a8dd2ac4259615a50150f9859f086fdd4855a9382fd34267dc4ca417a35a4e0e"
        const val TRANSLATION = "1b4a558ca69b0a2b4b54ef0f0ae8262a8aaba411c036e898ec2edd855fb9dbee"
        const val KEY = "videos/v1/index/$ID/entry.json"
        const val ENTRY = """{"id":"$ID","title":"食べる","container":"mkv","bytes":5,"digest":"$VIDEO","japanese":"$SOURCE","translated":"$TRANSLATION"}"""
    }
}
