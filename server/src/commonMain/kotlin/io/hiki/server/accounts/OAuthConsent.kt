package io.hiki.server.accounts

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AgentId

/*
 * **The consent seam** (M9.8). The consent page (`OAuthPages.consent`, ui-oauth.md, approved 2026-11-20) renders a
 * [ConsentView] and posts a [ConsentDecision] (`POST /oauth/authorize`, see `OAuthRoutes` for the field names);
 * [OAuthService.allow] applies it.
 */

/** One workspace the consent may give the new agent whole-workspace access to, with the most allowed. */
data class ConsentWorkspace(
    val workspaceId: String,
    val name: String,
    val personal: Boolean,
    /**
     * View or Edit: M9.4's rules (the person may add agents there, their role's baseline, never above Edit). Null: the
     * person may not add agents there (its Admins decide), so the page shows it greyed out (ui-oauth.md screen 5).
     */
    val maxLevel: AccessLevel?,
)

/**
 * How far the consent page can vouch for the client (ui-oauth.md decisions 4–6). [domain] is the part that is checked:
 * a metadata document's host (fetched over https), or for a registered client the host its codes go to (its redirect).
 */
data class ClientTrust(
    val domain: String,
    /** Decision 4: a built-in known app ([KnownOAuthApps]) at its own domain: never "First time". */
    val known: Boolean,
    /** Decision 6: false when nothing about the client was checked (a registration's own claims, a loopback-only one). */
    val verified: Boolean,
    /** Decision 5: its name is a known app's ("ChatGPT") but the domain isn't that app's. */
    val nameMismatch: Boolean,
    /** Decision 4: a checked domain no connection on this server came from before. */
    val firstTime: Boolean,
    /** Its redirect is on this computer (a loopback address): allowed, with a row saying so. */
    val local: Boolean,
) {
    /** Decisions 5 and 6: the warning banner, the name in quotes and the softer (tonal) Allow. */
    val warning: Boolean get() = !verified || nameMismatch
}

/**
 * What the consent page must show (MCP security: the client, **the redirect's host**, a warning for loopback-only
 * redirects) and offer:
 * - **Which agent:** a new one named [defaultAgentName] (the default), or one of [agents];
 * - **Step-up:** [existingConnection] is this client's live connection on one of the person's agents, if any (reuse its
 *   agent by default; [isStepUp] when it had read only and the client now asks to write);
 * - **What it may do:** read, or read and write when the client asks for `hiki:write` (the person may narrow it to read);
 * - **Access now** (optional, none by default): whole-workspace grants at view or edit in [workspaces].
 */
data class ConsentView(
    val request: PendingAuthorization,
    val user: User,
    val agents: List<AgentRecord>,
    val existingConnection: OAuthConnection?,
    val defaultAgentName: String,
    val workspaces: List<ConsentWorkspace>,
    val trust: ClientTrust,
) {
    val isStepUp: Boolean
        get() = existingConnection != null && io.hiki.core.accounts.OAuthScopes.WRITE !in existingConnection.scopes && request.asksToWrite

    /** The agent preselected: the existing connection's, else a new one. */
    val defaultAgent: AgentChoice
        get() = existingConnection?.let { AgentChoice.Existing(it.agentId) } ?: AgentChoice.New(defaultAgentName)
}

/** Which agent the connection acts as. */
sealed interface AgentChoice {
    /** A new agent named [name] (no key: it acts only through this connection until its owner adds more). */
    data class New(val name: String) : AgentChoice

    /** One of the person's live agents. */
    data class Existing(val agentId: AgentId) : AgentChoice
}

/**
 * What the person decided on Allow: the [agent], whether it may write ([allowWrite]; ignored unless the client asked
 * for `hiki:write`), and the optional [accessNow] grants (workspace id → View or Edit; each still checked by M9.4's
 * rules when applied, so a level above what [ConsentWorkspace.maxLevel] allows is refused there).
 */
data class ConsentDecision(
    val agent: AgentChoice,
    val allowWrite: Boolean,
    val accessNow: Map<String, AccessLevel> = emptyMap(),
)
