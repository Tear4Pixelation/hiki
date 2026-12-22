package io.hiki.server.publish

import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * docs/publish.md §11.3, the two checks behind an address's state: HTTPS from this server once the DNS is Ready (a fake
 * HTTPS client, never the network) and a DNS answer that resolves, but elsewhere (the addresses named both ways).
 */
class PublishAddressChecksTest {
    private val science = "science.example.org"
    private val proxied = "proxied.example.org"
    private val missing = "nothing.example.org"

    /** DNS: the server's name and [science] share an address; [proxied] resolves to a proxy's; [missing] to nothing. */
    private val resolver: (String) -> List<String> = { host ->
        when (host) {
            TEST_HOST, science -> listOf("192.0.2.80")
            proxied -> listOf("198.51.100.9", "2001:db8::9")
            else -> emptyList()
        }
    }

    /** How the fake HTTPS client answers; [Mode.Hiki] passes the probe on to the test server with the URL's host. */
    private enum class Mode { Hiki, NoTls, CaddyFetching, NoConnection, OtherServer }

    private class FakeHttps : AddressHttpsClient {
        var mode = Mode.Hiki
        var client: HttpClient? = null
        val requested = ArrayList<String>()

        override suspend fun get(url: String): HttpsAnswer {
            requested += url
            val parsed = Url(url)
            val testClient = checkNotNull(client)
            return when (mode) {
                Mode.Hiki -> {
                    val response = testClient.get(parsed.encodedPathAndQuery) { header(HttpHeaders.Host, parsed.host) }
                    HttpsAnswer.Answered(response.status.value, response.bodyAsText())
                }
                Mode.NoTls -> HttpsAnswer.NoHttps
                Mode.CaddyFetching -> {
                    // The handshake made Caddy ask for the certificate; it isn't there yet.
                    assertEquals(HttpStatusCode.OK, testClient.get("/_hiki/tls/allowed?domain=${parsed.host}").status)
                    HttpsAnswer.NoHttps
                }
                Mode.NoConnection -> HttpsAnswer.NoConnection
                Mode.OtherServer -> HttpsAnswer.Answered(200, "Welcome to nginx!")
            }
        }
    }

    private suspend fun ApplicationTestBuilder.adminWith(https: FakeHttps): Pair<HostedServer, Browser> {
        val server = HostedServer(addressResolver = resolver, addressHttps = https)
        server.install(this)
        startApplication()
        https.client = createClient { followRedirects = false }
        val admin = browser()
        firstAdminThroughSetup(server, admin, "admin", GOOD_PASSWORD)
        return server to admin
    }

    private suspend fun Browser.adds(host: String): String {
        get("/admin/addresses")
        val added = post("/admin/addresses", mapOf("host" to host))
        assertEquals(HttpStatusCode.SeeOther, added.status, lastBody)
        return assertNotNull(Regex("id=([0-9a-f-]{36})").find(added.headers[HttpHeaders.Location].orEmpty())).groupValues[1]
    }

    private suspend fun Browser.dialog(addressId: String): String {
        assertEquals(HttpStatusCode.OK, get("/admin/addresses?dialog=result&id=$addressId").status, lastBody)
        return lastBody
    }

    @Test
    fun httpsWorksWhenTheProbeReachesThisServer() = testApplication {
        val https = FakeHttps()
        val (server, admin) = adminWith(https)
        val scienceId = admin.adds(science)
        val probe = https.requested.single()
        assertTrue(probe.startsWith("https://$science/_hiki/address-probe?nonce="), probe)
        val dialog = admin.dialog(scienceId)
        assertTrue("$science is ready" in dialog && "It points to this server, and HTTPS works." in dialog, dialog)
        assertFalse("first visit" in dialog, dialog)
        admin.get("/admin/addresses")
        assertTrue("HTTPS works" in admin.lastBody && "No HTTPS" !in admin.lastBody, admin.lastBody)
        assertEquals(HttpsStates.OK, server.accounts(this).database.transaction { AddressStore.run { address(scienceId) } }?.httpsState)

        // The probe answers only for a Ready address, with a well-formed nonce, and isn't this server's for other hosts.
        val reader = browser("203.0.113.7").also { it.host = science }
        assertEquals(HttpStatusCode.NotFound, reader.get("/_hiki/address-probe?nonce=short").status)
        assertEquals(HttpStatusCode.NotFound, reader.get("/_hiki/address-probe").status)
        val answer = reader.get("/_hiki/address-probe?nonce=abcdefghijklmnopqrstuvwxyz")
        assertEquals(HttpStatusCode.OK, answer.status)
        assertEquals("no-store", answer.headers[HttpHeaders.CacheControl])
        val other = reader.lastBody
        assertTrue(other.isNotBlank() && "abcdefghijklmnopqrstuvwxyz" !in other, other)

        // Another server answering over HTTPS doesn't count.
        https.mode = Mode.OtherServer
        assertEquals(HttpStatusCode.SeeOther, admin.post("/admin/addresses/$scienceId/check", emptyMap()).status)
        val elsewhere = admin.dialog(scienceId)
        assertTrue("HTTPS reaches another server" in elsewhere && "didn’t come from this Hiki" in elsewhere, elsewhere)
        assertTrue("HTTPS stopped working on " in elsewhere, "it worked before: since when")
        admin.get("/admin/addresses")
        assertTrue("HTTPS failing since " in admin.lastBody && "No HTTPS" in admin.lastBody, admin.lastBody)
    }

    @Test
    fun httpsNotSetUpSaysWhatToDoAndStaysGrantable() = testApplication {
        val https = FakeHttps().apply { mode = Mode.NoTls }
        val (server, admin) = adminWith(https)
        val scienceId = admin.adds(science)
        assertEquals(1, https.requested.size, "Caddy never asked: no second try")
        val dialog = admin.dialog(scienceId)
        assertTrue("HTTPS isn’t set up on this server" in dialog, dialog)
        assertTrue("Turn on the on-demand TLS block in the Caddyfile (deploy.md §4) and reload Caddy. Then check again." in dialog, dialog)
        assertTrue("Check again" in dialog && "first visit" !in dialog, dialog)
        admin.get("/admin/addresses")
        val list = admin.lastBody
        assertTrue("No HTTPS" in list && "HTTPS isn’t set up on this server, so visitors to $science get a certificate error." in list, list)
        assertTrue("HTTPS failing since" !in list, "it never worked")

        // Still Ready for the organization (the warning is the admin's alone).
        val orgId = server.accounts(this).database.transaction { queryOne("SELECT id FROM organizations") { it.text(0) } }!!
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/orgs/$orgId/publish/addresses").status, admin.lastBody)
        assertTrue("\"state\":\"ready\"" in admin.lastBody && "https" !in admin.lastBody.lowercase().replace("https://", ""), admin.lastBody)

        // The operator turns on-demand TLS on: Check again finds HTTPS working.
        https.mode = Mode.Hiki
        admin.get("/admin/addresses")
        admin.post("/admin/addresses/$scienceId/check", emptyMap())
        assertTrue("It points to this server, and HTTPS works." in admin.dialog(scienceId))
        val audit = server.accounts(this).database.transaction { query("SELECT action FROM audit_events WHERE action = 'publish.addressHttpsChanged'") { it.text(0) } }
        assertEquals(2, audit.size, audit.toString())
    }

    @Test
    fun aCertificateOnItsWayIsInProgressNotAFailure() = testApplication {
        val https = FakeHttps().apply { mode = Mode.CaddyFetching }
        val (server, admin) = adminWith(https)
        // Through the routes: Caddy's ask reaches the module's service, which waits a moment and tries once more.
        val scienceId = admin.adds(science)
        assertEquals(2, https.requested.size, "Caddy asked: tried once more")
        val stored = assertNotNull(server.accounts(this).database.transaction { AddressStore.run { address(scienceId) } })
        assertEquals(HttpsStates.PENDING, stored.httpsState)
        assertNull(stored.httpsFailingSince)
        val dialog = admin.dialog(scienceId)
        assertTrue("$science is getting its certificate" in dialog && "Caddy is fetching its certificate now. Check again in a minute." in dialog, dialog)
        admin.get("/admin/addresses")
        assertTrue("Getting certificate" in admin.lastBody && "certificate error" !in admin.lastBody, admin.lastBody)

        // The certificate arrives between two tries: OK (a service without the wait, Caddy's ask faked on it).
        var service: AddressService? = null
        var tries = 0
        val arriving = AddressHttpsClient { url ->
            tries++
            if (tries == 1) {
                assertTrue(checkNotNull(service).allowsCertificate(Url(url).host))
                HttpsAnswer.NoHttps
            } else {
                https.mode = Mode.Hiki
                https.get(url)
            }
        }
        service = AddressService(server.accounts(this), AddressDns(TEST_HOST, resolve = resolver), server.clock, arriving, httpsRetryDelay = Duration.ZERO)
        assertEquals(HttpsStates.OK, service.check(scienceId)?.httpsState)
        assertEquals(2, tries)

        // No connection to port 443 at all: said so, not "not set up".
        https.mode = Mode.NoConnection
        admin.post("/admin/addresses/$scienceId/check", emptyMap())
        val unreachable = admin.dialog(scienceId)
        assertTrue("Hiki can’t reach $science over HTTPS" in unreachable && "port 443" in unreachable, unreachable)
    }

    @Test
    fun dnsThatResolvesElsewhereNamesBothAddressLists() = testApplication {
        val (_, admin) = adminWith(FakeHttps())
        val proxiedId = admin.adds(proxied)
        val dialog = admin.dialog(proxiedId)
        assertTrue("It doesn’t point to this server. It resolves to 198.51.100.9, 2001:db8::9. This server is at 192.0.2.80." in dialog, dialog)
        assertTrue("If traffic goes through a proxy (like Cloudflare), or the server has other public IPs, add them to HIKI_PUBLIC_ADDRESSES" in dialog, dialog)
        assertTrue("deploy.md §4" in dialog && "Otherwise create this record at the DNS provider. Then check again." in dialog, dialog)

        // A host that doesn't resolve keeps the plain record instructions.
        val missingId = admin.adds(missing)
        val plain = admin.dialog(missingId)
        assertTrue("It doesn’t point to this server yet. Create this record at the DNS provider, then check again." in plain, plain)
        assertTrue("resolves to" !in plain && "HIKI_PUBLIC_ADDRESSES" !in plain, plain)
    }
}
