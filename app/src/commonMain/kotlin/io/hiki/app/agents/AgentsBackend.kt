package io.hiki.app.agents

import io.hiki.app.groups.AgentHere
import io.hiki.app.sharing.ShareCall

/*
 * The seam between the agents screens (hiki/docs/ui-agents.md §3 and §4, M9.6) and the server's agents API (M9.4,
 * IMPLEMENTATION.md "M9"; accounts.md "Decided by the user, 2026-11-19" 17). An agent belongs to a person, across
 * workspaces: Account settings → Agents manages it through [AgentsBackend] (one per account), the Share dialog adds it
 * to a page through `ShareBackend` (one per workspace). These are app-side models: the wire DTOs come with the routes
 * (M9.4, core `AgentWire.kt`), and only the HTTP backends map them (`HttpAgentsBackend`, `HttpShareBackend`).
 *
 * A key's secret exists only in [KeySecret], answered once by createAgent and createKey; the screens show it in the one
 * "created" state and drop it when that state closes. Nothing here stores, lists or logs it.
 */

/** The expiry of a new key (New key, ui-agents.md §4): Never | 30 days | 90 days. */
enum class KeyExpiry(val days: Int?, val label: String) {
    Never(null, "Never"),
    Days30(30, "30 days"),
    Days90(90, "90 days"),
}

/**
 * One of the caller's agents, as Account → Agents lists it ("Claude · 2 keys · last used 2 hours ago · 6 pages in 2
 * workspaces"). [pageCount] and [workspaceCount] count the pages it has its own access to; [wholeWorkspaces] names the
 * workspaces it has workspace-level access to (a personal workspace's "Whole workspace").
 */
data class AgentSummary(
    val agentId: String,
    val name: String,
    val createdAt: Long,
    val keyCount: Int,
    val lastUsedAt: Long?,
    val pageCount: Int,
    val workspaceCount: Int,
    val wholeWorkspaces: List<String> = emptyList(),
    /** How many workspaces it has workspace-level access to (the list's answer has the count, not the names). */
    val wholeWorkspaceCount: Int = wholeWorkspaces.size,
    /** M9.8: its live OAuth connections (claude.ai, ChatGPT, …); the list says "Connected via claude.ai". */
    val connectionCount: Int = 0,
    /** "May read my inbox" (notifications-api.md §10): its read_inbox may list the owner's items, read-only. Off by default. */
    val mayReadInbox: Boolean = false,
)

/** One key of an agent (its secret is never in here): "Claude Code · created 3 November · last used 2 hours ago". */
data class AgentKey(
    val keyId: String,
    val name: String,
    val createdAt: Long,
    val lastUsedAt: Long?,
    val expiresAt: Long?,
)

/**
 * Where an agent has access (an agent's page, "Where it has access"): a page ([pageId], its [title], [iconKey] and
 * [path] "Ontic Labs › Projects", [subpageCount] under it) or, with [pageId] null, a whole workspace. [level] `edit` or
 * `view`, changed from each page's Share dialog.
 */
data class AgentAccess(
    val workspaceId: String,
    val workspaceName: String,
    val pageId: String?,
    val title: String,
    val iconKey: String?,
    val path: String,
    val subpageCount: Int,
    val level: String,
)

/**
 * One connection of an agent (M9.8, ui-oauth.md §6): an app the person allowed on the consent page ([clientName] at its
 * verified [clientHost]; [redirectHost] where it returns, a loopback one for a tool on a computer), [canEdit] for "Read
 * and edit" (`hiki:write`) or else "Read only", when it connected and was last used. Disconnect revokes its sign-in.
 */
data class AgentConnection(
    val connectionId: String,
    val clientName: String,
    val clientHost: String,
    val redirectHost: String,
    val canEdit: Boolean,
    val createdAt: Long,
    val lastUsedAt: Long?,
) {
    /** A tool on a computer: it returns to a loopback address ("claude.ai · on a computer (localhost)"). */
    val local: Boolean get() = isLoopbackHost(redirectHost)
}

/** True for a loopback host (`localhost`, `127.x.x.x`, `[::1]`): the redirect of a tool on the person's computer. */
fun isLoopbackHost(host: String): Boolean {
    val name = host.trim().lowercase()
    if (name == "[::1]" || name == "::1" || name.startsWith("[::1]:")) return true
    val withoutPort = name.substringBefore(':')
    return withoutPort == "localhost" || withoutPort.endsWith(".localhost") || withoutPort.startsWith("127.")
}

/** An agent's page (ui-agents.md §4, ui-oauth.md §6): the agent, its connections, its keys (not revoked), and where it has access. */
data class AgentDetail(
    val agent: AgentSummary,
    val keys: List<AgentKey>,
    val access: List<AgentAccess>,
    val connections: List<AgentConnection> = emptyList(),
)

/** Account → Agents: the caller's agents and the server's MCP address (the Connect row). */
data class AgentList(val agents: List<AgentSummary>, val mcpUrl: String)

/**
 * A new key's secret (`hiki_agent_…`), answered once: shown in the created state with [mcpUrl]'s config snippet and
 * never again. Not a data class: its [toString] never prints the secret.
 */
class KeySecret(val key: AgentKey, val secret: String, val mcpUrl: String) {
    override fun toString(): String = "KeySecret(${key.keyId}, ${key.name})"
}

/** A new agent with its first key's secret (New agent, in Account → Agents and in the Share dialog). */
class CreatedAgent(val agent: AgentSummary, val firstKey: KeySecret) {
    override fun toString(): String = "CreatedAgent(${agent.agentId}, ${agent.name})"
}

/**
 * The caller's agents API on one account's server (M9.4 "Account API: list/create/rename/delete agents, create/revoke
 * keys, where it has access"). Every call answers a [ShareCall]; nothing throws for a server's answer.
 */
interface AgentsBackend {
    /** `GET /api/v1/account/agents`: the caller's agents and the server's MCP address. */
    suspend fun agents(): ShareCall<AgentList>

    /** The agent, `GET …/account/agents/{id}/keys` and `…/access`: its keys and where it has access (within what the caller can see). */
    suspend fun agent(agentId: String): ShareCall<AgentDetail>

    /** `POST /api/v1/account/agents {name}`: the agent (no access anywhere) and its first key (named by the server, never expires). */
    suspend fun createAgent(name: String): ShareCall<CreatedAgent>

    /** `PATCH /api/v1/account/agents/{id} {name}`: everyone who sees it in Who has access sees the new name. */
    suspend fun renameAgent(agentId: String, name: String): ShareCall<AgentSummary>

    /** `DELETE /api/v1/account/agents/{id}`: every key stops working at once and every grant goes. */
    suspend fun deleteAgent(agentId: String): ShareCall<Unit>

    /** `POST /api/v1/account/agents/{id}/keys {name, expiry}`: the key's secret, once. */
    suspend fun createKey(agentId: String, name: String, expiry: KeyExpiry): ShareCall<KeySecret>

    /** `DELETE /api/v1/account/agents/{id}/keys/{keyId}`: a client using it is cut off at once. */
    suspend fun revokeKey(agentId: String, keyId: String): ShareCall<Unit>

    /** M9.8: `GET …/account/agents/{id}/connections`: the agent's live connections, newest first. */
    suspend fun connections(agentId: String): ShareCall<List<AgentConnection>>

    /** M9.8: `DELETE …/account/agents/{id}/connections/{connectionId}`: the app is signed out at once; the agent and its access stay. */
    suspend fun disconnect(agentId: String, connectionId: String): ShareCall<Unit>

    /**
     * The agents with access in that workspace, within the caller's view (Who has access's Agents, a member page's
     * "<name>’s agents here"); [AgentHere.ownerUserId] tells whose. The server has no such account route: the HTTP
     * backend answers [ShareCall.NotFound] and the screens take the workspace's groups API (`…/access/holders`,
     * `…/members/{userId}/agents`) instead; the in-memory stub answers it.
     */
    suspend fun agentsInWorkspace(workspaceId: String): ShareCall<List<AgentHere>>

    /** `PUT …/account/agents/{id}/inbox-access {allowed}`: the "May read my inbox" switch (notifications-api.md §10). */
    suspend fun setMayReadInbox(agentId: String, allowed: Boolean): ShareCall<AgentSummary> = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)
}

/** The refusal of a server without the agents routes (one older than M9.4): the screens hide or explain. */
internal val agentsNotAvailableYet: ShareCall.Refused get() = ShareCall.Refused("notPossible", io.hiki.app.groups.NOT_AVAILABLE_YET)

/** True for the refusal of a server without the agents routes (the screens hide or explain instead of failing). */
fun ShareCall<*>.agentsNotAvailable(): Boolean = this is ShareCall.Refused && reason == io.hiki.app.groups.NOT_AVAILABLE_YET

/**
 * The MCP config snippet of the created state (ui-agents.md §3, §4): paste it into the client's MCP settings, for
 * example `.mcp.json` for Claude Code. The same shape as the server's `mcpConfig` (Streamable HTTP, a bearer header).
 */
fun mcpConfigSnippet(mcpUrl: String, secret: String): String = """
{
  "mcpServers": {
    "hiki": {
      "type": "http",
      "url": "$mcpUrl",
      "headers": {
        "Authorization": "Bearer $secret"
      }
    }
  }
}
""".trim()
