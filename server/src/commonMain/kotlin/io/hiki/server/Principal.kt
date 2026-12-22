package io.hiki.server

import io.hiki.core.access.LinkId
import io.hiki.core.access.UserId
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.SessionKind
import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey

/**
 * The server's two modes (accounts.md A36, proposal (63)). Chosen once at startup from `HIKI_PUBLIC_ORIGIN`:
 *
 * - [Local] (no public origin): the desktop's in-process server and standalone servers on 127.0.0.1. One workspace,
 *   one implicit owner, the access token (`server-token`) as the only credential; no `accounts.db`, no Argon2 at runtime.
 * - [Hosted] (public origin set): `accounts.db`, sign-in, sessions, 2FA, invites, the app sign-in, later organizations,
 *   links and `/admin`. The token stops working once the first admin exists (A12 (22)).
 */
sealed interface ServerMode {
    data class Local(val token: String) : ServerMode

    data class Hosted(val publicOrigin: String) : ServerMode

    /** `"local"` or `"hosted"`, as `GET /api/v1/health` reports it. */
    val wireName: String get() = if (this is Hosted) "hosted" else "local"
}

/**
 * **Who a request acts for: the seam between identity (M8.4a) and authorization and filtered sync (M8.3).**
 *
 * The routes behind [authenticated] find it with [ApplicationCall.hikiPrincipal]; [principalKey] is the key
 * [DeviceGate] and the replicas use (`u:<userId>`, later `l:<linkId>` for link holders, A25). In hosted mode the sync
 * routes (feed, push, socket) act as this key ([syncPrincipalKey]) and [AccountPrincipals] resolves it: the served
 * workspace's owner (the first admin after A12) as its Admin, everyone else by the workspace's own access state.
 */
sealed interface Principal {
    val principalKey: String

    /** Local mode: the token holder is the implicit owner (Admin) of the one workspace (A36). */
    data object LocalOwner : Principal {
        override val principalKey: String = LOCAL_OWNER_PRINCIPAL
    }

    /** Hosted mode: a signed-in user, through a browser session (cookie) or an app session (bearer). */
    data class User(
        val userId: UserId,
        val sessionId: String,
        val sessionKind: SessionKind,
        val serverRole: ServerRole,
    ) : Principal {
        override val principalKey: String get() = "u:${userId.value}"
    }

    /**
     * Hosted mode (M8.5, A25 step 4): an **anonymous link holder**, the session of an Anyone link (after its password,
     * if it has one), bound to that one link. Its only subject is `Link(linkId)`; it reaches only the routes
     * [LinkHolderRoutes] allows (the workspace's metadata and icon, its feed and pushes, and the socket).
     */
    data class LinkHolder(val linkId: LinkId, val sessionId: String) : Principal {
        override val principalKey: String get() = "l:${linkId.value}"
    }

    /**
     * Hosted mode (M9.4, accounts.md 17): an **agent** acting through one of its keys (`Authorization: Bearer
     * hiki_agent_…`) for its owner. Its only subject is `Agent(agentId)`, capped at the owner's access; it reaches only
     * the routes [AgentRoutes] allows (never the sync routes, the socket, account, admin, share or member routes).
     *
     * M9.8: or through an **OAuth access token** of one of its connections ([connectionId]; [keyId] is then
     * `oauth:<connectionId>`), valid only at `/mcp` (its audience). [readOnly]: the token has `hiki:read` only, which
     * caps the agent at View on top of every other cap.
     */
    data class Agent(
        val agentId: io.hiki.core.access.AgentId,
        val ownerUserId: UserId,
        val keyId: String,
        val readOnly: Boolean = false,
        val connectionId: String? = null,
    ) : Principal {
        override val principalKey: String get() = AGENT_PREFIX + agentId.value
    }
}

/** The principal key prefix of agents (`a:<agentId>`, M9.4). */
const val AGENT_PREFIX: String = "a:"

/**
 * The only routes an agent key may use (M9.4; deny by default): its own `GET /api/v1/agent/access` now, the MCP
 * endpoint with M9.5. Every other authenticated route answers it 401 as if it had no credential (checked in
 * [RequireAuthentication]); the socket refuses it outright, and the account routes accept only user sessions.
 */
object AgentRoutes {
    /** The agent's own "who am I and what may I do" (M9.5's MCP `get_access` builds on it). */
    const val ACCESS_PATH: String = "/api/v1/agent/access"

    /**
     * The MCP endpoint (M9.5, `io.hiki.server.mcp`). It lies outside the [authenticated] routes and authenticates
     * itself: an agent key or (M9.8) an OAuth access token issued for it are the only credentials it accepts (a user
     * session or link session there reads as none, `401` with `WWW-Authenticate: Bearer …, resource_metadata=…`), so
     * [allows] needn't name it. OAuth tokens work nowhere else: their audience is this endpoint (RFC 8707).
     */
    const val MCP_PATH: String = "/mcp"

    /** True if [method] [path] is open to an agent key. */
    fun allows(method: String, path: String): Boolean = method == "GET" && path == ACCESS_PATH
}

/**
 * The only routes an anonymous link session may use (A25 step 5: the scoped app syncs its link's pages; nothing about
 * accounts, members, other workspaces, sharing or administration). Every other authenticated route answers it 401 as
 * if it had no credential. Checked in [RequireAuthentication]; the socket is the other entry point.
 */
object LinkHolderRoutes {
    private val workspacePath = Regex("^/api/v1/w/[0-9a-f-]{36}(/icon|/feed|/operations)?$")
    private val filePath = Regex("^/api/v1/w/[0-9a-f-]{36}" + io.hiki.core.files.FileApi.ROUTE_SUFFIX.pattern + "$")

    /**
     * True if [method] [path] is open to an anonymous link holder. Files (docs/images.md §6): reading those of the
     * link's pages, and uploading into a page the link lets them edit (the routes check the page and its level).
     */
    fun allows(method: String, path: String): Boolean {
        if (filePath.matches(path)) return method == "GET" || method == "PUT"
        val match = workspacePath.matchEntire(path) ?: return false
        return when (match.groupValues[1]) {
            "", "/icon", "/feed" -> method == "GET"
            "/operations" -> method == "POST"
            else -> false
        }
    }
}

internal val PrincipalAttribute: AttributeKey<Principal> = AttributeKey("HikiPrincipal")

/** The request's principal, set by the authentication of [authenticated] routes; null elsewhere. */
val ApplicationCall.hikiPrincipal: Principal? get() = attributes.getOrNull(PrincipalAttribute)
