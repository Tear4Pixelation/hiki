package io.hiki.app.links

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The app seam of the favicon proxy (docs/links.md §3.5). */
class FaviconSourceTest {
    @Test
    fun hostsComeFromWebLinksOnly() {
        assertEquals("example.com", FaviconHosts.hostOf("https://Example.COM./a?b#c"))
        assertEquals("example.com", FaviconHosts.hostOf("http://user@example.com:443/"))
        assertEquals("www.example.com", FaviconHosts.hostOf("www.example.com/x"))
        assertEquals("[2606:2800::1]", FaviconHosts.hostOf("https://[2606:2800::1]/"))
        assertNull(FaviconHosts.hostOf("https://example.com:8443/"))
        assertNull(FaviconHosts.hostOf("mailto:someone@example.com"))
        assertNull(FaviconHosts.hostOf("hiki:page/0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"))
        assertNull(FaviconHosts.hostOf("https://bücher.example/"))
        assertEquals("/api/v1/favicon?host=example.com", FaviconHosts.pathFor("example.com"))
        assertEquals("/api/v1/favicon?host=%5B2606%3A2800%3A%3A1%5D", FaviconHosts.pathFor("[2606:2800::1]"))
    }

    @Test
    fun localWorkspacesNeverFetch() = runTest {
        assertEquals(FaviconResult.None, LocalFaviconSource.favicon("example.com"))
    }

    @Test
    fun serverAnswersAreRememberedFailuresRetried() = runTest {
        var now = 0L
        val asked = ArrayList<String>()
        val answers = mapOf(
            "/api/v1/favicon?host=example.com" to FaviconHttpAnswer(200, byteArrayOf(1, 2, 3)),
            "/api/v1/favicon?host=none.example" to FaviconHttpAnswer(404, null),
        )
        val source = ServerFaviconSource({ path -> asked += path; answers[path] ?: FaviconHttpAnswer(503, null) }, { now })
        assertIs<FaviconResult.Icon>(source.favicon("example.com"))
        assertIs<FaviconResult.Icon>(source.favicon("EXAMPLE.com"))
        assertEquals(FaviconResult.None, source.favicon("none.example"))
        assertEquals(FaviconResult.None, source.favicon("none.example"))
        assertEquals(FaviconResult.Unavailable, source.favicon("down.example"))
        assertEquals(FaviconResult.Unavailable, source.favicon("down.example"))
        assertEquals(3, asked.size, "icons, misses and recent failures are remembered")
        now += 5 * 60_000L
        source.favicon("down.example")
        assertEquals(4, asked.size, "a failure is asked again later")
    }
}
