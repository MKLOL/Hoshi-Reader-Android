package moe.antimony.hoshi.dictionary

import android.content.ContentResolver
import android.net.Uri
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.importing.validateImportFile
import java.io.File
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.zip.ZipFile

/** A converted archive that is not installed yet. Closing it removes whatever was not committed. */
internal class StagedDictionaries(
    val root: File,
    val types: Set<DictionaryType>,
    private val cleanupLease: AutoCloseable,
) : AutoCloseable {
    override fun close() {
        root.deleteRecursively()
        cleanupLease.close()
    }
}

internal class DictionaryImportDataSource(
    private val nativeBridge: DictionaryNativeBridge = HoshiDictionaryNativeBridge,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private companion object {
        /** A large conversion needs hundreds of megabytes, so only one runs at a time. */
        val conversionLock = Any()
    }

    fun importDictionary(
        contentResolver: ContentResolver,
        uri: Uri,
        typeDirectory: File,
        lowRamImport: Boolean = false,
        shouldSkip: (DictionaryIndex) -> Boolean = { false },
    ): Boolean {
        contentResolver.validateImportFile(uri, ImportFileType.DictionaryArchive)
        return contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Unable to open dictionary file." }
            importDictionary(input, typeDirectory, lowRamImport, shouldSkip)
        }
    }

    fun importDictionary(
        input: InputStream,
        typeDirectory: File,
        lowRamImport: Boolean = false,
        shouldSkip: (DictionaryIndex) -> Boolean = { false },
    ): Boolean = stageDictionary(input, typeDirectory, lowRamImport, shouldSkip)
        ?.use { commitDictionaries(it, typeDirectory) }.orEmpty().isNotEmpty()

    fun stageDictionary(
        contentResolver: ContentResolver,
        uri: Uri,
        workDirectory: File,
        lowRamImport: Boolean = false,
    ): StagedDictionaries {
        contentResolver.validateImportFile(uri, ImportFileType.DictionaryArchive)
        val input = requireNotNull(contentResolver.openInputStream(uri)) { "Unable to open dictionary file." }
        return requireNotNull(stageDictionary(input, workDirectory, lowRamImport))
    }

    /**
     * Copies and converts an archive beside the installed dictionaries, which can take minutes.
     * Nothing is installed until the result is committed. Null when [shouldSkip] accepts its index.
     */
    fun stageDictionary(
        input: InputStream,
        workDirectory: File,
        lowRamImport: Boolean = false,
        shouldSkip: ((DictionaryIndex) -> Boolean)? = null,
    ): StagedDictionaries? {
        workDirectory.mkdirs()
        val importId = UUID.randomUUID()
        val tempZip = workDirectory.resolve(".dictionary-import-$importId.zip")
        val stagingRoot = workDirectory.resolve(".dictionary-import-$importId")
        val cleanupLease = moe.antimony.hoshi.features.storage.StorageCleanupWork.hold(workDirectory)
        var staged: StagedDictionaries? = null
        try {
            input.use { source ->
                tempZip.outputStream().use { output -> source.copyTo(output) }
            }
            if (shouldSkip?.invoke(readDictionaryIndexFromZip(tempZip)) == true) return null
            stagingRoot.mkdirs()
            val result = synchronized(conversionLock) {
                nativeBridge.importDictionary(tempZip.absolutePath, stagingRoot.absolutePath, lowRamImport)
            }
            require(result.success) { "Failed to import dictionary." }
            staged = StagedDictionaries(stagingRoot, result.detectedTypes(), cleanupLease)
            return staged
        } finally {
            tempZip.delete()
            if (staged == null) {
                stagingRoot.deleteRecursively()
                cleanupLease.close()
            }
        }
    }

    private fun readDictionaryIndexFromZip(zipFile: File): DictionaryIndex {
        ZipFile(zipFile).use { zip ->
            val entry = zip.getEntry("index.json")
                ?: error("Unable to read dictionary index.")
            zip.getInputStream(entry).use { input ->
                return json.decodeFromString<DictionaryIndex>(input.readBytes().decodeToString())
            }
        }
    }

    fun commitDictionaries(
        staged: StagedDictionaries,
        typeDirectory: File,
        shouldSkip: (DictionaryIndex) -> Boolean = { false },
        beforeCommit: (List<String>) -> Unit = {},
        activate: (ImportedDictionary) -> Unit = {},
    ): List<ImportedDictionary> {
        val importedDictionaries = staged.directories()
        beforeCommit(importedDictionaries.map { it.name })
        return importedDictionaries.mapNotNull { stagedDictionary ->
            val imported = importedDictionary(stagedDictionary)
            if (shouldSkip(imported.index)) return@mapNotNull null
            commitStagedDictionary(stagedDictionary, typeDirectory.resolve(stagedDictionary.name)) { activate(imported) }
            imported
        }
    }

    fun commitDictionariesByType(
        staged: StagedDictionaries,
        typeDirectories: Map<DictionaryType, File>,
        shouldSkip: (DictionaryType, DictionaryIndex) -> Boolean = { _, _ -> false },
    ): Map<DictionaryType, List<ImportedDictionary>> {
        require(staged.types.isNotEmpty()) { "Failed to detect dictionary type." }
        val stagedDictionaries = staged.directories()
        return staged.types.associateWith { type ->
            val typeDirectory = requireNotNull(typeDirectories[type]) { "Missing ${type.directoryName} dictionary directory." }
            typeDirectory.mkdirs()
            stagedDictionaries.mapNotNull { stagedDictionary ->
                val imported = importedDictionary(stagedDictionary)
                if (shouldSkip(type, imported.index)) {
                    null
                } else {
                    // Only an archive with several types needs copies. The last type takes the original.
                    val source = if (type == staged.types.last()) stagedDictionary else {
                        staged.root.resolve(".copy-${UUID.randomUUID()}").also {
                            copyDirectory(stagedDictionary.toPath(), it.toPath())
                        }
                    }
                    commitStagedDictionary(source, typeDirectory.resolve(stagedDictionary.name))
                    imported
                }
            }
        }.filterValues { it.isNotEmpty() }
    }

    private fun StagedDictionaries.directories(): List<File> =
        root.listFiles()?.filter(File::isDirectory).orEmpty()
            .also { require(it.isNotEmpty()) { "Failed to import dictionary." } }

    private fun importedDictionary(directory: File) = ImportedDictionary(
        fileName = directory.name,
        index = readDictionaryIndexFile(directory.resolve("index.json")),
    )

    private fun readDictionaryIndexFile(indexFile: File): DictionaryIndex =
        json.decodeFromString<DictionaryIndex>(indexFile.readText())

    private fun commitStagedDictionary(stagedDictionary: File, target: File, activate: () -> Unit = {}) {
        val replacementBackup = target.takeIf(File::exists)?.let { existing ->
            requireNotNull(target.parentFile).resolve("$REPLACED_DICTIONARY_PREFIX${UUID.randomUUID()}")
                .also { backup -> moveReplacing(existing, backup) }
        }
        try {
            moveReplacing(stagedDictionary, target)
            // Keep the original recoverable until the native lookup engine accepts its replacement.
            activate()
            replacementBackup?.deleteRecursively()
        } catch (error: Throwable) {
            target.deleteRecursively()
            if (replacementBackup?.exists() == true) {
                moveReplacing(replacementBackup, target)
            }
            throw error
        }
    }

    private fun copyDirectory(source: Path, target: Path) {
        Files.walkFileTree(
            source,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.createDirectories(target.resolve(source.relativize(dir)))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.copy(file, target.resolve(source.relativize(file)), StandardCopyOption.REPLACE_EXISTING)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun moveReplacing(source: File, target: File) {
        runCatching {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.recoverCatching { error ->
            if (error !is AtomicMoveNotSupportedException) throw error
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.getOrThrow()
    }
}

private fun NativeDictionaryImportResult.detectedTypes(): Set<DictionaryType> =
    buildSet {
        if (termCount > 0) add(DictionaryType.Term)
        if (freqCount > 0) add(DictionaryType.Frequency)
        if (pitchCount > 0) add(DictionaryType.Pitch)
    }
