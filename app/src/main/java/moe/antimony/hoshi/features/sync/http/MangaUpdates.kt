package moe.antimony.hoshi.features.sync.http

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import moe.antimony.hoshi.features.ai.PRETRANSLATIONS_FILENAME
import moe.antimony.hoshi.features.ai.PretranslationStore
import moe.antimony.hoshi.storage.writeSidecarAtomically

/** Only these fields can change. An empty lines list suppresses a false detection without
 * renumbering any other bubble. Image paths, page order and dimensions are immutable. */
@Serializable
internal data class OcrCorrection(
    val lines: List<String>,
    val box: List<Int>? = null,
    val vertical: Boolean? = null,
    val fontSize: Int? = null,
)

@Serializable
internal data class MangaUpdate(
    val version: Int,
    val syncId: String,
    val kind: String,
    val baseSha256: String,
    val revision: Int,
    val previousSha256: String? = null,
    val ocr: Map<String, OcrCorrection> = emptyMap(),
    val entries: Map<String, PretranslationEntryBlob?> = emptyMap(),
)

private const val MAX_PATCH_BYTES = 4 * 1024 * 1024
private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
private val address = Regex("p(0|[1-9][0-9]{0,6})b(0|[1-9][0-9]{0,6})")
private val updateKey = Regex("books/([A-Za-z0-9_.-]{1,64})/updates/(mokuro|translations)/([0-9a-f]{64})/([0-9]{8})")
internal fun isMangaUpdateKey(key: String) = updateKey.matches(key)

internal fun ByteArray.digest() = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { "%02x".format(it) }

/** Validate the legacy bootstrap before it can replace a base with installed deltas. */
internal fun checkedTranslationBase(
    bytes: ByteArray,
    syncId: String,
    etag: String?,
    size: Long?,
): String {
    if (size != null && size != bytes.size.toLong() ||
        etag != null && etag.matches(Regex("sha256:[0-9a-f]{64}")) && etag != "sha256:" + bytes.digest()
    ) throw HttpSyncException("Offline translations changed during sync for $syncId.")
    val body = bytes.decodeToString(throwOnInvalidSequence = true)
    val blob = sourceJson.decodeFromString<PretranslationsBlob>(body)
    if (blob.version !in 1..PretranslationStore.SUPPORTED_BLOB_VERSION ||
        blob.entries.values.none { it.text.isNotBlank() && it.translation.isNotBlank() } ||
        (blob.syncId.isNotEmpty() && blob.syncId != syncId)
    ) throw HttpSyncException("Invalid offline translations for $syncId.")
    return body
}

internal fun File.sidecarDigest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

// Keep both original files byte-identical for the normal sync engine. A single atomic
// rename commits the combined edits and the high-water mark together, even on a crash.
internal enum class MangaLayer(val wireName: String, val baseName: String, val filename: String) {
    OCR("mokuro", MOKURO_SIDECAR_FILE, ".hoshi-mokuro-updates.json"),
    LESSONS("translations", PRETRANSLATIONS_FILENAME, ".hoshi-translation-updates.json");

    fun read(root: File): MangaUpdate? = installed(root)?.combined

    // A full re-OCR can shift blocks while the old translation base remains on disk.
    // Only use a corrected address as an alias if the original source there still matches.
    fun alignedTexts(root: File, blob: PretranslationsBlob): Map<String, String> {
        val snapshot = installed(root) ?: return emptyMap()
        return snapshot.combined.ocr.filterKeys { key ->
            val source = snapshot.originals[key]
            source != null && source == blob.entries[key]?.text
        }.mapValues { (_, edit) -> edit.lines.joinToString("\n").trim() }
    }

    private fun installed(root: File): InstalledUpdate? {
        val file = root.resolve(filename)
        if (!file.isFile) return null
        return runCatching {
            val metadata = sourceJson.decodeFromString<BookMetadata>(root.resolve("metadata.json").readText())
            val id = syncIdForMetadata(metadata)
            readInstalled(file, root.resolve(baseName).sidecarDigest())
                ?.takeIf { it.combined.syncId == id && it.combined.kind == wireName }
        }.getOrNull()
    }
}

@Serializable
private data class InstalledUpdate(
    val head: String,
    val combined: MangaUpdate,
    val originals: Map<String, String> = emptyMap(),
)

private fun readInstalled(file: File, base: String): InstalledUpdate? {
    if (!file.isFile || file.length() !in 1..MAX_CACHE_BYTES.toLong()) return null
    return runCatching { Json.decodeFromString<InstalledUpdate>(file.readText()) }.getOrNull()
        ?.takeIf { it.combined.version == 1 && it.combined.baseSha256 == base && it.combined.revision > 0 }
}

/** Keyed by sync ID so a bootstrap plus any number of patches names each book once. */
@Serializable
data class MangaPackChanges(
    val translations: Map<String, String> = emptyMap(),
    val mokuro: Map<String, String> = emptyMap(),
    val epubTranslations: Map<String, String> = emptyMap(),
) {
    operator fun plus(other: MangaPackChanges) =
        MangaPackChanges(translations + other.translations, mokuro + other.mokuro, epubTranslations + other.epubTranslations)
}

/** The automatic pass can finish before the user taps Sync. Keep its titles until
 * the next visible result, even if the process exits or the account changes. */
internal class MangaUpdateNotices(private val directory: File) {
    private fun file(account: String) = directory.resolve("manga-updates-$account.json")

    @Serializable
    private data class Pending(val receipt: String, val changes: MangaPackChanges)

    private fun load(file: File): Pending? = runCatching {
        Json.decodeFromString<Pending>(file.readText())
    }.getOrNull()

    @Synchronized
    fun record(account: String?, changes: MangaPackChanges) {
        if (account == null || !account.matches(Regex("[0-9a-f]{64}"))) return
        val file = file(account)
        val all = (load(file)?.changes ?: MangaPackChanges()) + changes
        val pending = Pending(java.util.UUID.randomUUID().toString(), all)
        writeSidecarAtomically(file, Json.encodeToString(Pending.serializer(), pending))
    }

    @Synchronized
    fun collect(settings: HttpSyncSettings, result: HttpSyncResult): HttpSyncResult {
        val file = file(httpSyncCacheIdentity(settings.baseUrl, settings.bearerToken))
        val pending = load(file) ?: return result
        val all = pending.changes + result.mangaPacks
        return result.copy(mangaPacks = all, downloadedPretranslations = all.translations.size,
            downloadedSentenceTranslations = all.epubTranslations.size,
            onPacksShown = { acknowledge(file, pending.receipt) })
    }

    @Synchronized
    private fun acknowledge(file: File, receipt: String) {
        if (load(file)?.receipt == receipt) file.delete()
    }
}

internal data class MangaUpdateResult(
    val ocr: MutableMap<String, String> = mutableMapOf(),
    val lessons: MutableMap<String, String> = mutableMapOf(),
    val failures: MutableMap<String, String> = mutableMapOf(),
)

/** Called after ordinary payload and pack imports. Both engines reuse their existing
 * listing, so polling costs no extra requests. Cloud-only books wait until installed. */
internal suspend fun BookRepository.syncMangaUpdates(
    transport: HttpSyncKvTransport,
    listing: List<HttpSyncKvKeyMeta>,
    locks: HttpSyncBookLocks,
    onInstalled: (String?, MangaPackChanges) -> Unit = { _, _ -> },
): MangaUpdateResult {
    val result = MangaUpdateResult()
    if (listing.isEmpty()) return result
    val installed = loadBookEntries().associateBy { syncIdForMetadata(it.metadata) }
    for ((prefix, items) in listing.groupBy { it.key.substringBeforeLast('/') }) {
        val match = updateKey.matchEntire(items.first().key) ?: continue
        val (id, kind, base) = match.destructured
        val entry = installed[id] ?: continue
        if (!entry.root.resolve(MOKURO_SIDECAR_FILE).isFile) continue
        val layer = MangaLayer.entries.single { it.wireName == kind }
        try {
            val file = entry.root.resolve(layer.baseName)
            if (!file.isFile || file.sidecarDigest() != base) continue
            val target = entry.root.resolve(layer.filename)
            val installedHead = readInstalled(target, base)
            val previous = installedHead?.takeIf { it.combined.syncId == id && it.combined.kind == kind }
            val revisions = items.associateBy { it.key.substringAfterLast('/').toInt() }
            require(revisions.size == items.size && 0 !in revisions)
            val start = previous?.combined?.revision ?: 0
            if (start > 0) {
                require(revisions[start]?.etag == "sha256:" + requireNotNull(previous).head) { "Published revision changed" }
            }
            if (revisions.keys.max() == start) continue
            var head = previous?.head
            val ocr = previous?.combined?.ocr.orEmpty().toMutableMap()
            val lessons = previous?.combined?.entries.orEmpty().toMutableMap()
            var changes = previous?.combined
            var sizeEstimate = if (previous == null) 0L else target.length()
            val dimensions by lazy { sourcePages(entry.root) }
            for (rev in start + 1..revisions.keys.max()) {
                val meta = requireNotNull(revisions[rev]) { "Missing update $rev" }
                require(meta.size in 1..MAX_PATCH_BYTES.toLong())
                val bytes = requireNotNull(transport.getBounded(meta.key, MAX_PATCH_BYTES)).body
                val hash = bytes.digest()
                require(meta.size == bytes.size.toLong() && meta.etag == "sha256:$hash") { "Update checksum mismatch" }
                val change = Json.decodeFromString<MangaUpdate>(bytes.decodeToString(throwOnInvalidSequence = true))
                require(change.version == 1 && change.syncId == id && change.kind == kind &&
                    change.baseSha256 == base && change.revision == rev && change.previousSha256 == head)
                change.validate(layer, dimensions)
                ocr.putAll(change.ocr)
                lessons.putAll(change.entries)
                head = hash
                changes = change.copy(ocr = ocr, entries = lessons)
                sizeEstimate += bytes.size
                if (sizeEstimate > MAX_CACHE_BYTES) {
                    // Repeated rewrites of one bubble need only one stored record.
                    sizeEstimate = Json.encodeToString(MangaUpdate.serializer(), changes).toByteArray().size.toLong()
                    require(sizeEstimate <= MAX_CACHE_BYTES)
                }
            }
            val originals = ocr.keys.associateWith { key ->
                val (page, block) = requireNotNull(address.matchEntire(key)).destructured
                dimensions[page.toInt()].blocks[block.toInt()].lines.joinToString("\n").trim()
            }
            val encoded = Json.encodeToString(InstalledUpdate.serializer(),
                InstalledUpdate(requireNotNull(head), requireNotNull(changes), originals))
            require(encoded.toByteArray().size <= MAX_CACHE_BYTES)
            locks.withBookLock(entry.root) {
                currentCoroutineContext().ensureActive()
                val current = loadMetadata(entry.root)
                require(current?.id == entry.metadata.id && syncIdForMetadata(current) == id &&
                    file.sidecarDigest() == base && readInstalled(target, base)?.head == installedHead?.head) {
                    "Book changed during update"
                }
                writeSidecarAtomically(target, encoded)
                PretranslationStore.refreshIfLoaded(entry.root)
            }
            val titles = if (layer == MangaLayer.OCR) result.ocr else result.lessons
            titles[id] = entry.displayTitle
            val book = mapOf(id to entry.displayTitle)
            onInstalled(transport.cacheIdentity, if (layer == MangaLayer.OCR) MangaPackChanges(mokuro = book)
                else MangaPackChanges(translations = book))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            result.failures[prefix] = "$id/$kind update failed (${e.javaClass.simpleName})"
        }
    }
    return result
}

@Serializable
private data class SourcePages(val pages: List<SourcePage>)

@Serializable
private data class SourcePage(
    val img_width: Int = 0,
    val img_height: Int = 0,
    val blocks: List<SourceBlock> = emptyList(),
)

@Serializable
private data class SourceBlock(val lines: List<String> = emptyList())

private val sourceJson = Json { ignoreUnknownKeys = true }

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
private fun sourcePages(root: File) = root.resolve(MOKURO_SIDECAR_FILE).inputStream().buffered().use {
    sourceJson.decodeFromStream<SourcePages>(it).pages
}

private fun MangaUpdate.validate(layer: MangaLayer, pages: List<SourcePage>) {
    fun page(key: String): SourcePage {
        val (p, b) = requireNotNull(address.matchEntire(key)).destructured
        return pages[p.toInt()].also { require(b.toInt() in it.blocks.indices) }
    }
    when (layer) {
        MangaLayer.OCR -> {
            require(entries.isEmpty() && ocr.isNotEmpty())
            for ((id, edit) in ocr) {
                val p = page(id)
                require(edit.lines.size <= 256 && edit.lines.all { it.isNotBlank() && it.length <= 4096 })
                edit.fontSize?.let { require(it in 1..4096) }
                edit.box?.let {
                    require(it.size == 4 && it[0] >= 0 && it[1] >= 0 && it[0] < it[2] && it[1] < it[3] &&
                        it[2] <= p.img_width && it[3] <= p.img_height)
                }
            }
        }
        MangaLayer.LESSONS -> {
            require(ocr.isEmpty() && entries.isNotEmpty())
            for ((id, entry) in entries) {
                page(id)
                if (entry != null) {
                    require(entry.text.isNotBlank() && entry.translation.isNotBlank() && entry.explanation.isNotBlank())
                    require(entry.hash == PretranslationStore.textHash(entry.text))
                }
            }
        }
    }
}
