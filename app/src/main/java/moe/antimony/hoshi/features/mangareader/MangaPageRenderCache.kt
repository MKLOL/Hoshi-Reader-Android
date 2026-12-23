package moe.antimony.hoshi.features.mangareader

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.reader.ReaderSelectionScripts
import moe.antimony.hoshi.mokuro.MangaSmallTextRules
import moe.antimony.hoshi.mokuro.MokuroBook
import moe.antimony.hoshi.mokuro.MokuroPage

internal data class MangaPageRenderConfig(
    val backgroundCssColor: String,
    val scanNonJapaneseText: Boolean,
    val eInkMode: Boolean,
    val viewportCssWidth: Int,
    val viewportCssHeight: Int,
    /** See ReaderSettings.mangaSingleTapLookup — flips the tap handler's first-tap behavior. */
    val singleTapLookup: Boolean = false,
    /** See ReaderSettings.mangaUseNotoSansJp — when true, emits an explicit font-family. */
    val useNotoSansJpFont: Boolean = false,
    /** See ReaderSettings.mangaShowCopyButton — off hides Copy and enlarges Translate. */
    val showCopyButton: Boolean = false,
    val enlargeSmallText: Boolean = true,
    val smallTextAmount: Int = MangaSmallTextRules.defaults.amount,
    val smallTextThreshold: Int = MangaSmallTextRules.defaults.threshold,
    val selectionScript: String = ReaderSelectionScripts.source(),
    val showFurigana: Boolean = true,
    val textSizePreview: Boolean = false,
    val translateLabel: String = "",
    val copyLabel: String = "",
    /** The most characters one tap may look up. */
    val scanLength: Int = DictionarySettings().scanLength,
)

/**
 * Small LRU cache for generated manga page HTML.
 *
 * Mokuro pages can contain many OCR text boxes, so generating the HTML for every page turn
 * on the Compose update path can become visible on large volumes. This cache lets the live
 * page reuse HTML that the adjacent-page preloader already built on an IO/background turn.
 */
internal class MangaPageRenderCache(
    private val maxEntries: Int = 6,
    val imageLoader: MangaImageLoaderBackend? = null,
    private val furiganaGenerator: (String) -> List<MangaFuriganaSpan> = MangaFurigana::annotations,
) {
    private val lock = Any()
    private val entries = object : LinkedHashMap<MangaPageRenderKey, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MangaPageRenderKey, String>): Boolean =
            size > maxEntries.coerceAtLeast(1)
    }

    /**
     * The page's HTML for its image's current file version. With an [imageLoader] this reads file
     * metadata, so call it off the main thread.
     */
    fun htmlFor(page: MokuroPage, config: MangaPageRenderConfig): String =
        htmlFor(page, config, imageLoader?.imageUrl(page) ?: MangaPageHtml.encodeImagePath(page.imagePath))

    /**
     * Previously prepared HTML, without disk access, HTML generation or tokenization. Returns
     * null on a cache miss; callers prepare it with [htmlFor] in the background. This also keeps
     * the tokenizer's first dictionary load off the Compose/main-thread path.
     */
    fun knownHtmlFor(page: MokuroPage, config: MangaPageRenderConfig): String? {
        val imageUrl = if (imageLoader == null) {
            MangaPageHtml.encodeImagePath(page.imagePath)
        } else {
            imageLoader.knownImageUrl(page) ?: return null
        }
        return synchronized(lock) { entries[MangaPageRenderKey(page.index, config, imageUrl)] }
    }

    private fun htmlFor(page: MokuroPage, config: MangaPageRenderConfig, imageUrl: String): String {
        val key = MangaPageRenderKey(page.index, config, imageUrl)
        synchronized(lock) {
            entries[key]?.let { return it }
        }

        val furigana = if (config.showFurigana) {
            page.textBoxes.associate { box ->
                box.blockIndex to furiganaGenerator(box.lines.joinToString("\n"))
            }
        } else {
            emptyMap()
        }
        val html = MangaPageHtml.build(
            page = page,
            backgroundCssColor = config.backgroundCssColor,
            selectionScript = config.selectionScript,
            scanNonJapaneseText = config.scanNonJapaneseText,
            eInkMode = config.eInkMode,
            viewportCssWidth = config.viewportCssWidth,
            viewportCssHeight = config.viewportCssHeight,
            singleTapLookup = config.singleTapLookup,
            useNotoSansJpFont = config.useNotoSansJpFont,
            showCopyButton = config.showCopyButton,
            enlargeSmallText = config.enlargeSmallText,
            smallTextAmount = config.smallTextAmount,
            smallTextThreshold = config.smallTextThreshold,
            textSizePreview = config.textSizePreview,
            translateLabel = config.translateLabel,
            copyLabel = config.copyLabel,
            imageUrl = imageUrl,
            furigana = furigana,
            scanLength = config.scanLength,
        )

        synchronized(lock) {
            entries[key]?.let { return it }
            entries[key] = html
        }
        return html
    }

    suspend fun preloadAdjacentPages(
        book: MokuroBook,
        pageIndexes: List<Int>,
        config: MangaPageRenderConfig,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        withContext(ioDispatcher) {
            pageIndexes
                .distinct()
                .mapNotNull { pageIndex -> book.pages.getOrNull(pageIndex) }
                .forEach { page ->
                    ensureActive()
                    htmlFor(page, config)
                }
        }
    }

    fun cachedPageCount(): Int = synchronized(lock) { entries.size }

    fun contains(pageIndex: Int, config: MangaPageRenderConfig): Boolean =
        synchronized(lock) { entries.keys.any { it.pageIndex == pageIndex && it.config == config } }

    private data class MangaPageRenderKey(
        val pageIndex: Int,
        val config: MangaPageRenderConfig,
        val imageUrl: String,
    )
}
