package moe.antimony.hoshi.network

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpEndpointsTest {
    @Test fun internetAndExplicitServiceEndpointsHaveDifferentScopes() {
        assertTrue(HttpEndpoints.publicHttps("https://example.org/feed.xml"))
        assertFalse(HttpEndpoints.publicHttps("http://example.org/feed.xml"))
        assertNull(HttpEndpoints.configured("http://example.org"))
        for (host in listOf("localhost", "reader.local", "127.0.0.1", "[::1]", "192.168.2.4")) {
            assertFalse(HttpEndpoints.publicHttps("https://$host/feed"))
            assertNotNull(HttpEndpoints.configured("http://$host"))
        }
        assertFalse(HttpEndpoints.publicHttps("https://reader@example.org"))
        assertFalse(HttpEndpoints.publicHttps("https://127.1"))
        assertFalse(HttpEndpoints.publicHttps("https://[ff02::1]"))
        assertNull(HttpEndpoints.configured("content://example.org/article"))
    }

    @Test fun explicitlyConfiguredServiceCannotDelegateItsAccessThroughRedirects() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/moved"))
            server.enqueue(MockResponse().setBody("second endpoint"))
            assertThrows(IOException::class.java) {
                HttpEndpoints.get(server.url("/source").toString(), configuredService = true)
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun syncRedirectsRetainCredentialsOnlyWithinTheOriginalOrigin() {
        assertTrue(HttpEndpoints.sameOrigin("https://example.org/a", "https://EXAMPLE.org:443/b"))
        assertFalse(HttpEndpoints.sameOrigin("https://example.org/a", "https://example.org:8443/b"))
        assertFalse(HttpEndpoints.sameOrigin("https://example.org/a", "https://another.example.org/b"))
        assertFalse(HttpEndpoints.sameOrigin("https://localhost/a", "http://localhost/b"))
    }

    @Test fun responseBudgetIsInclusiveAndDoesNotTrustLengthMetadata() {
        val bytes = byteArrayOf(1, 2, 3)
        assertArrayEquals(bytes, ByteArrayInputStream(bytes).readLimited(3))
        assertThrows(IOException::class.java) { ByteArrayInputStream(bytes).readLimited(2) }
    }

    private fun dns(vararg addresses: String) = object : Dns {
        override fun lookup(hostname: String) = addresses.map(InetAddress::getByName)
    }

    @Test fun oneUnusableAddressDoesNotRejectAPublicHost() {
        fun usable(vararg addresses: String) = HttpEndpoints.publicAddresses("example.org", dns(*addresses)).map { it.hostAddress }
        assertEquals(listOf("140.82.112.4"), usable("fd00::1", "140.82.112.4"))
        assertEquals(2, usable("64:ff9b::8c52:7004", "140.82.112.4").size)
        assertEquals(listOf("198.18.0.5"), usable("198.18.0.5"))
        for (private in listOf("127.0.0.1", "192.168.1.1", "100.64.0.1", "64:ff9b::7f00:1", "64:ff9b::c0a8:101", "fd00::1")) {
            assertThrows(UnknownHostException::class.java) { usable(private) }
        }
    }

    @Test fun webViewHostsMustBePublicAtEveryAddress() {
        val url = "https://example.org/article"
        assertTrue(HttpEndpoints.resolvesPublicly(url, dns("140.82.112.4", "64:ff9b::8c52:7004")))
        assertFalse(HttpEndpoints.resolvesPublicly(url, dns("140.82.112.4", "192.168.1.1")))
        assertFalse(HttpEndpoints.resolvesPublicly(url, dns()))
    }

    @Test fun publicGetsUseTheSystemProxy() {
        MockWebServer().use { proxyServer ->
            proxyServer.enqueue(MockResponse().setResponseCode(407))
            // Android reports proxies unresolved, so the proxy's own name goes through the client's DNS.
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("localhost", proxyServer.port))
            val previous = ProxySelector.getDefault()
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(proxy)
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
            })
            try {
                assertThrows(IOException::class.java) { HttpEndpoints.get("https://example.org/feed") }
                assertTrue(HttpEndpoints.resolvesPublicly("https://example.org/feed", dns()))
            } finally {
                ProxySelector.setDefault(previous)
            }
            val request = checkNotNull(proxyServer.takeRequest(5, TimeUnit.SECONDS)) { "The proxy was not used" }
            assertEquals("CONNECT example.org:443 HTTP/1.1", request.requestLine)
        }
    }
}
