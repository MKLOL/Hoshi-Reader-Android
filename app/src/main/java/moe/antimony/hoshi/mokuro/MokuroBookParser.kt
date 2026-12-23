package moe.antimony.hoshi.mokuro

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import moe.antimony.hoshi.features.sync.http.MangaLayer
import moe.antimony.hoshi.features.sync.http.OcrCorrection
import moe.antimony.hoshi.features.sync.http.syncIdForMetadata
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

/**
 * Parses the `mokuro.json` sidecar — the raw mokuro tool output, copied verbatim into the
 * book directory by the importer — into a [MokuroBook].
 *
 * Kotlin decodes the structured OCR JSON and applies the shared default size to recognized text.
 */
class MokuroBookParser {
    private val json = Json { ignoreUnknownKeys = true }

    // Single-entry cache keyed by source and installed corrections. The book-open path parses
    // the same mokuro.json twice in quick succession — once in BookshelfRepository to write
    // metadata sidecars, once in MangaReaderLoader when navigation lands on the reader.
    // Coalesces those into one parse + decode. Cleared automatically when the file changes.
    @Volatile private var cached: CachedParse? = null

    /** Parses [bookRoot]/`mokuro.json`. Throws if the directory is not a mokuro book. */
    @OptIn(ExperimentalSerializationApi::class)
    fun parse(bookRoot: File): MokuroBook {
        val sidecar = bookRoot.resolve(MOKURO_SIDECAR_FILE)
        require(sidecar.isFile) { "Not a mokuro book directory: ${bookRoot.absolutePath}" }
        val path = sidecar.absolutePath
        val source = sidecar.stamp()
        val overlay = bookRoot.resolve(MangaLayer.OCR.filename).stamp()
        // Opening a volume rewrites lastAccess between the shelf and reader parses. Only a
        // different sync identity can change which corrections apply to the same source.
        val syncId = if (overlay == null) null else runCatching {
            syncIdForMetadata(json.decodeFromString<BookMetadata>(bookRoot.resolve("metadata.json").readText()))
        }.getOrNull()
        cached?.let { hit ->
            if (hit.path == path && source != null && hit.source == source &&
                hit.overlay == overlay && hit.syncId == syncId
            ) return hit.book
        }
        val edits = MangaLayer.OCR.read(bookRoot)?.ocr.orEmpty()
        val raw = sidecar.inputStream().buffered().use { json.decodeFromStream<RawMokuro>(it) }
        // A volume reuses a small set of glyph heights. Cross the native bridge once and
        // keep each block's source order and index as the pages are converted.
        val originalSizes = raw.pages.asSequence().flatMap { it.blocks.asSequence() }
            .map { it.fontSize.toInt() }.plus(edits.values.mapNotNull { it.fontSize }).distinct().toList()
        val defaultSizes = if (originalSizes.isEmpty()) emptyMap() else
            originalSizes.zip(MangaSmallTextRules.fontSizes(originalSizes, enabled = true)).toMap()
        val pages = raw.pages.mapIndexed { index, page -> page.toMokuroPage(index, defaultSizes, edits) }
        require(pages.isNotEmpty()) { "mokuro.json contains no pages" }
        val book = MokuroBook(
            title = raw.volume?.ifBlank { null }
                ?: raw.title?.ifBlank { null }
                ?: bookRoot.nameWithoutExtension,
            pages = pages,
            coverImagePath = pages.firstOrNull()?.imagePath,
        )
        cached = CachedParse(path, source, overlay, syncId, book)
        return book
    }

    // The updater uses atomic rename. Include inode identity for same-size writes in one tick.
    private data class Stamp(val key: Any?, val modified: java.nio.file.attribute.FileTime, val size: Long)
    private fun File.stamp(): Stamp? = if (!isFile) null else runCatching {
        val attrs = Files.readAttributes(toPath(), BasicFileAttributes::class.java)
        Stamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size())
    }.getOrNull()

    private data class CachedParse(
        val path: String,
        val source: Stamp?,
        val overlay: Stamp?,
        val syncId: String?,
        val book: MokuroBook,
    )
}

/** Whether two book folders hold the same scans with the same recognized text. */
@OptIn(ExperimentalSerializationApi::class)
internal fun sameMokuroVolume(one: File, other: File): Boolean = runCatching {
    val json = Json { ignoreUnknownKeys = true }
    fun pages(root: File) = root.resolve(MOKURO_SIDECAR_FILE).inputStream().buffered().use { json.decodeFromStream<RawMokuro>(it) }.pages
    val pages = pages(one)
    pages == pages(other) && pages.all { page -> sameBytes(one.resolve(page.imgPath), other.resolve(page.imgPath)) }
}.getOrDefault(false)

private fun sameBytes(one: File, other: File): Boolean {
    if (!one.isFile || !other.isFile || one.length() != other.length()) return false
    val left = ByteArray(64 * 1024)
    val right = ByteArray(left.size)
    java.io.DataInputStream(one.inputStream()).use { a ->
        java.io.DataInputStream(other.inputStream()).use { b ->
            var remaining = one.length()
            while (remaining > 0) {
                val count = minOf(remaining, left.size.toLong()).toInt()
                a.readFully(left, 0, count)
                b.readFully(right, 0, count)
                if (!left.contentEquals(right)) return false
                remaining -= count
            }
        }
    }
    return true
}

private fun RawMokuroPage.toMokuroPage(
    index: Int,
    defaultSizes: Map<Int, Int>,
    edits: Map<String, OcrCorrection>,
): MokuroPage =
    MokuroPage(
        index = index,
        imagePath = imgPath,
        imageWidth = imgWidth,
        imageHeight = imgHeight,
        // mapIndexed so each box remembers its ORIGINAL mokuro block index; mapNotNull drops
        // unusable blocks, which would otherwise silently renumber every later bubble and break
        // the offline pre-translation addresses (`p{page}b{block}`).
        textBoxes = blocks.mapIndexedNotNull { blockIndex, block ->
            val correction = if (edits.isEmpty()) null else edits["p${index}b$blockIndex"]
            if (correction?.lines?.isEmpty() == true) return@mapIndexedNotNull null
            val effective = if (correction == null) block else block.copy(
                lines = correction.lines,
                box = correction.box?.map(Int::toDouble) ?: block.box,
                vertical = correction.vertical ?: block.vertical,
                fontSize = correction.fontSize?.toDouble() ?: block.fontSize,
            )
            effective.toMokuroTextBox(blockIndex, defaultSizes.getValue(effective.fontSize.toInt()))
        },
    )

private fun RawMokuroBlock.toMokuroTextBox(blockIndex: Int, defaultFontSize: Int): MokuroTextBox? {
    if (box.size < 4) return null
    // mokuro stores box as [xMin, yMin, xMax, yMax] in image-pixel coordinates.
    val xMin = box[0]
    val yMin = box[1]
    val xMax = box[2]
    val yMax = box[3]
    val width = (xMax - xMin).toInt().coerceAtLeast(0)
    val height = (yMax - yMin).toInt().coerceAtLeast(0)
    return MokuroTextBox(
        left = xMin.toInt(),
        top = yMin.toInt(),
        width = width,
        height = height,
        fontSize = defaultFontSize,
        vertical = vertical,
        lines = lines,
        blockIndex = blockIndex,
        originalFontSize = fontSize.toInt().coerceAtLeast(1),
    )
}

/** Default image-space size retained for cached and legacy Mokuro boxes. */
@Suppress("UNUSED_PARAMETER")
internal fun clampMokuroFontSize(
    mokuroFontSize: Double,
    boxWidth: Int,
    boxHeight: Int,
    vertical: Boolean,
    lines: List<String>,
): Int = mangaRevealFontSize(mokuroFontSize.toInt(), enabled = true)

// --- Raw mokuro tool schema (mokuro >= 0.2.x). Unknown fields are ignored so newer
// mokuro versions keep parsing; only the fields the reader needs are modelled here. ---

@Serializable
private data class RawMokuro(
    val title: String? = null,
    val volume: String? = null,
    val pages: List<RawMokuroPage> = emptyList(),
)

@Serializable
private data class RawMokuroPage(
    @SerialName("img_width") val imgWidth: Int = 0,
    @SerialName("img_height") val imgHeight: Int = 0,
    @SerialName("img_path") val imgPath: String = "",
    val blocks: List<RawMokuroBlock> = emptyList(),
)

@Serializable
private data class RawMokuroBlock(
    /** [xMin, yMin, xMax, yMax] in image pixels. */
    val box: List<Double> = emptyList(),
    val vertical: Boolean = false,
    @SerialName("font_size") val fontSize: Double = 0.0,
    val lines: List<String> = emptyList(),
)
