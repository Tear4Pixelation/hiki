package io.hiki.server.favicons

import io.hiki.core.sync.SyncErrors
import io.hiki.server.accounts.AttemptLimiter
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.TestClock
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.freshDataDirectory
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** The proxy around the fetch (docs/links.md §3.1, §3.4): cache, negative cache, TTLs, rate limit, the route. */
class FaviconServiceTest {
    private val icon = jdkPng(twoColourImage(16, 16))

    private fun fake() = FakeFaviconTransport(
        addresses = mapOf("example.com" to listOf("93.184.215.14"), "empty.example" to listOf("93.184.215.14")),
        responses = mapOf("https://example.com/favicon.ico" to ok(icon)),
    )

    private fun service(fake: FakeFaviconTransport?, clock: TestClock, directory: String = freshDataDirectory(), fetchesPerMinute: Int = 60) =
        FaviconService(
            directory, fake?.transport, clock, FaviconFetchLimits(), iconTtl = 7.days, missTtl = 1.days, maxConcurrentFetches = 4,
            limiter = AttemptLimiter(clock, listOf(fetchesPerMinute to 1.minutes, 600 to 24.hours)),
        )

    @Test
    fun iconsAndMissesAreCachedOnDiskUntilTheirTtl(): Unit = runBlocking {
        val clock = TestClock()
        val fake = fake()
        val directory = freshDataDirectory()
        val first = service(fake, clock, directory)
        assertIs<FaviconAnswer.Icon>(first.favicon("example.com", "u:1"))
        assertIs<FaviconAnswer.None>(first.favicon("empty.example", "u:1"))
        val requests = fake.requests.size

        // A restarted server (a new service on the same directory) answers from disk.
        val second = service(fake, clock, directory)
        assertIs<FaviconAnswer.Icon>(second.favicon("EXAMPLE.com", "u:2"))
        assertIs<FaviconAnswer.None>(second.favicon("empty.example", "u:2"))
        assertEquals(requests, fake.requests.size, "no fetch while cached")
        // Cache files are named by hash, never by host.
        val names = java.io.File(directory, FaviconCache.DIRECTORY_NAME).list().orEmpty().toList()
        assertTrue(names.isNotEmpty() && names.none { "example" in it }, names.toString())

        clock.advance(1.days + 1.minutes)
        assertIs<FaviconAnswer.Icon>(second.favicon("example.com", "u:2"))
        assertEquals(requests, fake.requests.size, "icons live 7 days")
        assertIs<FaviconAnswer.None>(second.favicon("empty.example", "u:2"))
        assertTrue(fake.requests.size > requests, "misses are fetched again after a day")

        val beforeWeek = fake.requests.size
        clock.advance(7.days)
        assertIs<FaviconAnswer.Icon>(second.favicon("example.com", "u:2"))
        assertTrue(fake.requests.size > beforeWeek, "icons are fetched again after 7 days")
    }

    @Test
    fun fetchesAreRateLimitedPerRequesterButCacheHitsAreFree(): Unit = runBlocking {
        val clock = TestClock()
        val fake = FakeFaviconTransport(addresses = (0 until 10).associate { "site$it.example" to listOf("93.184.215.14") })
        val service = service(fake, clock, fetchesPerMinute = 3)
        repeat(3) { assertIs<FaviconAnswer.None>(service.favicon("site$it.example", "u:1")) }
        assertIs<FaviconAnswer.RateLimited>(service.favicon("site5.example", "u:1"))
        assertIs<FaviconAnswer.None>(service.favicon("site0.example", "u:1"), "a cache hit costs nothing")
        assertIs<FaviconAnswer.None>(service.favicon("site6.example", "u:2"), "another user has their own budget")
        clock.advance(1.minutes)
        assertIs<FaviconAnswer.None>(service.favicon("site5.example", "u:1"))
    }

    @Test
    fun invalidHostsAndTheSwitchedOffProxyFetchNothing(): Unit = runBlocking {
        val clock = TestClock()
        val fake = fake()
        val service = service(fake, clock)
        for (host in listOf("localhost", "127.0.0.1", "example.com:8080", "https://example.com/")) {
            assertIs<FaviconAnswer.InvalidHost>(service.favicon(host, "u:1"), host)
        }
        assertTrue(fake.requests.isEmpty() && fake.resolved.isEmpty())
        assertIs<FaviconAnswer.Off>(service(null, clock).favicon("example.com", "u:1"))
    }

    @Test
    fun theRouteServesTheIconToSignedInUsersOnly() = testApplication {
        val fake = fake()
        val server = HostedServer(faviconTransport = fake.transport)
        server.install(this)
        startApplication()
        val user: Browser = browser("192.0.2.41")
        firstAdminThroughSetup(server, user)
        val anonymous = browser("192.0.2.40")
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(FaviconService.PATH + "?host=example.com").status)
        assertTrue(fake.requests.isEmpty())

        val response = user.get(FaviconService.PATH + "?host=example.com")
        assertEquals(HttpStatusCode.OK, response.status, user.lastBody)
        assertEquals("image/png", response.headers[HttpHeaders.ContentType])
        assertEquals("nosniff", response.headers["X-Content-Type-Options"])
        assertTrue(response.headers["Content-Security-Policy"].orEmpty().contains("sandbox"))
        assertTrue(response.readRawBytes().contentEquals(icon))

        assertEquals(HttpStatusCode.NotFound, user.get(FaviconService.PATH + "?host=empty.example").status)
        assertTrue("noFavicon" in user.lastBody)
        assertEquals(HttpStatusCode.BadRequest, user.get(FaviconService.PATH + "?host=169.254.169.254").status)
        assertEquals(HttpStatusCode.BadRequest, user.get(FaviconService.PATH).status)
        assertTrue(fake.requests.none { it.first.contains("169.254") })
    }

    @Test
    fun theRouteSaysOffWithoutATransport() = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val user = browser("192.0.2.42")
        firstAdminThroughSetup(server, user)
        assertEquals(HttpStatusCode.ServiceUnavailable, user.get(FaviconService.PATH + "?host=example.com").status)
        assertTrue(FAVICONS_OFF in user.lastBody, user.lastBody)
        assertTrue(SyncErrors.NOT_FOUND.isNotEmpty())
    }
}
