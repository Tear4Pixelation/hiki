package io.hiki.server.mcp

import io.hiki.core.accounts.AgentLimits
import io.hiki.core.accounts.OAuthScopes
import io.hiki.core.accounts.OAuthTokenPrefixes
import io.hiki.server.AgentRoutes
import io.hiki.server.JsonLimits
import io.hiki.server.Principal
import io.hiki.server.SERVER_VERSION
import io.hiki.server.ServerSecurity
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * **`POST /mcp`, the MCP endpoint** (M9.5, docs/accounts.md "MCP"; research/mcp-practices.md §2), hosted mode only:
 *
 * - **An agent key or an OAuth access token are the only credentials** (`Authorization: Bearer hiki_agent_…`, M9.4;
 *   `Bearer hiki_oat_…`, M9.8, valid only for this endpoint's canonical URI, RFC 8707): no credential, a bad, revoked
 *   or expired one, a user session or a link session all get 401 with `WWW-Authenticate: Bearer realm="hiki",
 *   resource_metadata="<origin>/.well-known/oauth-protected-resource/mcp", scope="hiki:read hiki:write"` (RFC 9728
 *   §5.1; the MCP spec's "Scope Selection Strategy"), plus `error="invalid_token"` when one was sent. A write tool with
 *   a `hiki:read` token: 403 `insufficient_scope` ([McpInsufficientScopeException]). Credentials are never logged.
 * - **Streamable HTTP, JSON only**: one POST, `Content-Type: application/json` answers, never SSE, never a redirect;
 *   GET and DELETE 405; no `Mcp-Session-Id` minted, one sent is ignored. `Host` and `Origin` are checked by
 *   `HostOriginGuard` for the whole server (a foreign `Origin` → 403); the body limit is the server's 1 MiB.
 * - The JSON-RPC itself: [McpDispatcher]; the tools: [McpTools].
 */
internal fun Route.mcpRoutes(security: ServerSecurity, tools: McpTools) {
    val path = AgentRoutes.MCP_PATH
    post(path) { call.handleMcp(security, tools) }
    get(path) { call.methodNotAllowed() }
    delete(path) { call.methodNotAllowed() }
}

private suspend fun ApplicationCall.methodNotAllowed() {
    response.header(HttpHeaders.Allow, "POST")
    respondText(METHOD_NOT_ALLOWED_BODY, ContentType.Application.Json, HttpStatusCode.MethodNotAllowed)
}

/** The constant 405 body (GET would open an SSE stream, DELETE end a session: neither exists here). */
private val METHOD_NOT_ALLOWED_BODY: String = Json.encodeToString(
    JsonObject.serializer(),
    McpDispatcher.errorBody(null, McpErrorCodes.INVALID_REQUEST, "Method not allowed: this MCP endpoint takes POST only (no SSE stream, no sessions).", null),
)

private suspend fun ApplicationCall.handleMcp(security: ServerSecurity, tools: McpTools) {
    val accounts = security.accounts ?: return respondMcp(McpReply(HttpStatusCode.NotFound.value, null))
    if (accounts.isSetupRequired()) {
        return respondMcp(McpDispatcher.error(HttpStatusCode.ServiceUnavailable.value, null, McpErrorCodes.INTERNAL_ERROR, "This Hiki server isn't set up yet."))
    }
    val agent = authenticateAgent(security) ?: run {
        val presented = request.headers[HttpHeaders.Authorization] != null
        response.header(HttpHeaders.WWWAuthenticate, unauthorizedChallenge(accounts.oauth.issuer, invalidToken = presented))
        return respondMcp(
            McpDispatcher.error(
                HttpStatusCode.Unauthorized.value, null, McpErrorCodes.INVALID_REQUEST,
                "Unauthorized: connect with OAuth (this server's metadata is at ${protectedResourceMetadataUrl(accounts.oauth.issuer)}), " +
                    "or send a Hiki agent key as Authorization: Bearer hiki_agent_… (create one under Account → Agents).",
            ),
            accounts.oauth.issuer,
        )
    }
    if (!request.contentType().match(ContentType.Application.Json)) {
        return respondMcp(McpDispatcher.error(HttpStatusCode.UnsupportedMediaType.value, null, McpErrorCodes.INVALID_REQUEST, "The body must be JSON (Content-Type: application/json)."))
    }
    val body = receiveText()
    // Deep nesting would overflow the decoder's stack, which crashes a native server (JsonLimits).
    if (JsonLimits.exceedsJsonDepth(body)) {
        return respondMcp(McpDispatcher.error(HttpStatusCode.BadRequest.value, null, McpErrorCodes.INVALID_REQUEST, "The JSON is nested too deeply."))
    }
    val headers = McpRequestHeaders(
        protocolVersion = request.headers["MCP-Protocol-Version"],
        method = request.headers["Mcp-Method"],
        name = request.headers["Mcp-Name"],
    )
    respondMcp(McpDispatcher(tools.host(agent), SERVER_VERSION).handle(headers, body), accounts.oauth.issuer)
}

/**
 * The agent of the request's credential, or null: `Bearer hiki_agent_…` (a live key, agent and owner) or `Bearer
 * hiki_oat_…` (M9.8: a live access token issued for this endpoint's canonical URI, its connection, agent and owner live).
 */
private suspend fun ApplicationCall.authenticateAgent(security: ServerSecurity): Principal.Agent? {
    val accounts = security.accounts ?: return null
    val authorization = request.headers[HttpHeaders.Authorization] ?: return null
    if (!authorization.startsWith("Bearer ")) return null
    val presented = authorization.removePrefix("Bearer ").trim()
    if (presented.startsWith(OAuthTokenPrefixes.ACCESS_TOKEN_PREFIX)) {
        val access = accounts.oauth.authenticate(presented, accounts.oauth.resource) ?: return null
        return Principal.Agent(access.agentId, access.ownerUserId, "oauth:${access.connectionId}", readOnly = access.readOnly, connectionId = access.connectionId)
    }
    if (!presented.startsWith(AgentLimits.KEY_PREFIX)) return null
    val agent = accounts.agents.authenticate(presented) ?: return null
    return Principal.Agent(agent.agentId, agent.ownerUserId, agent.keyId)
}

/** RFC 9728 §3.1: the protected resource metadata of `<issuer>/mcp` (path inserted after the well-known prefix). */
internal fun protectedResourceMetadataUrl(issuer: String): String = "$issuer/.well-known/oauth-protected-resource${AgentRoutes.MCP_PATH}"

/** The 401's challenge (RFC 6750 §3, RFC 9728 §5.1, the MCP spec's scope selection): where to start OAuth, what to ask for. */
internal fun unauthorizedChallenge(issuer: String, invalidToken: Boolean): String =
    "Bearer realm=\"hiki\", resource_metadata=\"${protectedResourceMetadataUrl(issuer)}\", scope=\"${OAuthScopes.RESOURCE.joinToString(" ")}\"" +
        if (invalidToken) ", error=\"invalid_token\"" else ""

private suspend fun ApplicationCall.respondMcp(reply: McpReply, issuer: String? = null) {
    reply.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    // M9.8 (MCP authorization, "Runtime Insufficient Scope Errors"): 403 with the scope to step up to.
    if (reply.insufficientScope != null && issuer != null) {
        response.header(
            HttpHeaders.WWWAuthenticate,
            "Bearer error=\"insufficient_scope\", scope=\"${reply.insufficientScope}\", resource_metadata=\"${protectedResourceMetadataUrl(issuer)}\", " +
                "error_description=\"This connection may only read; connect again and allow changes.\"",
        )
    }
    val status = HttpStatusCode.fromValue(reply.status)
    val body = reply.body
    if (body == null) {
        respondText("", ContentType.Application.Json, status)
    } else {
        respondText(Json.encodeToString(JsonObject.serializer(), body), ContentType.Application.Json, status)
    }
}
