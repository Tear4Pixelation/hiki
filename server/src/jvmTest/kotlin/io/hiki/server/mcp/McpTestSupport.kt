package io.hiki.server.mcp

import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.access.json
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An agent created through the account API: its id and its key (shown once). */
internal class CreatedAgent(val agentId: String, val secret: String, val keyId: String)

internal suspend fun Browser.createAgent(name: String): CreatedAgent {
    val response = json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"$name","keyName":"Laptop","keyExpiry":"never"}""")
    assertEquals(HttpStatusCode.Created, response.status, lastBody)
    val created = Json.parseToJsonElement(lastBody).jsonObject
    return CreatedAgent(
        created["agent"]!!.jsonObject["agentId"]!!.jsonPrimitive.content,
        created["secret"]!!.jsonPrimitive.content,
        created["key"]!!.jsonObject["keyId"]!!.jsonPrimitive.content,
    )
}

/** Sets [pageId]'s entry for a subject (`agent` with [id], or `agents` for the Agents row) through the share API. */
internal suspend fun Browser.shareWith(workspace: String, pageId: PageId, kind: String, id: String?, level: String?): HttpStatusCode {
    val subject = if (id == null) """{"kind":"$kind"}""" else """{"kind":"$kind","id":"$id"}"""
    val levelJson = if (level == null) "null" else "\"$level\""
    return json(
        HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
        """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":$subject,"level":$levelJson}]}""",
    ).status
}

/** One HTTP answer of the MCP endpoint. */
internal class McpAnswer(val status: HttpStatusCode, val text: String, val response: HttpResponse) {
    val json: JsonObject get() = Json.parseToJsonElement(text).jsonObject
    val result: JsonObject get() = json["result"]!!.jsonObject
    val errorCode: Int get() = json["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt()

    /** A tools/call result's first text block. */
    val toolText: String get() = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
    val isError: Boolean get() = result["isError"]!!.jsonPrimitive.boolean
    val structured: JsonObject get() = result["structuredContent"]!!.jsonObject
}

/**
 * An MCP client as Claude Code is one: no cookies, no `Origin`, the key in `Authorization`. [modern] sends 2026-07-28
 * requests (the `_meta` version and the `Mcp-Method` / `Mcp-Name` headers); otherwise the legacy era's
 * `MCP-Protocol-Version: 2025-11-25`.
 */
internal class McpClient(private val http: HttpClient, val secret: String?, private val address: String, val modern: Boolean = false) {
    private var nextId = 1

    suspend fun post(body: String, headers: Map<String, String> = emptyMap(), contentType: ContentType = ContentType.Application.Json): McpAnswer {
        val response = http.request(AgentPath) {
            method = HttpMethod.Post
            header(HttpHeaders.Host, TEST_HOST)
            header("X-Forwarded-For", address)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            if (secret != null) header(HttpHeaders.Authorization, "Bearer $secret")
            for ((name, value) in headers) header(name, value)
            contentType(contentType)
            setBody(body)
        }
        return McpAnswer(response.status, response.bodyAsText(), response)
    }

    /** A request of [method] with [params], headers as this client's era sends them (plus [extraHeaders]). */
    suspend fun request(method: String, params: JsonObject = JsonObject(emptyMap()), extraHeaders: Map<String, String> = emptyMap()): McpAnswer {
        val withMeta = if (modern) {
            JsonObject(params + ("_meta" to buildJsonObject {
                put("io.modelcontextprotocol/protocolVersion", McpVersions.MODERN)
                putJsonObject("io.modelcontextprotocol/clientInfo") { put("name", "test-client"); put("version", "1") }
                putJsonObject("io.modelcontextprotocol/clientCapabilities") {}
            }))
        } else {
            params
        }
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", nextId++)
            put("method", method)
            put("params", withMeta)
        }
        val headers = LinkedHashMap<String, String>()
        if (modern) {
            headers["MCP-Protocol-Version"] = McpVersions.MODERN
            headers["Mcp-Method"] = method
            (params["name"] as? JsonPrimitive)?.content?.let { headers["Mcp-Name"] = it }
        } else {
            headers["MCP-Protocol-Version"] = McpVersions.LEGACY_NEWEST
        }
        headers.putAll(extraHeaders)
        return post(Json.encodeToString(JsonObject.serializer(), body), headers)
    }

    /** `tools/call` of [tool] with [arguments] (a JSON object's text). */
    suspend fun call(tool: String, arguments: String = "{}"): McpAnswer {
        val answer = request("tools/call", buildJsonObject {
            put("name", tool)
            put("arguments", Json.parseToJsonElement(arguments))
        })
        assertEquals(HttpStatusCode.OK, answer.status, answer.text)
        return answer
    }

    /** A successful tool call's text (fails on `isError`). */
    suspend fun ok(tool: String, arguments: String = "{}"): McpAnswer {
        val answer = call(tool, arguments)
        assertTrue(!answer.isError, "$tool $arguments: ${answer.toolText}")
        return answer
    }

    /** A refused tool call's text (fails unless `isError`). */
    suspend fun refused(tool: String, arguments: String = "{}"): String {
        val answer = call(tool, arguments)
        assertTrue(answer.isError, "$tool $arguments should be refused: ${answer.toolText}")
        return answer.toolText
    }

    companion object {
        const val AgentPath = "/mcp"
    }
}

internal fun ApplicationTestBuilder.mcpClient(secret: String?, address: String = "198.51.100.60", modern: Boolean = false): McpClient =
    McpClient(createClient { followRedirects = false }, secret, address, modern)

/** The `version:` line of a read_page answer. */
internal fun versionIn(text: String): String = Regex("""- version: (v\S+)""").find(text)!!.groupValues[1]

/** JSON text of a string (quotes and escapes). */
internal fun quoted(text: String): String = JsonPrimitive(text).toString()

internal fun JsonElement.text(key: String): String = jsonObject[key]!!.jsonPrimitive.content
