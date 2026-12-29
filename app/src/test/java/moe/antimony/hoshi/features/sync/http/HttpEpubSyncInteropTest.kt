package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.integration.SyncCorpus
import moe.antimony.hoshi.epub.BookFileDataSource
import moe.antimony.hoshi.epub.BookImportDataSource
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.Bookmark
import moe.antimony.hoshi.features.ai.AiChatHistoryStore
import moe.antimony.hoshi.features.ai.EPUB_TRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.ai.EpubTranslationStore
import moe.antimony.hoshi.features.sync.v3.V3SyncEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import moe.antimony.hoshi.features.bookshelf.readUpdateInfo
import java.security.MessageDigest
import java.util.UUID

class HttpEpubSyncInteropTest {
    @get:Rule val temp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val settings = HttpSyncSettings("https://sync.invalid", "token", useV3Sync = false)

    @Test
    fun twoDevicesRoundTripCanonicalEpubAndSentenceTranslations() = runBlocking {
        val transport = FakeKvTransport()
        val sender = BookRepository(temp.newFolder("sender"))
        val receiver = BookRepository(temp.newFolder("receiver"))
        val syncId = "Zenitendou-01"
        val sourceRoot = sender.createBookDirectoryForImportedTitle("Interop EPUB")
        writeMinimalEpub(sourceRoot)
        sender.saveMetadata(
            sourceRoot,
            BookMetadata(
                id = UUID.randomUUID().toString(),
                title = "Interop EPUB",
                cover = null,
                folder = sourceRoot.name,
                lastAccess = 0.0,
                syncId = syncId,
            ),
        )

        val senderResult = reconciler(sender, transport).syncOnce(settings)
        assertEquals(1, senderResult.uploadedPayloads)
        assertNotNull(transport.kv[epubZipKey(syncId)])
        assertNotNull(transport.kv[epubManifestKey(syncId)])
        assertFalse("new EPUB uploads must not occupy Mokuro keys", payloadManifestKey(syncId) in transport.kv)

        val sentence = "食べる。"
        val normalized = "食べる"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }
        val sentences = HttpSyncSentencesBlob(
            kind = "epub",
            syncId = syncId,
            title = "Interop EPUB",
            model = "test-model",
            promptId = "test-prompt",
            generatedAt = "2026-08-23T00:00:00Z",
            spineCount = 1,
            entries = mapOf(
                "c0s0" to HttpSyncSentenceEntry(
                    spine = 0,
                    start = 0,
                    len = 3,
                    text = sentence,
                    hash = hash,
                    translation = "To eat.",
                    explanation = "Dictionary form.",
                ),
            ),
        )
        transport.put(
            sentencesKey(syncId),
            "application/json",
            json.encodeToString(HttpSyncSentencesBlob.serializer(), sentences).toByteArray(),
        )

        val receiverResult = reconciler(receiver, transport).syncOnce(settings)
        assertEquals(receiverResult.errors.joinToString(), 0, receiverResult.errors.size)
        assertEquals(1, receiverResult.downloadedPayloads)
        assertEquals(1, receiverResult.downloadedSentenceTranslations)
        val received = receiver.loadBookEntries().single()
        assertEquals(syncId, received.metadata.syncId)
        assertTrue(received.root.resolve("OEBPS/chapter.xhtml").isFile)
        assertTrue(received.root.resolve(EPUB_TRANSLATIONS_FILENAME).isFile)
        assertTrue(
            "downloaded EPUB must expose shelf progress before it is opened",
            (receiver.loadBookInfo(received.root)?.characterCount ?: 0) > 0,
        )

        assertTrue(EpubTranslationStore.preload(received.root, syncId, spineCount = 1))
        val anchor = EpubTranslationStore.anchors(received.root, syncId, 1, 0).single()
        val translation = EpubTranslationStore.lookup(anchor.id, received.root, syncId, 1)
        assertEquals("To eat.", translation?.translation)
        assertEquals("Dictionary form.", translation?.explanation)

        val followUp = reconciler(receiver, transport).syncOnce(settings)
        assertEquals(followUp.errors.joinToString(), 0, followUp.errors.size)
        assertEquals(
            "a subsequent scan must preserve the canonical iOS sync identity",
            syncId,
            syncIdForMetadata(receiver.loadMetadata(received.root)!!),
        )
    }

    @Test
    fun v3TwoDevicesDownloadCanonicalIosEpubAndSentences() = runBlocking {
        val transport = FakeKvTransport()
        val sender = BookRepository(temp.newFolder("v3-sender"))
        val receiver = BookRepository(temp.newFolder("v3-receiver"))
        val syncId = "v3_interop_epub"
        val root = sender.createBookDirectoryForImportedTitle("V3 Interop EPUB")
        writeMinimalEpub(root)
        sender.saveMetadata(
            root,
            BookMetadata(
                id = UUID.randomUUID().toString(),
                title = "V3 Interop EPUB",
                cover = null,
                folder = root.name,
                lastAccess = 0.0,
                syncId = syncId,
            ),
        )
        val pushed = v3(sender, transport).syncOnce(settings.copy(useV3Sync = true))
        assertTrue("v3 push errors: ${pushed.errors}", pushed.errors.isEmpty())
        assertNotNull(transport.kv[epubManifestKey(syncId)])
        assertNotNull(transport.kv[epubZipKey(syncId)])

        val normalized = "食べる"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        val blob = HttpSyncSentencesBlob(
            kind = "epub",
            syncId = syncId,
            spineCount = 1,
            entries = mapOf(
                "c0s0" to HttpSyncSentenceEntry(
                    spine = 0,
                    start = 0,
                    len = 3,
                    text = "食べる。",
                    hash = hash,
                    translation = "To eat.",
                ),
            ),
        )
        transport.put(
            sentencesKey(syncId),
            "application/json",
            json.encodeToString(HttpSyncSentencesBlob.serializer(), blob).toByteArray(),
        )

        val pulled = v3(receiver, transport).syncOnce(settings.copy(useV3Sync = true))
        assertTrue("v3 pull errors: ${pulled.errors}", pulled.errors.isEmpty())
        assertEquals(1, pulled.applied.payloads)
        assertEquals(1, pulled.applied.sentenceTranslations)
        val received = receiver.loadBookEntries().single()
        assertEquals(syncId, received.metadata.syncId)
        assertTrue(
            "v3 downloaded EPUB must expose shelf progress before it is opened",
            (receiver.loadBookInfo(received.root)?.characterCount ?: 0) > 0,
        )
        assertTrue(EpubTranslationStore.preload(received.root, syncId, 1))
    }

    @Test
    fun v3RepublishesLegacyAndroidEpubUnderCanonicalIosKeys() = runBlocking {
        val transport = FakeKvTransport()
        val repository = BookRepository(temp.newFolder("legacy-v3-sender"))
        val syncId = "legacy_v3_epub"
        val root = repository.createBookDirectoryForImportedTitle("Legacy V3 EPUB")
        writeMinimalEpub(root)
        repository.saveMetadata(
            root,
            BookMetadata(
                id = UUID.randomUUID().toString(),
                title = "Legacy V3 EPUB",
                cover = null,
                folder = root.name,
                lastAccess = 0.0,
                syncId = syncId,
            ),
        )
        val codec = HttpSyncPayloadCodec(Dispatchers.Unconfined)
        codec.uploadIfChanged(
            transport = transport,
            syncId = syncId,
            bookRoot = root,
            originalName = "Legacy V3 EPUB",
            format = HttpSyncContentType.Epub,
        )
        transport.kv[payloadZipKey(syncId)] = transport.kv.remove(epubZipKey(syncId))!!
        transport.kv[payloadManifestKey(syncId)] = transport.kv.remove(epubManifestKey(syncId))!!
        transport.put(
            metadataKey(syncId),
            "application/json",
            json.encodeToString(
                HttpSyncMetadataBlob.serializer(),
                HttpSyncMetadataBlob(title = "Legacy V3 EPUB", contentType = HttpSyncContentType.Epub),
            ).toByteArray(),
        )

        val result = v3(repository, transport).syncOnce(settings.copy(useV3Sync = true))

        assertTrue("v3 migration errors: ${result.errors}", result.errors.isEmpty())
        assertNotNull(transport.kv[epubZipKey(syncId)])
        assertNotNull(transport.kv[epubManifestKey(syncId)])
        assertNotNull("legacy EPUB remains available to older Android clients", transport.kv[payloadManifestKey(syncId)])
    }

    @Test
    fun v3FreshDeviceImportsLegacyAndroidEpubAndRepublishesCanonicalKeysInOnePass() = runBlocking {
        val transport = FakeKvTransport()
        val source = BookRepository(temp.newFolder("legacy-v3-source"))
        val receiver = BookRepository(temp.newFolder("legacy-v3-receiver"))
        val syncId = "remote_legacy_v3_epub"
        val root = source.createBookDirectoryForImportedTitle("Remote Legacy V3 EPUB")
        writeMinimalEpub(root)
        val codec = HttpSyncPayloadCodec(Dispatchers.Unconfined)
        codec.uploadIfChanged(
            transport,
            syncId,
            root,
            "Remote Legacy V3 EPUB",
            HttpSyncContentType.Epub,
        )
        transport.kv[payloadZipKey(syncId)] = transport.kv.remove(epubZipKey(syncId))!!
        transport.kv[payloadManifestKey(syncId)] = transport.kv.remove(epubManifestKey(syncId))!!
        transport.put(
            metadataKey(syncId),
            "application/json",
            json.encodeToString(
                HttpSyncMetadataBlob.serializer(),
                HttpSyncMetadataBlob("Remote Legacy V3 EPUB", HttpSyncContentType.Epub),
            ).toByteArray(),
        )

        val result = v3(receiver, transport).syncOnce(settings.copy(useV3Sync = true))

        assertTrue("v3 remote migration errors: ${result.errors}", result.errors.isEmpty())
        assertEquals(1, result.applied.payloads)
        assertEquals(syncId, receiver.loadBookEntries().single().metadata.syncId)
        assertNotNull(transport.kv[epubZipKey(syncId)])
        assertNotNull(transport.kv[epubManifestKey(syncId)])
    }

    @Test
    fun failedV2RemoteImportNeverDeletesPreexistingCollidingFolder() = runBlocking {
        val transport = FakeKvTransport()
        val source = BookRepository(temp.newFolder("collision-source"))
        val receiver = BookRepository(temp.newFolder("collision-receiver"))
        val syncId = "colliding_folder"
        val occupant = receiver.booksDirectory.resolve(syncId).apply {
            mkdirs()
            resolve("keep-me.txt").writeText("local data")
        }
        val invalid = source.createBookDirectoryForImportedTitle("Invalid Remote EPUB").apply {
            SyncCorpus.writeContainer(this).writeText("invalid")
        }
        HttpSyncPayloadCodec(Dispatchers.Unconfined).uploadIfChanged(
            transport,
            syncId,
            invalid,
            "Invalid Remote EPUB",
            HttpSyncContentType.Epub,
        )
        transport.put(
            metadataKey(syncId),
            "application/json",
            json.encodeToString(
                HttpSyncMetadataBlob.serializer(),
                HttpSyncMetadataBlob("Invalid Remote EPUB", HttpSyncContentType.Epub),
            ).toByteArray(),
        )

        val result = reconciler(receiver, transport).syncOnce(settings)

        assertTrue("invalid EPUB should be reported", result.errors.any { it.contains(syncId) })
        assertEquals("local data", occupant.resolve("keep-me.txt").readText())
        assertEquals(
            "failed staging import must not leave another book directory",
            listOf(occupant.canonicalFile),
            receiver.booksDirectory.listFiles().orEmpty().filter(File::isDirectory).map(File::getCanonicalFile),
        )
    }

    @Test
    fun bothEnginesReportAutomaticEpubUpdatesOnceWithoutRedownloading() = runBlocking {
        for (useV3 in listOf(false, true)) {
            val account = settings.copy(useV3Sync = useV3)
            val server = ContentAddressedKv(httpSyncCacheIdentity(account.baseUrl, account.bearerToken))
            val syncId = "epub_pack"
            val title = "My novel"
            val key = sentencesKey(syncId)
            var requests = 0
            val transport = object : HttpSyncKvTransport by server {
                override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
                    if (key == sentencesKey(syncId)) requests++
                    return server.getBounded(key, maxBytes)
                }
            }
            val repo = BookRepository(temp.newFolder())
            val root = repo.createBookDirectoryForImportedTitle(title)
            writeMinimalEpub(root)
            repo.saveMetadata(root, BookMetadata(UUID.randomUUID().toString(), title, null,
                root.name, 0.0, syncId = syncId))
            val noticesDir = temp.newFolder()
            val notices = MangaUpdateNotices(noticesDir)
            val legacy = HttpSyncReconciler(repo, onMangaPack = notices::record)
            val v3 = V3SyncEngine(repo, onMangaPack = notices::record)
            suspend fun sync() = HttpSyncEngineDispatcher.syncOnce(legacy, v3, account, transport).also {
                assertTrue(it.errors.toString(), it.errors.isEmpty())
            }
            sync()
            val hash = "食べる".toByteArray().digest().take(16)
            fun pack(english: String) = json.encodeToString(HttpSyncSentencesBlob.serializer(),
                HttpSyncSentencesBlob(kind = "epub", syncId = syncId, spineCount = 1, entries = mapOf(
                    "c0s0" to HttpSyncSentenceEntry(0, 0, 3, "食べる。", hash, english),
                ))).toByteArray()
            root.resolve(EPUB_TRANSLATIONS_FILENAME).writeBytes(pack("To run."))
            assertTrue(EpubTranslationStore.preload(root, syncId, 1))
            server.put(key, "application/json", pack("To eat."))
            val background = sync()
            val info = repo.loadBookEntries().single().readUpdateInfo()
            assertNull(info.ocr)
            assertEquals(root.resolve(EPUB_TRANSLATIONS_FILENAME).lastModified(), info.translations!!.modifiedAt)
            assertNull(info.translations.revision)
            assertEquals(mapOf(syncId to title), background.mangaPacks.epubTranslations)
            assertEquals(1, background.followedBy(background).downloadedSentenceTranslations)
            assertEquals(0, background.downloadedPretranslations)
            assertEquals("To eat.", EpubTranslationStore.lookup("c0s0#$hash", root, syncId, 1)?.translation)

            val manual = sync()
            assertEquals(1, requests)
            assertEquals(0, manual.downloadedSentenceTranslations)
            assertTrue(manual.mangaPacks.epubTranslations.isEmpty())
            val restarted = MangaUpdateNotices(noticesDir)
            assertTrue(restarted.collect(account.copy(bearerToken = "other"), manual).mangaPacks.epubTranslations.isEmpty())
            val shown = restarted.collect(account, manual)
            assertEquals(1, shown.downloadedSentenceTranslations)
            assertTrue(shown.summary().contains(title))
            assertFalse(shown.summaryParts(includePacks = false).any { it.contains("EPUB") })
            shown.onPacksShown!!.invoke()
            assertTrue(restarted.collect(account, manual).mangaPacks.epubTranslations.isEmpty())
        }
    }

    @Test
    fun sameEngineRechecksThePreservedTranslationAfterReplacingAnEpub() = runBlocking {
        checkPreservedTranslation(remote = false)
    }

    @Test
    fun remoteReplacementChecksThePreservedTranslationDuringTheSameSync() = runBlocking {
        checkPreservedTranslation(remote = true)
    }

    private suspend fun checkPreservedTranslation(remote: Boolean) {
        val files = temp.newFolder()
        val repo = BookRepository(files)
        val source = BookImportDataSource(files, BookFileDataSource(files))
        val title = "Interop EPUB"
        val root = source.installImportedEpub(temp.newFolder().also(::writeMinimalEpub), title).root
        val original = repo.loadBookEntries().single().metadata
        val syncId = requireNotNull(original.syncId)
        val account = settings.copy(useV3Sync = true)
        val server = ContentAddressedKv(httpSyncCacheIdentity(account.baseUrl, account.bearerToken))
        val engine = V3SyncEngine(repo)
        val hash = "食べる".toByteArray().digest().take(16)
        val pack = json.encodeToString(HttpSyncSentencesBlob.serializer(),
            HttpSyncSentencesBlob(kind = "epub", syncId = syncId, spineCount = 1, entries = mapOf(
                "c0s0" to HttpSyncSentenceEntry(0, 0, 3, "食べる。", hash, "To eat."),
            ))).toByteArray()
        root.resolve(EPUB_TRANSLATIONS_FILENAME).writeBytes(pack)
        server.put(sentencesKey(syncId), "application/json", pack)
        repeat(2) {
            val result = engine.syncOnce(account, server)
            assertTrue(result.errors.toString(), result.errors.isEmpty())
        }

        val revised = temp.newFolder().also(::writeMinimalEpub)
        val opf = revised.resolve("OEBPS/content.opf")
        opf.writeText(opf.readText()
            .replace("</manifest>", """<item id="second" href="second.xhtml" media-type="application/xhtml+xml"/></manifest>""")
            .replace("</spine>", """<itemref idref="second"/></spine>"""))
        revised.resolve("OEBPS/chapter.xhtml").copyTo(revised.resolve("OEBPS/second.xhtml"))
        if (remote) {
            val sender = HttpSyncPayloadCodec()
            sender.markPayloadContentDirty(revised)
            assertTrue(sender.uploadIfChanged(server, syncId, revised, title, HttpSyncContentType.Epub))
        } else {
            assertEquals(root, source.installImportedEpub(revised, title).root)
        }
        val result = engine.syncOnce(account, server)
        assertTrue(root.resolve("OEBPS/second.xhtml").isFile)
        assertEquals(original.id, repo.loadBookEntries().single().metadata.id)
        assertTrue(root.resolve(EPUB_TRANSLATIONS_FILENAME).readBytes().contentEquals(pack))
        assertTrue(result.errors.toString(), result.errors.any {
            it.syncId == syncId && it.action == "ImportSentences" && "spine count 2" in it.message
        })
    }

    @Test
    fun identicalMalformedSentenceBlobIsStillRejectedByBothEngines() = runBlocking {
        suspend fun verify(useV3: Boolean) {
            val transport = FakeKvTransport()
            val repository = BookRepository(temp.newFolder("bad-sentences-$useV3"))
            val syncId = "bad_sentences_${if (useV3) "v3" else "v2"}"
            val root = repository.createBookDirectoryForImportedTitle(syncId)
            writeMinimalEpub(root)
            repository.saveMetadata(
                root,
                BookMetadata(
                    UUID.randomUUID().toString(),
                    syncId,
                    null,
                    root.name,
                    0.0,
                    syncId = syncId,
                ),
            )
            root.resolve(EPUB_TRANSLATIONS_FILENAME).writeText("{}")
            transport.put(sentencesKey(syncId), "application/json", "{}".toByteArray())

            if (useV3) {
                val result = v3(repository, transport).syncOnce(settings.copy(useV3Sync = true))
                assertTrue("v3 must reject identical malformed bytes", result.errors.isNotEmpty())
            } else {
                val result = reconciler(repository, transport).syncOnce(settings)
                assertTrue("v2 must reject identical malformed bytes", result.errors.isNotEmpty())
            }
        }

        verify(useV3 = false)
        verify(useV3 = true)
    }

    @Test
    fun aMalformedV2ManifestDoesNotStopAnotherBookImporting() = runBlocking<Unit> {
        val server = ContentAddressedKv()
        val repo = BookRepository(temp.newFolder())
        server.put(epubManifestKey("broken"), "application/json", "{".toByteArray())
        val good = temp.newFolder()
        writeMinimalEpub(good)
        HttpSyncPayloadCodec().uploadIfChanged(server, "valid", good, "Valid", HttpSyncContentType.Epub)
        val result = HttpSyncEngineDispatcher.syncOnce(HttpSyncReconciler(repo), V3SyncEngine(repo), settings, server)
        assertTrue(result.errors.toString(), result.errors.any { "broken" in it })
        assertEquals("valid", repo.loadBookEntries().single().metadata.syncId)
    }

    @Test
    fun splitLegacyBooksDoNotReimportTheirOldRemoteEpubV2() = verifySplitPayload(useV3 = false)

    @Test
    fun splitLegacyBooksDoNotReimportTheirOldRemoteEpubV3() = verifySplitPayload(useV3 = true)

    @Test
    fun splitLegacyMangaDoNotReappearAsCloudDownloads() = verifySplitPayload(useV3 = true, manga = true)

    @Test
    fun aDifferentTitleUnderAFormerlySharedKeyIsStillAvailableV2() =
        verifySplitPayload(useV3 = false, unrelatedSlug = true)

    @Test
    fun aDifferentTitleUnderAFormerlySharedKeyIsStillAvailableV3() =
        verifySplitPayload(useV3 = true, unrelatedSlug = true)

    private fun verifySplitPayload(
        useV3: Boolean,
        manga: Boolean = false,
        unrelatedSlug: Boolean = false,
    ) = runBlocking<Unit> {
        val files = temp.newFolder()
        val library = BookRepository(files)
        val server = ContentAddressedKv()
        val format = if (manga) HttpSyncContentType.Mokuro else HttpSyncContentType.Epub
        fun writePayload(root: File, title: String) {
            if (!manga) return writeMinimalEpub(root)
            root.resolve("mokuro.json").writeText(
                """{"version":"1.0","title":"$title","pages":[{"img_path":"p.jpg","img_width":1,"img_height":1,"blocks":[]}]}""",
            )
            root.resolve("p.jpg").writeBytes(byteArrayOf(1))
        }
        suspend fun publish(root: File, title: String, id: String) {
            HttpSyncPayloadCodec().uploadIfChanged(server, id, root, title, format)
            val metadata = HttpSyncMetadataBlob(title, format)
            server.put(metadataKey(id), "application/json",
                json.encodeToString(HttpSyncMetadataBlob.serializer(), metadata).toByteArray())
        }
        suspend fun sync(repo: BookRepository, cloud: HttpSyncCloudBooks? = null) {
            val result = HttpSyncEngineDispatcher.syncOnce(HttpSyncReconciler(repo),
                V3SyncEngine(repo, cloudBooks = cloud), settings.copy(useV3Sync = useV3), server)
            assertTrue(result.errors.toString(), result.errors.isEmpty())
        }
        // An older device already published a volume under this shared slug.
        val titles = listOf("青い空 1", "赤い海 1")
        for (title in titles) {
            val root = library.createBookDirectoryForImportedTitle(title)
            writePayload(root, title)
            library.saveMetadata(root, BookMetadata(UUID.randomUUID().toString(), title, null,
                root.name, 0.0, syncId = "1"))
            if (!unrelatedSlug && title == titles.first()) publish(root, title, "1")
        }
        if (unrelatedSlug) {
            val remote = temp.newFolder()
            writePayload(remote, "白い雲 1")
            publish(remote, "白い雲 1", "1")
        }
        // A peer downloaded only that old EPUB before the split. Its local folder has a
        // generated name, not the original title, and it has its own unsynced page.
        val peer = if (!manga && !unrelatedSlug) temp.newFolder() else null
        val original = peer?.let {
            val repo = BookRepository(it)
            sync(repo)
            val entry = repo.loadBookEntries().single()
            assertEquals("1", entry.metadata.syncId)
            repo.saveBookmark(entry.root, Bookmark(0, 0.5, 2, 800_000_000.0))
            entry
        }
        // This second peer stays offline through both the split and the deletion.
        val offlinePeer = peer?.let {
            val repo = BookRepository(temp.newFolder())
            sync(repo)
            assertEquals("1", repo.loadBookEntries().single().metadata.syncId)
            repo
        }
        val unrelated = temp.newFolder()
        writePayload(unrelated, "Other")
        publish(unrelated, "Other", "other")
        val separated = titles.map { deriveSyncId(it, it) }.toSet()
        assertEquals(separated, library.loadBookEntries().map { it.metadata.syncId }.toSet())

        // Both the upgrading device and a clean install without a quarantine marker must
        // see each title once. Do not hide a different title just because its slug matches.
        val remoteOnly = if (unrelatedSlug) setOf("1", "other") else setOf("other")
        val all = separated + remoteOnly
        for (device in listOfNotNull(files, temp.newFolder(), peer)) {
            val repo = BookRepository(device)
            val cloud = if (manga) HttpSyncCloudBooks(repo.booksDirectory, coverThumbnail = { it }) else null
            sync(repo, cloud)
            val expectedLocal = when {
                !manga -> all
                device == files -> separated
                else -> emptySet()
            }
            val entries = repo.loadBookEntries()
            assertEquals(expectedLocal.size, entries.size)
            assertEquals(expectedLocal, entries.map { it.metadata.syncId }.toSet())
            if (cloud != null) assertEquals(all - expectedLocal, cloud.records().map { it.syncId }.toSet())
            if (unrelatedSlug) assertEquals("白い雲 1", entries.single { it.metadata.syncId == "1" }.metadata.title)
            if (device == peer && original != null) {
                val matched = entries.single { it.metadata.title == titles.first() }
                assertEquals(original.metadata.id, matched.metadata.id)
                assertEquals(original.root, matched.root)
                assertEquals(0.5, requireNotNull(repo.loadBookmark(matched.root)).progress, 0.0)
            }
            assertTrue("Keep the old remote archive intact", HttpSyncPayloadKeys.forFormat(format, "1").zip in server.keys())
        }

        if (offlinePeer != null) {
            // A real delete leaves both archives in place and tombstones just the canonical ID.
            val deleted = requireNotNull(deriveSyncId(titles.first(), titles.first()))
            val stamp = "2029-01-01T00:00:00Z"
            val tombstone = HttpSyncMetadataBlob(titles.first(), format, deletedAt = stamp, rev = 10)
            server.put(metadataKey(deleted), "application/json",
                json.encodeToString(HttpSyncMetadataBlob.serializer(), tombstone).toByteArray())
            assertTrue(epubZipKey("1") in server.keys() && epubZipKey(deleted) in server.keys())
            for (repo in listOf(BookRepository(temp.newFolder()), offlinePeer)) {
                repeat(2) {
                    sync(repo)
                    val survivors = repo.loadBookEntries().map { it.metadata.syncId }
                    assertEquals(all - deleted, survivors.toSet())
                    assertEquals(all.size - 1, survivors.size)
                    val remote = json.decodeFromString(HttpSyncMetadataBlob.serializer(),
                        server.body(metadataKey(deleted)).decodeToString())
                    assertEquals(stamp, remote.deletedAt)
                }
            }
        }
    }

    private fun reconciler(repository: BookRepository, transport: FakeKvTransport) =
        HttpSyncReconciler(
            bookRepository = repository,
            aiHistoryStore = AiChatHistoryStore(),
            transportFactory = { transport },
            ioDispatcher = Dispatchers.Unconfined,
        )

    private fun v3(repository: BookRepository, transport: FakeKvTransport) =
        V3SyncEngine(
            bookRepository = repository,
            aiHistoryStore = AiChatHistoryStore(),
            payloadCodec = HttpSyncPayloadCodec(Dispatchers.Unconfined),
            transportFactory = { transport },
            ioDispatcher = Dispatchers.Unconfined,
        )

    private fun writeMinimalEpub(root: File) {
        root.resolve("META-INF").mkdirs()
        root.resolve("OEBPS").mkdirs()
        root.resolve("META-INF/container.xml").writeText(
            """<?xml version="1.0"?>
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
              <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>""".trimIndent(),
        )
        root.resolve("OEBPS/content.opf").writeText(
            """<?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" unique-identifier="book-id" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="book-id">interop</dc:identifier><dc:title>Interop EPUB</dc:title><dc:language>ja</dc:language>
              </metadata>
              <manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="chapter"/></spine>
            </package>""".trimIndent(),
        )
        root.resolve("OEBPS/chapter.xhtml").writeText(
            """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>食べる。</p></body></html>""",
        )
    }
}
