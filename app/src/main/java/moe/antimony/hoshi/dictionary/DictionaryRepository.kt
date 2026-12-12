package moe.antimony.hoshi.dictionary

import android.content.ContentResolver
import android.net.Uri
import de.manhhao.hoshi.LookupResult
import java.io.File
import java.io.InputStream

internal class DictionaryRepository(
    filesDir: File,
    private val storage: DictionaryStorageDataSource = DictionaryStorageDataSource(filesDir),
    private val importDataSource: DictionaryImportDataSource = DictionaryImportDataSource(),
    private val lookupQueryService: DictionaryLookupQueryService = DictionaryLookupQueryService(),
    private val remoteDataSource: DictionaryRemoteDataSource = UrlDictionaryRemoteDataSource(),
) {
    companion object {
        internal val lookupQueryLock = Any()
    }
    private val defaultDictionariesLock = Any()

    @Volatile
    private var lookupQueryReady = false

    fun loadDictionaries(type: DictionaryType): List<DictionaryInfo> =
        synchronized(lookupQueryLock) { storage.loadDictionaries(type) }

    fun updatableDictionaries(): List<DictionaryUpdateCandidate> =
        synchronized(lookupQueryLock) { storage.updatableDictionaries() }

    fun importDictionary(contentResolver: ContentResolver, uri: Uri, lowRamImport: Boolean = false): Unit = synchronized(lookupQueryLock) {
        val imported = importDataSource.importDictionaryByDetectedTypes(
            contentResolver = contentResolver,
            uri = uri,
            importRootDirectory = storage.importRootDirectory(),
            typeDirectories = typeDirectories(),
            lowRamImport = lowRamImport,
            shouldSkip = { type, index -> storage.hasDictionaryWithIndex(type, index) },
        ).values.sumOf { it.size }
        if (imported > 0) {
            storage.saveConfigFromStorage()
            rebuildLookupQuery()
        }
    }

    fun importDictionary(input: InputStream, lowRamImport: Boolean = false): Unit = synchronized(lookupQueryLock) {
        val imported = importDataSource.importDictionaryByDetectedTypes(
            input = input,
            importRootDirectory = storage.importRootDirectory(),
            typeDirectories = typeDirectories(),
            lowRamImport = lowRamImport,
            shouldSkip = { type, index -> storage.hasDictionaryWithIndex(type, index) },
        ).values.sumOf { it.size }
        if (imported > 0) {
            storage.saveConfigFromStorage()
            rebuildLookupQuery()
        }
    }

    fun setDictionaryEnabled(type: DictionaryType, fileName: String, enabled: Boolean): Unit = synchronized(lookupQueryLock) {
        val config = storage.configWithDictionaryEnabled(type, fileName, enabled)
        storage.saveConfig(config)
        rebuildLookupQuery()
    }

    fun deleteDictionary(type: DictionaryType, fileName: String): Unit = synchronized(lookupQueryLock) {
        // Drop native references to the files before unlinking them. JNI media reads and
        // rebuildQuery already use the same native-session monitor.
        storage.saveConfig(storage.configWithDictionaryEnabled(type, fileName, false))
        rebuildLookupQueryLocked()
        storage.deleteDictionary(type, fileName)
        storage.saveConfigFromStorage()
    }

    fun moveDictionary(type: DictionaryType, fromIndex: Int, toIndex: Int): Unit = synchronized(lookupQueryLock) {
        val config = storage.configWithDictionaryMoved(type, fromIndex, toIndex)
        storage.saveConfig(config)
        rebuildLookupQuery()
    }

    fun updateDictionaries(
        lowRamImport: Boolean = false,
        onProgress: (DictionaryUpdateProgress) -> Unit = {},
    ): DictionaryUpdateSummary {
        val candidates = updatableDictionaries()
        var updatedCount = 0
        val renames = mutableListOf<DictionaryRename>()
        candidates.forEach { candidate ->
            val installed = candidate.dictionary
            val installedIndex = installed.index
            onProgress(DictionaryUpdateProgress(DictionaryUpdateStage.Checking, installedIndex.title))
            val remoteIndex = remoteDataSource.fetchIndex(installedIndex.indexUrl)
            if (remoteIndex.revision == installedIndex.revision) return@forEach

            onProgress(DictionaryUpdateProgress(DictionaryUpdateStage.Downloading, remoteIndex.title))
            val replacement = remoteDataSource.downloadArchive(remoteIndex.downloadUrl).use { input ->
                onProgress(DictionaryUpdateProgress(DictionaryUpdateStage.Importing, remoteIndex.title))
                synchronized(lookupQueryLock) {
                    // A deletion, update or reorder may have happened while the network was busy.
                    val current = storage.loadDictionaries(candidate.type).firstOrNull {
                        it.path == installed.path && it.index == installedIndex
                    } ?: return@forEach
                    val original = storage.currentConfig()
                    val directory = storage.typeDirectory(candidate.type)
                    val replacement = try {
                        importDataSource.importDictionaryWithResult(
                            input = input,
                            typeDirectory = directory,
                            lowRamImport = lowRamImport,
                            beforeCommit = { incomingNames ->
                                // Use the actual staged name, even if it differs from the remote index.
                                // An update may replace only its own folder, never a neighbour.
                                val name = incomingNames.singleOrNull() ?: throw IllegalStateException()
                                if (name != current.path.name && directory.resolve(name).exists()) {
                                    throw IllegalStateException()
                                }
                            },
                            activate = { imported ->
                                storage.saveConfig(
                                    storage.configWithImportedDictionaryReplacing(
                                        candidate.type, imported.fileName, current.isEnabled, current.order,
                                    ),
                                )
                                if (imported.fileName != current.path.name) {
                                    storage.saveConfig(
                                        storage.configWithDictionaryEnabled(candidate.type, current.path.name, false),
                                    )
                                }
                                rebuildLookupQueryLocked()
                            },
                        ).single()
                    } catch (error: Throwable) {
                        runCatching {
                            storage.saveConfig(original)
                            rebuildLookupQueryLocked()
                        }.exceptionOrNull()?.let(error::addSuppressed)
                        throw error
                    }
                    if (replacement.fileName != current.path.name) {
                        storage.deleteDictionary(candidate.type, current.path.name)
                        storage.saveConfigFromStorage()
                    }
                    replacement
                }
            }
            if (replacement.index.title != installedIndex.title) {
                renames += DictionaryRename(
                    oldTitle = installedIndex.title,
                    newTitle = replacement.index.title,
                )
            }
            updatedCount += 1
        }
        return DictionaryUpdateSummary(
            checkedCount = candidates.size,
            updatedCount = updatedCount,
            renamedDictionaries = renames,
        )
    }

    /**
     * Resumes the starter set without downloading dictionaries a previous attempt installed.
     * Serialized so a second setup prompt (another activity instance) waits and then skips them.
     */
    fun importDefaultDictionaries(
        lowRamImport: Boolean = false,
        onProgress: (DictionaryUpdateProgress) -> Unit = {},
    ) = synchronized(defaultDictionariesLock) {
        DefaultDictionaries.forEach { dictionary ->
            val alreadyInstalled = loadDictionaries(dictionary.type).any { it.index.indexUrl == dictionary.indexUrl }
            if (!alreadyInstalled) {
                importRecommendedDictionaries(listOf(dictionary), lowRamImport, onProgress)
            }
        }
    }

    fun importRecommendedDictionaries(
        dictionaries: List<RecommendedDictionary>,
        lowRamImport: Boolean = false,
        onProgress: (DictionaryUpdateProgress) -> Unit = {},
    ) {
        dictionaries.forEach { dictionary ->
            onProgress(DictionaryUpdateProgress(DictionaryUpdateStage.Fetching, dictionary.name))
            val remoteIndex = remoteDataSource.fetchIndex(dictionary.indexUrl)
            onProgress(DictionaryUpdateProgress(DictionaryUpdateStage.Downloading, remoteIndex.title))
            remoteDataSource.downloadRecommended(dictionary, remoteIndex.downloadUrl).use { input ->
                onProgress(DictionaryUpdateProgress(DictionaryUpdateStage.Importing, remoteIndex.title))
                synchronized(lookupQueryLock) {
                    val imported = importDataSource.importDictionaryWithResult(
                        input = input,
                        typeDirectory = storage.typeDirectory(dictionary.type),
                        lowRamImport = lowRamImport,
                        shouldSkip = { index -> storage.hasDictionaryWithIndex(dictionary.type, index) },
                    )
                    if (imported.isNotEmpty()) {
                        storage.saveConfigFromStorage()
                        rebuildLookupQueryLocked()
                    }
                }
            }
        }
    }

    fun rebuildLookupQuery() {
        synchronized(lookupQueryLock) {
            rebuildLookupQueryLocked()
        }
    }

    fun ensureLookupQueryReady() {
        if (lookupQueryReady) return
        synchronized(lookupQueryLock) {
            if (!lookupQueryReady) {
                rebuildLookupQueryLocked()
            }
        }
    }

    fun lookup(text: String, maxResults: Int = 16, scanLength: Int = 16): List<LookupResult> {
        ensureLookupQueryReady()
        return LookupEngine.lookup(text, maxResults, scanLength)
    }

    fun dictionaryStyles(): Map<String, String> {
        ensureLookupQueryReady()
        return LookupEngine.dictionaryStyles()
    }

    private fun rebuildLookupQueryLocked() {
        lookupQueryService.rebuild(
            termDictionaries = storage.enabledDictionaryPaths(DictionaryType.Term),
            frequencyDictionaries = storage.enabledDictionaryPaths(DictionaryType.Frequency),
            pitchDictionaries = storage.enabledDictionaryPaths(DictionaryType.Pitch),
        )
        lookupQueryReady = true
    }

    private fun typeDirectories(): Map<DictionaryType, File> =
        DictionaryType.entries.associateWith { type -> storage.typeDirectory(type) }
}
