package moe.antimony.hoshi.features.web

import moe.antimony.hoshi.network.HttpEndpoints
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MAX_ADDRESS_LENGTH = 8192
private val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private val numericLabel = Regex("([0-9]+|0x[0-9a-f]*)")
private val search = "https://duckduckgo.com/".toHttpUrl()

internal fun Char.isUnsafeWebCharacter(): Boolean =
    isISOControl() || this == '\u061C' || this in '\u200B'..'\u200F' || this in '\u2028'..'\u202E' ||
        this in '\u2066'..'\u2069' || this == '\uFEFF'

private fun String.authorityPart(): String =
    substringBefore('/').substringBefore('?').substringBefore('#')

/** Only the address field can turn a string into a search or upgrade typed HTTP. */
internal fun webAddress(input: String): String? {
    if (input.length > MAX_ADDRESS_LENGTH || input.any { it.isUnsafeWebCharacter() || it == '\\' }) return null
    val text = input.trim()
    if (text.isEmpty() || text.startsWith('/')) return null
    if (text.startsWith("https://", ignoreCase = true)) return safeWebUrl(text)
    if (text.startsWith("http://", ignoreCase = true)) return safeWebUrl("https://" + text.substring(7))

    // Never send a malformed address, credentials or a non-web URI to a search provider.
    val authority = text.authorityPart()
    if ('@' in authority || "://" in text) return null
    val domain = '.' in authority && authority.none(Char::isWhitespace)
    if (scheme.containsMatchIn(text) && !domain) return null
    if (domain || authority.startsWith('[')) return safeWebUrl("https://$text")
    return search.newBuilder().addQueryParameter("q", text).build().toString()
        .takeIf { it.length <= MAX_ADDRESS_LENGTH }
}

/** Navigation, history and bookmarks use the same canonical HTTPS address. Never repairs a bad scheme. */
internal fun safeWebUrl(url: String): String? {
    if (url.length > MAX_ADDRESS_LENGTH || !url.startsWith("https://", ignoreCase = true)) return null
    if (url.any { it.isUnsafeWebCharacter() || it == '\\' }) return null
    val authority = url.substring(8).authorityPart()
    if (authority.isEmpty() || authority.any { it.isWhitespace() || it == '@' || it == '%' }) return null
    if (authority.endsWith(':') || authority.substringAfterLast(':', "").startsWith('+')) return null
    val parsed = url.toHttpUrlOrNull() ?: return null
    val host = parsed.host.trimEnd('.')
    if (host == "appassets.androidplatform.net" || host.endsWith(".appassets.androidplatform.net")) return null
    // Chromium interprets octal, hexadecimal and short numeric hosts as addresses.
    // Require a full decimal dotted quad before applying the app's local-address policy.
    if (numericLabel.matches(host.substringAfterLast('.'))) {
        val octets = host.split('.')
        if (octets.size != 4 || octets.any { it.toIntOrNull()?.toString() != it }) return null
    }
    val canonical = parsed.toString()
    // publicHttps also excludes the reader and dictionary origin (hoshi.local and subdomains).
    return canonical.takeIf { it.length <= MAX_ADDRESS_LENGTH && HttpEndpoints.publicHttps(it) }
}
