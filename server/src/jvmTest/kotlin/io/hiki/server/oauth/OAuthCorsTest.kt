package io.hiki.server.oauth

import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.accounts.TEST_HOST
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CORS for browser-based MCP clients (accounts.OAuthCors): `*` without credentials on the discovery documents and the
 * token, registration and revocation endpoints, preflights answered there; nothing anywhere else, and `/mcp` and
 * `/oauth/authorize` keep refusing a foreign `Origin`.
 */
class OAuthCorsTest {
    private val inspector = "http://localhost:6274"

    private fun assertCors(response: HttpResponse, what: String) {
        assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin], what)
        assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials], "$what: never credentials")
    }

    private fun assertNoCors(response: HttpResponse, what: String) {
        assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin], what)
        assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials], what)
    }

    @Test
    fun onlyTheOAuthClientEndpointsAnswerCrossOriginScript() = testApplication {
        HostedCanaryFixture.build(this)
        val http = createClient { followRedirects = false }
        fun io.ktor.client.request.HttpRequestBuilder.fromInspector() {
            header(HttpHeaders.Host, TEST_HOST)
            header(HttpHeaders.Origin, inspector)
            header("X-Forwarded-For", "198.51.100.120")
        }

        // Discovery: GET with the header the TypeScript SDK adds, after its preflight.
        for (path in listOf("/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-protected-resource", "/.well-known/oauth-authorization-server")) {
            val preflight = http.options(path) {
                fromInspector()
                header(HttpHeaders.AccessControlRequestMethod, "GET")
                header(HttpHeaders.AccessControlRequestHeaders, "mcp-protocol-version")
            }
            assertEquals(HttpStatusCode.NoContent, preflight.status, path)
            assertCors(preflight, path)
            assertEquals("GET", preflight.headers[HttpHeaders.AccessControlAllowMethods])
            assertTrue("MCP-Protocol-Version" in preflight.headers[HttpHeaders.AccessControlAllowHeaders]!!)
            val document = http.get(path) { fromInspector(); header("MCP-Protocol-Version", "2025-11-25") }
            assertEquals(HttpStatusCode.OK, document.status, path)
            assertCors(document, path)
        }

        // Registration (JSON: preflighted), token and revocation (forms) from the page: not refused for the Origin.
        val registerPreflight = http.options("/oauth/register") {
            fromInspector()
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type")
        }
        assertEquals(HttpStatusCode.NoContent, registerPreflight.status)
        assertEquals("POST", registerPreflight.headers[HttpHeaders.AccessControlAllowMethods])
        val registered = http.post("/oauth/register") {
            fromInspector()
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"MCP Inspector","redirect_uris":["http://localhost:6274/oauth/callback"],"token_endpoint_auth_method":"none"}""")
        }
        assertEquals(HttpStatusCode.Created, registered.status)
        assertCors(registered, "register")
        val token = http.submitForm("/oauth/token", parameters { append("grant_type", "authorization_code"); append("code", "nope"); append("client_id", "x"); append("code_verifier", "v".repeat(43)) }) { fromInspector() }
        assertEquals(HttpStatusCode.BadRequest, token.status, "an OAuth error, not the Origin rule")
        assertCors(token, "token")
        val revoke = http.submitForm("/oauth/revoke", parameters { append("token", "nope") }) { fromInspector() }
        assertEquals(HttpStatusCode.OK, revoke.status)
        assertCors(revoke, "revoke")

        // Never: the authorization endpoint (a page with the person's session), /mcp, sessions, the API.
        assertNoCors(http.get("/oauth/authorize?client_id=x") { fromInspector() }, "authorize GET")
        val authorizePost = http.submitForm("/oauth/authorize", parameters { append("request", "x") }) { fromInspector() }
        assertEquals(HttpStatusCode.Forbidden, authorizePost.status, "the Origin rule holds on the consent post")
        assertNoCors(authorizePost, "authorize POST")
        val mcp = http.post("/mcp") {
            fromInspector()
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, mcp.status, "MCP's Origin rule: a browser client reaches /mcp through its proxy")
        assertNoCors(mcp, "/mcp")
        val mcpPreflight = http.options("/mcp") { fromInspector(); header(HttpHeaders.AccessControlRequestMethod, "POST") }
        assertNoCors(mcpPreflight, "/mcp preflight")
        assertNoCors(http.get("/api/v1/account") { fromInspector() }, "the API")
        assertNoCors(http.get("/login") { fromInspector() }, "sign-in")
    }
}
