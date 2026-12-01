package moe.antimony.hoshi.features.news

/**
 * Built-in easy-Japanese news sources. Users can disable any of them and add their own RSS feeds
 * through [NewsSettingsRepository]; those custom sources carry `builtIn = false`.
 */
object NewsSourceCatalog {
    const val NHK_EASY_ID = "nhk-easy"
    const val WATANOC_ID = "watanoc"
    const val MATCHA_EASY_ID = "matcha-easy"
    const val NHK_EASIER_ID = "nhk-easier"
    const val SLOW_COMMUNICATION_ID = "slow-communication"

    /** Independent easy-Japanese sites with dated RSS listings accessible outside Japan. */
    val nhkEasier = NewsSource(
        id = NHK_EASIER_ID,
        name = "NHK Easier",
        homepage = "https://nhkeasier.com/",
        listing = NewsListing.Rss("https://nhkeasier.com/feed/"),
        hints = NewsExtractionHints(
            articleSelectors = listOf("article"),
            titleSelectors = listOf("article h3"),
            removeSelectors = listOf("h3", "nav", "footer", "aside", "table.links"),
        ),
    )

    val slowCommunication = NewsSource(
        id = SLOW_COMMUNICATION_ID,
        name = "Slow Communication",
        homepage = "https://slow-communication.jp/",
        listing = NewsListing.Rss("https://slow-communication.jp/news/feed/"),
        hints = NewsExtractionHints(
            articleSelectors = listOf("article"),
            titleSelectors = listOf("h1"),
            removeSelectors = listOf("nav", "footer", "aside", ".reaction-container", ".share-area"),
        ),
    )

    /**
     * NHK NEWS WEB EASY moved to a client-rendered site in 2025 whose news API needs a session
     * token, so both the listing and the articles are read from the rendered page. Outside Japan
     * the site first shows an access notice whose acknowledgment runs through a sign-in redirect;
     * the extractor clicks it, but the listing has not been reachable from abroad in testing, so
     * the source starts disabled and says so in its name.
     */
    val nhkEasy = NewsSource(
        id = NHK_EASY_ID,
        name = "NHK NEWS WEB EASY (Japan only)",
        enabledByDefault = false,
        homepage = "https://news.web.nhk/news/easy/",
        listing = NewsListing.WebPage(
            url = "https://news.web.nhk/news/easy/",
            articleUrlPattern = """https://news\.web\.nhk/news/easy/(ne\d+)/\1\.html""",
        ),
        hints = NewsExtractionHints(
            articleSelectors = listOf("article", "main"),
            titleSelectors = listOf("h1"),
            removeSelectors = listOf("nav", "header", "footer", "aside", "video", "audio", "button"),
            readySelector = "article p, main p",
            acknowledgeSelector = "button[data-erpccontent-start-button-abroad]",
        ),
    )

    val watanoc = NewsSource(
        id = WATANOC_ID,
        name = "Watanoc",
        // Its RSS feed ends in 2016. Keep the archive available as an optional source.
        enabledByDefault = false,
        homepage = "https://watanoc.com/",
        listing = NewsListing.Rss("https://watanoc.com/feed"),
        hints = NewsExtractionHints(
            articleSelectors = listOf(".entry-content", "article"),
            titleSelectors = listOf("h1.entry-title", "h1"),
            removeSelectors = listOf(".sharedaddy", ".jp-relatedposts", ".wp-block-buttons", "nav", "footer", "aside"),
        ),
    )

    val matchaEasy = NewsSource(
        id = MATCHA_EASY_ID,
        name = "MATCHA Easy Japanese",
        homepage = "https://matcha-jp.com/easy",
        listing = NewsListing.WebPage(
            url = "https://matcha-jp.com/easy",
            articleUrlPattern = """https://matcha-jp\.com/easy/\d+""",
        ),
        hints = NewsExtractionHints(
            articleSelectors = listOf(".article-body", ".p-article__body", "article", "main"),
            titleSelectors = listOf("h1"),
            removeSelectors = listOf(
                "nav", "header", "footer", "aside", ".c-ad", ".ad", "[class*=\"share\"]",
                "[class*=\"breadcrumb\"]", "[class*=\"tagList\"]", "[class*=\"tag-list\"]", ".tags", "[class*=\"related\"]",
            ),
        ),
    )

    val builtIn: List<NewsSource> = listOf(nhkEasier, slowCommunication, nhkEasy, watanoc, matchaEasy)

    const val SHARED_LINK_ID = "shared-link"

    /** Pseudo-source for article URLs shared into the app from a browser; never listed. */
    val sharedLink = NewsSource(
        id = SHARED_LINK_ID,
        name = "Shared link",
        homepage = "",
        listing = NewsListing.None,
        builtIn = true,
        enabledByDefault = true,
    )

    /** The built-in source that owns [url], or [sharedLink] when none matches. */
    fun sourceForUrl(url: String): NewsSource {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()?.trimEnd('.') ?: return sharedLink
        return builtIn.firstOrNull { source ->
            val domain = java.net.URI(source.homepage).host.removePrefix("www.")
            host == domain || host.endsWith(".$domain")
        } ?: sharedLink
    }

    /** Only first-party, built-in dynamic publishers retain browser sessions. */
    internal fun trustedWebListing(source: NewsSource, url: String): NewsSource? =
        builtInById(source.id)?.takeIf { it.listing is NewsListing.WebPage && sourceForUrl(url) == it }

    fun builtInById(id: String): NewsSource? = builtIn.firstOrNull { it.id == id }

    /** A user-added RSS feed. The id is derived from the URL so re-adding the same feed is idempotent. */
    fun customRss(name: String, url: String): NewsSource = NewsSource(
        id = "rss-" + sha256Hex(url.trim()).take(16),
        name = name.trim().ifEmpty { url.trim() },
        homepage = url.trim(),
        listing = NewsListing.Rss(url.trim()),
        builtIn = false,
    )
}

internal fun NewsSource.ownsWebNavigation(host: String?): Boolean {
    val domain = host?.lowercase()?.trimEnd('.') ?: return false
    return when (id) {
        NewsSourceCatalog.NHK_EASY_ID -> domain.endsWith(".nhk") || domain == "nhk.or.jp" || domain.endsWith(".nhk.or.jp")
        NewsSourceCatalog.MATCHA_EASY_ID -> domain == "matcha-jp.com" || domain.endsWith(".matcha-jp.com")
        else -> false
    }
}
