package moe.antimony.hoshi.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class DictionaryRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun repositoryMutationsPersistStorageConfigAndRebuildLookupPaths() {
        val filesDir = temporaryFolder.newFolder("files")
        val storage = DictionaryStorageDataSource(filesDir)
        val bridge = RecordingDictionaryNativeBridge()
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(bridge),
            DictionaryLookupQueryService(bridge),
        )
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "First", "First")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "Second", "Second")
        writeDictionary(storage.typeDirectory(DictionaryType.Frequency), "Freq", "Freq")
        writeDictionary(storage.typeDirectory(DictionaryType.Pitch), "Pitch", "Pitch")

        repository.setDictionaryEnabled(DictionaryType.Term, "Second", enabled = false)

        val termDictionaries = repository.loadDictionaries(DictionaryType.Term).associateBy { it.path.name }
        assertEquals(setOf("First", "Second"), termDictionaries.keys)
        assertEquals(true, termDictionaries.getValue("First").isEnabled)
        assertEquals(false, termDictionaries.getValue("Second").isEnabled)
        assertEquals(listOf(filesDir.resolve("Dictionaries/Term/First").absolutePath), bridge.termPaths.toList())
        assertEquals(listOf(filesDir.resolve("Dictionaries/Frequency/Freq").absolutePath), bridge.freqPaths.toList())
        assertEquals(listOf(filesDir.resolve("Dictionaries/Pitch/Pitch").absolutePath), bridge.pitchPaths.toList())

        repository.deleteDictionary(DictionaryType.Frequency, "Freq")

        assertEquals(emptyList<String>(), repository.loadDictionaries(DictionaryType.Frequency).map { it.path.name })
        assertEquals(emptyList<String>(), bridge.freqPaths.toList())
    }

    @Test
    fun lookupQueryReadyRebuildsPersistedDictionariesAfterProcessStart() {
        val filesDir = temporaryFolder.newFolder("ready-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val bridge = RecordingDictionaryNativeBridge()
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(bridge),
            DictionaryLookupQueryService(bridge),
        )
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "First", "First")
        writeDictionary(storage.typeDirectory(DictionaryType.Frequency), "Freq", "Freq")
        writeDictionary(storage.typeDirectory(DictionaryType.Pitch), "Pitch", "Pitch")
        storage.saveConfigFromStorage()

        repository.ensureLookupQueryReady()
        repository.ensureLookupQueryReady()

        assertEquals(listOf(filesDir.resolve("Dictionaries/Term/First").absolutePath), bridge.termPaths.toList())
        assertEquals(listOf(filesDir.resolve("Dictionaries/Frequency/Freq").absolutePath), bridge.freqPaths.toList())
        assertEquals(listOf(filesDir.resolve("Dictionaries/Pitch/Pitch").absolutePath), bridge.pitchPaths.toList())
        assertEquals(1, bridge.rebuildCount)
    }

    @Test
    fun aDictionaryIsDeletedEvenWhenTheListCannotBeSaved() {
        val filesDir = temporaryFolder.newFolder("full-storage")
        val storage = DictionaryStorageDataSource(filesDir)
        val native = RecordingDictionaryNativeBridge()
        val repository = DictionaryRepository(filesDir, storage, DictionaryImportDataSource(native), DictionaryLookupQueryService(native))
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "First", "First")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "Second", "Second")
        // Stands in for a full disk: a file cannot replace a folder that is not empty.
        filesDir.resolve("Dictionaries/config.json/blocked").mkdirs()

        assertTrue(runCatching { repository.deleteDictionary(DictionaryType.Term, "First") }.exceptionOrNull() is java.io.IOException)

        assertEquals(listOf("Second"), repository.loadDictionaries(DictionaryType.Term).map { it.path.name })
        assertFalse(storage.typeDirectory(DictionaryType.Term).resolve("First").exists())
    }

    @Test
    fun repositoryMoveRewritesIosOrderThroughStorage() {
        val filesDir = temporaryFolder.newFolder("move-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(RecordingDictionaryNativeBridge()),
            DictionaryLookupQueryService(RecordingDictionaryNativeBridge()),
        )
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "First", "First")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "Second", "Second")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "Third", "Third")
        val initialOrder = repository.loadDictionaries(DictionaryType.Term).map { it.path.name }
        val expectedOrder = initialOrder.toMutableList().also { names ->
            val moved = names.removeAt(2)
            names.add(0, moved)
        }

        repository.moveDictionary(DictionaryType.Term, fromIndex = 2, toIndex = 0)

        assertEquals(expectedOrder, repository.loadDictionaries(DictionaryType.Term).map { it.path.name })
        assertEquals(listOf(0, 1, 2), repository.loadDictionaries(DictionaryType.Term).map { it.order })
    }

    @Test
    fun updateDictionariesDownloadsNewRevisionAndPreservesOrderAndEnabledState() {
        val filesDir = temporaryFolder.newFolder("update-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val bridge = ImportingDictionaryNativeBridge()
        val installedIndex = updatableTestDictionaryIndex()
        val remoteIndex = installedIndex.copy(
            title = "JMdict [2099-01-01]",
            revision = "JMdict.2099-01-01",
            downloadUrl = "https://example.invalid/JMdict_english.zip",
        )
        val remote = FakeDictionaryRemoteDataSource(
            indexes = mapOf(installedIndex.indexUrl to remoteIndex),
            archives = mapOf(remoteIndex.downloadUrl to dictionaryArchive(remoteIndex)),
        )
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(bridge),
            DictionaryLookupQueryService(bridge),
            remote,
        )
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "First", "First")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), installedIndex.title, installedIndex)
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "Third", "Third")
        storage.saveConfig(
            DictionaryConfig(
                termDictionaries = listOf(
                    DictionaryConfig.DictionaryEntry("First", isEnabled = true, order = 0),
                    DictionaryConfig.DictionaryEntry(installedIndex.title, isEnabled = true, order = 1),
                    DictionaryConfig.DictionaryEntry("Third", isEnabled = true, order = 2),
                ),
                frequencyDictionaries = emptyList(),
                pitchDictionaries = emptyList(),
            ),
        )
        repository.setDictionaryEnabled(DictionaryType.Term, installedIndex.title, enabled = false)

        val progress = mutableListOf<String>()
        val summary = repository.updateDictionaries(lowRamImport = true) { update ->
            progress += "${update.stage}:${update.title}"
        }

        assertEquals(1, summary.updatedCount)
        assertEquals(
            listOf(
                "Checking:${installedIndex.title}",
                "Downloading:${remoteIndex.title}",
                "Importing:${remoteIndex.title}",
            ),
            progress,
        )
        assertEquals(listOf(remoteIndex.downloadUrl), remote.downloadedUrls)
        assertEquals(listOf(true), bridge.lowRamModes)
        assertFalse(storage.typeDirectory(DictionaryType.Term).resolve(installedIndex.title).exists())
        val updated = repository.loadDictionaries(DictionaryType.Term)
        assertEquals(listOf("First", remoteIndex.title, "Third"), updated.map { it.index.title })
        assertEquals(listOf(true, false, true), updated.map { it.isEnabled })
        assertEquals(listOf(0, 1, 2), updated.map { it.order })
        assertEquals(
            listOf(
                filesDir.resolve("Dictionaries/Term/First").absolutePath,
                filesDir.resolve("Dictionaries/Term/Third").absolutePath,
            ),
            bridge.termPaths.toList(),
        )
    }

    @Test
    fun updateRejectsOccupiedStagedNameEvenWhenRemoteIndexAdvertisesUnusedName() {
        for (enabled in listOf(true, false)) {
            val dir = temporaryFolder.newFolder()
            val storage = DictionaryStorageDataSource(dir)
            val installed = updatableTestDictionaryIndex()
            val advertised = installed.copy(title = "Free", revision = "next")
            val occupied = advertised.copy(title = "Other")
            val bridge = ImportingDictionaryNativeBridge()
            val repository = DictionaryRepository(
                dir, storage, DictionaryImportDataSource(bridge), DictionaryLookupQueryService(bridge),
                FakeDictionaryRemoteDataSource(
                    mapOf(installed.indexUrl to advertised),
                    mapOf(advertised.downloadUrl to dictionaryArchive(occupied)),
                ),
            )
            val type = DictionaryType.Term
            val root = storage.typeDirectory(type)
            writeDictionary(root, installed.title, installed)
            writeDictionary(root, occupied.title, occupied.title)
            val marker = root.resolve("Other/original").apply { writeText("keep") }
            repository.setDictionaryEnabled(type, installed.title, enabled)
            val original = storage.currentConfig()
            assertTrue(runCatching { repository.updateDictionaries() }.isFailure)
            assertEquals("keep", marker.readText())
            assertEquals(original, storage.currentConfig())
            assertEquals(2, storage.loadDictionaries(type).size)
            assertEquals(installed, storage.loadDictionaries(type).single { it.index.title == installed.title }.index)
        }
    }

    @Test
    fun failedActivationRestoresTheOriginalDirectoryAndLookupConfig() {
        for (rename in listOf(true, false)) {
            val dir = temporaryFolder.newFolder()
            val storage = DictionaryStorageDataSource(dir)
            val installed = updatableTestDictionaryIndex()
            val updated = installed.copy(title = if (rename) "Renamed" else installed.title, revision = "next")
            val root = storage.typeDirectory(DictionaryType.Term)
            val bridge = object : ImportingDictionaryNativeBridge() {
                override fun rebuildQuery(termPaths: Array<String>, freqPaths: Array<String>, pitchPaths: Array<String>) {
                    if (termPaths.any { File(it, "index.json").readText().contains("next") }) error("broken query")
                    super.rebuildQuery(termPaths, freqPaths, pitchPaths)
                }
            }
            val repository = DictionaryRepository(
                dir, storage, DictionaryImportDataSource(bridge), DictionaryLookupQueryService(bridge),
                FakeDictionaryRemoteDataSource(
                    mapOf(installed.indexUrl to updated),
                    mapOf(updated.downloadUrl to dictionaryArchive(updated)),
                ),
            )
            writeDictionary(root, installed.title, installed)
            val original = storage.currentConfig()
            assertTrue(runCatching { repository.updateDictionaries() }.isFailure)
            assertEquals(original, storage.currentConfig())
            assertEquals(installed, storage.loadDictionaries(DictionaryType.Term).single().index)
            assertEquals(listOf(root.resolve(installed.title).absolutePath), bridge.termPaths.toList())
        }
    }

    @Test
    fun updateDictionariesSkipsDownloadWhenRemoteRevisionMatchesInstalledRevision() {
        val filesDir = temporaryFolder.newFolder("same-revision-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val installedIndex = updatableTestDictionaryIndex()
        val remote = FakeDictionaryRemoteDataSource(
            indexes = mapOf(installedIndex.indexUrl to installedIndex),
            archives = emptyMap(),
        )
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(ImportingDictionaryNativeBridge()),
            DictionaryLookupQueryService(RecordingDictionaryNativeBridge()),
            remote,
        )
        writeDictionary(storage.typeDirectory(DictionaryType.Term), installedIndex.title, installedIndex)

        val summary = repository.updateDictionaries()

        assertEquals(0, summary.updatedCount)
        assertEquals(emptyList<String>(), remote.downloadedUrls)
        assertEquals(listOf(installedIndex.title), repository.loadDictionaries(DictionaryType.Term).map { it.index.title })
    }

    @Test
    fun updateDictionariesRebuildsNativeQueryBeforeDeletingRenamedOldFolder() {
        val filesDir = temporaryFolder.newFolder("rename-order-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val installedIndex = updatableTestDictionaryIndex()
        val remoteIndex = installedIndex.copy(
            title = "JMdict [2099-01-01]",
            revision = "JMdict.2099-01-01",
            downloadUrl = "https://example.invalid/JMdict_renamed.zip",
        )
        val oldDir = storage.typeDirectory(DictionaryType.Term).resolve(installedIndex.title)
        val oldDirExistedAtRebuild = mutableListOf<Boolean>()
        val termPathsHistory = mutableListOf<List<String>>()
        val bridge = object : ImportingDictionaryNativeBridge() {
            override fun rebuildQuery(
                termPaths: Array<String>,
                freqPaths: Array<String>,
                pitchPaths: Array<String>,
            ) {
                super.rebuildQuery(termPaths, freqPaths, pitchPaths)
                oldDirExistedAtRebuild += oldDir.exists()
                termPathsHistory += termPaths.toList()
            }
        }
        val remote = FakeDictionaryRemoteDataSource(
            indexes = mapOf(installedIndex.indexUrl to remoteIndex),
            archives = mapOf(remoteIndex.downloadUrl to dictionaryArchive(remoteIndex)),
        )
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(bridge),
            DictionaryLookupQueryService(bridge),
            remote,
        )
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "First", "First")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), installedIndex.title, installedIndex)
        writeDictionary(storage.typeDirectory(DictionaryType.Term), "Third", "Third")
        storage.saveConfig(
            DictionaryConfig(
                termDictionaries = listOf(
                    DictionaryConfig.DictionaryEntry("First", isEnabled = true, order = 0),
                    DictionaryConfig.DictionaryEntry(installedIndex.title, isEnabled = true, order = 1),
                    DictionaryConfig.DictionaryEntry("Third", isEnabled = true, order = 2),
                ),
                frequencyDictionaries = emptyList(),
                pitchDictionaries = emptyList(),
            ),
        )

        val summary = repository.updateDictionaries()

        assertEquals(1, summary.updatedCount)
        assertEquals(listOf(true), oldDirExistedAtRebuild)
        assertFalse(oldDir.exists())
        val expectedNewPath = filesDir.resolve("Dictionaries/Term/${remoteIndex.title}").absolutePath
        assertEquals(
            listOf(
                filesDir.resolve("Dictionaries/Term/First").absolutePath,
                expectedNewPath,
                filesDir.resolve("Dictionaries/Term/Third").absolutePath,
            ),
            termPathsHistory.single(),
        )
        val updated = repository.loadDictionaries(DictionaryType.Term)
        assertEquals(listOf("First", remoteIndex.title, "Third"), updated.map { it.index.title })
        assertEquals(listOf(true, true, true), updated.map { it.isEnabled })
        assertEquals(listOf(0, 1, 2), updated.map { it.order })
    }

    @Test
    fun importRecommendedDictionariesDownloadsSelectedIndexesByType() {
        val filesDir = temporaryFolder.newFolder("recommended-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val bridge = ImportingDictionaryNativeBridge()
        val jmdictIndex = DictionaryIndex(
            title = "JMdict [2099-01-01]",
            format = 3,
            revision = "JMdict.2099-01-01",
            isUpdatable = true,
            indexUrl = "https://example.invalid/jmdict.json",
            downloadUrl = "https://example.invalid/jmdict.zip",
        )
        val jitenIndex = DictionaryIndex(
            title = "Jiten",
            format = 3,
            revision = "Jiten 99-01-01",
            isUpdatable = true,
            indexUrl = "https://example.invalid/jiten.json",
            downloadUrl = "https://example.invalid/jiten.zip",
        )
        val jitendexIndex = DictionaryIndex(
            title = "Jitendex.org [2026-05-05]",
            format = 3,
            revision = "2026.05.05.0",
            isUpdatable = true,
            indexUrl = "https://jitendex.org/static/yomitan.json",
            downloadUrl = "https://example.invalid/jitendex.zip",
        )
        val remote = FakeDictionaryRemoteDataSource(
            indexes = mapOf(
                jmdictIndex.indexUrl to jmdictIndex,
                jitenIndex.indexUrl to jitenIndex,
                jitendexIndex.indexUrl to jitendexIndex,
            ),
            archives = mapOf(
                jmdictIndex.downloadUrl to dictionaryArchive(jmdictIndex),
                jitenIndex.downloadUrl to dictionaryArchive(jitenIndex),
                jitendexIndex.downloadUrl to dictionaryArchive(jitendexIndex),
            ),
        )
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(bridge),
            DictionaryLookupQueryService(bridge),
            remote,
        )
        val selected = listOf(
            RecommendedDictionary(
                id = "jmdict",
                name = "JMdict",
                type = DictionaryType.Term,
                indexUrl = jmdictIndex.indexUrl,
            ),
            RecommendedDictionary(
                id = "jiten",
                name = "Jiten",
                type = DictionaryType.Frequency,
                indexUrl = jitenIndex.indexUrl,
            ),
            RecommendedDictionary(
                id = "jitendex",
                name = "Jitendex",
                type = DictionaryType.Term,
                indexUrl = jitendexIndex.indexUrl,
            ),
        )
        val progress = mutableListOf<String>()

        repository.importRecommendedDictionaries(selected, lowRamImport = true) { update ->
            progress += "${update.stage}:${update.title}"
        }

        assertEquals(
            listOf(
                "Fetching:JMdict",
                "Downloading:${jmdictIndex.title}",
                "Importing:${jmdictIndex.title}",
                "Fetching:Jiten",
                "Downloading:${jitenIndex.title}",
                "Importing:${jitenIndex.title}",
                "Fetching:Jitendex",
                "Downloading:${jitendexIndex.title}",
                "Importing:${jitendexIndex.title}",
            ),
            progress,
        )
        assertEquals(
            listOf(jmdictIndex.downloadUrl, jitenIndex.downloadUrl, jitendexIndex.downloadUrl),
            remote.downloadedUrls,
        )
        assertEquals(listOf(true, true, true), bridge.lowRamModes)
        assertEquals(listOf(jmdictIndex.title, jitendexIndex.title), repository.loadDictionaries(DictionaryType.Term).map { it.index.title })
        assertEquals(listOf(jitenIndex.title), repository.loadDictionaries(DictionaryType.Frequency).map { it.index.title })
        assertEquals(
            listOf(
                filesDir.resolve("Dictionaries/Term/${jmdictIndex.title}").absolutePath,
                filesDir.resolve("Dictionaries/Term/${jitendexIndex.title}").absolutePath,
            ),
            bridge.termPaths.toList(),
        )
        assertEquals(
            listOf(filesDir.resolve("Dictionaries/Frequency/${jitenIndex.title}").absolutePath),
            bridge.freqPaths.toList(),
        )
    }

    @Test
    fun defaultDictionaryRetryKeepsTheFirstDictionaryAndDownloadsOnlyTheMissingOne() {
        val filesDir = temporaryFolder.newFolder("default-retry")
        val bridge = ImportingDictionaryNativeBridge()
        val indexes = DefaultDictionaries.associate { dictionary ->
            dictionary.indexUrl to DictionaryIndex(
                title = dictionary.name, format = 3, revision = "first",
                indexUrl = dictionary.indexUrl, downloadUrl = "https://example.invalid/${dictionary.id}.zip",
            )
        }
        val attempts = mutableListOf<String>()
        var failJiten = true
        val remote = object : DictionaryRemoteDataSource {
            override fun fetchIndex(url: String) = indexes.getValue(url)
            override fun downloadArchive(url: String): InputStream {
                attempts += url
                if (url.endsWith("jiten.zip") && failJiten) throw java.io.IOException("Offline")
                return ByteArrayInputStream(dictionaryArchive(indexes.values.single { it.downloadUrl == url }))
            }
        }
        val repository = DictionaryRepository(
            filesDir, importDataSource = DictionaryImportDataSource(bridge),
            lookupQueryService = DictionaryLookupQueryService(bridge), remoteDataSource = remote,
        )
        runCatching { repository.importDefaultDictionaries() }.onSuccess { error("Jiten should fail") }
        assertEquals(listOf("JMdict"), repository.loadDictionaries(DictionaryType.Term).map { it.index.title })
        failJiten = false
        repository.importDefaultDictionaries()
        assertEquals(listOf("jmdict.zip", "jiten.zip", "jiten.zip"), attempts.map { it.substringAfterLast('/') })
        assertEquals(listOf("Jiten"), repository.loadDictionaries(DictionaryType.Frequency).map { it.index.title })
        assertEquals(2, bridge.rebuildCount)
    }

    @Test
    fun manualImportUsesNativeResultCountsToCommitEachDictionaryType() {
        val filesDir = temporaryFolder.newFolder("detected-import-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val bridge = ImportingDictionaryNativeBridge(
            result = NativeDictionaryImportResult(
                success = true,
                title = "Mixed",
                termCount = 10,
                metaCount = 0,
                freqCount = 3,
                pitchCount = 2,
                mediaCount = 0,
            ),
        )
        val repository = DictionaryRepository(
            filesDir,
            storage,
            DictionaryImportDataSource(bridge),
            DictionaryLookupQueryService(bridge),
        )

        repository.importDictionary(
            input = ByteArrayInputStream(dictionaryArchive(DictionaryIndex("Mixed", 3, "rev"))),
            lowRamImport = true,
        )

        assertEquals(listOf("Mixed"), repository.loadDictionaries(DictionaryType.Term).map { it.index.title })
        assertEquals(listOf("Mixed"), repository.loadDictionaries(DictionaryType.Frequency).map { it.index.title })
        assertEquals(listOf("Mixed"), repository.loadDictionaries(DictionaryType.Pitch).map { it.index.title })
        assertEquals(listOf(true), bridge.lowRamModes)
        assertEquals(listOf(filesDir.resolve("Dictionaries/Term/Mixed").absolutePath), bridge.termPaths.toList())
        assertEquals(listOf(filesDir.resolve("Dictionaries/Frequency/Mixed").absolutePath), bridge.freqPaths.toList())
        assertEquals(listOf(filesDir.resolve("Dictionaries/Pitch/Mixed").absolutePath), bridge.pitchPaths.toList())
    }

    @Test
    fun readersDoNotWaitForADictionaryToDownloadOrConvert() {
        val filesDir = temporaryFolder.newFolder("busy-update")
        val storage = DictionaryStorageDataSource(filesDir)
        val installed = updatableTestDictionaryIndex()
        val remoteIndex = installed.copy(revision = "next")
        writeDictionary(storage.typeDirectory(DictionaryType.Term), installed.title, installed)
        val stages = listOf("download", "conversion")
        val reached = stages.associateWith { CountDownLatch(1) }
        val release = stages.associateWith { CountDownLatch(1) }
        fun pauseAt(stage: String) {
            reached.getValue(stage).countDown()
            release.getValue(stage).await(20, TimeUnit.SECONDS)
        }
        val bridge = object : ImportingDictionaryNativeBridge() {
            override fun importDictionary(zipPath: String, outputDir: String, lowRam: Boolean): NativeDictionaryImportResult {
                pauseAt("conversion")
                return super.importDictionary(zipPath, outputDir, lowRam)
            }
        }
        val remote = object : DictionaryRemoteDataSource {
            override fun fetchIndex(url: String) = remoteIndex
            override fun downloadArchive(url: String): InputStream =
                object : FilterInputStream(ByteArrayInputStream(dictionaryArchive(remoteIndex))) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        pauseAt("download")
                        return super.read(b, off, len)
                    }
                }
        }
        val repository = DictionaryRepository(
            filesDir, storage, DictionaryImportDataSource(bridge), DictionaryLookupQueryService(bridge), remote,
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val update = pool.submit<DictionaryUpdateSummary> { repository.updateDictionaries() }
            for (stage in stages) {
                assertTrue(reached.getValue(stage).await(10, TimeUnit.SECONDS))
                val titles = pool.submit<List<String>> {
                    repository.rebuildLookupQuery()
                    repository.loadDictionaries(DictionaryType.Term).map { it.index.revision }
                }.get(5, TimeUnit.SECONDS)
                assertEquals("The installed dictionary stays usable during $stage", listOf(installed.revision), titles)
                release.getValue(stage).countDown()
            }
            assertEquals(1, update.get(10, TimeUnit.SECONDS).updatedCount)
        } finally {
            release.values.forEach { it.countDown() }
            pool.shutdownNow()
        }
        assertEquals("next", repository.loadDictionaries(DictionaryType.Term).single().index.revision)
        assertEquals(listOf(installed.title), storage.typeDirectory(DictionaryType.Term).list().orEmpty().toList())
    }

    @Test
    fun halfCopiedDictionaryIsNeverLoadedAndDoesNotBlockTheSameImport() {
        val filesDir = temporaryFolder.newFolder("ghost-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val terms = storage.typeDirectory(DictionaryType.Term)
        val index = DictionaryIndex("JMdict [2026-12-09]", 3, "rev")
        val ghost = ".${index.title}-copy-${UUID.randomUUID()}"
        writeDictionary(terms, ghost, index)
        // The old version also saved the ghost as an enabled dictionary.
        storage.saveConfig(
            DictionaryConfig(listOf(DictionaryConfig.DictionaryEntry(ghost, isEnabled = true, order = 0)), emptyList(), emptyList()),
        )
        val bridge = ImportingDictionaryNativeBridge()
        fun repository() = DictionaryRepository(
            filesDir, storage, DictionaryImportDataSource(bridge), DictionaryLookupQueryService(bridge),
        )

        assertEquals(emptyList<DictionaryInfo>(), repository().loadDictionaries(DictionaryType.Term))
        repository().ensureLookupQueryReady()
        assertEquals("The engine must not open half a dictionary", emptyList<String>(), bridge.termPaths.toList())
        assertFalse("Its space is freed", terms.resolve(ghost).exists())

        writeDictionary(terms, ghost, index)
        repository().importDictionary(ByteArrayInputStream(dictionaryArchive(index)))
        assertEquals(listOf(index.title), repository().loadDictionaries(DictionaryType.Term).map { it.path.name })
        assertEquals(listOf(terms.resolve(index.title).absolutePath), bridge.termPaths.toList())
    }

    @Test
    fun interruptedReplacementPutsTheOldDictionaryBackOrRemovesItsBackup() {
        val filesDir = temporaryFolder.newFolder("replacement-files")
        val storage = DictionaryStorageDataSource(filesDir)
        val terms = storage.typeDirectory(DictionaryType.Term)
        writeDictionary(terms, "$REPLACED_DICTIONARY_PREFIX${UUID.randomUUID()}", DictionaryIndex("Lost", 3, "old"))
        writeDictionary(terms, "$REPLACED_DICTIONARY_PREFIX${UUID.randomUUID()}", DictionaryIndex("Updated", 3, "old"))
        writeDictionary(terms, "Updated", DictionaryIndex("Updated", 3, "new"))
        val bridge = RecordingDictionaryNativeBridge()
        val repository = DictionaryRepository(
            filesDir, storage, DictionaryImportDataSource(bridge), DictionaryLookupQueryService(bridge),
        )

        repository.ensureLookupQueryReady()

        assertEquals(
            mapOf("Lost" to "old", "Updated" to "new"),
            repository.loadDictionaries(DictionaryType.Term).associate { it.path.name to it.index.revision },
        )
        assertEquals(setOf("Lost", "Updated"), terms.list().orEmpty().toSet())
        assertEquals(2, bridge.termPaths.size)
    }

    @Test
    fun recommendedDictionariesMatchIosList() {
        assertEquals(
            listOf("jmdict", "jmnedict", "jiten", "jitendex"),
            RecommendedDictionaries.map { it.id },
        )
        assertEquals(
            "https://github.com/yomidevs/jmdict-yomitan/releases/latest/download/JMdict_english_without_proper_names.json",
            RecommendedDictionaries.first { it.id == "jmdict" }.indexUrl,
        )
    }

    private fun writeDictionary(typeDirectory: File, fileName: String, title: String) {
        writeDictionary(
            typeDirectory = typeDirectory,
            fileName = fileName,
            index = DictionaryIndex(title = title, format = 3, revision = "rev"),
        )
    }

    private fun writeDictionary(typeDirectory: File, fileName: String, index: DictionaryIndex) {
        val dictionaryDir = typeDirectory.resolve(fileName)
        dictionaryDir.mkdirs()
        dictionaryDir.resolve("index.json").writeText(dictionaryIndexJson(index))
    }

    private fun updatableTestDictionaryIndex(): DictionaryIndex =
        DictionaryIndex(
            title = "JMdict [2026-01-01]",
            format = 3,
            revision = "JMdict.2026-01-01",
            isUpdatable = true,
            indexUrl = "https://example.invalid/JMdict_english.json",
            downloadUrl = "https://example.invalid/JMdict_english.zip",
        )

    private fun dictionaryArchive(index: DictionaryIndex): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("index.json"))
            zip.write(dictionaryIndexJson(index).toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun dictionaryIndexJson(index: DictionaryIndex): String =
        kotlinx.serialization.json.Json.encodeToString(DictionaryIndex.serializer(), index)

    private class FakeDictionaryRemoteDataSource(
        private val indexes: Map<String, DictionaryIndex>,
        private val archives: Map<String, ByteArray>,
    ) : DictionaryRemoteDataSource {
        val downloadedUrls = mutableListOf<String>()

        override fun fetchIndex(url: String): DictionaryIndex =
            indexes.getValue(url)

        override fun downloadArchive(url: String): InputStream {
            downloadedUrls += url
            return ByteArrayInputStream(archives.getValue(url))
        }
    }

    private open class ImportingDictionaryNativeBridge(
        private val result: NativeDictionaryImportResult = NativeDictionaryImportResult(
            success = true,
            title = "",
            termCount = 1,
            metaCount = 0,
            freqCount = 0,
            pitchCount = 0,
            mediaCount = 0,
        ),
    ) : RecordingDictionaryNativeBridge() {
        override fun importDictionary(zipPath: String, outputDir: String, lowRam: Boolean): NativeDictionaryImportResult {
            lowRamModes += lowRam
            val index = ZipFile(File(zipPath)).use { zip ->
                val entry = zip.getEntry("index.json")
                val json = zip.getInputStream(entry).use { it.readBytes().decodeToString() }
                kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString<DictionaryIndex>(json)
            }
            File(outputDir, "${index.title}/index.json").also { file ->
                file.parentFile!!.mkdirs()
                file.writeText(kotlinx.serialization.json.Json.encodeToString(DictionaryIndex.serializer(), index))
            }
            return result.copy(title = result.title.ifBlank { index.title })
        }
    }

    private open class RecordingDictionaryNativeBridge : DictionaryNativeBridge {
        var termPaths: Array<String> = emptyArray()
            private set
        var freqPaths: Array<String> = emptyArray()
            private set
        var pitchPaths: Array<String> = emptyArray()
            private set
        val lowRamModes = mutableListOf<Boolean>()
        var rebuildCount = 0
            private set

        override fun importDictionary(zipPath: String, outputDir: String, lowRam: Boolean): NativeDictionaryImportResult {
            lowRamModes += lowRam
            return NativeDictionaryImportResult(
                success = true,
                title = "",
                termCount = 1,
                metaCount = 0,
                freqCount = 0,
                pitchCount = 0,
                mediaCount = 0,
            )
        }

        override fun rebuildQuery(
            termPaths: Array<String>,
            freqPaths: Array<String>,
            pitchPaths: Array<String>,
        ) {
            rebuildCount += 1
            this.termPaths = termPaths
            this.freqPaths = freqPaths
            this.pitchPaths = pitchPaths
        }
    }
}
