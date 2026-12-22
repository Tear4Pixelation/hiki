package io.hiki.server.oauth

import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.accounts.ClientLookup
import io.hiki.server.accounts.ClientMetadataResponse
import io.hiki.server.accounts.ClientRegistration
import io.hiki.server.accounts.OAuthClientKind
import io.hiki.server.accounts.OAuthClientRegistry
import io.hiki.server.accounts.OAuthRedirects
import io.hiki.server.accounts.SpecialUseAddresses
import io.hiki.server.accounts.accountsTest
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * M9.8: the authorization server's clients: Client ID Metadata Documents (fetched through a fake network, with the SSRF
 * defences of CIMD §10.7), Dynamic Client Registration (RFC 7591), and redirect URI matching (RFC 8252).
 */
class OAuthClientsTest {
    private val documentUrl = "https://chatgpt.example/oauth/client.json"
    private val chatgptCallback = "https://chatgpt.com/connector_platform_oauth_redirect"

    @Test
    fun specialUseAddressesAreNeverFetched() {
        val forbidden = listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0",
            "192.0.2.1", "198.18.0.1", "198.51.100.7", "203.0.113.9", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1",
            "fc00::1", "fd12:3456::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "64:ff9b::a00:1", "2001:db8::1", "2002:c0a8:101::1",
            "ff02::1", "2001::1", "not-an-address", "[::1]", "fe80::1%eth0",
        )
        for (address in forbidden) assertTrue(SpecialUseAddresses.isForbidden(address), address)
        for (address in listOf("93.184.215.14", "8.8.8.8", "172.32.0.1", "2606:4700:4700::1111", "2a00:1450:4001::200e")) {
            assertFalse(SpecialUseAddresses.isForbidden(address), address)
        }
    }

    @Test
    fun clientIdentifierUrlsFollowCimdSectionThree() {
        assertTrue(OAuthClientRegistry.isClientIdentifierUrl("https://claude.ai/oauth/claude-code-client-metadata"))
        assertTrue(OAuthClientRegistry.isClientIdentifierUrl("https://example.com:8443/client.json?v=1"))
        for (url in listOf(
            "http://example.com/client.json", "https://example.com", "https://example.com/", "https://user@example.com/c",
            "https://example.com/a/../c", "https://example.com/./c", "https://example.com/%2E%2E/c", "https://example.com/c#frag",
        )) assertFalse(OAuthClientRegistry.isClientIdentifierUrl(url), url)
        assertEquals(1.hours, OAuthClientRegistry.cacheLifetime(null))
        assertEquals(5.minutes, OAuthClientRegistry.cacheLifetime("no-store"))
        assertEquals(5.minutes, OAuthClientRegistry.cacheLifetime("max-age=10"))
        assertEquals(24.hours, OAuthClientRegistry.cacheLifetime("public, max-age=31536000"))
        assertEquals(2.hours, OAuthClientRegistry.cacheLifetime("max-age=7200"))
    }

    @Test
    fun redirectUrisMatchExactlyOrAsLoopbackOnAnyPort() {
        assertTrue(OAuthRedirects.matches("https://claude.ai/api/mcp/auth_callback", "https://claude.ai/api/mcp/auth_callback"))
        assertFalse(OAuthRedirects.matches("https://claude.ai/api/mcp/auth_callback", "https://claude.ai/api/mcp/auth_callback/"))
        assertFalse(OAuthRedirects.matches("https://claude.ai/cb", "https://claude.ai:8443/cb"), "ports matter except on loopback")
        assertTrue(OAuthRedirects.matches("http://localhost/callback", "http://localhost:3118/callback"))
        assertTrue(OAuthRedirects.matches("http://127.0.0.1:9999/callback", "http://127.0.0.1:3118/callback"))
        assertTrue(OAuthRedirects.matches("http://[::1]/callback", "http://[::1]:50000/callback"))
        assertFalse(OAuthRedirects.matches("http://localhost/callback", "http://127.0.0.1:3118/callback"), "the host must match")
        assertFalse(OAuthRedirects.matches("http://localhost/callback", "http://localhost:3118/other"))
        assertFalse(OAuthRedirects.matches("http://localhost/callback", "http://localhost.evil.example:3118/callback"))
        val refused = listOf(
            "cursor://callback", "http://example.com/cb", "https://a@b.example/cb", "https://example.com/cb#x", "javascript:alert(1)",
            // Security review O1: browsers read `\` as `/`, so this would show as claude.ai but redirect to attacker.example.
            "https://attacker.example\\.claude.ai/cb", "https://x.example/a\\b", "https://a.example;x.claude.ai/cb",
            "https://a.example,b.claude.ai/cb", "https://a.example:44x/cb", "https://ex%61mple.com/cb",
        )
        for (uri in refused) {
            assertFalse(OAuthRedirects.isAcceptable(uri), uri)
        }
        for (uri in listOf("https://claude.ai/api/mcp/auth_callback", "https://x.example:8443/cb?a=1", "https://[2001:db8::1]/cb", "http://localhost:3118/callback", "http://127.0.0.1/cb")) {
            assertTrue(OAuthRedirects.isAcceptable(uri), uri)
        }
        assertEquals("https://x.example/cb?a=1&code=c%20d", OAuthRedirects.withParameters("https://x.example/cb?a=1", listOf("code" to "c d", "state" to null)))
    }

    @Test
    fun aMetadataDocumentIsFetchedOnceValidatedAndCached() = accountsTest {
        val registry = accounts.oauth.clients
        assertIs<ClientLookup.Refused>(registry.lookup(documentUrl), "no transport: CIMD isn't offered")
        val network = FakeMetadataTransport()
        registry.transport = network
        network.publish(documentUrl, listOf(chatgptCallback))
        val found = assertIs<ClientLookup.Found>(registry.lookup(documentUrl)).client
        assertEquals("ChatGPT", found.name)
        assertEquals(OAuthClientKind.MetadataDocument, found.kind)
        assertEquals("chatgpt.example", found.host)
        assertEquals(listOf(documentUrl to "93.184.215.14"), network.fetched, "pinned to the checked address")
        assertIs<ClientLookup.Found>(registry.lookup(documentUrl))
        assertEquals(1, network.fetched.size, "cached")
        clock.advance(1.hours + 1.seconds)
        assertIs<ClientLookup.Found>(registry.lookup(documentUrl))
        assertEquals(2, network.fetched.size, "fetched again after max-age")
    }

    @Test
    fun ssrfAndInvalidDocumentsAreRefused() = accountsTest {
        val registry = accounts.oauth.clients
        val network = FakeMetadataTransport()
        registry.transport = network
        // Names resolving to special-use addresses (one bad address among good ones is enough): never fetched.
        val resolvesTo = mapOf(
            "loopback.example" to listOf("127.0.0.1"), "private.example" to listOf("10.0.0.5"), "metadata.example" to listOf("169.254.169.254"),
            "mixed.example" to listOf("93.184.215.14", "192.168.0.10"), "mapped.example" to listOf("::ffff:127.0.0.1"), "nowhere.example" to emptyList(),
        )
        for ((host, addresses) in resolvesTo) {
            val url = "https://$host/client.json"
            network.addresses[host] = addresses
            network.documents[url] = ClientMetadataResponse(200, "application/json", null, """{"client_id":"$url","redirect_uris":["$chatgptCallback"]}""".encodeToByteArray())
            assertIs<ClientLookup.Refused>(registry.lookup(url), host)
        }
        // IP literals too.
        assertIs<ClientLookup.Refused>(registry.lookup("https://127.0.0.1/client.json"))
        assertIs<ClientLookup.Refused>(registry.lookup("https://[::1]/client.json"))
        assertTrue(network.fetched.isEmpty(), "nothing was fetched: ${network.fetched}")

        // Documents that aren't valid for us.
        suspend fun refusedFor(name: String, response: ClientMetadataResponse) {
            val url = "https://$name.example/client.json"
            network.addresses["$name.example"] = listOf("93.184.215.14")
            network.documents[url] = response
            assertIs<ClientLookup.Refused>(registry.lookup(url), name)
        }
        val valid = { url: String -> """{"client_id":"$url","client_name":"X","redirect_uris":["$chatgptCallback"]}""" }
        refusedFor("redirected", ClientMetadataResponse(302, "application/json", null, ByteArray(0)))
        refusedFor("huge", ClientMetadataResponse(200, "application/json", null, ByteArray(20_000) { ' '.code.toByte() }, truncated = true))
        refusedFor("html", ClientMetadataResponse(200, "text/html", null, valid("https://html.example/client.json").encodeToByteArray()))
        refusedFor("mismatch", ClientMetadataResponse(200, "application/json", null, valid("https://other.example/client.json").encodeToByteArray()))
        refusedFor(
            "secret", ClientMetadataResponse(200, "application/json", null, """{"client_id":"https://secret.example/client.json","client_secret":"s","redirect_uris":["$chatgptCallback"]}""".encodeToByteArray()),
        )
        refusedFor(
            "confidential",
            ClientMetadataResponse(200, "application/json", null, """{"client_id":"https://confidential.example/client.json","token_endpoint_auth_methods_supported":["private_key_jwt"],"redirect_uris":["$chatgptCallback"]}""".encodeToByteArray()),
        )
        refusedFor("badredirect", ClientMetadataResponse(200, "application/json", null, """{"client_id":"https://badredirect.example/client.json","redirect_uris":["http://evil.example/cb"]}""".encodeToByteArray()))
        refusedFor("notjson", ClientMetadataResponse(200, "application/json", null, "not json".encodeToByteArray()))
        // A failed URL isn't fetched again for 30 seconds (then it is).
        val fetches = network.fetched.size
        assertIs<ClientLookup.Refused>(registry.lookup("https://notjson.example/client.json"))
        assertEquals(fetches, network.fetched.size)
        clock.advance(31.seconds)
        assertIs<ClientLookup.Refused>(registry.lookup("https://notjson.example/client.json"))
        assertEquals(fetches + 1, network.fetched.size)
    }

    @Test
    fun dynamicRegistrationTakesPublicClientsWithSafeRedirectsOnly() = accountsTest {
        val registry = accounts.oauth.clients
        suspend fun register(json: String) = registry.register(Json.parseToJsonElement(json).jsonObject)
        val registered = assertIs<ClientRegistration.Registered>(register("""{"client_name":"Claude","redirect_uris":["https://claude.ai/api/mcp/auth_callback"]}"""))
        assertTrue(registered.client.clientId.startsWith("hiki_dcr_"))
        assertEquals(listOf("authorization_code", "refresh_token"), registered.grantTypes)
        assertIs<ClientLookup.Found>(registry.lookup(registered.client.clientId))
        for ((json, error) in listOf(
            """{"redirect_uris":[]}""" to "invalid_redirect_uri",
            """{"client_name":"X"}""" to "invalid_redirect_uri",
            """{"redirect_uris":["cursor://callback"]}""" to "invalid_redirect_uri",
            """{"redirect_uris":["http://example.com/cb"]}""" to "invalid_redirect_uri",
            """{"redirect_uris":["https://x.example/cb"],"token_endpoint_auth_method":"client_secret_basic"}""" to "invalid_client_metadata",
            """{"redirect_uris":["https://x.example/cb"],"grant_types":["client_credentials"]}""" to "invalid_client_metadata",
            """{"redirect_uris":["https://x.example/cb"],"response_types":["token"]}""" to "invalid_client_metadata",
        )) {
            assertEquals(error, assertIs<ClientRegistration.Refused>(register(json), json).error, json)
        }
        // Names are cleaned and capped; a registration nobody used goes after 30 days.
        val unnamed = assertIs<ClientRegistration.Registered>(register("""{"client_name":"  \u0007 ","redirect_uris":["http://127.0.0.1/callback"]}"""))
        assertEquals("127.0.0.1", unnamed.client.name)
        clock.advance((30 * 24).hours + 1.seconds)
        accounts.maintenance()
        assertIs<ClientLookup.Refused>(registry.lookup(unnamed.client.clientId))
    }

    @Test
    fun aMetadataDocumentClientConnectsEndToEnd() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val network = FakeMetadataTransport()
        fixture.accounts.oauth.clients.transport = network
        network.publish(documentUrl, listOf(chatgptCallback))
        val client = oauthClient()
        val connected = connect(fixture, fixture.felix, client, documentUrl, redirectUri = chatgptCallback, fields = mapOf("agent" to "new", "agentName" to "ChatGPT"), agentName = "ChatGPT")
        assertEquals("hiki:read", connected.tokens.string("scope"), "allowWrite unchecked: read only")
        val consent = fixture.accounts.oauth.connectionsOf(fixture.felixId, io.hiki.core.access.AgentId(connected.agentId))!!.single()
        assertEquals("chatgpt.example", consent.clientHost)
        assertEquals("chatgpt.com", consent.redirectHost)
        // A redirect the document doesn't list: the error page, no redirect.
        val wrong = fixture.felix.get(authorizePath(documentUrl, Pkce(), redirectUri = "https://chatgpt.com/other"))
        assertEquals(HttpStatusCode.BadRequest, wrong.status)
        assertEquals(null, wrong.headers[HttpHeaders.Location])
        assertEquals(1, network.fetched.size, "cached across the flow")
    }
}
