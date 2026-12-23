package moe.antimony.hoshi.features.update

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** GitHub answers for a renamed repository with 301 to https://api.github.com/repositories/<id>/... */
class GitHubRedirectTest {
    private val start = "https://api.github.com/repos/owner/old-name/releases/latest"
    private val permanent = "https://api.github.com/repositories/42/releases/latest"

    private class Reply(val code: Int, val body: String = "", val location: String? = null)

    private val opened = mutableListOf<FakeConnection>()

    private inner class FakeConnection(url: URL, private val reply: Reply) : HttpURLConnection(url) {
        val headers = mutableMapOf<String, String>()
        var closed = false
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = reply.code
        override fun setRequestProperty(key: String, value: String) { headers[key] = value }
        override fun getHeaderField(name: String): String? = reply.location.takeIf { name.equals("Location", true) }
        override fun getInputStream(): InputStream = ByteArrayInputStream(reply.body.toByteArray())
    }

    private fun client(vararg replies: Pair<String, Reply>) = UrlConnectionGitHubHttpClient { url ->
        FakeConnection(url, replies.toMap().getValue(url.toString())).also { opened += it }
    }

    private fun refused(client: UrlConnectionGitHubHttpClient): List<String> {
        opened.clear()
        assertTrue(runCatching { client.get(start, emptyMap()) }.exceptionOrNull() is GitHubReleaseException)
        assertTrue(opened.all { it.closed })
        return opened.map { it.url.toString() }
    }

    @Test fun aRenamedRepositoryStillAnswersOnTheSameHost() {
        for ((code, location) in listOf(301 to permanent, 302 to permanent, 307 to permanent, 308 to "/repositories/42/releases/latest")) {
            opened.clear()
            val client = client(start to Reply(code, location = location), permanent to Reply(200, "release"))
            assertEquals("release", client.get(start, mapOf("User-Agent" to "test")))
            assertEquals(listOf(start, permanent), opened.map { it.url.toString() })
            assertTrue(opened.all { it.closed && it.headers == mapOf("User-Agent" to "test") })
            assertFalse("Every hop must be checked here first", opened.any { it.instanceFollowRedirects })
        }
    }

    @Test fun anotherHostSchemeOrPortIsNeverContacted() {
        for (location in listOf(
            "https://example.com/releases/latest", "https://github.com/releases/latest", "http://api.github.com/releases/latest",
            "https://api.github.com.example.com/latest", "https://api.github.com:8443/latest", "https://user@api.github.com/latest",
            "//example.com/latest", "file:///etc/hosts", "not a url", "", null,
        )) assertEquals("$location", listOf(start), refused(client(start to Reply(301, location = location))))
    }

    @Test fun redirectLoopsStopAfterAFewHops() {
        assertEquals(4, refused(client(start to Reply(301, location = permanent), permanent to Reply(301, location = start))).size)
    }

    @Test fun theSizeLimitAndErrorsStillApplyAfterARedirect() {
        val moved = start to Reply(301, location = permanent)
        assertEquals(2, refused(client(moved, permanent to Reply(200, "x".repeat(2 * 1024 * 1024 + 1)))).size)
        assertEquals(2, refused(client(moved, permanent to Reply(404))).size)
    }
}
