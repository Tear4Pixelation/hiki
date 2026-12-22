package io.hiki.server.workspaces

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.AgentAccessResponse
import io.hiki.core.accounts.AgentConnectionsResponse
import io.hiki.core.accounts.AgentKeySummary
import io.hiki.core.accounts.AgentKeysResponse
import io.hiki.core.accounts.AgentPlacesResponse
import io.hiki.core.accounts.AgentSummary
import io.hiki.core.accounts.AgentWorkspaceGrantRequest
import io.hiki.core.accounts.AgentWorkspaceGrantResponse
import io.hiki.core.accounts.AgentsResponse
import io.hiki.core.accounts.CreateAgentKeyRequest
import io.hiki.core.accounts.CreateAgentKeyResponse
import io.hiki.core.accounts.CreateAgentRequest
import io.hiki.core.accounts.CreateAgentResponse
import io.hiki.core.accounts.MemberAgentsResponse
import io.hiki.core.accounts.RenameAgentRequest
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.AgentRoutes
import io.hiki.server.Principal
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AgentChange
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer

/**
 * The routes of M9.4 (docs/accounts.md 17; ui-agents.md §2–§4), hosted mode only, behind authentication. The account
 * routes take signed-in users only (anyone else: 404); the agent's own route takes agent keys only (the only route an
 * agent key reaches, [AgentRoutes]). Wire types and refusals: `io.hiki.core.accounts.AgentWire`.
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /api/v1/account/agents` | user | [AgentsResponse] |
 * | `POST /api/v1/account/agents` [CreateAgentRequest] | user | 201 [CreateAgentResponse] (the key once) |
 * | `PATCH /api/v1/account/agents/{agentId}` [RenameAgentRequest] | its owner | [AgentSummary] |
 * | `DELETE /api/v1/account/agents/{agentId}` | its owner | 204 |
 * | `GET /api/v1/account/agents/{agentId}/keys` | its owner | [AgentKeysResponse] |
 * | `POST /api/v1/account/agents/{agentId}/keys` [CreateAgentKeyRequest] | its owner | 201 [CreateAgentKeyResponse] (the key once) |
 * | `DELETE /api/v1/account/agents/{agentId}/keys/{keyId}` | its owner | [AgentKeySummary] |
 * | `GET /api/v1/account/agents/{agentId}/access` | its owner | [AgentPlacesResponse] |
 * | `PUT /api/v1/account/agents/{agentId}/inbox-access` [AgentInboxAccessRequest] | its owner | [AgentSummary] |
 * | `GET /api/v1/account/agents/{agentId}/connections` (M9.8) | its owner | [AgentConnectionsResponse] (OAuth connections) |
 * | `DELETE /api/v1/account/agents/{agentId}/connections/{connectionId}` (M9.8) | its owner | 204; its tokens stop at once |
 * | `PUT /api/v1/w/{id}/agents/{agentId}/workspace-grant` [AgentWorkspaceGrantRequest] | its owner; Admins lower | [AgentWorkspaceGrantResponse] |
 * | `GET /api/v1/w/{id}/members/{userId}/agents` | workspace Admins (personal: its owner) | [MemberAgentsResponse] |
 * | `GET /api/v1/agent/access` | an agent key | [AgentAccessResponse] |
 */
internal fun Route.agentApiRoutes(agents: AgentService, workspaces: Workspaces) {
    route("/api/v1/account/agents") {
        get {
            val user = call.accountUser() ?: return@get
            call.respondWorkspaceJson(AgentsResponse.serializer(), agents.list(user.userId))
        }
        post {
            val user = call.accountUser() ?: return@post
            val request = call.receiveJson(CreateAgentRequest.serializer()) ?: return@post
            call.respondAgentChange(CreateAgentResponse.serializer(), agents.create(user.userId, actorOf(user), request.name, request.keyName, request.keyExpiry), HttpStatusCode.Created)
        }
        route("{agentId}") {
            patch {
                val user = call.accountUser() ?: return@patch
                val agentId = call.agentIdParameter() ?: return@patch
                val request = call.receiveJson(RenameAgentRequest.serializer()) ?: return@patch
                call.respondAgentChange(AgentSummary.serializer(), agents.rename(user.userId, agentId, request.name, actorOf(user)))
            }
            delete {
                val user = call.accountUser() ?: return@delete
                val agentId = call.agentIdParameter() ?: return@delete
                when (val result = agents.delete(user.userId, agentId, actorOf(user))) {
                    is AgentChange.Done -> call.respondText("", status = HttpStatusCode.NoContent)
                    else -> call.respondAgentFailure(result)
                }
            }
            get("keys") {
                val user = call.accountUser() ?: return@get
                val agentId = call.agentIdParameter() ?: return@get
                val keys = agents.keys(user.userId, agentId) ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondWorkspaceJson(AgentKeysResponse.serializer(), AgentKeysResponse(keys))
            }
            post("keys") {
                val user = call.accountUser() ?: return@post
                val agentId = call.agentIdParameter() ?: return@post
                val request = call.receiveJson(CreateAgentKeyRequest.serializer()) ?: return@post
                call.respondAgentChange(CreateAgentKeyResponse.serializer(), agents.createKey(user.userId, agentId, request.name, request.expiry, actorOf(user)), HttpStatusCode.Created)
            }
            delete("keys/{keyId}") {
                val user = call.accountUser() ?: return@delete
                val agentId = call.agentIdParameter() ?: return@delete
                val keyId = call.parameters["keyId"]?.takeIf(::isValidUuid) ?: return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondAgentChange(AgentKeySummary.serializer(), agents.revokeKey(user.userId, agentId, keyId, actorOf(user)))
            }
            put("inbox-access") {
                val user = call.accountUser() ?: return@put
                val agentId = call.agentIdParameter() ?: return@put
                val request = call.receiveJson(io.hiki.core.accounts.AgentInboxAccessRequest.serializer()) ?: return@put
                call.respondAgentChange(AgentSummary.serializer(), agents.setMayReadInbox(user.userId, agentId, request.allowed, actorOf(user)))
            }
            get("access") {
                val user = call.accountUser() ?: return@get
                val agentId = call.agentIdParameter() ?: return@get
                val places = agents.places(user.userId, agentId) ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondWorkspaceJson(AgentPlacesResponse.serializer(), places)
            }
            // M9.8: the agent's OAuth connections (claude.ai, ChatGPT, Claude Code) and disconnecting one.
            get("connections") {
                val user = call.accountUser() ?: return@get
                val agentId = call.agentIdParameter() ?: return@get
                val connections = agents.connections(user.userId, agentId) ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondWorkspaceJson(AgentConnectionsResponse.serializer(), connections)
            }
            delete("connections/{connectionId}") {
                val user = call.accountUser() ?: return@delete
                val agentId = call.agentIdParameter() ?: return@delete
                val connectionId = call.parameters["connectionId"]?.takeIf(::isValidUuid) ?: return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (!agents.disconnect(user.userId, agentId, connectionId, actorOf(user))) return@delete call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondText("", status = HttpStatusCode.NoContent)
            }
        }
    }
    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}") {
        put("agents/{agentId}/workspace-grant") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                if (hikiPrincipal !is Principal.User) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val agentId = agentIdParameter() ?: return@withWorkspace
                val request = receiveJson(AgentWorkspaceGrantRequest.serializer()) ?: return@withWorkspace
                val level = when (request.level) {
                    null -> null
                    else -> AccessLevel.entries.firstOrNull { it.name.lowercase() == request.level } ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidLevel")
                }
                respondOrg(AgentWorkspaceGrantResponse.serializer(), agents.setWorkspaceGrant(open, principalKey, agentId, level))
            }
        }
        get("members/{userId}/agents") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                if (hikiPrincipal !is Principal.User) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val userId = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOrg(MemberAgentsResponse.serializer(), agents.memberAgents(open, principalKey, userId))
            }
        }
    }
    get(AgentRoutes.ACCESS_PATH) {
        val agent = call.hikiPrincipal as? Principal.Agent ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val access = agents.whoami(agent) ?: return@get call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
        call.respondWorkspaceJson(AgentAccessResponse.serializer(), access)
    }
}

private fun actorOf(user: Principal.User): Actor.Person = Actor.Person(user.userId, user.sessionId)

/** The signed-in user (never a link holder or an agent: 404 for them). */
private suspend fun ApplicationCall.accountUser(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

private suspend fun ApplicationCall.agentIdParameter(): AgentId? {
    val agentId = parameters["agentId"]?.takeIf(::isValidUuid)?.let(::AgentId)
    if (agentId == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return agentId
}

private suspend fun <Body> ApplicationCall.respondAgentChange(serializer: KSerializer<Body>, result: AgentChange<Body>, status: HttpStatusCode = HttpStatusCode.OK) {
    if (result is AgentChange.Done) respondWorkspaceJson(serializer, result.value, status) else respondAgentFailure(result)
}

/** 404, 400 `invalidName` / `invalidExpiry`, 409 `notPossible` + `tooManyAgents` / `tooManyKeys`. */
private suspend fun ApplicationCall.respondAgentFailure(result: AgentChange<*>) {
    when (result) {
        is AgentChange.Done -> respondError(HttpStatusCode.InternalServerError, "internal")
        AgentChange.NotFound -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        is AgentChange.Refused ->
            if (result.code == io.hiki.core.accounts.GuestRefusals.GUEST_ACCOUNT) respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", result.code))
            else if (result.code.startsWith("invalid")) respondError(HttpStatusCode.BadRequest, result.code)
            else respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody("notPossible", result.code))
    }
}
