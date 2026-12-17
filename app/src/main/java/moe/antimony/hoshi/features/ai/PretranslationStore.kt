package moe.antimony.hoshi.features.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.MangaLayer
import moe.antimony.hoshi.features.sync.http.PretranslationEntryBlob
import moe.antimony.hoshi.features.sync.http.PretranslationsBlob
import java.io.File
import java.security.MessageDigest

/** On-disk name of a book's offline translation cache, synced from `books/{syncId}/pretranslations`. */
const val PRETRANSLATIONS_FILENAME: String = "pretranslations.json"

/** One resolved offline translation for a bubble. */
data class Pretranslation(
    val bubbleText: String,
    val translation: String,
    val explanation: String,
    /** The model that produced it, so a cached reply is never mistaken for a live one. */
    val model: String,
) {
    /**
     * The popup renders Markdown, so present the translation and explanation the same way the
     * online tutor prompt does.
     */
    val markdownResponse: String
        get() = if (explanation.isBlank()) translation else "$translation\n\n$explanation"
}

/**
 * Reads the per-volume offline translation cache and resolves a tapped speech bubble to its
 * pre-computed translation + explanation.
 *
 * These are produced ahead of time by the desktop tool (tools/pretranslate in the iOS repo) and
 * are strictly a read-only cache: nothing here writes to `ai_chat_log.json`, because a cache hit is
 * not a conversation the user had.
 *
 * Bubble addressing: the primary key is the bubble's mokuro address, `p{page}b{block}`, carried
 * through the page HTML as `data-hoshi-block`. Because that address comes from the OCR file it is
 * identical on every device and survives re-imports. The stored text hash guards against a re-OCR
 * having changed what the address points at; when it has, a whole-text match is tried instead.
 *
 * Mirrors the iOS `PretranslationStore`.
 */
object PretranslationStore {

    /** Highest blob version this build understands; see the Python writer's BLOB_VERSION. */
    const val SUPPORTED_BLOB_VERSION: Int = 1

    private class Loaded(
        val blob: PretranslationsBlob,
        /** Secondary index: source-text hash -> entry, for when block indices have shifted. */
        val byHash: Map<String, PretranslationEntryBlob>,
        val originalTexts: Map<String, String>,
        val ocrTexts: Map<String, String>,
        val removed: Set<String>,
    )

    private val revision = MutableStateFlow(0L)
    internal val studyRevisions = revision.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Keyed by book directory path. A volume's blob is a few hundred KB and only one book is open
     * at a time, so caching the parsed form avoids re-reading on every bubble tap.
     */
    private val cache = HashMap<String, Loaded?>()
    // Imports return canonical roots, directory listings can return an alias of that root.
    // Resolve it once off the tap path so either spelling refreshes the same loaded snapshot.
    private val paths = HashMap<String, String>()
    @Synchronized
    private fun keyFor(root: File) = paths.getOrPut(root.absolutePath) {
        runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
    }

    /** Drops the cached parse for a book (called after sync writes a fresh blob). */
    @Synchronized
    fun invalidate(bookRoot: File) {
        cache.remove(keyFor(bookRoot))
        revision.value++
    }

    /** Sync already runs on IO. Keep the old snapshot usable until the replacement is ready. */
    internal fun refreshIfLoaded(bookRoot: File) {
        val key = keyFor(bookRoot)
        val old = synchronized(this) {
            if (!cache.containsKey(key)) return
            cache[key]
        }
        val refreshed = readFromDisk(bookRoot)
        synchronized(this) {
            if (cache.containsKey(key) && cache[key] === old) {
                cache[key] = refreshed
                revision.value++
            }
        }
    }

    @Synchronized
    fun invalidateAll() {
        cache.clear()
        paths.clear()
        revision.value++
    }

    /**
     * Parses and caches a book's blob ahead of time.
     *
     * Call this off the main thread when the reader opens: the blob can be a few MB, and
     * [lookup] is invoked synchronously from the bubble-tap handler on the UI thread.
     */
    @Synchronized
    fun preload(bookRoot: File) {
        load(bookRoot)
    }

    /** Prepare only the visible page on IO. Its callback reads immutable maps without taking the store lock. */
    internal fun prepareStudyWords(bookRoot: File, blocks: Map<String, String>): MangaStudyWordAt? {
        val version = revision.value
        val entries = synchronized(this) { load(bookRoot)?.blob?.entries } ?: return null
        val words = blocks.mapValues { (id, text) ->
            // A translation may fall back to an older OCR string or an identical line elsewhere.
            // A word boundary needs the current text at this exact address.
            val entry = entries[id]?.takeIf { it.text == text } ?: return@mapValues emptyMap()
            runCatching { mangaStudyWords(text, entry.explanation) }.getOrDefault(emptyMap())
        }
        return { id, text, offset ->
            if (revision.value == version && blocks[id] == text) words[id]?.get(offset) else null
        }
    }

    /** True when this book has any offline translations available. */
    @Synchronized
    fun hasPretranslations(bookRoot: File): Boolean = load(bookRoot) != null

    /** Number of cached bubbles for the book, for settings/diagnostics display. */
    @Synchronized
    fun count(bookRoot: File): Int = load(bookRoot)?.blob?.entries?.size ?: 0

    /**
     * Resolves a tapped bubble.
     *
     * @param blockId the bubble's `p{page}b{block}` address, when the reader knew it.
     * @param bubbleText the OCR text actually tapped; validates the hit and acts as a fallback key.
     */
    @Synchronized
    fun lookup(bookRoot: File, blockId: String?, bubbleText: String): Pretranslation? {
        val loaded = load(bookRoot) ?: return null
        val trimmed = bubbleText.trim()
        if (trimmed.isEmpty()) return null
        val wantedHash = textHash(trimmed)

        if (!blockId.isNullOrEmpty()) {
            if (blockId in loaded.removed) return null
            val entry = loaded.blob.entries[blockId]
            // Trust the address only while the text still matches. A blob generated before a
            // re-OCR would otherwise hand back a neighbouring line with total confidence.
            if (entry != null && (entry.hash == wantedHash || entry.text == trimmed ||
                    loaded.originalTexts[blockId] == trimmed || loaded.ocrTexts[blockId] == trimmed)) {
                return entry.toPretranslation(loaded.blob.model)
            }
            if (blockId in loaded.ocrTexts || blockId in loaded.originalTexts) return null
        }
        // Either no address (an older page render) or the address went stale — fall back to the
        // text itself. Identical lines elsewhere in the volume share a translation, which is the
        // right answer for a bubble whose entire content is "うん".
        return loaded.byHash[wantedHash]?.toPretranslation(loaded.blob.model)
    }

    private fun PretranslationEntryBlob.toPretranslation(model: String) = Pretranslation(
        bubbleText = text,
        translation = translation,
        explanation = explanation,
        model = model,
    )

    private fun load(bookRoot: File): Loaded? {
        val key = keyFor(bookRoot)
        if (cache.containsKey(key)) return cache[key]
        val loaded = readFromDisk(bookRoot)
        cache[key] = loaded
        return loaded
    }

    private fun readFromDisk(bookRoot: File): Loaded? {
        val file = File(bookRoot, PRETRANSLATIONS_FILENAME)
        if (!file.isFile) return null
        val blob = runCatching {
            json.decodeFromString(PretranslationsBlob.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        // Every field decodes leniently, so an unknown future shape would otherwise present as a
        // blob with zero entries and silently serve nothing instead of falling back to the live
        // path. Reject it outright instead.
        if (blob.version > SUPPORTED_BLOB_VERSION || blob.entries.isEmpty()) return null
        val patch = MangaLayer.LESSONS.read(bookRoot)
            ?.takeIf { blob.syncId.isEmpty() || it.syncId == blob.syncId }
        val originals = mutableMapOf<String, String>()
        val removed = mutableSetOf<String>()
        val effective = if (patch == null) blob else {
            val entries = blob.entries.toMutableMap()
            for ((key, value) in patch.entries) {
                if (value == null) {
                    entries.remove(key)
                    removed += key
                } else {
                    // A translation can arrive before the OCR, or while the old page is open.
                    // Only accept that exact old text at its original address.
                    entries.put(key, value)?.let { originals[key] = it.text }
                }
            }
            blob.copy(entries = entries)
        }
        if (effective.entries.isEmpty()) return null
        val byHash = HashMap<String, PretranslationEntryBlob>(effective.entries.size)
        for (entry in effective.entries.values) {
            byHash.putIfAbsent(entry.hash, entry)
        }
        val ocrTexts = MangaLayer.OCR.alignedTexts(bookRoot, blob)
        return Loaded(effective, byHash, originals, ocrTexts, removed)
    }

    /**
     * Short sha256 of the source Japanese. Must match the writer in
     * tools/pretranslate/hoshi_pretranslate/blob.py (`sha256(...).hexdigest()[:16]`) and the iOS
     * reader's `PretranslationStore.textHash`.
     */
    fun textHash(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
}
