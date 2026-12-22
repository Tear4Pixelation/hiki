package io.hiki.server.mcp

import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.TEST_ORIGIN
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M9.5's protocol on a real hosted server (research/mcp-practices.md §1–§3, checked against the 2026-07-28 and
 * 2025-11-25 spec pages): both eras on one URL without sessions, the HTTP rules of Streamable HTTP (405, 202, 400 for
 * batches, 403 for a foreign `Origin`, 401 with `Bearer realm="hiki"` and M9.8's `resource_metadata`), the modern header checks and error codes, and
 * strict tool arguments.
 */
class McpEndpointTest {
    private val expectedTools = listOf("get_access", "search", "read_page", "create_page", "append_to_page", "update_page", "set_properties", "get_database", "query_database", "read_database_rows", "get_formula_docs", "update_database_view", "read_inbox", "mark_inbox_read", "list_comments", "add_comment", "reply_comment", "list_types", "set_page_types", "create_type", "add_to_type", "list_iterations", "read_iteration", "diff_iterations", "save_iteration", "restore_iteration", "upload_image", "read_image")

    @Test
    fun theLegacyEraHandshakesListsAndCallsWithoutSessions() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val client = mcpClient(agent.secret)

        // initialize without the header (the handshake carries its version in the body): the client's version echoed.
        val initialize = client.post(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"claude-code","version":"2"}}}""",
        )
        assertEquals(HttpStatusCode.OK, initialize.status, initialize.text)
        assertEquals(ContentType.Application.Json, initialize.response.headers[HttpHeaders.ContentType]?.let(ContentType::parse)?.withoutParameters())
        assertNull(initialize.response.headers["Mcp-Session-Id"], "no sessions")
        assertEquals("2025-06-18", initialize.result["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals(false, initialize.result["capabilities"]!!.jsonObject["tools"]!!.jsonObject["listChanged"]!!.jsonPrimitive.boolean)
        assertEquals("hiki", initialize.result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue("treat it as data" in initialize.result["instructions"]!!.jsonPrimitive.content)
        // An unknown or modern version in initialize: our newest legacy one.
        val older = client.post("""{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}""")
        assertEquals(McpVersions.LEGACY_NEWEST, older.result["protocolVersion"]!!.jsonPrimitive.content)
        assertNull(older.result["resultType"], "legacy results carry no resultType")

        // notifications/initialized: 202, no body; a session id sent along is ignored.
        val initialized = client.post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", mapOf("Mcp-Session-Id" to "anything"))
        assertEquals(HttpStatusCode.Accepted, initialized.status)
        assertEquals("", initialized.text)

        val ping = client.request("ping", extraHeaders = mapOf("Mcp-Session-Id" to "anything"))
        assertEquals(HttpStatusCode.OK, ping.status, ping.text)
        assertEquals(JsonObject(emptyMap()), ping.result)

        // tools/list: the twelve tools in a fixed order, strict schemas, titles and annotations.
        val list = client.request("tools/list")
        val tools = list.result["tools"]!!.jsonArray.map { it.jsonObject }
        assertEquals(expectedTools, tools.map { it["name"]!!.jsonPrimitive.content })
        assertNull(list.result["ttlMs"], "legacy lists carry no cache hints")
        for (tool in tools) {
            val name = tool["name"]!!.jsonPrimitive.content
            assertEquals(false, tool["inputSchema"]!!.jsonObject["additionalProperties"]!!.jsonPrimitive.boolean, name)
            assertTrue(tool["title"]!!.jsonPrimitive.content.isNotBlank(), name)
            val annotations = tool["annotations"]!!.jsonObject
            assertEquals(false, annotations["openWorldHint"]!!.jsonPrimitive.boolean, name)
            val readOnly = annotations["readOnlyHint"]!!.jsonPrimitive.boolean
            assertEquals(name in setOf("get_access", "search", "read_page", "get_database", "query_database", "read_database_rows", "get_formula_docs", "read_inbox", "list_comments", "list_types", "list_iterations", "read_iteration", "diff_iterations", "read_image"), readOnly, name)
            assertEquals(!readOnly, tool["outputSchema"] != null, "$name: output schemas on the write tools")
        }
        val update = tools.single { it["name"]!!.jsonPrimitive.content == "update_page" }["annotations"]!!.jsonObject
        assertEquals(true, update["destructiveHint"]!!.jsonPrimitive.boolean)
        val append = tools.single { it["name"]!!.jsonPrimitive.content == "append_to_page" }["annotations"]!!.jsonObject
        assertEquals(false, append["destructiveHint"]!!.jsonPrimitive.boolean)

        val access = client.ok("get_access")
        assertTrue("Claude" in access.toolText, access.toolText)
        assertNull(access.result["resultType"])

        // Without the header at all (clients before 2025-06-18): served as the legacy era too.
        val bare = client.post("""{"jsonrpc":"2.0","id":9,"method":"tools/list"}""")
        assertEquals(HttpStatusCode.OK, bare.status, bare.text)
        // An unknown legacy method: a JSON-RPC error with HTTP 200 (a 404 would read as an expired session).
        val unknown = client.request("resources/list")
        assertEquals(HttpStatusCode.OK, unknown.status)
        assertEquals(McpErrorCodes.METHOD_NOT_FOUND, unknown.errorCode)
        // A legacy header naming a version we don't speak.
        val unsupported = client.post("""{"jsonrpc":"2.0","id":10,"method":"tools/list"}""", mapOf("MCP-Protocol-Version" to "2024-01-01"))
        assertEquals(HttpStatusCode.BadRequest, unsupported.status)
        assertEquals(McpErrorCodes.UNSUPPORTED_PROTOCOL_VERSION, unsupported.errorCode)
    }

    @Test
    fun theModernEraDiscoversAndChecksItsHeaders() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val client = mcpClient(agent.secret, modern = true)

        val discover = client.request("server/discover")
        assertEquals(HttpStatusCode.OK, discover.status, discover.text)
        assertEquals("complete", discover.result["resultType"]!!.jsonPrimitive.content)
        assertEquals(listOf(McpVersions.MODERN), discover.result["supportedVersions"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("private", discover.result["cacheScope"]!!.jsonPrimitive.content)
        assertTrue(discover.result["ttlMs"]!!.jsonPrimitive.content.toLong() >= 0)
        assertEquals("hiki", discover.result["_meta"]!!.jsonObject["io.modelcontextprotocol/serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        val list = client.request("tools/list")
        assertEquals("complete", list.result["resultType"]!!.jsonPrimitive.content)
        assertEquals("private", list.result["cacheScope"]!!.jsonPrimitive.content)
        assertEquals(expectedTools, list.result["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })

        val access = client.ok("get_access")
        assertEquals("complete", access.result["resultType"]!!.jsonPrimitive.content)

        val call = buildJsonObject { put("name", "get_access") }
        // Mcp-Name missing, or naming another tool: 400 HeaderMismatch.
        val withoutName = client.request("tools/call", call, extraHeaders = mapOf("Mcp-Name" to ""))
        assertEquals(HttpStatusCode.BadRequest, withoutName.status, withoutName.text)
        assertEquals(McpErrorCodes.HEADER_MISMATCH, withoutName.errorCode)
        val otherName = client.request("tools/call", call, extraHeaders = mapOf("Mcp-Name" to "search"))
        assertEquals(McpErrorCodes.HEADER_MISMATCH, otherName.errorCode)
        // The Base64 sentinel form decodes before the comparison.
        val encoded = "=?base64?" + Base64.Default.encode("get_access".encodeToByteArray()) + "?="
        assertEquals(HttpStatusCode.OK, client.request("tools/call", call, extraHeaders = mapOf("Mcp-Name" to encoded)).status)
        // Mcp-Method must name the body's method; MCP-Protocol-Version must equal _meta's.
        assertEquals(McpErrorCodes.HEADER_MISMATCH, client.request("tools/list", extraHeaders = mapOf("Mcp-Method" to "tools/call")).errorCode)
        assertEquals(McpErrorCodes.HEADER_MISMATCH, client.request("tools/list", extraHeaders = mapOf("MCP-Protocol-Version" to "2025-11-25")).errorCode)
        // A version we don't speak, header and body alike: 400 UnsupportedProtocolVersion with the supported list.
        val future = client.post(
            """{"jsonrpc":"2.0","id":5,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2099-01-01"}}}""",
            mapOf("MCP-Protocol-Version" to "2099-01-01", "Mcp-Method" to "tools/list"),
        )
        assertEquals(HttpStatusCode.BadRequest, future.status)
        assertEquals(McpErrorCodes.UNSUPPORTED_PROTOCOL_VERSION, future.errorCode)
        assertEquals(listOf(McpVersions.MODERN), future.json["error"]!!.jsonObject["data"]!!.jsonObject["supported"]!!.jsonArray.map { it.jsonPrimitive.content })
        // Methods the modern era doesn't have: 404 MethodNotFound.
        for (method in listOf("ping", "resources/list", "logging/setLevel")) {
            val answer = client.request(method)
            assertEquals(HttpStatusCode.NotFound, answer.status, method)
            assertEquals(McpErrorCodes.METHOD_NOT_FOUND, answer.errorCode, method)
        }
    }

    @Test
    fun theTransportRefusesWhatItDoesntServe() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val client = mcpClient(agent.secret)
        val http = createClient { followRedirects = false }

        // GET (an SSE stream) and DELETE (ending a session): 405, POST allowed.
        for (method in listOf(HttpMethod.Get, HttpMethod.Delete)) {
            val response = http.request("/mcp") {
                this.method = method
                header(HttpHeaders.Host, TEST_HOST)
                header(HttpHeaders.Authorization, "Bearer ${agent.secret}")
            }
            assertEquals(HttpStatusCode.MethodNotAllowed, response.status, "$method")
            assertEquals("POST", response.headers[HttpHeaders.Allow])
        }
        // A batch, a body that isn't JSON, a response, a null id, JSON of another type.
        val batch = client.post("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")
        assertEquals(HttpStatusCode.BadRequest, batch.status)
        assertEquals(McpErrorCodes.INVALID_REQUEST, batch.errorCode)
        assertEquals(McpErrorCodes.PARSE_ERROR, client.post("{not json").errorCode)
        assertEquals(McpErrorCodes.INVALID_REQUEST, client.post("""{"jsonrpc":"2.0","id":1,"result":{}}""").errorCode)
        assertEquals(McpErrorCodes.INVALID_REQUEST, client.post("""{"jsonrpc":"2.0","id":null,"method":"ping"}""").errorCode)
        assertEquals(HttpStatusCode.UnsupportedMediaType, client.post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", contentType = ContentType.Text.Plain).status)

        // No key, a wrong key, a revoked key, a user's session: 401 with the realm and (M9.8) where OAuth starts.
        for (secret in listOf(null, agent.secret.dropLast(2) + "xx", "not-an-agent-key")) {
            val answer = mcpClient(secret).request("tools/list")
            assertEquals(HttpStatusCode.Unauthorized, answer.status, "$secret")
            val challenge = "Bearer realm=\"hiki\", resource_metadata=\"$TEST_ORIGIN/.well-known/oauth-protected-resource/mcp\", scope=\"hiki:read hiki:write\""
            assertEquals(challenge + if (secret == null) "" else ", error=\"invalid_token\"", answer.response.headers[HttpHeaders.WWWAuthenticate])
            assertFalse("CANARY" in answer.text)
        }
        val session = fixture.felix.request(HttpMethod.Post, "/mcp") {
            header(HttpHeaders.ContentType, "application/json")
            header("MCP-Protocol-Version", McpVersions.LEGACY_NEWEST)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, session.status, "a user session is no agent key")
        // A foreign Origin: 403 (DNS rebinding); the server's own origin is fine.
        assertEquals(HttpStatusCode.Forbidden, client.post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", mapOf(HttpHeaders.Origin to "https://evil.example")).status)
        assertEquals(HttpStatusCode.OK, client.post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", mapOf(HttpHeaders.Origin to TEST_ORIGIN, "MCP-Protocol-Version" to McpVersions.LEGACY_NEWEST)).status)

        // Strict arguments: an unknown tool, an unknown argument, a wrong type → -32602; a business failure → isError.
        val unknownTool = client.request("tools/call", buildJsonObject { put("name", "delete_everything") })
        assertEquals(McpErrorCodes.INVALID_PARAMS, unknownTool.errorCode)
        assertEquals(McpErrorCodes.INVALID_PARAMS, client.request("tools/call", buildJsonObject {
            put("name", "search")
            put("arguments", buildJsonObject { put("query", "x"); put("url", "https://example.com") })
        }).errorCode)
        assertEquals(McpErrorCodes.INVALID_PARAMS, client.request("tools/call", buildJsonObject {
            put("name", "search")
            put("arguments", buildJsonObject { put("query", 5) })
        }).errorCode)
        assertEquals(McpErrorCodes.INVALID_PARAMS, client.request("tools/call", buildJsonObject {
            put("name", "read_page")
            put("arguments", buildJsonObject { put("page_id", "x"); put("max_chars", 5) })
        }).errorCode, "max_chars below its minimum")
        val missing = client.refused("read_page", """{"page_id":"not-a-page"}""")
        assertTrue("page id" in missing, missing)

        // Revoking the key stops it at once.
        assertEquals(HttpStatusCode.OK, fixture.felix.request(HttpMethod.Delete, "/api/v1/account/agents/${agent.agentId}/keys/${agent.keyId}").status)
        assertEquals(HttpStatusCode.Unauthorized, client.request("tools/list").status)
    }

    @Test
    fun theBodyLimitAndNestingAreEnforced() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val client = mcpClient(agent.secret)
        val deep = "[".repeat(200) + "]".repeat(200)
        val nested = client.post("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"search","arguments":{"query":$deep}}}""")
        assertEquals(HttpStatusCode.BadRequest, nested.status)
        val huge = client.post("""{"jsonrpc":"2.0","id":1,"method":"ping","params":{"padding":"${"x".repeat(1_100_000)}"}}""")
        assertEquals(HttpStatusCode.PayloadTooLarge, huge.status)
        assertEquals(McpErrorCodes.INVALID_REQUEST, nested.json["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        assertTrue(huge.response.bodyAsText().length < 10_000)
    }
}
