package moe.antimony.hoshi.features.news

import moe.antimony.hoshi.network.HttpEndpoints
import java.io.StringReader
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * Reduces an extracted article fragment to the small XHTML vocabulary the reader needs.
 *
 * The WebView extractor already serializes the article container as XML, but a page can still
 * carry inline styles, event handlers, tracking pixels or elements the reader has no use for.
 * Everything not on the allow-list is unwrapped (its children survive) or dropped, attributes are
 * reduced to `src`/`alt` on images, and the result is re-serialized as
 * a well-formed fragment. When the input is not parseable XML at all the caller falls back to
 * [paragraphsFromText].
 */
object NewsArticleXhtml {
    private const val XHTML_NS = "http://www.w3.org/1999/xhtml"

    /** Elements kept as-is. Anything else is unwrapped, except [DROPPED], whose subtree is removed. */
    private val ALLOWED = setOf(
        "p", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "blockquote", "figure", "figcaption",
        "ruby", "rt", "rp", "rb", "br", "img", "strong", "em", "b", "i", "table", "thead", "tbody", "tr", "td", "th", "div",
    )
    private val DROPPED = setOf(
        "script", "style", "nav", "header", "footer", "aside", "iframe", "form", "button", "input", "select",
        "textarea", "svg", "noscript", "video", "audio", "canvas", "object", "embed", "template", "head", "link", "meta",
    )

    /**
     * Returns the sanitized fragment, or null when [xhtml] is not well-formed XML. With
     * [fullWidthDigits], ASCII digits in text become full-width so they stay upright when the
     * reader shows the article vertically; attributes such as image URLs are untouched.
     */
    fun sanitize(
        xhtml: String,
        fullWidthDigits: Boolean = false,
        embeddedImage: (String) -> String? = { null },
    ): String? {
        val document = parse(xhtml) ?: return null
        val output = newDocument()
        val root = output.createElementNS(XHTML_NS, "div")
        output.appendChild(root)
        copyChildren(document.documentElement, root, output, fullWidthDigits, embeddedImage)
        dropEmptyBlocks(root)
        if (root.textContent.isNullOrBlank() && root.getElementsByTagName("img").length == 0) return null
        return serializeChildren(root)
    }

    /**
     * The headline as inline XHTML with its ruby kept, for the saved article's own `<h1>`, or
     * null when [xhtml] is not well-formed or carries no text. Wrapping heading/paragraph elements
     * are unwrapped and images dropped; links and spans lose their tags like everywhere else.
     */
    fun sanitizeTitle(xhtml: String, fullWidthDigits: Boolean = false): String? {
        val document = parse(xhtml) ?: return null
        val output = newDocument()
        val root = output.createElementNS(XHTML_NS, "div")
        output.appendChild(root)
        copyChildren(document.documentElement, root, output, fullWidthDigits)
        var container = root
        while (container.childNodes.length == 1) {
            val only = container.firstChild as? Element ?: break
            if (only.localName !in TITLE_WRAPPERS) break
            container = only
        }
        val images = container.getElementsByTagName("img")
        for (index in images.length - 1 downTo 0) images.item(index).let { it.parentNode?.removeChild(it) }
        if (container.textContent.isNullOrBlank()) return null
        return serializeChildren(container)
    }

    /** Escapes [text] into one `<p>` per non-blank line for the plain-text fallback. */
    fun paragraphsFromText(text: String, fullWidthDigits: Boolean = false): String =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n") { "<p>${escape(if (fullWidthDigits) fullWidthDigits(it) else it)}</p>" }

    /**
     * ASCII digits as their full-width forms (`4` → `４`). Japanese vertical text rotates ASCII
     * digits on their side; full-width digits stand upright there and read normally horizontally.
     */
    fun fullWidthDigits(text: String): String {
        if (text.none { it in '0'..'9' }) return text
        return buildString(text.length) {
            for (char in text) append(if (char in '0'..'9') (FULL_WIDTH_ZERO + (char - '0')).toChar() else char)
        }
    }

    fun escape(text: String): String = buildString(text.length) {
        var index = 0
        while (index < text.length) {
            val code = text.codePointAt(index)
            index += Character.charCount(code)
            if (code in 0x10000..0x10ffff) {
                appendCodePoint(code)
                continue
            }
            if (code !in 0x20..0xd7ff && code !in 0xe000..0xfffd && code != 9 && code != 10 && code != 13) continue
            val char = code.toChar()
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(char)
            }
        }
    }

    private fun copyChildren(
        from: Node, to: Element, output: Document, fullWidthDigits: Boolean,
        embeddedImage: (String) -> String? = { null },
    ) {
        var child = from.firstChild
        while (child != null) {
            when (child.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    val text = child.nodeValue.orEmpty()
                    to.appendChild(output.createTextNode(if (fullWidthDigits) fullWidthDigits(text) else text))
                }
                Node.ELEMENT_NODE -> {
                    val element = child as Element
                    val name = element.localName?.lowercase() ?: element.tagName.substringAfter(':').lowercase()
                    when {
                        name in DROPPED -> Unit
                        name in ALLOWED -> {
                            val copy = output.createElementNS(XHTML_NS, name)
                            if (name == "img") {
                                val src = element.getAttribute("src").trim()
                                val image = if (src.length <= MAX_DATA_URI && RASTER_DATA.matches(src)) src else {
                                    val https = if (src.startsWith("http://", true)) "https://" + src.substring(7) else src
                                    if (HttpEndpoints.publicHttps(https)) embeddedImage(https) else null
                                }
                                if (image == null) {
                                    child = child.nextSibling
                                    continue
                                }
                                copy.setAttribute("src", image)
                                element.getAttribute("alt").takeIf { it.isNotBlank() }?.let { copy.setAttribute("alt", it) }
                            }
                            to.appendChild(copy)
                            copyChildren(element, copy, output, fullWidthDigits, embeddedImage)
                        }
                        // Unknown inline/structural wrappers (span, a, section, main, article...) are unwrapped.
                        else -> copyChildren(element, to, output, fullWidthDigits, embeddedImage)
                    }
                }
                else -> Unit
            }
            child = child.nextSibling
        }
    }

    /** Removes block elements that ended up with no text and no image, e.g. emptied wrappers. */
    private fun dropEmptyBlocks(root: Element) {
        val blocks = listOf("p", "div", "li", "ul", "ol", "blockquote", "figure", "h1", "h2", "h3", "h4", "h5", "h6")
        var removed = true
        while (removed) {
            removed = false
            for (tag in blocks) {
                val nodes = root.getElementsByTagName(tag)
                val toRemove = (0 until nodes.length).map { nodes.item(it) as Element }
                    .filter { it.textContent.isNullOrBlank() && it.getElementsByTagName("img").length == 0 && it.getElementsByTagName("br").length == 0 }
                toRemove.forEach { it.parentNode?.removeChild(it); removed = true }
            }
        }
    }

    private fun parse(xml: String): Document? = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val builder = factory.newDocumentBuilder()
        builder.setErrorHandler(null)
        builder.parse(InputSource(StringReader(xml)))
    }.getOrNull()

    private fun newDocument(): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().newDocument()

    /** Generated legacy article documents already contain sanitized markup. Change only image sources. */
    internal fun localizeIllustrations(xhtml: String, localPath: (String) -> String?): String {
        if (!xhtml.contains("<img") || !xhtml.contains("https://")) return xhtml
        val document = parse(xhtml) ?: return xhtml
        val images = document.getElementsByTagNameNS(XHTML_NS, "img")
        var changed = false
        for (index in 0 until images.length) {
            val image = images.item(index) as Element
            val path = localPath(image.getAttribute("src")) ?: continue
            image.setAttribute("src", path)
            changed = true
        }
        if (!changed) return xhtml
        val writer = StringWriter()
        xmlTransformer().transform(DOMSource(document), StreamResult(writer))
        return writer.toString()
    }

    private fun xmlTransformer() = TransformerFactory.newInstance().newTransformer().apply {
        setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        setOutputProperty(OutputKeys.METHOD, "xml")
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }

    private fun serializeChildren(root: Element): String {
        val transformer = xmlTransformer()
        val out = StringBuilder()
        var child = root.firstChild
        while (child != null) {
            val writer = StringWriter()
            transformer.transform(DOMSource(child), StreamResult(writer))
            out.append(writer.toString())
            child = child.nextSibling
        }
        // Each top-level element was serialized on its own, so the namespace declaration repeats;
        // the wrapper document declares it once instead.
        return out.toString().replace(" xmlns=\"$XHTML_NS\"", "").trim()
    }

    private val RASTER_DATA = Regex("""data:image/(?:png|jpeg|webp|gif);base64,[A-Za-z0-9+/=\s]+""", RegexOption.IGNORE_CASE)
    private const val MAX_DATA_URI = 200_000
    private const val FULL_WIDTH_ZERO = 0xFF10
    private val TITLE_WRAPPERS = setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "div")
}
