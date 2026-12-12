package moe.antimony.hoshi.features.sync.http

import java.io.File
import moe.antimony.hoshi.features.bookshelf.readUpdateInfo
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import moe.antimony.hoshi.features.ai.PRETRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.ai.PretranslationStore
import moe.antimony.hoshi.features.bookshelf.BookTranslationAvailability
import moe.antimony.hoshi.features.sync.v3.V3SyncEngine
import moe.antimony.hoshi.mokuro.MokuroBookParser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MangaUpdatesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val settings = HttpSyncSettings("https://example.invalid", "test")

    private fun lesson(source: String, english: String) =
        PretranslationEntryBlob(source, PretranslationStore.textHash(source), english, "Explanation")

    private inner class Library(val repo: BookRepository, val root: File) {
        val server = ContentAddressedKv()
        val ocr = root.resolve(MOKURO_SIDECAR_FILE)
        val pack = root.resolve(PRETRANSLATIONS_FILENAME)
        val parser = MokuroBookParser()
        val locks = HttpSyncBookLocks()
        val reads = mutableListOf<String>()
        val tracking = object : HttpSyncKvTransport by server {
            override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                reads += key
                return server.getBounded(key, maxBytes)
            }

            override suspend fun get(key: String): HttpSyncKvFetched? {
                reads += key
                return server.get(key)
            }
        }

        fun change(source: String = "来る") = MangaUpdate(1, "book", "mokuro", ocr.sidecarDigest(), 1,
            ocr = mapOf("p0b0" to OcrCorrection(listOf(source), listOf(2, 4, 28, 95), true, 24)))

        fun lessons() = MangaUpdate(1, "book", "translations", pack.sidecarDigest(), 1,
            entries = mapOf("p0b0" to lesson("来る", "To come"), "p0b1" to null))

        suspend fun post(change: MangaUpdate, body: MangaUpdate = change): String {
            val key = "books/${change.syncId}/updates/${change.kind}/${change.baseSha256}/" +
                change.revision.toString().padStart(8, '0')
            server.put(key, "application/json", Json.encodeToString(MangaUpdate.serializer(), body).encodeToByteArray())
            return key
        }

        suspend fun apply(transport: HttpSyncKvTransport = tracking, listing: List<HttpSyncKvKeyMeta> = server.listing()) =
            repo.syncMangaUpdates(transport, listing.filter { isMangaUpdateKey(it.key) }, locks)

        suspend fun sync(v3: Boolean, transport: HttpSyncKvTransport = tracking): HttpSyncResult {
            return HttpSyncEngineDispatcher.syncOnce(HttpSyncReconciler(repo), V3SyncEngine(repo),
                settings.copy(useV3Sync = v3), transport)
        }

        fun boxes() = parser.parse(root).pages.first().textBoxes
        fun translate(text: String, id: String = "p0b0") = PretranslationStore.lookup(root, id, text)?.translation
    }

    private suspend fun library(): Library {
        val repo = BookRepository(tmp.newFolder())
        val root = repo.createBookDirectory("Book")
        repo.saveMetadata(root, BookMetadata(UUID.randomUUID().toString(), title = "Book",
            folder = root.name, lastAccess = 0.0, syncId = "book", renamedTitle = "My volume"))
        val lib = Library(repo, root)
        root.resolve("page.jpg").writeBytes(byteArrayOf(10, 20, 30))
        lib.ocr.writeText("""{"pages":[{"img_path":"page.jpg","img_width":100,"img_height":120,
            "blocks":[{"box":[2,2,24,90],"lines":["来"],"font_size":16},
            {"box":[33,3,52,91],"lines":["来る"],"font_size":16},
            {"box":[60,3,75,75],"lines":["春"],"font_size":17}]},{"img_path":"blank.jpg"}]}""")
        val pack = PretranslationsBlob(syncId = "book", model = "offline", entries = mapOf(
            "p0b0" to lesson("来", "Come"), "p0b1" to lesson("来る", "Different context"),
            "p0b2" to lesson("春", "Spring")))
        lib.pack.writeText(Json.encodeToString(PretranslationsBlob.serializer(), pack))
        return lib
    }

    @Test fun bookInfoShowsOnlyAppliedRevisionsAndKeepsOriginalDatesOnRepeatSync() = runBlocking {
        with(library()) {
            val book = repo.loadBookEntries().single()
            val base = book.readUpdateInfo()
            assertNull(base.ocr!!.revision)
            assertNull(base.translations!!.revision)
            post(change())
            apply()
            val partial = book.readUpdateInfo()
            assertEquals(1, partial.ocr!!.revision)
            assertEquals(root.resolve(MangaLayer.OCR.filename).lastModified(), partial.ocr.modifiedAt)
            assertEquals(base.translations, partial.translations)
            post(lessons())
            apply()
            val both = book.readUpdateInfo()
            assertEquals(1, both.translations!!.revision)
            assertTrue(both.translations.modifiedAt > 0)
            apply()
            assertEquals(both, book.readUpdateInfo())
            ocr.appendText(" ")
            assertNull(book.readUpdateInfo().ocr!!.revision)
            assertTrue(pack.delete())
            assertNull(book.readUpdateInfo().translations)
        }
    }

    @Test fun ocrOnlyKeepsOfflineMeaningEvenWhenAnotherBubbleHasTheNewText() = runBlocking {
        with(library()) {
            val old = boxes()
            val base = pack.readBytes()
            assertEquals("Come", translate("来"))
            post(change())
            val result = apply()
            assertEquals(mapOf("book" to "My volume"), result.ocr)
            assertTrue(result.lessons.isEmpty())
            assertEquals("来", old.first().lines.single())
            assertEquals("来る", boxes().first().lines.single())
            assertTrue(boxes().first().vertical)
            assertEquals(26, boxes().first().width)
            assertEquals(24, boxes().first().originalFontSize)
            assertEquals("Come", translate("来る"))
            assertEquals("Come", translate("来"))
            assertNull(translate("春"))
            assertArrayEquals(base, pack.readBytes())
        }
    }

    @Test fun changedOcrCannotAttachAnUnrelatedPreviousEditionLessonToANewBubble() = runBlocking {
        with(library()) {
            ocr.writeText(ocr.readText().replace("\"来\"", "\"明日\""))
            post(change("明日は"))
            assertTrue(apply().failures.isEmpty())
            assertEquals("明日は", boxes().first().lines.single())
            assertNull(translate("明日は"))
        }
    }

    @Test fun translationFirstSurvivesReopenAndSuppressionsPreserveAddresses() = runBlocking {
        with(library()) {
            val old = boxes()
            assertEquals("Come", translate("来"))
            post(lessons())
            assertEquals(mapOf("book" to "My volume"), apply().lessons)
            assertSame(old, boxes())
            assertEquals("To come", translate("来"))
            assertNull(translate("来る", "p0b1"))
            post(change().let { it.copy(ocr = it.ocr + ("p0b1" to OcrCorrection(emptyList()))) })
            assertEquals(1, apply().ocr.size)
            assertEquals(listOf(0, 2), boxes().map { it.blockIndex })
            PretranslationStore.invalidateAll()
            assertEquals("To come", translate("来る"))
            assertEquals("Spring", translate("春", "p0b2"))
            assertEquals(2, PretranslationStore.count(root))
        }
    }

    @Test fun patchChainOnlyFetchesMissingRevisionsAndDoesNotLeakIntoZipOrPayloadHash() = runBlocking {
        with(library()) {
            val codec = HttpSyncPayloadCodec()
            val before = codec.computePayloadContentSha(root)
            val first = post(change())
            assertTrue(apply().failures.isEmpty())
            assertEquals(listOf(first), reads)
            val second = post(change("来た").copy(revision = 2, previousSha256 = server.body(first).digest()))
            val third = post(change().copy(revision = 3, previousSha256 = server.body(second).digest(),
                ocr = mapOf("p0b2" to OcrCorrection(listOf("春風")))))
            val translated = post(lessons())
            reads.clear()
            assertTrue(apply(listing = server.listing().reversed()).failures.isEmpty())
            assertEquals(setOf(second, third, translated), reads.toSet())
            assertEquals("来た", boxes().first().lines.single())
            assertEquals("春風", boxes().last().lines.single())
            reads.clear()
            assertTrue(apply().failures.isEmpty())
            assertTrue(reads.isEmpty())
            assertEquals(before, codec.computePayloadContentSha(root))
            val names = ZipInputStream(codec.zipDirectory(root).first.inputStream()).use { stream ->
                generateSequence { stream.nextEntry }.map { it.name }.toList()
            }
            assertFalse(names.any { it.contains("updates") || it.endsWith(PRETRANSLATIONS_FILENAME) })
            assertTrue(names.contains("page.jpg"))
            assertTrue(names.contains(MOKURO_SIDECAR_FILE))
        }
    }

    @Test fun rejectGapCorruptHeadAndBrokenChainKeepLastGoodRevisionUntilRetry() = runBlocking {
        with(library()) {
            val first = post(change())
            assertTrue(apply().failures.isEmpty())
            val next = change("来た").copy(revision = 2, previousSha256 = server.body(first).digest())
            val second = post(next)
            val third = change("来ない").copy(revision = 3, previousSha256 = server.body(second).digest())
            post(third.copy(previousSha256 = "0".repeat(64)))
            assertEquals(1, apply().failures.size)
            assertEquals("来る", boxes().first().lines.single())
            post(third)
            assertEquals(1, apply(listing = server.listing().filter { it.key != second }).failures.size)
            assertEquals(1, apply(listing = server.listing().map {
                if (it.key == second) it.copy(etag = "broken") else it
            }).failures.size)
            assertEquals("来る", boxes().first().lines.single())
            assertTrue(apply().failures.isEmpty())
            assertEquals("来ない", boxes().first().lines.single())
            post(third.copy(ocr = next.ocr))
            assertEquals(1, apply().failures.size)
            assertEquals("来ない", boxes().first().lines.single())
        }
    }

    @Test fun malformedOcrDoesNotBlockIndependentLessonsAndInvalidDataIsNeverInstalled() = runBlocking {
        with(library()) {
            val valid = change()
            val wrong = listOf(valid.copy(version = 2), valid.copy(syncId = "x"), valid.copy(kind = "translations"),
                valid.copy(baseSha256 = "e".repeat(64)), valid.copy(revision = 2), valid.copy(ocr = emptyMap()),
                valid.copy(ocr = mapOf("p0b3" to OcrCorrection(listOf("お")))),
                valid.copy(ocr = mapOf("p0b0" to OcrCorrection(listOf("一"), listOf(1, 1, 200, 2)))),
                valid.copy(ocr = mapOf("p0b0" to OcrCorrection(listOf(" ")))))
            post(lessons())
            for (invalid in wrong) {
                post(valid, invalid)
                assertEquals(1, apply().failures.size)
                assertFalse(root.resolve(MangaLayer.OCR.filename).exists())
                assertEquals("To come", translate("来"))
            }
            post(valid)
            assertTrue(apply().failures.isEmpty())
            val old = translate("来る")
            val next = lessons().copy(revision = 2, previousSha256 =
                server.body(server.keys().single { "translations" in it }).digest())
            post(next.copy(entries = mapOf("p0b0" to lesson("different", "bad").copy(hash = "bad"))))
            assertEquals(1, apply().failures.size)
            assertEquals(old, translate("来る"))
        }
    }

    @Test fun wrongEditionCloudOnlyAndOversizedDeltasNeverDownload() = runBlocking {
        with(library()) {
            post(change().copy(baseSha256 = "0".repeat(64)))
            post(change().copy(syncId = "uninstalled"))
            assertTrue(apply().failures.isEmpty())
            post(change())
            assertEquals(1, apply(listing = server.listing().map { it.copy(size = 4 * 1024 * 1024 + 1L) }).failures.size)
            assertTrue(reads.isEmpty())
            assertEquals("来", boxes().first().lines.single())
        }
    }

    @Test fun cancellationOrBookReplacementDuringDownloadCannotCommit() = runBlocking {
        with(library()) {
            post(change())
            val replace = object : HttpSyncKvTransport by server {
                override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                    ocr.appendText(" ")
                    return server.get(key)
                }
            }
            val cancel = object : HttpSyncKvTransport by server {
                override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? =
                    throw CancellationException()
            }
            try { apply(cancel); fail("Expected cancellation") } catch (_: CancellationException) {}
            assertEquals(1, apply(replace).failures.size)
            assertFalse(root.resolve(MangaLayer.OCR.filename).isFile)
        }
    }

    @Test fun suppressionOfLastLessonClearsCachedAvailability() = runBlocking {
        with(library()) {
            val entry = repo.loadBookEntries().single()
            assertTrue(BookTranslationAvailability.hasTranslations(entry))
            post(lessons().copy(entries = mapOf("p0b0" to null, "p0b1" to null, "p0b2" to null)))
            assertTrue(apply().failures.isEmpty())
            assertFalse(BookTranslationAvailability.hasTranslations(entry))
            assertFalse(PretranslationStore.hasPretranslations(root))
        }
    }

    @Test fun bothEnginesReportTitlesAndFetchOnlyChangedRecordsAfterBootstrap() = runBlocking {
        for (v3 in listOf(false, true)) with(library()) {
            val base = pack.readBytes()
            val baseKey = "books/book/pretranslations"
            server.put(baseKey, "application/json", base)
            assertTrue(pack.delete())
            val boot = sync(v3)
            assertTrue(boot.errors.toString(), boot.errors.isEmpty())
            assertEquals(1, boot.downloadedPretranslations)
            assertTrue(boot.summary().contains("My volume"))
            val first = post(change())
            val second = post(lessons())
            server.resetCounts()
            reads.clear()
            val result = sync(v3)
            assertTrue(result.errors.toString(), result.errors.isEmpty())
            assertEquals(mapOf("book" to "My volume"), result.mangaPacks.translations)
            assertEquals(result.mangaPacks.translations, result.mangaPacks.mokuro)
            assertEquals(setOf(first, second), reads.filter { "/updates/" in it }.toSet())
            assertFalse(reads.any { it == baseKey || it.endsWith(".zip") })
            assertFalse(server.putKeys.any { it.endsWith(".zip") || it == baseKey || "/updates/" in it })
            assertEquals(0, result.downloadedPayloads)
            assertArrayEquals(base, pack.readBytes())
            reads.clear()
            val unchanged = sync(v3)
            assertEquals(MangaPackChanges(), unchanged.mangaPacks)
            assertFalse(reads.any { it == baseKey || it.contains("/updates/") || it.endsWith(".zip") })
        }
    }

    @Test fun sameSizeFullReplacementInvalidatesOldPatchAndBadBaseIsRejected() = runBlocking {
        for (v3 in listOf(true, false)) with(library()) {
            val key = "books/book/pretranslations"
            val before = pack.readText()
            post(lessons())
            assertTrue(apply().failures.isEmpty())
            assertEquals("To come", translate("来"))
            val updated = before.replace("Come", "Here")
            server.put(key, "application/json", updated.toByteArray())
            assertEquals(1, sync(v3).downloadedPretranslations)
            assertEquals("Here", translate("来"))
            val emptyLesson = """{"syncId":"book","entries":{"p0b0":{}}}"""
            for (bad in listOf("{}", emptyLesson, before.replace("book", "oops"))) {
                server.put(key, "application/json", bad.toByteArray())
                assertTrue(sync(v3).hasErrors)
                assertEquals(updated, pack.readText())
            }
        }
    }

    @Test fun interruptedSyncStillReportsTheComponentItCommittedBeforeCancellation() = runBlocking {
        with(library()) {
            val inbox = MangaUpdateNotices(tmp.newFolder())
            val empty = sync(true)
            post(change())
            post(lessons())
            val transport = object : HttpSyncKvTransport by server {
                override val cacheIdentity = httpSyncCacheIdentity(settings.baseUrl, settings.bearerToken)
                override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                    if ("/translations/" in key) throw CancellationException()
                    return server.get(key)
                }
            }
            try {
                repo.syncMangaUpdates(transport, server.listing().filter { isMangaUpdateKey(it.key) },
                    locks, inbox::record)
                fail("Expected cancellation")
            } catch (_: CancellationException) {}
            val pending = inbox.collect(settings, empty)
            assertEquals(mapOf("book" to "My volume"), pending.mangaPacks.mokuro)
            assertTrue(pending.mangaPacks.translations.isEmpty())
        }
    }

    @Test fun hiddenSyncDoesNotConsumeTitlesAndOlderReportsCannotClearNewerChanges() = runBlocking {
        val dir = tmp.newFolder()
        val inbox = MangaUpdateNotices(dir)
        val empty = library().sync(true).copy(mangaPacks = MangaPackChanges())
        val initial = MangaPackChanges(mokuro = mapOf("a" to "A"))
        inbox.record(httpSyncCacheIdentity(settings.baseUrl, settings.bearerToken), initial)
        val hidden = inbox.collect(settings, empty)
        assertEquals(initial, hidden.mangaPacks)
        assertEquals(MangaPackChanges(), inbox.collect(settings.copy(bearerToken = "different"), empty).mangaPacks)
        val afterRestart = MangaUpdateNotices(dir)
        assertTrue(afterRestart.collect(settings, empty).summary().contains("A"))
        val second = MangaPackChanges(translations = mapOf("a" to "A", "b" to "B"))
        inbox.record(httpSyncCacheIdentity(settings.baseUrl, settings.bearerToken), second)
        hidden.onPacksShown!!.invoke()
        val shown = inbox.collect(settings, empty)
        assertEquals(initial + second, shown.mangaPacks)
        shown.onPacksShown!!.invoke()
        assertEquals(MangaPackChanges(), inbox.collect(settings, empty).mangaPacks)
    }

    @Test fun fastSyncDiscoversNewAndPreviouslyIgnoredKeysButSkipsUnchangedPolls() = runBlocking {
        val lib = library()
        val state = HttpSyncBatchState(lib.repo)
        val fast = HttpSyncFastSync(state, HttpSyncFullCycleRunner(this)) { lib.server }
        var reconciles = 0
        suspend fun tap() = fast.syncNow(settings) { _, transport, _ ->
            reconciles++
            lib.sync(true, transport)
        }
        val boot = tap()
        assertTrue(boot.errors.toString(), !boot.hasErrors)
        tap()
        val initial = reconciles
        lib.post(lib.change())
        assertEquals(1, tap().mangaPacks.mokuro.size)
        assertEquals(initial + 1, reconciles)
        tap()
        assertEquals(initial + 1, reconciles)
        // Reproduce a pre-upgrade map cache which acknowledged the key but did not apply it.
        val cache = lib.repo.booksDirectory.resolve(".http_sync_exchange_cache.json")
        cache.writeText(cache.readText().replace("manga-v1/", ""))
        assertTrue(lib.root.resolve(MangaLayer.OCR.filename).delete())
        val afterUpgrade = HttpSyncFastSync(HttpSyncBatchState(lib.repo), HttpSyncFullCycleRunner(this)) { lib.server }
        val updated = afterUpgrade.syncNow(settings) { _, transport, _ -> lib.sync(true, transport) }
        assertEquals(1, updated.mangaPacks.mokuro.size)
        assertEquals("来る", lib.boxes().first().lines.single())
    }

    @Test fun changingSyncIdDropsWarmLessonCorrectionsAndOcrAliasesForTheOldBook() = runBlocking {
        with(library()) {
            post(lessons())
            post(change("来た"))
            assertTrue(apply().failures.isEmpty())
            assertEquals("To come", translate("来"))
            assertEquals("To come", translate("来た"))
            assertNull(translate("来る", "p0b1"))

            val old = repo.loadMetadata(root)!!
            repo.saveMetadata(root, old.copy(syncId = "renamed"))
            PretranslationStore.preload(root)
            assertEquals("Come", translate("来"))
            assertNull(translate("来た"))
            assertEquals("Different context", translate("来る", "p0b1"))
            repo.saveMetadata(root, old)
            assertEquals("To come", translate("来た"))
        }
    }

    @Test fun changingSyncIdDropsCachedMissWhenOldBookSuppressedEveryLesson() = runBlocking {
        with(library()) {
            post(lessons().copy(entries = mapOf("p0b0" to null, "p0b1" to null, "p0b2" to null)))
            assertTrue(apply().failures.isEmpty())
            assertEquals(0, PretranslationStore.count(root))
            repo.saveMetadata(root, repo.loadMetadata(root)!!.copy(syncId = "renamed"))
            assertEquals(3, PretranslationStore.count(root))
        }
    }

    @Test fun correctedBookSurvivesLastAccessWritesButReparsesForADifferentSyncId() = runBlocking {
        with(library()) {
            post(change())
            assertTrue(apply().failures.isEmpty())
            val corrected = parser.parse(root)
            assertEquals("来る", corrected.pages.first().textBoxes.first().lines.single())

            val opened = repo.loadMetadata(root)!!.copy(lastAccess = 123456.0)
            repo.saveMetadata(root, opened)
            assertSame(corrected, parser.parse(root))

            repo.saveMetadata(root, opened.copy(syncId = "renamed"))
            val migrated = parser.parse(root)
            assertNotSame(corrected, migrated)
            assertEquals("来", migrated.pages.first().textBoxes.first().lines.single())
        }
    }

    @Test fun migratedBookGetsItsOwnRevisionEvenForSameSourceBytes() = runBlocking {
        with(library()) {
            post(change())
            assertEquals(1, apply().ocr.size)
            assertEquals("来る", boxes().first().lines.single())
            val old = repo.loadMetadata(root)!!
            repo.saveMetadata(root, old.copy(syncId = "renamed"))
            assertNull(MangaLayer.OCR.read(root))
            assertEquals("来", boxes().first().lines.single())
            post(change("来た").copy(syncId = "renamed"))
            val fresh = apply()
            assertTrue(fresh.failures.toString(), fresh.failures.isEmpty())
            assertEquals(setOf("renamed"), fresh.ocr.keys)
            assertEquals("来た", boxes().first().lines.single())
        }
    }
}
