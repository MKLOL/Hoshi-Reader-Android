package moe.antimony.hoshi.features.web

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebAddressTest {
    @Test fun acceptsBareDomainsPastedHttpAndJapaneseLinks() {
        assertEquals("https://example.com/", webAddress("  Example.COM  "))
        assertEquals("https://example.org:8443/news", webAddress("example.org:8443/news"))
        assertEquals("https://example.org/?v=1#go", webAddress("HTTP://ExAmPlE.org?v=1#go"))
        assertEquals("https://example.org/2", safeWebUrl("HTTPS://Example.ORG:443/a/../2"))
        val japanese = requireNotNull(webAddress("例え.テスト/日本語?q=食べた")).toHttpUrl()
        assertEquals("xn--r8jz45g.xn--zckzah", japanese.host)
        assertEquals(listOf("日本語"), japanese.pathSegments)
        assertEquals("食べた", japanese.queryParameter("q"))
        assertEquals(japanese.toString(), safeWebUrl(japanese.toString()))
    }

    @Test fun encodesSearchAsOneParameter() {
        for (query in listOf("食べる", "猫と犬。", "A + B & C? #タグ", "site news.go.jp", "１００％ 日本語")) {
            val url = requireNotNull(webAddress(query)).toHttpUrl()
            assertEquals("https", url.scheme)
            assertEquals("duckduckgo.com", url.host)
            assertEquals(1, url.querySize)
            assertEquals(query, url.queryParameter("q"))
            assertNull(url.fragment)
            assertEquals(url.toString(), safeWebUrl(url.toString()))
        }
    }

    @Test fun pagesCannotSearchOrUpgradeHttpImplicitly() {
        listOf("example.org", "猫", "http://example.org", " https://example.org", "/news").forEach {
            assertNull(it, safeWebUrl(it))
        }
    }

    @Test fun rejectsSchemesCredentialsAndAmbiguousInputsInsteadOfForwardingToSearch() {
        listOf(
            "", "  ", "//example.org", "ftp://example.org", "javascript:alert(1)",
            "data:text/html,<b>猫</b>", "intent://example.org", "file:///storage", "content://docs/4",
            "mailto:news@example.org", "https:/example.org", "https:///example.org",
            "https://", "https://@example.org", "name:password@example.org", "https://name:password@example.org",
            "https://example.org\\@other.org", "https://ex%61mple.org", "https://ex ample.org",
            "https://example.org:", "https://example.org:+80", "https://example.org:70000",
            "https://example.org\n", "https://exam\tple.org", "https://ex\u200Dample.org",
            "\u202Ehttps://example.org", "https://example.org/" + "a".repeat(8192),
        ).forEach {
            assertNull(it, safeWebUrl(it))
            assertNull(it, webAddress(it))
        }
    }

    @Test fun excludesInternalWebViewsAndLocalNetworkAddresses() {
        listOf(
            "hoshi.local", "HoShi.LOCAL.", "a.hoshi.local.", "appassets.androidplatform.net",
            "x.appassets.androidplatform.net.", "localhost", "localtest.localhost", "127.0.0.1",
            "127.1", "0177.0.0.1", "0x7f.0.0.1", "192.168.4.1", "10.0.2.2",
            "[::1]", "[::ffff:127.0.0.1]", "169.254.1.2", "0.0.0.0", "2130706433",
        ).forEach { host ->
            assertNull(host, safeWebUrl("https://$host/path"))
            assertNull(host, webAddress("http://$host/path"))
        }
        assertEquals("https://example.org/hoshi.local", safeWebUrl("https://example.org/hoshi.local"))
    }
}
