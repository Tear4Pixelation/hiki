package io.hiki.server.favicons

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The favicon fetch (docs/links.md §3.2), with SSRF cases: private, loopback, link-local and metadata addresses are
 * never contacted, whether a host resolves to them directly, partly, or a redirect or an `<link rel=icon>` leads there;
 * only https on 443; the connection is pinned to the checked address.
 */
class FaviconFetcherTest {
    private val publicAddress = "93.184.215.14"
    private val icon = jdkPng(twoColourImage(32, 32))

    private fun fetch(fake: FakeFaviconTransport, host: String): FaviconImage? = runBlocking { FaviconFetcher(fake.transport).fetch(host) }

    @Test
    fun faviconIcoIsFetchedPinnedToTheCheckedAddress() {
        val fake = FakeFaviconTransport(
            addresses = mapOf("example.com" to listOf(publicAddress)),
            responses = mapOf("https://example.com/favicon.ico" to ok(icon, "image/x-icon")),
        )
        val fetched = assertNotNull(fetch(fake, "example.com"))
        assertEquals(FaviconFormat.Png, fetched.format)
        assertTrue(fetched.bytes.contentEquals(icon), "passed through as fetched, never re-encoded")
        assertEquals(listOf("https://example.com/favicon.ico" to publicAddress), fake.requests)
    }

    @Test
    fun hostsResolvingToSpecialUseAddressesAreNeverContacted() {
        val forbidden = listOf(
            "127.0.0.1", "10.0.0.5", "172.16.3.4", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0",
            "::1", "fe80::1", "fd00::1", "::ffff:127.0.0.1", "64:ff9b::a00:1", "2002:a00:1::1", "224.0.0.1",
        )
        for (address in forbidden) {
            val fake = FakeFaviconTransport(
                addresses = mapOf("evil.example" to listOf(address)),
                responses = mapOf("https://evil.example/favicon.ico" to ok(icon)),
            )
            assertNull(fetch(fake, "evil.example"), address)
            assertTrue(fake.requests.isEmpty(), "contacted $address")
        }
    }

    @Test
    fun oneForbiddenAddressAmongPublicOnesRefusesTheHost() {
        val fake = FakeFaviconTransport(
            addresses = mapOf("mixed.example" to listOf(publicAddress, "10.1.2.3")),
            responses = mapOf("https://mixed.example/favicon.ico" to ok(icon)),
        )
        assertNull(fetch(fake, "mixed.example"))
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun unresolvableHostsFetchNothing() {
        val fake = FakeFaviconTransport()
        assertNull(fetch(fake, "nowhere.example"))
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun redirectsAreCheckedAtEveryHop() {
        val cases = mapOf(
            "to the metadata address by name" to "https://metadata.example/latest",
            "to a private IP literal" to "https://10.0.0.1/favicon.ico",
            "to plain http" to "http://cdn.example/favicon.ico",
            "to another port" to "https://cdn.example:8443/favicon.ico",
            "with userinfo" to "https://user@cdn.example/favicon.ico",
            "to a local name" to "https://printer.local/favicon.ico",
            "to another scheme" to "file:///etc/passwd",
        )
        for ((case, location) in cases) {
            val fake = FakeFaviconTransport(
                addresses = mapOf("example.com" to listOf(publicAddress), "metadata.example" to listOf("169.254.169.254"), "cdn.example" to listOf(publicAddress)),
                responses = mapOf(
                    "https://example.com/favicon.ico" to redirect(location),
                    "https://example.com/" to html("<p>no icons</p>"),
                    "https://metadata.example/latest" to ok(icon),
                    "https://10.0.0.1/favicon.ico" to ok(icon),
                ),
            )
            assertNull(fetch(fake, "example.com"), case)
            assertTrue(fake.requests.none { (_, address) -> address != publicAddress }, "$case: ${fake.requests}")
            assertTrue(fake.requestedUrls.none { "metadata" in it || "10.0.0.1" in it || "8443" in it || "http://" in it }, case)
        }
    }

    @Test
    fun aGoodRedirectIsFollowedAndChainsAreCapped() {
        val followed = FakeFaviconTransport(
            addresses = mapOf("example.com" to listOf(publicAddress), "www.example.com" to listOf(publicAddress)),
            responses = mapOf(
                "https://example.com/favicon.ico" to redirect("https://www.example.com/favicon.ico", 301),
                "https://www.example.com/favicon.ico" to ok(icon),
            ),
        )
        assertNotNull(fetch(followed, "example.com"))

        val loop = FakeFaviconTransport(
            addresses = mapOf("loop.example" to listOf(publicAddress)),
            responses = mapOf(
                "https://loop.example/favicon.ico" to redirect("/a"),
                "https://loop.example/a" to redirect("/b"),
                "https://loop.example/b" to redirect("/c"),
                "https://loop.example/c" to redirect("/d"),
                "https://loop.example/d" to ok(icon),
                "https://loop.example/" to redirect("/a"),
            ),
        )
        assertNull(fetch(loop, "loop.example"), "more than 3 redirects")
        assertTrue(loop.requests.size <= FaviconFetchLimits().maxRequestsPerHost)
        assertTrue("https://loop.example/d" !in loop.requestedUrls)
    }

    @Test
    fun linkRelIconIsUsedWhenThereIsNoFaviconIcoAndChecked() {
        val page = """
            <html><head>
            <link rel="mask-icon" href="/mask.svg">
            <link rel="icon" type="image/svg+xml" href="/icon.svg">
            <link rel="icon" href="https://internal.example/icon.png" sizes="64x64">
            <link rel="icon" href="//cdn.example/icons/fav-32.png" sizes="32x32">
            </head></html>
        """.trimIndent()
        val fake = FakeFaviconTransport(
            addresses = mapOf("example.com" to listOf(publicAddress), "cdn.example" to listOf("151.101.1.1"), "internal.example" to listOf("192.168.0.9")),
            responses = mapOf(
                "https://example.com/" to html(page),
                "https://cdn.example/icons/fav-32.png" to ok(icon),
                "https://example.com/icon.svg" to ok("<svg/>".encodeToByteArray(), "image/svg+xml"),
                "https://internal.example/icon.png" to ok(icon),
            ),
        )
        assertNotNull(fetch(fake, "example.com"))
        assertTrue("https://example.com/icon.svg" !in fake.requestedUrls, "SVG candidates are skipped")
        assertTrue(fake.requests.none { it.second == "192.168.0.9" }, "the private candidate is never contacted")
        assertEquals("https://cdn.example/icons/fav-32.png" to "151.101.1.1", fake.requests.last())
    }

    @Test
    fun wrongContentIsRefused() {
        val svg = "<?xml version=\"1.0\"?><svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".encodeToByteArray()
        val cases = mapOf(
            "svg as png" to ok(svg, "image/png"),
            "svg typed" to ok(svg, "image/svg+xml"),
            "html with a png body" to ok(icon, "text/html"),
            "unknown bytes" to ok(ByteArray(64) { 7 }, "image/png"),
            "too large" to ok(icon + ByteArray(101 * 1024), "image/png"),
        )
        for ((case, response) in cases) {
            val fake = FakeFaviconTransport(
                addresses = mapOf("example.com" to listOf(publicAddress)),
                responses = mapOf("https://example.com/favicon.ico" to response),
            )
            assertNull(fetch(fake, "example.com"), case)
        }
    }

    @Test
    fun otherImageFormatsPassThroughWithTheirSniffedFormat() {
        val gif = "GIF89a".encodeToByteArray() + ByteArray(20)
        val fake = FakeFaviconTransport(
            addresses = mapOf("example.com" to listOf(publicAddress)),
            responses = mapOf("https://example.com/favicon.ico" to ok(gif, "application/octet-stream")),
        )
        assertEquals(FaviconFormat.Gif, assertNotNull(fetch(fake, "example.com")).format)
    }

    @Test
    fun hostRulesRefuseUrlsPortsAndLocalNames() {
        val refused = listOf(
            "", "localhost", "intranet", "printer.local", "db.internal", "router.lan", "x.home.arpa", "example.com:8080",
            "example.com/path", "https://example.com", "user@example.com", "127.0.0.1", "10.0.0.1", "169.254.169.254",
            "[::1]", "[fd00::1]", "127.1", "0x7f.1", "-bad-.com", "a..com", "exa mple.com", "${"a".repeat(64)}.com",
        )
        for (host in refused) assertNull(FaviconHosts.normalize(host), host)
        assertEquals("example.com", FaviconHosts.normalize("Example.COM."))
        assertEquals("example.com", FaviconHosts.normalize("example.com:443"))
        assertEquals("xn--bcher-kva.example", FaviconHosts.normalize("xn--bcher-kva.example"))
        assertEquals("93.184.215.14", FaviconHosts.normalize("93.184.215.14"))
        assertEquals("[2606:2800:220:1::1]", FaviconHosts.normalize("[2606:2800:220:1::1]"))
    }

    @Test
    fun referencesResolveLikeABrowserButOnlyToHttps() {
        val base = HttpsUrl("example.com", "/a/b/page?x=1")
        assertEquals("https://example.com/a/b/icon.png", FaviconHosts.resolve(base, "icon.png").toString())
        assertEquals("https://example.com/a/icon.png", FaviconHosts.resolve(base, "../icon.png").toString())
        assertEquals("https://example.com/icon.png", FaviconHosts.resolve(base, "/icon.png").toString())
        assertEquals("https://cdn.example/i.ico", FaviconHosts.resolve(base, "//cdn.example/i.ico").toString())
        assertEquals("https://example.com/a/b/page?y=2", FaviconHosts.resolve(base, "?y=2").toString())
        for (refused in listOf("http://example.com/i.png", "data:image/png;base64,AAAA", "javascript:alert(1)", "https://example.com:444/i.png")) {
            assertNull(FaviconHosts.resolve(base, refused), refused)
        }
    }

    @Test
    fun linkTagsAndAttributesParseLikeBefore() {
        val tags = IconLinks.linkTags("<LINK rel=icon href='/a.png'><linker x=1><link\nREL=\"Icon\" HREF=/b.png?x=1&amp;y=2 sizes = \"32x32\"></head><link rel=icon href=/late.png>")
        assertEquals(2, tags.size)
        assertEquals(mapOf("rel" to "icon", "href" to "/a.png"), IconLinks.attributes(tags[0]))
        assertEquals(mapOf("rel" to "Icon", "href" to "/b.png?x=1&y=2", "sizes" to "32x32"), IconLinks.attributes(tags[1]))
        assertEquals(mapOf("href" to "/c.png"), IconLinks.attributes(" aaa href = \"/c.png\" bb= 'unclosed"))
    }

    /** Security review F1: attacker HTML that made the old regexes backtrack quadratically is scanned in linear time. */
    @Test
    fun hostilePagesAreScannedQuickly() {
        val base = HttpsUrl("example.com", "/")
        val pages = listOf(
            "<link " + "a".repeat(256 * 1024),
            "<link ".repeat(256 * 1024 / 6),
            ("<link " + "a".repeat(2000) + ">").repeat(120),
            "<link " + "a ".repeat(1000) + "rel=icon href=/x.png>" + "<link rel=icon href=/huge.png " + "b".repeat(3000) + ">",
        )
        val started = System.nanoTime()
        for (page in pages) IconLinks.candidates(page, base)
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue(millis < 2_000, "took $millis ms")
        assertEquals(IconLinks.MAX_TAGS, IconLinks.linkTags(("<link rel=icon href=/i.png>").repeat(500)).size)
        assertEquals(listOf("https://example.com/x.png"), IconLinks.candidates(pages[3], base).map { it.toString() })
    }
}
