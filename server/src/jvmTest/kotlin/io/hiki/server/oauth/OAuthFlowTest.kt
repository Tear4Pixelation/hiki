package io.hiki.server.oauth

import io.hiki.core.access.AgentId
import io.hiki.core.sync.SyncApi
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.TEST_ORIGIN
import io.hiki.server.accounts.browser
import io.hiki.server.mcp.mcpClient
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * M9.8: the OAuth 2.1 authorization server of `/mcp` end to end (docs/accounts.md "MCP" → "OAuth"; the MCP
 * authorization spec 2025-11-25 and 2026-07-28, RFC 9728, RFC 8414, RFC 8707, RFC 9207, RFC 7591, RFC 7009).
 */
class OAuthFlowTest {
    @Test
    fun theDiscoveryDocumentsAndThe401PointTheWay() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        for (path in listOf("/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-protected-resource")) {
            val resource = client.get(path)
            assertEquals(HttpStatusCode.OK, resource.status, path)
            assertEquals(MCP_RESOURCE, resource.string("resource"))
            assertEquals(listOf(TEST_ORIGIN), resource.json["authorization_servers"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("hiki:read", "hiki:write"), resource.json["scopes_supported"]!!.jsonArray.map { it.jsonPrimitive.content }, "never offline_access here")
        }
        val server = client.get("/.well-known/oauth-authorization-server")
        assertEquals(HttpStatusCode.OK, server.status)
        val metadata = server.json
        fun list(name: String) = metadata[name]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(TEST_ORIGIN, server.string("issuer"))
        assertEquals("$TEST_ORIGIN/oauth/authorize", server.string("authorization_endpoint"))
        assertEquals("$TEST_ORIGIN/oauth/token", server.string("token_endpoint"))
        assertEquals("$TEST_ORIGIN/oauth/register", server.string("registration_endpoint"))
        assertEquals("$TEST_ORIGIN/oauth/revoke", server.string("revocation_endpoint"))
        assertEquals(listOf("S256"), list("code_challenge_methods_supported"), "PKCE S256 only")
        assertEquals(listOf("none"), list("token_endpoint_auth_methods_supported"))
        assertEquals(listOf("hiki:read", "hiki:write", "offline_access"), list("scopes_supported"))
        assertEquals(listOf("authorization_code", "refresh_token"), list("grant_types_supported"))
        assertEquals(true, metadata["authorization_response_iss_parameter_supported"]!!.jsonPrimitive.boolean)
        // CIMD only where documents can be fetched (no transport by default: clients fall back to DCR).
        assertEquals(false, metadata["client_id_metadata_document_supported"]!!.jsonPrimitive.boolean)
        fixture.accounts.oauth.clients.transport = FakeMetadataTransport()
        assertEquals(true, client.get("/.well-known/oauth-authorization-server").json["client_id_metadata_document_supported"]!!.jsonPrimitive.boolean)

        // /mcp without a credential: 401 pointing at the metadata and the scopes; with a bad token: invalid_token too.
        val anonymous = mcpClient(null).request("tools/list")
        assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
        val challenge = assertNotNull(anonymous.response.headers[HttpHeaders.WWWAuthenticate])
        assertTrue("resource_metadata=\"$TEST_ORIGIN/.well-known/oauth-protected-resource/mcp\"" in challenge, challenge)
        assertTrue("scope=\"hiki:read hiki:write\"" in challenge, challenge)
        assertFalse("error=" in challenge, challenge)
        val badToken = mcpClient("hiki_oat_not-a-token").request("tools/list")
        assertEquals(HttpStatusCode.Unauthorized, badToken.status)
        assertTrue("error=\"invalid_token\"" in badToken.response.headers[HttpHeaders.WWWAuthenticate]!!)
    }

    @Test
    fun theCodeFlowConnectsAnAgentThatReadsAndWritesThroughMcp() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register("Claude")
        // Signed out: the authorization request survives the sign-in (through /login?next=…).
        val signedOut = browser("192.0.2.70")
        val pkce = Pkce()
        val opened = signedOut.get(authorizePath(clientId, pkce))
        val consentPath = opened.headers[HttpHeaders.Location]!!
        val toLogin = signedOut.get(consentPath)
        assertEquals(HttpStatusCode.SeeOther, toLogin.status)
        assertTrue(toLogin.headers[HttpHeaders.Location]!!.startsWith("/login?next=%2Foauth%2Fauthorize%3Frequest%3D"), toLogin.headers[HttpHeaders.Location])

        // Felix allows: a new agent named after the client, edit access to his workspace B now.
        val connected = connect(
            fixture, fixture.felix, client, clientId,
            fields = mapOf("agent" to "new", "agentName" to "Claude", "allowWrite" to "true", "access:${fixture.workspaceB}" to "edit"),
        )
        assertEquals("Bearer", connected.tokens.string("token_type"))
        assertEquals("3600", connected.tokens.string("expires_in"))
        assertEquals("hiki:read hiki:write", connected.tokens.string("scope"))
        assertTrue(connected.accessToken.startsWith("hiki_oat_") && connected.refreshToken.startsWith("hiki_ort_"))
        assertEquals("no-store", connected.tokens.response.headers[HttpHeaders.CacheControl])

        // The token acts as the agent through /mcp: reads B's page, appends to it, sees its access.
        val mcp = mcpClient(connected.accessToken)
        val access = mcp.ok("get_access").toolText
        assertTrue("Claude" in access && fixture.workspaceB in access, access)
        val page = mcp.ok("read_page", """{"page_id":"${fixture.workspaceBPage.value}"}""").toolText
        assertTrue(fixture.workspaceBCanaries.first() in page, page)
        mcp.ok("append_to_page", """{"page_id":"${fixture.workspaceBPage.value}","markdown":"Written through OAuth"}""")

        // Account → Agents: the connection, its client and scope; the agent's summary counts it.
        val connections = fixture.felix.get("/api/v1/account/agents/${connected.agentId}/connections")
        assertEquals(HttpStatusCode.OK, connections.status, fixture.felix.lastBody)
        val connection = Json.parseToJsonElement(fixture.felix.lastBody).jsonObject["connections"]!!.jsonArray.single().jsonObject
        assertEquals("Claude", connection["clientName"]!!.jsonPrimitive.content)
        assertEquals("claude.ai", connection["redirectHost"]!!.jsonPrimitive.content)
        assertEquals(listOf("hiki:read", "hiki:write"), connection["scopes"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNotNull(connection["lastUsedAt"])
        fixture.felix.get("/api/v1/account/agents")
        val summary = Json.parseToJsonElement(fixture.felix.lastBody).jsonObject["agents"]!!.jsonArray.map { it.jsonObject }.single { it["agentId"]!!.jsonPrimitive.content == connected.agentId }
        assertEquals(1, summary["connectionCount"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, summary["keyCount"]!!.jsonPrimitive.content.toInt(), "an agent made by the consent has no key")
        // Someone else can't see or end it.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("/api/v1/account/agents/${connected.agentId}/connections").status)

        // Audit: the consent and the code exchange, never a secret.
        val events = fixture.accounts.database.transaction { query("SELECT action, detail_json FROM audit_events WHERE action LIKE 'oauth.%'") { it.text(0) to it.text(1) } }
        assertEquals(listOf("oauth.clientRegistered", "oauth.consented", "oauth.tokenIssued"), events.map { it.first })
        for ((_, detail) in events) {
            assertFalse(connected.accessToken in detail || connected.refreshToken in detail || connected.code in detail, detail)
        }
    }

    @Test
    fun pkceIsS256OnlyAndCodesAreOneTime() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        // plain, or no method (which means plain): refused with a redirect carrying the error, the state and iss.
        for (method in listOf("plain", null)) {
            val refused = fixture.felix.get(authorizePath(clientId, Pkce(), method = method))
            assertEquals(HttpStatusCode.SeeOther, refused.status)
            val query = queryOf(refused.headers[HttpHeaders.Location]!!)
            assertEquals("invalid_request", query["error"], "$method")
            assertEquals("state-123", query["state"])
            assertEquals(TEST_ORIGIN, query["iss"])
        }
        // No challenge at all.
        assertEquals("invalid_request", queryOf(fixture.felix.get(authorizePath(clientId, null)).headers[HttpHeaders.Location]!!)["error"])
        assertEquals("unsupported_response_type", queryOf(fixture.felix.get(authorizePath(clientId, Pkce(), responseType = "token")).headers[HttpHeaders.Location]!!)["error"])
        assertEquals("invalid_target", queryOf(fixture.felix.get(authorizePath(clientId, Pkce(), resource = "https://other.example/mcp")).headers[HttpHeaders.Location]!!)["error"])

        // A wrong verifier: invalid_grant, and the code is used up.
        val pkce = Pkce()
        val code = codeFor(fixture, clientId, pkce)
        assertEquals("invalid_grant", client.exchange(code, clientId, Pkce().verifier).string("error"))
        assertEquals("invalid_grant", client.exchange(code, clientId, pkce.verifier).string("error"), "used by the failed attempt")

        // A code used twice: the second use fails and revokes what the first issued.
        val second = Pkce()
        val secondCode = codeFor(fixture, clientId, second)
        val first = client.exchange(secondCode, clientId, second.verifier)
        assertEquals(HttpStatusCode.OK, first.status, first.text)
        val again = client.exchange(secondCode, clientId, second.verifier)
        assertEquals(HttpStatusCode.BadRequest, again.status)
        assertEquals("invalid_grant", again.string("error"))
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(first.string("access_token")).request("tools/list").status, "revoked by the reuse")
        assertEquals("invalid_grant", client.refresh(first.string("refresh_token")!!, clientId).string("error"))

        // Another client's code, or another resource at the token endpoint.
        val third = Pkce()
        val thirdCode = codeFor(fixture, clientId, third)
        val otherClient = client.register("Other")
        assertEquals("invalid_grant", client.exchange(thirdCode, otherClient, third.verifier).string("error"))
        val fourth = Pkce()
        assertEquals("invalid_target", client.exchange(codeFor(fixture, clientId, fourth), clientId, fourth.verifier, resource = "https://hiki.test/other").string("error"))
        // Codes live 60 seconds.
        val fifth = Pkce()
        val lateCode = codeFor(fixture, clientId, fifth)
        fixture.server.clock.advance(61.seconds)
        assertEquals("invalid_grant", client.exchange(lateCode, clientId, fifth.verifier).string("error"))
    }

    @Test
    fun redirectUrisMatchExactlyExceptTheLoopbackPortAndBadOnesNeverRedirect() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register("Claude Code", listOf("http://localhost/callback", "http://127.0.0.1/callback"))
        // Unregistered redirect, unknown client, a URL client id without CIMD: the error page, no Location at all.
        for (path in listOf(
            authorizePath(clientId, Pkce(), redirectUri = "https://evil.example/callback"),
            authorizePath(clientId, Pkce(), redirectUri = "http://localhost:3118/other"),
            authorizePath("hiki_dcr_unknown", Pkce(), redirectUri = "http://localhost:3118/callback"),
            authorizePath("https://client.example/meta.json", Pkce(), redirectUri = "http://localhost:3118/callback"),
        )) {
            val answer = fixture.felix.get(path)
            assertEquals(HttpStatusCode.BadRequest, answer.status, path)
            assertNull(answer.headers[HttpHeaders.Location], path)
        }
        // Loopback on any port (RFC 8252 §7.3; Claude Code uses localhost); the consent page warns and names the host.
        val pkce = Pkce()
        val opened = fixture.felix.get(authorizePath(clientId, pkce, redirectUri = "http://localhost:3118/callback"))
        assertEquals(HttpStatusCode.SeeOther, opened.status, fixture.felix.lastBody)
        fixture.felix.get(opened.headers[HttpHeaders.Location]!!)
        assertTrue("Returns to this computer" in fixture.felix.lastBody && "localhost:3118" in fixture.felix.lastBody, fixture.felix.lastBody)
        val csp = fixture.felix.get(opened.headers[HttpHeaders.Location]!!).headers["Content-Security-Policy"]!!
        assertTrue("form-action 'self' http://localhost:3118;" in csp, csp)
        val decided = fixture.felix.post("/oauth/authorize", mapOf("request" to queryOf(opened.headers[HttpHeaders.Location]!!).getValue("request"), "action" to "allow", "agent" to "new", "agentName" to "Claude Code"))
        assertEquals(HttpStatusCode.OK, decided.status)
        val location = returnUrlOf(fixture.felix.lastBody)
        assertTrue(location.startsWith("http://localhost:3118/callback?code="), location)
        // The token request must name the same redirect, port included.
        val code = queryOf(location).getValue("code")
        assertEquals("invalid_grant", client.exchange(code, clientId, pkce.verifier, redirectUri = "http://localhost:4000/callback").string("error"))

        // Cancel: access_denied with state and iss, to the validated redirect.
        val cancelOpened = fixture.felix.get(authorizePath(clientId, Pkce(), redirectUri = "http://127.0.0.1:5000/callback"))
        fixture.felix.get(cancelOpened.headers[HttpHeaders.Location]!!)
        val cancelled = fixture.felix.post("/oauth/authorize", mapOf("request" to queryOf(cancelOpened.headers[HttpHeaders.Location]!!).getValue("request"), "action" to "cancel"))
        assertEquals(HttpStatusCode.OK, cancelled.status)
        assertTrue("Not connected" in fixture.felix.lastBody, fixture.felix.lastBody)
        val cancelQuery = queryOf(returnUrlOf(fixture.felix.lastBody))
        assertEquals("access_denied", cancelQuery["error"])
        assertEquals("state-123", cancelQuery["state"])
        assertEquals(TEST_ORIGIN, cancelQuery["iss"])
        // The consent form needs its CSRF token.
        val noToken = fixture.felix.get(authorizePath(clientId, Pkce(), redirectUri = "http://127.0.0.1:5000/callback"))
        fixture.felix.get(noToken.headers[HttpHeaders.Location]!!)
        val forged = fixture.felix.post("/oauth/authorize", mapOf("request" to queryOf(noToken.headers[HttpHeaders.Location]!!).getValue("request"), "action" to "allow"), csrf = "forged")
        assertEquals(HttpStatusCode.Forbidden, forged.status)
    }

    @Test
    fun refreshTokensRotateAndAReusedOneRevokesItsFamily() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        val connected = connect(fixture, fixture.felix, client, clientId)
        val rotated = client.refresh(connected.refreshToken, clientId)
        assertEquals(HttpStatusCode.OK, rotated.status, rotated.text)
        val newRefresh = rotated.string("refresh_token")!!
        assertTrue(newRefresh != connected.refreshToken)
        // A refresh can't widen the scope; another client can't use it.
        assertEquals("invalid_grant", client.refresh(newRefresh, client.register("Other")).string("error"))
        // Within the grace: the old one is refused, nothing else happens (a client's own concurrent refresh).
        assertEquals("invalid_grant", client.refresh(connected.refreshToken, clientId).string("error"))
        assertEquals(HttpStatusCode.OK, mcpClient(rotated.string("access_token")).request("tools/list").status)
        // Later: reuse of the rotated token revokes the whole family.
        fixture.server.clock.advance(31.seconds)
        assertEquals("invalid_grant", client.refresh(connected.refreshToken, clientId).string("error"))
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(rotated.string("access_token")).request("tools/list").status)
        assertEquals("invalid_grant", client.refresh(newRefresh, clientId).string("error"))
        val events = fixture.accounts.database.transaction { query("SELECT action FROM audit_events WHERE action = 'oauth.refreshReused'") { it.text(0) } }
        assertEquals(1, events.size)

        // A narrower scope on refresh is fine; access tokens expire after an hour.
        val fresh = connect(fixture, fixture.felix, client, clientId, fields = mapOf("agent" to connected.agentId, "allowWrite" to "true"))
        val narrowed = client.refresh(fresh.refreshToken, clientId, scope = "hiki:read")
        assertEquals("hiki:read", narrowed.string("scope"))
        assertEquals("invalid_scope", client.refresh(narrowed.string("refresh_token")!!, clientId, scope = "hiki:read hiki:write").string("error"))
        fixture.server.clock.advance(1.hours + 1.seconds)
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(narrowed.string("access_token")).request("tools/list").status, "expired")
    }

    @Test
    fun aReadScopeCapsTheAgentAtViewAndWritesGetInsufficientScope() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        // The client asks to write, Felix allows reading only; the agent has edit on B.
        val connected = connect(
            fixture, fixture.felix, client, clientId,
            fields = mapOf("agent" to "new", "agentName" to "Reader", "access:${fixture.workspaceB}" to "edit"), agentName = "Reader",
        )
        assertEquals("hiki:read", connected.tokens.string("scope"))
        val mcp = mcpClient(connected.accessToken)
        assertTrue(fixture.workspaceBCanaries.first() in mcp.ok("read_page", """{"page_id":"${fixture.workspaceBPage.value}"}""").toolText)
        val access = mcp.ok("get_access").toolText
        assertTrue("may only read" in access && "of which you can edit: 0" in access, access)
        // A write tool: 403 insufficient_scope with the scope to step up to (both eras).
        for (modern in listOf(false, true)) {
            val write = mcpClient(connected.accessToken, modern = modern).request("tools/call", buildJsonObject {
                put("name", "append_to_page")
                put("arguments", buildJsonObject { put("page_id", fixture.workspaceBPage.value); put("markdown", "nope") })
            })
            assertEquals(HttpStatusCode.Forbidden, write.status, write.text)
            val challenge = write.response.headers[HttpHeaders.WWWAuthenticate]!!
            assertTrue("error=\"insufficient_scope\"" in challenge && "scope=\"hiki:write\"" in challenge && "resource_metadata=" in challenge, challenge)
        }
        assertFalse(fixture.open(fixture.workspaceB).service.readState { view, _ -> view.blocksOfPage(fixture.workspaceBPage).any { "nope" in it.toString() } })

        // Step-up: the same client asks again with write; the consent reuses the connection's agent and grants write.
        val opened = fixture.felix.get(authorizePath(clientId, Pkce()))
        fixture.felix.get(opened.headers[HttpHeaders.Location]!!)
        assertTrue("Claude wants to edit too" in fixture.felix.lastBody, fixture.felix.lastBody.take(500))
        val upgraded = connect(fixture, fixture.felix, client, clientId, fields = mapOf("agent" to connected.agentId, "allowWrite" to "true"))
        assertEquals("hiki:read hiki:write", upgraded.tokens.string("scope"))
        mcpClient(upgraded.accessToken).ok("append_to_page", """{"page_id":"${fixture.workspaceBPage.value}","markdown":"Stepped up"}""")
        val connections = fixture.accounts.oauth.connectionsOf(fixture.felixId, AgentId(connected.agentId))!!
        assertEquals(1, connections.size, "one connection per agent and client")
    }

    @Test
    fun revocationDisconnectionAndTheOwnerEndTokensAtOnce() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        // RFC 7009: a refresh token revokes its family; unknown tokens still answer 200.
        val first = connect(fixture, fixture.felix, client, clientId)
        assertEquals(HttpStatusCode.OK, client.form("/oauth/revoke", mapOf("token" to first.refreshToken, "client_id" to clientId)).status)
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(first.accessToken).request("tools/list").status)
        assertEquals(HttpStatusCode.OK, client.form("/oauth/revoke", mapOf("token" to "hiki_ort_unknown")).status)

        // Disconnect from Account → Agents.
        val second = connect(fixture, fixture.felix, client, clientId, fields = mapOf("agent" to "new", "agentName" to "Second", "allowWrite" to "true"), agentName = "Second")
        assertEquals(HttpStatusCode.OK, mcpClient(second.accessToken).request("tools/list").status)
        val connectionId = fixture.accounts.oauth.connectionsOf(fixture.felixId, AgentId(second.agentId))!!.single().id
        assertEquals(HttpStatusCode.NoContent, fixture.felix.request(HttpMethod.Delete, "/api/v1/account/agents/${second.agentId}/connections/$connectionId").status)
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(second.accessToken).request("tools/list").status)
        assertEquals("invalid_grant", client.refresh(second.refreshToken, clientId).string("error"))

        // Deleting the agent.
        val third = connect(fixture, fixture.felix, client, clientId, fields = mapOf("agent" to "new", "agentName" to "Third", "allowWrite" to "true"), agentName = "Third")
        assertEquals(HttpStatusCode.NoContent, fixture.felix.request(HttpMethod.Delete, "/api/v1/account/agents/${third.agentId}").status)
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(third.accessToken).request("tools/list").status)

        // Disabling the owner revokes the connection for good (enabling doesn't bring it back).
        val fourth = connect(fixture, fixture.felix, client, clientId, fields = mapOf("agent" to "new", "agentName" to "Fourth", "allowWrite" to "true"), agentName = "Fourth")
        val admin = Actor.Person(fixture.adminId, null)
        fixture.accounts.admin.setDisabled(fixture.felixId, true, admin)
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(fourth.accessToken).request("tools/list").status)
        fixture.accounts.admin.setDisabled(fixture.felixId, false, admin)
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(fourth.accessToken).request("tools/list").status)
        assertEquals("invalid_grant", client.refresh(fourth.refreshToken, clientId).string("error"))
    }

    @Test
    fun anAccessTokenWorksOnlyAtMcpForItsAudience() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val connected = connect(fixture, fixture.felix, client, client.register())
        // Bound to the canonical /mcp: a check for another audience refuses it; the canonical one (any case of host) accepts.
        assertNull(fixture.accounts.oauth.authenticate(connected.accessToken, expectedResource = "https://other.example/mcp"))
        assertNull(fixture.accounts.oauth.authenticate(connected.accessToken, expectedResource = "$TEST_ORIGIN/other"))
        assertNotNull(fixture.accounts.oauth.authenticate(connected.accessToken, expectedResource = "https://HIKI.test/mcp"))
        // Anywhere but /mcp it is no credential (also the agent's own access route, and refresh tokens everywhere).
        val other = browser("198.51.100.91")
        for (path in listOf(io.hiki.server.AgentRoutes.ACCESS_PATH, SyncApi.WORKSPACES_PATH, "${SyncApi.PREFIX}/me", SyncApi.workspaceFeedPath(fixture.workspaceB))) {
            for (secret in listOf(connected.accessToken, connected.refreshToken)) {
                val answer = other.request(HttpMethod.Get, path) { header(HttpHeaders.Authorization, "Bearer $secret") }
                assertEquals(HttpStatusCode.Unauthorized, answer.status, path)
            }
        }
        assertEquals(HttpStatusCode.Unauthorized, mcpClient(connected.refreshToken).request("tools/list").status, "a refresh token is no access token")
    }

    /** Like M9.4's agent keys: on every API, account and admin route an access token reads exactly as no credential. */
    @Test
    fun anAccessTokenIsFencedLikeAnAgentKeyEverywhereElse() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val connected = connect(fixture, fixture.felix, client, client.register(), fields = mapOf("agent" to "new", "agentName" to "Claude", "allowWrite" to "true", "access:${fixture.workspaceB}" to "edit"))
        val problems = ArrayList<String>()
        var index = 0
        for (route in io.hiki.server.access.routesOf(application)) {
            val (method, template) = route.split(' ', limit = 2)
            if (!(template.startsWith("/api/") || template.startsWith("/admin") || template.startsWith("/account") || template.startsWith("/oauth"))) continue
            if (route == "GET ${SyncApi.SYNC_SOCKET_PATH}" || method == "ANY") continue
            val path = template.replace("{workspaceId}", fixture.workspaceB).replace("{pageId}", fixture.workspaceBPage.value)
                .replace("{userId}", fixture.felixId.value).replace("{agentId}", connected.agentId)
                .replace("{id}", fixture.workspaceB).replace("{orgId}", fixture.orgId).replace("{groupId}", fixture.orgGroupId)
                .replace("{area}", "users").replace("{file}", "x.css").replace("{token}", "x")
                .replace(Regex("""\{[^}]+}"""), "00000000-0000-7000-8000-000000000001")
            index++
            val anonymous = browser("203.0.113.${index % 250 + 1}")
            val holder = browser("198.18.${index / 250}.${index % 250 + 1}")
            val httpMethod = HttpMethod.parse(method)
            val requestBody = if (httpMethod == HttpMethod.Get || httpMethod == HttpMethod.Delete) null else "{}"
            val withoutToken = anonymous.request(httpMethod, path) {
                if (requestBody != null) { contentType(ContentType.Application.Json); setBody(requestBody) }
            }.status
            val withToken = holder.request(httpMethod, path) {
                header(HttpHeaders.Authorization, "Bearer ${connected.accessToken}")
                if (requestBody != null) { contentType(ContentType.Application.Json); setBody(requestBody) }
            }.status
            if (withToken != withoutToken) problems += "$route: token $withToken, anonymous $withoutToken: ${holder.lastBody.take(160)}"
            if (fixture.workspaceBCanaries.any { it in holder.lastBody }) problems += "$route: canaries of B"
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun theAdminAccountCannotConsent() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        // A browser holding only the admin account's cookie (scoped to /admin): at /oauth/authorize it is signed out.
        val adminCookie = fixture.adminAccount.cookies.entries.single { it.key.endsWith("hiki_admin") }
        val adminOnly = browser("192.0.2.71").also { it.cookies[adminCookie.key] = adminCookie.value }
        val opened = adminOnly.get(authorizePath(clientId, Pkce()))
        val consentPath = opened.headers[HttpHeaders.Location]!!
        val answer = adminOnly.get(consentPath)
        assertEquals(HttpStatusCode.SeeOther, answer.status)
        assertTrue(answer.headers[HttpHeaders.Location]!!.startsWith("/login?next="), answer.headers[HttpHeaders.Location])
        // And the service refuses the admin account's session whatever reaches it.
        val accounts = fixture.accounts
        val lookup = accounts.sessions.authenticate(adminCookie.value, io.hiki.server.accounts.SessionKind.Browser, io.hiki.server.accounts.ClientAddress.UNKNOWN)
        val adminSession = (lookup as io.hiki.server.accounts.SessionLookup.Valid).authenticated
        assertTrue(adminSession.user.isAdminAccount)
        val refused = accounts.oauth.allow(
            queryOf(consentPath).getValue("request"), adminSession,
            io.hiki.server.accounts.ConsentDecision(io.hiki.server.accounts.AgentChoice.New("Nope"), allowWrite = true),
        )
        assertEquals(io.hiki.server.accounts.AuthorizeOutcome.Refused("adminAccount"), refused)
        assertTrue(accounts.agents.agentsOf(adminSession.userId).isEmpty())
    }

    /** A code for [pkce] from Felix's consent (a new agent each time). */
    private suspend fun codeFor(fixture: HostedCanaryFixture, clientId: String, pkce: Pkce): String {
        val opened = fixture.felix.get(authorizePath(clientId, pkce))
        val consentPath = opened.headers[HttpHeaders.Location]!!
        fixture.felix.get(consentPath)
        val existing = fixture.accounts.agents.agentsOf(fixture.felixId).firstOrNull()
        val agentFields = if (existing != null) mapOf("agent" to existing.id.value) else mapOf("agent" to "new", "agentName" to "Claude")
        fixture.felix.post("/oauth/authorize", agentFields + mapOf("request" to queryOf(consentPath).getValue("request"), "action" to "allow", "allowWrite" to "true"))
        return queryOf(returnUrlOf(fixture.felix.lastBody)).getValue("code")
    }
}
