package moe.antimony.hoshi.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Settings can explicitly address a LAN service. URLs supplied by downloaded content cannot. */
internal object HttpEndpoints {
    fun configured(url: String): URI? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (uri.rawUserInfo != null || uri.port > 65535) return null
        return uri.takeIf {
            uri.scheme.equals("https", true) || uri.scheme.equals("http", true) && isLocalName(host)
        }
    }

    fun sameOrigin(first: String, second: String): Boolean {
        val a = configured(first)?.toURL() ?: return false
        val b = configured(second)?.toURL() ?: return false
        return a.protocol.equals(b.protocol, true) && a.host.equals(b.host, true) &&
            (if (a.port == -1) a.defaultPort else a.port) == (if (b.port == -1) b.defaultPort else b.port)
    }

    fun publicHttps(url: String): Boolean {
        val uri = configured(url) ?: return false
        return uri.scheme.equals("https", true) && publicHost(uri.host)
    }

    /** For an address the caller has already parsed: [URI] refuses characters that browsers accept. */
    fun publicHost(raw: String): Boolean {
        val host = raw.lowercase().trimEnd('.')
        return !isLocalName(host) && ('.' in host || ':' in host) &&
            !((':' in host || host.all { it.isDigit() || it == '.' }) && literalAddress(host)?.let(::isPublicAddress) != true)
    }

    private fun literalAddress(raw: String): InetAddress? {
        val host = raw.removeSurrounding("[", "]")
        if (':' in host && host.all { it in "0123456789abcdef:." }) {
            return runCatching { InetAddress.getByName(host) }.getOrNull()
        }
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 || it.any { ch -> ch !in '0'..'9' } }) return null
        val octets = parts.map { it.toInt() }
        if (octets.any { it > 255 }) return null
        return InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
    }

    private fun isLocalName(raw: String): Boolean {
        val host = raw.trimEnd('.')
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        val address = literalAddress(host) ?: return false
        return address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
            (address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc)
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address
        // IPv6-only mobile networks reach IPv4 hosts through 64:ff9b::/96. Judge the host itself.
        if (bytes.size == 16 && NAT64_PREFIX.indices.all { bytes[it] == NAT64_PREFIX[it] }) {
            return isPublicAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
        }
        val first = bytes[0].toInt() and 255
        val second = bytes[1].toInt() and 255
        return if (bytes.size == 4) {
            first != 0 && first < 224 && !(first == 100 && second in 64..127) &&
                !(first == 198 && second in 18..19)
        } else {
            first in 0x20..0x3f
        }
    }

    // VPN apps in fake-IP mode answer every name from the benchmark range and route it themselves.
    private fun isRoutedByVpn(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.size == 4 && bytes[0].toInt() and 255 == 198 && bytes[1].toInt() and 255 in 18..19
    }

    /** Connect only to what this returns. One unusable address must not reject the whole host. */
    fun publicAddresses(host: String, resolver: Dns = Dns.SYSTEM): List<InetAddress> =
        resolver.lookup(host).filter { isPublicAddress(it) || isRoutedByVpn(it) }
            .ifEmpty { throw UnknownHostException("Public HTTPS endpoint required") }

    /**
     * For WebView requests. Chromium resolves the name again, so every address must be acceptable,
     * unless a system proxy does the resolving.
     */
    fun resolvesPublicly(url: String, resolver: Dns = Dns.SYSTEM): Boolean = runCatching {
        val uri = URI(url)
        systemProxies(uri).firstOrNull()?.type()?.let { it != Proxy.Type.DIRECT } == true ||
            resolver.lookup(uri.host).let { all -> all.isNotEmpty() && all.all { isPublicAddress(it) || isRoutedByVpn(it) } }
    }.getOrDefault(false)

    private fun systemProxies(uri: URI?): List<Proxy> = ProxySelector.getDefault()?.select(uri).orEmpty()

    /** Follows proxy changes while the app runs, and remembers which hosts are the proxies. */
    private object SystemProxies : ProxySelector() {
        val hosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

        override fun select(uri: URI?): List<Proxy> = systemProxies(uri).ifEmpty { listOf(Proxy.NO_PROXY) }.onEach {
            (it.address() as? InetSocketAddress)?.hostString?.let(hosts::add)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            ProxySelector.getDefault()?.connectFailed(uri, sa, ioe)
        }
    }

    private val NAT64_PREFIX = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

    private val directClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private val publicClient by lazy {
        directClient.newBuilder()
            .proxySelector(SystemProxies)
            .dns(object : Dns {
                // The proxy itself is usually on the local network. Only the user can choose it.
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname in SystemProxies.hosts) Dns.SYSTEM.lookup(hostname) else publicAddresses(hostname)
            })
            .build()
    }

    /** The caller closes the returned response. Only public HTTPS GETs may follow redirects. */
    fun get(url: String, configuredService: Boolean = false, userAgent: String? = null): Response {
        var target = url
        repeat(6) {
            val allowed = if (configuredService) configured(target) != null else publicHttps(target)
            if (!allowed) throw IOException("Unsupported HTTP endpoint")
            val request = Request.Builder().url(target).apply {
                if (userAgent != null) header("User-Agent", userAgent)
            }.build()
            val response = (if (configuredService) directClient else publicClient).newCall(request).execute()
            if (response.isSuccessful) return response
            response.use {
                val next = response.header("Location")?.let { request.url.resolve(it) }
                if (configuredService || !response.isRedirect || next == null) throw IOException("HTTP ${response.code}")
                target = next.toString()
            }
        }
        throw IOException("Too many HTTP redirects")
    }
}

internal fun InputStream.readLimited(maxBytes: Int): ByteArray {
    val result = ByteArrayOutputStream(minOf(DEFAULT_BUFFER_SIZE, maxBytes))
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (count > maxBytes - result.size()) throw IOException("Response exceeds size limit")
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
}
