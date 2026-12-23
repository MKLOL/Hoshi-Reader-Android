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

    @Test fun namesThatSitesUseStayAddresses() {
        for ((typed, address) in listOf(
            "ja.wikipedia.org" to "https://ja.wikipedia.org/", "nhk.or.jp/news" to "https://nhk.or.jp/news",
            "bbc.co.uk" to "https://bbc.co.uk/", "youtu.be/abc" to "https://youtu.be/abc", "web.dev" to "https://web.dev/",
            "example.photography/work" to "https://example.photography/work", "example.org." to "https://example.org./",
            "例え.みんな" to "https://xn--r8jz45g.xn--q9jyb4c/", "8.8.8.8" to "https://8.8.8.8/",
        )) assertEquals(typed, address, webAddress(typed))
    }

    @Test fun charactersThatBrowsersLeaveAsTheyAreDoNotBlockAnAddress() {
        listOf(
            "https://fonts.googleapis.com/css?family=Roboto|Open+Sans", "https://example.org/?q={x}",
            "https://example.org/?a=^b", "https://example.org/?a=`b`", "https://example.org/?q=100%",
            "https://example.org/?q=a\\b", "https://example.org/image[1].jpg", "https://example.org/#a b",
            "https://example.org/#{x}|y", "https://my_site.example.org/", "https://example.org/100%",
        ).forEach {
            val address = requireNotNull(safeWebUrl(it)) { it }
            assertEquals("Reports from WebView must match the page", address, safeWebUrl(address))
        }
    }

    @Test fun thoseCharactersNeverOpenALocalOrInternalAddress() {
        for (tail in listOf("/?q=a|b", "/?q={x}", "/a[1]", "/#a b", "/?q=100%", "/?q=a\\b")) {
            for (host in listOf(
                "hoshi.local", "a.hoshi.local.", "appassets.androidplatform.net", "localhost", "router", "nas_box",
                "127.0.0.1", "127.1", "0177.0.0.1", "0x7f.0.0.1", "0x7f000001", "2130706433", "192.168.4.1", "10.0.2.2",
                "172.16.0.1", "169.254.1.2", "100.64.0.1", "0.0.0.0", "224.0.0.1", "１２７.０.０.１", "127。0。0。1",
                "[::1]", "[::ffff:127.0.0.1]", "[::ffff:7f00:1]", "[fe80::1]", "[fd00::1]", "[64:ff9b::7f00:1]",
            )) {
                assertNull("$host$tail", safeWebUrl("https://$host$tail"))
                assertNull("$host$tail", webAddress("https://$host$tail"))
                assertNull("$host$tail", webAddress("http://$host$tail"))
            }
            for (scheme in listOf("http", "file", "content", "intent", "ftp", "ws")) {
                assertNull(safeWebUrl("$scheme://example.org$tail"))
            }
        }
        listOf(
            "https://example.org\\@hoshi.local/", "https://hoshi.local\\.example.org/", "https://a|b.example.org/",
            "https://reader@example.org/?q=a|b",
        ).forEach { assertNull(it, safeWebUrl(it)) }
    }

    @Test fun typedLocalAddressesAreRefusedRatherThanSearched() {
        listOf(
            "localhost", "localhost:3000", "localhost:80/admin", "nas:8080", "hoshi.local", "printer.local:631", "192.168.4.1",
            "10.0.2.2:8443/x", "0177.0.0.1", "0x7f.0.0.1", "[::1]", "[::1]:8080/x", "appassets.androidplatform.net",
        ).forEach { assertNull(it, webAddress(it)) }
    }

    @Test fun encodesSearchAsOneParameter() {
        for (query in listOf(
            "食べる", "猫と犬。", "A + B & C? #タグ", "site news.go.jp", "１００％ 日本語",
            // Titles, versions and search operators have dots and colons too.
            "Re:ゼロから始める異世界生活", "Re:Zero anime", "site:aozora.gr.jp 漱石", "define:猫", "TODO: 意味", "12:30",
            "2.5次元", "3.14とは", "3.11", "No.1", "ver.2", "vs.", "GEEK.", "Mr.Children", "Dr.STONE", "St.ルークス",
            "node.js", "127.1", "[新刊] おすすめ", "Mr.Children/Tomorrow never knows", "猫\\犬",
        )) {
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
