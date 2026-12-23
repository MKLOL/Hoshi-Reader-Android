package moe.antimony.hoshi.features.web

import java.util.Locale
import moe.antimony.hoshi.network.HttpEndpoints
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MAX_ADDRESS_LENGTH = 8192
private val foreignScheme = Regex(
    "^(?:https?|ftp|wss?|file|content|data|blob|filesystem|about|chrome|view-source|javascript|vbscript|" +
        "intent|android-app|market|mailto|tel|sms|smsto|mms|geo):",
    RegexOption.IGNORE_CASE,
)
private val ipv6Address = Regex("^\\[[0-9A-Fa-f:.]+](?::[0-9]+)?$")
private val numericLabel = Regex("([0-9]+|0x[0-9a-f]*)")
private val search = "https://duckduckgo.com/".toHttpUrl()

/** Endings that make a bare name with a dot an address. Any other name needs a path, a port or a scheme. */
private val siteEndings: Set<String> = buildSet {
    Locale.getISOCountries().mapTo(this) { it.lowercase(Locale.ROOT) }
    addAll(
        ("uk eu su ac com net org info biz name pro edu gov mil int arpa mobi asia jobs museum app dev page web " +
            "blog shop store site online website space tech cloud wiki news press media network systems digital " +
            "design studio live stream club live top xyz vip icu work team agency company group inc ltd academy " +
            "education school social chat codes software solutions services support center foundation global " +
            "health bio link click email host games game moe tokyo osaka nagoya yokohama kyoto okinawa ryukyu " +
            "google youtube goog art pics gallery photos video fan guide tips tools world today zone " +
            "local localhost lan internal home corp").split(' '),
    )
    addAll("みんな コム ストア セール ファッション ポイント クラウド グーグル アマゾン 世界 中国 中國 台灣 香港 한국 рф テスト".split(' '))
}

internal fun Char.isUnsafeWebCharacter(): Boolean =
    isISOControl() || this == '\u061C' || this in '\u200B'..'\u200F' || this in '\u2028'..'\u202E' ||
        this in '\u2066'..'\u2069' || this == '\uFEFF'

private fun String.authorityPart(): String =
    substringBefore('/').substringBefore('?').substringBefore('#')

/** Only the address field can turn a string into a search or upgrade typed HTTP. */
internal fun webAddress(input: String): String? {
    if (input.length > MAX_ADDRESS_LENGTH || input.any { it.isUnsafeWebCharacter() }) return null
    val text = input.trim()
    if (text.isEmpty() || text.startsWith('/')) return null
    if (text.startsWith("https://", ignoreCase = true)) return safeWebUrl(text)
    if (text.startsWith("http://", ignoreCase = true)) return safeWebUrl("https://" + text.substring(7))

    // Never send a malformed address, credentials or a non-web URI to a search provider.
    val authority = text.authorityPart()
    if ('@' in authority || "://" in text || foreignScheme.containsMatchIn(text)) return null
    if (ipv6Address.matches(authority) || namesSite(text, authority)) return safeWebUrl("https://$text")
    return search.newBuilder().addQueryParameter("q", text).build().toString()
        .takeIf { it.length <= MAX_ADDRESS_LENGTH }
}

/** Titles have dots and colons too: Mr.Children, 2.5次元, No.1, Re:ゼロ. */
private fun namesSite(text: String, authority: String): Boolean {
    if (authority.any { it.isWhitespace() || it == '\\' }) return false
    val host = authority.substringBefore(':')
    val port = authority.substringAfter(':', "")
    if (':' in authority && (port.isEmpty() || port.any { it !in '0'..'9' })) return false
    val labels = host.trimEnd('.').lowercase(Locale.ROOT).split('.')
    // localhost:3000 and nas:8080 are refused like other local addresses, not sent to the search provider.
    if (labels.size == 1) return labels[0] == "localhost" || (host.firstOrNull()?.isLetter() == true && port.length in 4..5)
    if (labels.any { it.isEmpty() }) return false
    val ending = labels.last()
    if (numericLabel.matches(ending)) return labels.size == 4 && labels.all(numericLabel::matches)
    if (ending in siteEndings || ending.startsWith("xn--")) return true
    return !ending[0].isDigit() && (':' in authority || text.length > authority.length) && text.none(Char::isWhitespace)
}

/** Navigation, history and bookmarks use the same canonical HTTPS address. Never repairs a bad scheme. */
internal fun safeWebUrl(url: String): String? {
    if (url.length > MAX_ADDRESS_LENGTH || !url.startsWith("https://", ignoreCase = true)) return null
    if (url.any { it.isUnsafeWebCharacter() }) return null
    // A browser reads a backslash as a slash up to the query, where it is an ordinary character.
    if ('\\' in url.substringBefore('?').substringBefore('#')) return null
    val authority = url.substring(8).authorityPart()
    if (authority.isEmpty() || authority.any { it.isWhitespace() || it == '@' || it == '%' }) return null
    if (authority.endsWith(':') || authority.substringAfterLast(':', "").startsWith('+')) return null
    val parsed = url.toHttpUrlOrNull() ?: return null
    val host = parsed.host.trimEnd('.')
    // OkHttp lets characters through that no browser accepts in a host name.
    if (host.any { it !in 'a'..'z' && it !in '0'..'9' && it !in "-_.:" }) return null
    if (host == "appassets.androidplatform.net" || host.endsWith(".appassets.androidplatform.net")) return null
    // Chromium interprets octal, hexadecimal and short numeric hosts as addresses.
    // Require a full decimal dotted quad before applying the app's local-address policy.
    if (numericLabel.matches(host.substringAfterLast('.'))) {
        val octets = host.split('.')
        if (octets.size != 4 || octets.any { it.toIntOrNull()?.toString() != it }) return null
    }
    // publicHost also excludes the reader and dictionary origin (hoshi.local and subdomains). Judge the
    // host this parser found: java.net.URI refuses whole addresses over characters such as | or { that
    // Chromium leaves as they are.
    return parsed.toString().takeIf { it.length <= MAX_ADDRESS_LENGTH && HttpEndpoints.publicHost(parsed.host) }
}
