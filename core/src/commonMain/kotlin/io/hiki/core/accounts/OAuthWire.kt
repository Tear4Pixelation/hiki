package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * M9.8: OAuth for the MCP endpoint (docs/accounts.md "MCP" → "OAuth"). Remote connectors (claude.ai, ChatGPT, Claude
 * Code) connect through the authorization code flow; each consent is a **connection** on one of the person's agents
 * (the same agent model, caps and audit as a key). These are the JSON shapes the app's Account → Agents reads.
 */

/** The OAuth scopes of the MCP endpoint, and `offline_access` (refresh tokens; accepted, never required). */
object OAuthScopes {
    /** Read: the agent's access, capped at View on top of every other cap. */
    const val READ: String = "hiki:read"

    /** Read and write: up to the agent's caps (its grants, its owner's access, at most Edit). Implies [READ]. */
    const val WRITE: String = "hiki:write"

    const val OFFLINE_ACCESS: String = "offline_access"

    /** What the protected resource asks for (RFC 9728 `scopes_supported`, the 401's `scope`): never `offline_access`. */
    val RESOURCE: List<String> = listOf(READ, WRITE)
}

/** Every OAuth access token starts with this; refresh tokens with [REFRESH_TOKEN_PREFIX]. Opaque otherwise. */
object OAuthTokenPrefixes {
    const val ACCESS_TOKEN_PREFIX: String = "hiki_oat_"
    const val REFRESH_TOKEN_PREFIX: String = "hiki_ort_"
}

/**
 * One connection of an agent (Account → Agents → the agent): the client that connected ([clientName], its
 * [clientHost], the redirect's [redirectHost]), what it may do ([scopes]: `hiki:read` or `hiki:read hiki:write`), when it
 * connected and was last used (epoch milliseconds). Disconnecting revokes its tokens at once.
 */
@Serializable
data class AgentConnectionSummary(
    val connectionId: String,
    val clientName: String,
    val clientHost: String,
    val redirectHost: String,
    val scopes: List<String>,
    val createdAt: Long,
    val lastUsedAt: Long? = null,
)

/** `GET /api/v1/account/agents/{agentId}/connections`: the agent's live connections, newest first. */
@Serializable
data class AgentConnectionsResponse(val agentId: String, val connections: List<AgentConnectionSummary>)
