package moe.antimony.hoshi.mokuro

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import java.io.File

/**
 * Parses the `mokuro.json` sidecar — the raw mokuro tool output, copied verbatim into the
 * book directory by the importer — into a [MokuroBook].
 *
 * Kotlin decodes the structured OCR JSON and applies the shared default size to recognized text.
 */
class MokuroBookParser {
    private val json = Json { ignoreUnknownKeys = true }

    // Single-entry cache keyed by (sidecar path, mtime, size). The book-open path parses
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
        val mtime = sidecar.lastModified()
        val size = sidecar.length()
        cached?.let { hit ->
            if (hit.path == path && hit.mtime == mtime && hit.size == size) return hit.book
        }
        val raw = sidecar.inputStream().buffered().use { json.decodeFromStream<RawMokuro>(it) }
        // A volume reuses a small set of glyph heights. Cross the native bridge once and
        // keep each block's source order and index as the pages are converted.
        val originalSizes = raw.pages.asSequence().flatMap { it.blocks.asSequence() }
            .map { it.fontSize.toInt() }.distinct().toList()
        val defaultSizes = if (originalSizes.isEmpty()) emptyMap() else
            originalSizes.zip(MangaSmallTextRules.fontSizes(originalSizes, enabled = true)).toMap()
        val pages = raw.pages.mapIndexed { index, page -> page.toMokuroPage(index, defaultSizes) }
        require(pages.isNotEmpty()) { "mokuro.json contains no pages" }
        val book = MokuroBook(
            title = raw.volume?.ifBlank { null }
                ?: raw.title?.ifBlank { null }
                ?: bookRoot.nameWithoutExtension,
            pages = pages,
            coverImagePath = pages.firstOrNull()?.imagePath,
        )
        cached = CachedParse(path = path, mtime = mtime, size = size, book = book)
        return book
    }

    private data class CachedParse(
        val path: String,
        val mtime: Long,
        val size: Long,
        val book: MokuroBook,
    )
}

private fun RawMokuroPage.toMokuroPage(index: Int, defaultSizes: Map<Int, Int>): MokuroPage =
    MokuroPage(
        index = index,
        imagePath = imgPath,
        imageWidth = imgWidth,
        imageHeight = imgHeight,
        // mapIndexed so each box remembers its ORIGINAL mokuro block index; mapNotNull drops
        // unusable blocks, which would otherwise silently renumber every later bubble and break
        // the offline pre-translation addresses (`p{page}b{block}`).
        textBoxes = blocks.mapIndexedNotNull { blockIndex, block ->
            block.toMokuroTextBox(blockIndex, defaultSizes.getValue(block.fontSize.toInt()))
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
