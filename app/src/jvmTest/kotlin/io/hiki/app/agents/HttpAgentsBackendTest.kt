package io.hiki.app.agents

import com.sun.net.httpserver.HttpServer
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.failureText
import io.hiki.core.accounts.AgentConnectionSummary
import io.hiki.core.accounts.AgentConnectionsResponse
import io.hiki.core.accounts.AgentKeySummary
import io.hiki.core.accounts.AgentKeyStatuses
import io.hiki.core.accounts.AgentKeysResponse
import io.hiki.core.accounts.AgentPageRow
import io.hiki.core.accounts.AgentPlacesResponse
import io.hiki.core.accounts.AgentWorkspacePlaces
import io.hiki.core.accounts.AgentsResponse
import io.hiki.core.accounts.CreateAgentKeyRequest
import io.hiki.core.accounts.CreateAgentKeyResponse
import io.hiki.core.accounts.CreateAgentRequest
import io.hiki.core.accounts.CreateAgentResponse
import io.hiki.core.accounts.RenameAgentRequest
import io.hiki.core.operations.HikiJson
import io.hiki.storage.SyncCredentials
import io.hiki.storage.accounts.AccountHttpApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.hiki.core.accounts.AgentSummary as AgentSummaryWire

/**
 * [HttpAgentsBackend] against a recording HTTP server (the JDK's, as `HttpGroupsBackendTest`): the M9.4 account routes
 * each call takes, the JSON it sends, the secret kept only in the created state, and refusals mapped to words.
 */
class HttpAgentsBackendTest {
    private class Recorded(val method: String, val path: String, val body: String)

    private val requests = ArrayList<Recorded>()

    /** "METHOD path" → status and JSON body (204: no body). */
    private val answers = HashMap<String, Pair<Int, String>>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val body = exchange.requestBody.readBytes().decodeToString()
            synchronized(requests) { requests += Recorded(exchange.requestMethod, target, body) }
            val (status, text) = answers["${exchange.requestMethod} $target"] ?: (404 to """{"error":"notFound"}""")
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (status == 204) {
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            } else {
                val bytes = text.encodeToByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        start()
    }

    private val baseUrl = "http://127.0.0.1:${server.address.port}"
    private var signedOut = 0
    private val backend = HttpAgentsBackend(AccountHttpApi(baseUrl, SyncCredentials.Bearer("token"))) { signedOut++ }

    @AfterTest
    fun stop() = server.stop(0)

    private fun <Value> answer(method: String, path: String, serializer: KSerializer<Value>, value: Value, status: Int = 200) {
        answers["$method $path"] = status to HikiJson.client.encodeToString(serializer, value)
    }

    private fun refuse(method: String, path: String, status: Int, error: String, reason: String?) {
        answers["$method $path"] = status to (if (reason == null) """{"error":"$error"}""" else """{"error":"$error","reason":"$reason"}""")
    }

    private fun <Value> sent(method: String, path: String, serializer: KSerializer<Value>): Value =
        HikiJson.client.decodeFromString(serializer, requests.last { it.method == method && it.path == path }.body)

    private val base = "/api/v1/account/agents"

    private val claude = AgentSummaryWire("a-1", "Claude", createdAt = 10L, keyCount = 2, lastUsedAt = 20L, pageCount = 6, workspaceCount = 2, wholeWorkspaceCount = 1)
    private val laptop = AgentKeySummary("k-1", "Laptop", createdAt = 11L, expiresAt = 99L, lastUsedAt = 20L)

    @Test
    fun theListTakesTheAccountRouteAndCountsWholeWorkspaces() = runBlocking {
        answer("GET", base, AgentsResponse.serializer(), AgentsResponse(listOf(claude), "https://h/mcp"))
        val list = assertIs<ShareCall.Ok<AgentList>>(backend.agents()).value
        assertEquals("https://h/mcp", list.mcpUrl)
        val agent = list.agents.single()
        assertEquals(AgentSummary("a-1", "Claude", 10L, 2, 20L, 6, 2, emptyList(), wholeWorkspaceCount = 1), agent)
        assertEquals("1 whole workspace · 6 pages in 2 workspaces", agentReachSummary(agent))
    }

    @Test
    fun aServerWithoutTheRoutesSaysNotAvailableAndAnEndedSessionSignsOut() = runBlocking {
        assertTrue(backend.agents().agentsNotAvailable(), "404 on the list: a server older than M9.4")
        answers["GET $base"] = 401 to """{"error":"unauthorized"}"""
        assertEquals(ShareCall.SignedOut, backend.agents())
        assertEquals(1, signedOut)
        assertEquals(ShareCall.Offline, HttpAgentsBackend(AccountHttpApi("http://127.0.0.1:1", SyncCredentials.Bearer("token"))).agents())
    }

    @Test
    fun anAgentsPageJoinsTheListItsWorkingKeysAndWhereItHasAccess() = runBlocking {
        answer("GET", base, AgentsResponse.serializer(), AgentsResponse(listOf(claude), "https://h/mcp"))
        answer(
            "GET", "$base/a-1/keys", AgentKeysResponse.serializer(),
            AgentKeysResponse(listOf(laptop, AgentKeySummary("k-0", "Old", 1L, revokedAt = 5L, status = AgentKeyStatuses.REVOKED))),
        )
        answer(
            "GET", "$base/a-1/access", AgentPlacesResponse.serializer(),
            AgentPlacesResponse(
                "a-1",
                listOf(
                    AgentWorkspacePlaces("w-p", "Jan’s notes", personal = true, wholeWorkspace = "edit", pages = listOf(AgentPageRow("p-1", "Journal", "edit"))),
                    AgentWorkspacePlaces(
                        "w-o", "Ontic Labs",
                        pages = listOf(AgentPageRow("p-2", "Projects", "edit", explicit = true), AgentPageRow("p-3", "Budget", "edit"), AgentPageRow("p-4", null, "view", explicit = true, cappedByOwner = true)),
                    ),
                ),
            ),
        )
        val detail = assertIs<ShareCall.Ok<AgentDetail>>(backend.agent("a-1")).value
        assertEquals(listOf("Jan’s notes"), detail.agent.wholeWorkspaces)
        assertEquals("Jan’s notes, whole workspace · 6 pages in 2 workspaces", agentReachSummary(detail.agent))
        assertEquals(listOf(AgentKey("k-1", "Laptop", 11L, 20L, 99L)), detail.keys, "revoked keys are left out")
        assertEquals(
            listOf(
                AgentAccess("w-p", "Jan’s notes", null, "Jan’s notes", null, "Whole workspace · can create top-level pages and types", 0, "edit"),
                AgentAccess("w-o", "Ontic Labs", "p-2", "Projects", null, "Ontic Labs", 0, "edit"),
                AgentAccess("w-o", "Ontic Labs", "p-4", "Untitled", null, "Ontic Labs", 0, "view"),
            ),
            detail.access,
            "the workspace grant, then the pages with its own entry (inherited ones come with them)",
        )
        assertEquals(ShareCall.NotFound, backend.agent("a-other"), "not in the caller's list")
    }

    @Test
    fun createAgentSendsTheNameAndKeepsTheSecretOnlyInTheCreatedState() = runBlocking {
        answer(
            "POST", base, CreateAgentResponse.serializer(),
            CreateAgentResponse(claude.copy(keyCount = 1, pageCount = 0, workspaceCount = 0), laptop.copy(expiresAt = null), "hiki_agent_s3cret", "https://h/mcp", "{}"),
            status = 201,
        )
        val created = assertIs<ShareCall.Ok<CreatedAgent>>(backend.createAgent("  Claude ")).value
        assertEquals(CreateAgentRequest("Claude"), sent("POST", base, CreateAgentRequest.serializer()))
        assertEquals("hiki_agent_s3cret", created.firstKey.secret)
        assertEquals("https://h/mcp", created.firstKey.mcpUrl)
        assertEquals("k-1", created.firstKey.key.keyId)
        assertFalse(created.toString().contains("s3cret"))
        assertFalse(created.firstKey.toString().contains("s3cret"))
        assertFalse(created.agent.toString().contains("s3cret"), "the summary never carries it")
    }

    @Test
    fun keysRenameAndDeleteTakeTheirRoutes() = runBlocking {
        answer("POST", "$base/a-1/keys", CreateAgentKeyResponse.serializer(), CreateAgentKeyResponse(laptop, "hiki_agent_k2", "https://h/mcp", "{}"), status = 201)
        val key = assertIs<ShareCall.Ok<KeySecret>>(backend.createKey("a-1", "Laptop", KeyExpiry.Days30)).value
        assertEquals(CreateAgentKeyRequest("Laptop", "30d"), sent("POST", "$base/a-1/keys", CreateAgentKeyRequest.serializer()))
        assertEquals("hiki_agent_k2", key.secret)
        backend.createKey("a-1", "Script", KeyExpiry.Never)
        assertEquals("never", sent("POST", "$base/a-1/keys", CreateAgentKeyRequest.serializer()).expiry)
        backend.createKey("a-1", "Script", KeyExpiry.Days90)
        assertEquals("90d", sent("POST", "$base/a-1/keys", CreateAgentKeyRequest.serializer()).expiry)

        answer("DELETE", "$base/a-1/keys/k-1", AgentKeySummary.serializer(), laptop.copy(revokedAt = 30L, status = AgentKeyStatuses.REVOKED))
        assertEquals(ShareCall.Ok(Unit), backend.revokeKey("a-1", "k-1"))

        answer("PATCH", "$base/a-1", AgentSummaryWire.serializer(), claude.copy(name = "Claude Code"))
        assertEquals("Claude Code", assertIs<ShareCall.Ok<AgentSummary>>(backend.renameAgent("a-1", "Claude Code ")).value.name)
        assertEquals(RenameAgentRequest("Claude Code"), sent("PATCH", "$base/a-1", RenameAgentRequest.serializer()))

        answers["DELETE $base/a-1"] = 204 to ""
        assertEquals(ShareCall.Ok(Unit), backend.deleteAgent("a-1"), "204 without a body is done")
        assertEquals(ShareCall.NotFound, backend.deleteAgent("a-gone"))
        assertEquals(ShareCall.NotFound, backend.agentsInWorkspace("w-o"), "no account route: the groups API answers instead")
    }

    @Test
    fun connectionsTakeTheirRoutesAndDisconnectIsDoneOn204() = runBlocking {
        answer(
            "GET", "$base/a-1/connections", AgentConnectionsResponse.serializer(),
            AgentConnectionsResponse(
                "a-1",
                listOf(
                    AgentConnectionSummary("c-1", "Claude", "claude.ai", "claude.ai", listOf("hiki:read", "hiki:write"), createdAt = 30L, lastUsedAt = 40L),
                    AgentConnectionSummary("c-2", "Claude Code", "claude.ai", "127.0.0.1", listOf("hiki:read"), createdAt = 20L),
                ),
            ),
        )
        val connections = assertIs<ShareCall.Ok<List<AgentConnection>>>(backend.connections("a-1")).value
        assertEquals(
            listOf(
                AgentConnection("c-1", "Claude", "claude.ai", "claude.ai", canEdit = true, createdAt = 30L, lastUsedAt = 40L),
                AgentConnection("c-2", "Claude Code", "claude.ai", "127.0.0.1", canEdit = false, createdAt = 20L, lastUsedAt = null),
            ),
            connections,
            "hiki:write reads as Read and edit, hiki:read alone as Read only",
        )
        assertFalse(connections[0].local)
        assertTrue(connections[1].local, "a loopback redirect: a tool on a computer")

        // The agent's page joins them; the list's connectionCount comes through.
        answer("GET", base, AgentsResponse.serializer(), AgentsResponse(listOf(claude.copy(keyCount = 0, connectionCount = 2)), "https://h/mcp"))
        answer("GET", "$base/a-1/keys", AgentKeysResponse.serializer(), AgentKeysResponse(emptyList()))
        answer("GET", "$base/a-1/access", AgentPlacesResponse.serializer(), AgentPlacesResponse("a-1", emptyList()))
        val detail = assertIs<ShareCall.Ok<AgentDetail>>(backend.agent("a-1")).value
        assertEquals(2, detail.agent.connectionCount)
        assertEquals(listOf("c-1", "c-2"), detail.connections.map { it.connectionId })
        assertTrue(detail.keys.isEmpty(), "an agent created by consent may have no keys")

        answers["DELETE $base/a-1/connections/c-1"] = 204 to ""
        assertEquals(ShareCall.Ok(Unit), backend.disconnect("a-1", "c-1"), "204 without a body is done")
        assertTrue(requests.any { it.method == "DELETE" && it.path == "$base/a-1/connections/c-1" })
        assertEquals(ShareCall.NotFound, backend.disconnect("a-1", "c-gone"))
    }

    @Test
    fun aServerWithoutConnectionsShowsNone() = runBlocking {
        answer("GET", base, AgentsResponse.serializer(), AgentsResponse(listOf(claude), "https://h/mcp"))
        answer("GET", "$base/a-1/keys", AgentKeysResponse.serializer(), AgentKeysResponse(listOf(laptop)))
        answer("GET", "$base/a-1/access", AgentPlacesResponse.serializer(), AgentPlacesResponse("a-1", emptyList()))
        val detail = assertIs<ShareCall.Ok<AgentDetail>>(backend.agent("a-1")).value
        assertTrue(detail.connections.isEmpty(), "404 on the connections route (older than M9.8): none")
    }

    @Test
    fun refusalsReadAsWords() = runBlocking {
        refuse("POST", base, 409, "notPossible", "tooManyAgents")
        assertEquals("You can have at most 20 agents", backend.createAgent("Twenty-first").failureText())
        refuse("POST", base, 400, "invalidName", null)
        assertEquals("Use 1 to 60 characters", backend.createAgent("x".repeat(61)).failureText())
        refuse("POST", "$base/a-1/keys", 409, "notPossible", "tooManyKeys")
        assertEquals("An agent can have at most 10 keys", backend.createKey("a-1", "Eleventh", KeyExpiry.Never).failureText())
        refuse("POST", "$base/a-1/keys", 400, "invalidExpiry", null)
        assertEquals("Pick Never, 30 days or 90 days", backend.createKey("a-1", "Key", KeyExpiry.Never).failureText())
        answers["POST $base"] = 429 to """{"error":"rateLimited"}"""
        assertEquals(ShareCall.RateLimited(60), backend.createAgent("Again"))
    }
}
