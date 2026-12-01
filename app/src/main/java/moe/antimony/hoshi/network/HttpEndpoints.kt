package moe.antimony.hoshi.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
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
        val host = uri.host.lowercase().trimEnd('.')
        return uri.scheme.equals("https", true) && !isLocalName(host) &&
            ('.' in host || ':' in host) &&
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
        val first = bytes[0].toInt() and 255
        val second = bytes[1].toInt() and 255
        return if (bytes.size == 4) {
            first != 0 && first < 224 && !(first == 100 && second in 64..127) &&
                !(first == 198 && second in 18..19)
        } else {
            first in 0x20..0x3f
        }
    }

    fun publicAddresses(host: String): List<InetAddress> =
        Dns.SYSTEM.lookup(host).also { addresses ->
            if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                throw UnknownHostException("Public HTTPS endpoint required")
            }
        }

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
            .proxy(java.net.Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = publicAddresses(hostname)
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
