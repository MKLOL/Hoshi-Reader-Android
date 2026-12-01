package moe.antimony.hoshi.network

import java.io.ByteArrayInputStream
import java.io.IOException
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
}
