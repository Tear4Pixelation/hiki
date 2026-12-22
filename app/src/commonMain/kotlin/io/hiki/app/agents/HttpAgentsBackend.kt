package io.hiki.app.agents

import io.hiki.app.groups.AgentHere
import io.hiki.app.sharing.ShareCall
import io.hiki.core.accounts.AgentConnectionSummary
import io.hiki.core.accounts.AgentConnectionsResponse
import io.hiki.core.accounts.AgentKeyExpiries
import io.hiki.core.accounts.AgentKeyStatuses
import io.hiki.core.accounts.AgentKeySummary
import io.hiki.core.accounts.AgentKeysResponse
import io.hiki.core.accounts.AgentPlacesResponse
import io.hiki.core.accounts.AgentsResponse
import io.hiki.core.accounts.CreateAgentKeyRequest
import io.hiki.core.accounts.CreateAgentKeyResponse
import io.hiki.core.accounts.CreateAgentRequest
import io.hiki.core.accounts.CreateAgentResponse
import io.hiki.core.accounts.OAuthScopes
import io.hiki.core.accounts.RenameAgentRequest
import io.hiki.core.sync.SyncApi
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.builtins.serializer
import io.hiki.core.accounts.AgentSummary as AgentSummaryWire

/**
 * The real [AgentsBackend] of an account (M9.4's account routes, core `AgentWire.kt`): `…/account/agents` through the
 * account's [AccountHttpApi]. [onSignedOut] runs when the server says the session ended.
 *
 * A key's secret is read from the answer that created it straight into [KeySecret] and goes nowhere else: never into a
 * log, a summary or an error text.
 */
class HttpAgentsBackend(private val api: AccountHttpApi, private val onSignedOut: suspend () -> Unit = {}) : AgentsBackend {
    private val base: String get() = "${SyncApi.PREFIX}/account/agents"

    private fun agentPath(agentId: String): String = "$base/${agentId.encodeURLPathPart()}"

    private suspend fun <Value> answer(result: AccountApiResult<Value>): ShareCall<Value> = when (result) {
        is AccountApiResult.Success -> ShareCall.Ok(result.value)
        is AccountApiResult.SessionEnded -> {
            onSignedOut()
            ShareCall.SignedOut
        }
        is AccountApiResult.Refused -> when (result.status) {
            404 -> ShareCall.NotFound
            429 -> ShareCall.RateLimited(result.retryAfterSeconds ?: 60)
            else -> ShareCall.Refused(result.error ?: "notPossible", result.reason)
        }
        is AccountApiResult.Unreachable -> ShareCall.Offline
    }

    /** `GET …/account/agents`; a server without the route (older than M9.4) answers "not available yet". */
    override suspend fun agents(): ShareCall<AgentList> = when (val call = answer(api.getJson(base, AgentsResponse.serializer()))) {
        is ShareCall.Ok -> ShareCall.Ok(AgentList(call.value.agents.map { it.toApp() }, call.value.mcpUrl))
        ShareCall.NotFound -> agentsNotAvailableYet
        else -> call.mapFailure()
    }

    /** The agent from the list (there is no single-agent route), its keys (not revoked) and where it has access. */
    override suspend fun agent(agentId: String): ShareCall<AgentDetail> {
        val list = when (val call = answer(api.getJson(base, AgentsResponse.serializer()))) {
            is ShareCall.Ok -> call.value
            else -> return call.mapFailure()
        }
        val summary = list.agents.firstOrNull { it.agentId == agentId } ?: return ShareCall.NotFound
        val keys = when (val call = answer(api.getJson("${agentPath(agentId)}/keys", AgentKeysResponse.serializer()))) {
            is ShareCall.Ok -> call.value.keys
            else -> return call.mapFailure()
        }
        val places = when (val call = answer(api.getJson("${agentPath(agentId)}/access", AgentPlacesResponse.serializer()))) {
            is ShareCall.Ok -> call.value
            else -> return call.mapFailure()
        }
        // A server older than M9.8 has no connections route: no connections.
        val connections = when (val call = connections(agentId)) {
            is ShareCall.Ok -> call.value
            ShareCall.NotFound -> emptyList()
            else -> return call.mapFailure()
        }
        val wholeWorkspaces = places.workspaces.filter { it.wholeWorkspace != null }.map { it.workspaceName }
        return ShareCall.Ok(
            AgentDetail(
                agent = summary.toApp(wholeWorkspaces),
                keys = keys.filter { it.status != AgentKeyStatuses.REVOKED }.map { it.toApp() },
                access = accessOf(places),
                connections = connections,
            ),
        )
    }

    override suspend fun createAgent(name: String): ShareCall<CreatedAgent> = when (
        val call = answer(api.sendJson(HttpMethod.Post, base, CreateAgentRequest.serializer(), CreateAgentRequest(name.trim()), CreateAgentResponse.serializer()))
    ) {
        is ShareCall.Ok -> ShareCall.Ok(CreatedAgent(call.value.agent.toApp(), KeySecret(call.value.key.toApp(), call.value.secret, call.value.mcpUrl)))
        else -> call.mapFailure()
    }

    override suspend fun renameAgent(agentId: String, name: String): ShareCall<AgentSummary> = when (
        val call = answer(api.sendJson(HttpMethod.Patch, agentPath(agentId), RenameAgentRequest.serializer(), RenameAgentRequest(name.trim()), AgentSummaryWire.serializer()))
    ) {
        is ShareCall.Ok -> ShareCall.Ok(call.value.toApp())
        else -> call.mapFailure()
    }

    override suspend fun setMayReadInbox(agentId: String, allowed: Boolean): ShareCall<AgentSummary> = when (
        val call = answer(
            api.sendJson(
                HttpMethod.Put, "${agentPath(agentId)}/inbox-access",
                io.hiki.core.accounts.AgentInboxAccessRequest.serializer(), io.hiki.core.accounts.AgentInboxAccessRequest(allowed), AgentSummaryWire.serializer(),
            ),
        )
    ) {
        is ShareCall.Ok -> ShareCall.Ok(call.value.toApp())
        else -> call.mapFailure()
    }

    /** `DELETE …/{agentId}` answers 204 without a body, which the client counts as a refusal with that status. */
    override suspend fun deleteAgent(agentId: String): ShareCall<Unit> {
        val result = api.sendJson<Unit, Unit>(HttpMethod.Delete, agentPath(agentId), null, null, Unit.serializer())
        if (result is AccountApiResult.Refused && result.status == 204) return ShareCall.Ok(Unit)
        return answer(result)
    }

    override suspend fun createKey(agentId: String, name: String, expiry: KeyExpiry): ShareCall<KeySecret> = when (
        val call = answer(
            api.sendJson(
                HttpMethod.Post, "${agentPath(agentId)}/keys", CreateAgentKeyRequest.serializer(), CreateAgentKeyRequest(name.trim(), expiry.wire), CreateAgentKeyResponse.serializer(),
            ),
        )
    ) {
        is ShareCall.Ok -> ShareCall.Ok(KeySecret(call.value.key.toApp(), call.value.secret, call.value.mcpUrl))
        else -> call.mapFailure()
    }

    override suspend fun revokeKey(agentId: String, keyId: String): ShareCall<Unit> = when (
        val call = answer(api.sendJson<Unit, AgentKeySummary>(HttpMethod.Delete, "${agentPath(agentId)}/keys/${keyId.encodeURLPathPart()}", null, null, AgentKeySummary.serializer()))
    ) {
        is ShareCall.Ok -> ShareCall.Ok(Unit)
        else -> call.mapFailure()
    }

    override suspend fun connections(agentId: String): ShareCall<List<AgentConnection>> = when (
        val call = answer(api.getJson("${agentPath(agentId)}/connections", AgentConnectionsResponse.serializer()))
    ) {
        is ShareCall.Ok -> ShareCall.Ok(call.value.connections.map { it.toApp() })
        else -> call.mapFailure()
    }

    /** `DELETE …/connections/{connectionId}` answers 204 without a body, like Delete agent. */
    override suspend fun disconnect(agentId: String, connectionId: String): ShareCall<Unit> {
        val result = api.sendJson<Unit, Unit>(HttpMethod.Delete, "${agentPath(agentId)}/connections/${connectionId.encodeURLPathPart()}", null, null, Unit.serializer())
        if (result is AccountApiResult.Refused && result.status == 204) return ShareCall.Ok(Unit)
        return answer(result)
    }

    /** No account route lists a workspace's agents: the screens take the groups API's (`…/access/holders`). */
    override suspend fun agentsInWorkspace(workspaceId: String): ShareCall<List<AgentHere>> = ShareCall.NotFound
}

/** A failed call as a call of another value type (the failure itself unchanged). */
internal fun <Value> ShareCall<*>.mapFailure(): ShareCall<Value> = when (this) {
    is ShareCall.Ok -> error("mapFailure of a successful call")
    is ShareCall.Refused -> this
    ShareCall.NotFound -> ShareCall.NotFound
    ShareCall.Offline -> ShareCall.Offline
    ShareCall.SignedOut -> ShareCall.SignedOut
    is ShareCall.RateLimited -> this
}

/** The wire value of a key expiry (core [AgentKeyExpiries]). */
internal val KeyExpiry.wire: String
    get() = when (this) {
        KeyExpiry.Never -> AgentKeyExpiries.NEVER
        KeyExpiry.Days30 -> AgentKeyExpiries.DAYS_30
        KeyExpiry.Days90 -> AgentKeyExpiries.DAYS_90
    }

/** The app's summary of a wire one; [wholeWorkspaces] names them when known (an agent's page), else only counted. */
internal fun AgentSummaryWire.toApp(wholeWorkspaces: List<String> = emptyList()): AgentSummary = AgentSummary(
    agentId = agentId,
    name = name,
    createdAt = createdAt,
    keyCount = keyCount,
    lastUsedAt = lastUsedAt,
    pageCount = pageCount,
    workspaceCount = workspaceCount,
    wholeWorkspaces = wholeWorkspaces,
    wholeWorkspaceCount = maxOf(wholeWorkspaceCount, wholeWorkspaces.size),
    connectionCount = connectionCount,
    mayReadInbox = mayReadInbox,
)

/** "Read and edit" with `hiki:write`, else "Read only". */
internal fun AgentConnectionSummary.toApp(): AgentConnection = AgentConnection(
    connectionId = connectionId,
    clientName = clientName,
    clientHost = clientHost,
    redirectHost = redirectHost,
    canEdit = OAuthScopes.WRITE in scopes,
    createdAt = createdAt,
    lastUsedAt = lastUsedAt,
)

internal fun AgentKeySummary.toApp(): AgentKey = AgentKey(keyId = keyId, name = name, createdAt = createdAt, lastUsedAt = lastUsedAt, expiresAt = expiresAt)

/**
 * "Where it has access": per workspace its workspace-level grant ("Whole workspace") and the pages with an entry for the
 * agent itself (pages it reaches by inheritance or through the workspace grant are covered by those rows; the wire has
 * no page paths, so a page's path is its workspace). A workspace whose pages are all inherited lists them all.
 */
internal fun accessOf(places: AgentPlacesResponse): List<AgentAccess> = places.workspaces.flatMap { workspace ->
    val whole = workspace.wholeWorkspace?.let { level ->
        AgentAccess(
            workspaceId = workspace.workspaceId,
            workspaceName = workspace.workspaceName,
            pageId = null,
            title = workspace.workspaceName,
            iconKey = null,
            path = if (level == "edit") "Whole workspace · can create top-level pages and types" else "Whole workspace",
            subpageCount = 0,
            level = level,
        )
    }
    val ownPages = workspace.pages.filter { it.explicit }.ifEmpty { if (whole == null) workspace.pages else emptyList() }
    listOfNotNull(whole) + ownPages.map { page ->
        AgentAccess(
            workspaceId = workspace.workspaceId,
            workspaceName = workspace.workspaceName,
            pageId = page.pageId,
            title = page.title ?: "Untitled",
            iconKey = null,
            path = workspace.workspaceName,
            subpageCount = 0,
            level = page.level,
        )
    }
}
