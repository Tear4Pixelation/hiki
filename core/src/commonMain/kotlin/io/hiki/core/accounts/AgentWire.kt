package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * JSON wire types of agents (docs/accounts.md 17, M9.4; ui-agents.md §2–§4), shared by the server and the apps. Times
 * are epoch milliseconds; levels `none`, `view`, `edit` (agents never get `full`). An agent key is shown **once**, in
 * the answer that created it ([CreateAgentResponse.secret], [CreateAgentKeyResponse.secret]); no other answer carries it.
 *
 * | Route | Who | Body → answer |
 * |---|---|---|
 * | `GET /api/v1/account/agents` | signed-in user | → [AgentsResponse] |
 * | `POST /api/v1/account/agents` | signed-in user | [CreateAgentRequest] → 201 [CreateAgentResponse] |
 * | `PATCH /api/v1/account/agents/{agentId}` | its owner | [RenameAgentRequest] → [AgentSummary] |
 * | `DELETE /api/v1/account/agents/{agentId}` | its owner | → 204 (every key stops, every grant goes) |
 * | `GET /api/v1/account/agents/{agentId}/keys` | its owner | → [AgentKeysResponse] |
 * | `POST /api/v1/account/agents/{agentId}/keys` | its owner | [CreateAgentKeyRequest] → 201 [CreateAgentKeyResponse] |
 * | `DELETE /api/v1/account/agents/{agentId}/keys/{keyId}` | its owner | → [AgentKeySummary] (revoked) |
 * | `GET /api/v1/account/agents/{agentId}/access` | its owner | → [AgentPlacesResponse] |
 * | `PUT /api/v1/account/agents/{agentId}/inbox-access` | its owner | [AgentInboxAccessRequest] → [AgentSummary] |
 * | `PUT /api/v1/w/{id}/agents/{agentId}/workspace-grant` | its owner (lower: workspace Admins) | [AgentWorkspaceGrantRequest] → [AgentWorkspaceGrantResponse] |
 * | `GET /api/v1/w/{id}/members/{userId}/agents` | workspace Admins (personal: its owner) | → [MemberAgentsResponse] |
 * | `GET /api/v1/agent/access` | an agent key | → [AgentAccessResponse] (MCP `get_access`) |
 *
 * Page entries for agents and the Agents row go through `POST /api/v1/w/{id}/access/commands` with
 * `SubjectRef(SubjectKinds.AGENT, agentId)` / `SubjectRef(SubjectKinds.AGENTS)`. Refusals (`AccessRefusalBody.reason`):
 * `agentAtMostEdit`, `agentGrantNeedsOwner`, `mayNotAddAgents`, `agentsOffHere`, `needsEditAccess`, `agentAboveOwner`,
 * `agentGrantNeedsRole`, `agentTypeGrant`; 404 for an agent that isn't the caller's (when adding) or doesn't exist.
 */

/** Values of [CreateAgentKeyRequest.expiry] and [CreateAgentRequest.keyExpiry] (ui-agents.md §4: Never | 30 days | 90 days). */
object AgentKeyExpiries {
    const val NEVER: String = "never"
    const val DAYS_30: String = "30d"
    const val DAYS_90: String = "90d"

    val all: List<String> = listOf(NEVER, DAYS_30, DAYS_90)
}

/** Values of [AgentKeySummary.status]. */
object AgentKeyStatuses {
    const val ACTIVE: String = "active"
    const val EXPIRED: String = "expired"
    const val REVOKED: String = "revoked"
}

/** Values of [ShareDialogResponse.addAgentRefusal] (ui-agents.md §3 "Disabled Add agent"). */
object AddAgentRefusals {
    /** "Admins decide who can add agents in <workspace>". */
    const val NO_PERMISSION: String = "noPermission"

    /** "Agents are off on this page" (the Agents row is No access here or above). */
    const val AGENTS_OFF_HERE: String = "agentsOffHere"

    /**
     * Not produced any more (accounts.md 17, 2026-11-19: an owner adds their agent to any page they can see, at no more
     * than their own level); kept for clients that still map it.
     */
    const val NEEDS_EDIT_ACCESS: String = "needsEditAccess"
}

/** Limits on agents and keys (A35-style DoS limits). */
object AgentLimits {
    const val MAX_AGENTS_PER_USER: Int = 20
    const val MAX_KEYS_PER_AGENT: Int = 10
    const val MAX_NAME_LENGTH: Int = 60

    /** Every agent key starts with this (accounts.md 17), so the server tells it from an app session at once. */
    const val KEY_PREFIX: String = "hiki_agent_"
}

// ---------------------------------------------------------------------------------------------------------------------
// Account → Agents (ui-agents.md §4)
// ---------------------------------------------------------------------------------------------------------------------

/**
 * One agent of the caller ("Claude · 2 keys · last used 2 hours ago · 6 pages in 2 workspaces"). [keyCount] counts keys
 * that work now (not revoked, not expired); [lastUsedAt] is its keys' latest use. [pageCount] / [workspaceCount] are
 * where it has access now (owner cap included); [wholeWorkspaceCount] the workspaces where it has a workspace-level grant.
 */
@Serializable
data class AgentSummary(
    val agentId: String,
    val name: String,
    val createdAt: Long,
    val keyCount: Int,
    val lastUsedAt: Long? = null,
    val pageCount: Int = 0,
    val workspaceCount: Int = 0,
    val wholeWorkspaceCount: Int = 0,
    /** M9.8: its live OAuth connections (claude.ai, ChatGPT, …); their last use counts in [lastUsedAt] too. */
    val connectionCount: Int = 0,
    /** "May read my inbox" (notifications-api.md §10): its read_inbox may include the owner's items (read-only). */
    val mayReadInbox: Boolean = false,
)

/** `PUT /api/v1/account/agents/{agentId}/inbox-access` (its owner): the "May read my inbox" switch → [AgentSummary]. */
@Serializable
data class AgentInboxAccessRequest(val allowed: Boolean)

/**
 * One agent in the organization's agents overview (M9.7, ui-admin-merged.md §3; Owners and Admins): who owns it, how
 * many working keys it has and when one was last used, and in how many workspaces and pages it has access now (counts
 * only: no page titles, no workspace names).
 */
@Serializable
data class OrgAgentSummary(
    val agentId: String,
    val name: String,
    val ownerUserId: String,
    val ownerUsername: String,
    val ownerDisplayName: String,
    val keyCount: Int,
    val lastUsedAt: Long? = null,
    val workspaceCount: Int = 0,
    val pageCount: Int = 0,
    /** M9.8: its live OAuth connections (counted like keys; no client names here). */
    val connectionCount: Int = 0,
)

/** `GET /api/v1/orgs/{id}/agents` (Owners and Admins): every agent of the organization's people, grouped by owner by the UI. */
@Serializable
data class OrgAgentsResponse(val agents: List<OrgAgentSummary>)

/** The answer of revoking agent keys as an administrator: how many keys stopped working. */
@Serializable
data class RevokedAgentKeysResponse(val revoked: Int)

/** `GET /api/v1/account/agents`: the caller's agents and the server's MCP address for the **Connect** row. */
@Serializable
data class AgentsResponse(val agents: List<AgentSummary>, val mcpUrl: String)

/**
 * `POST /api/v1/account/agents`: a new agent named [name] (1–60 characters) with its first key ([keyName], default
 * "Default"; [keyExpiry] one of [AgentKeyExpiries]). 409 `notPossible` + `tooManyAgents` at [AgentLimits.MAX_AGENTS_PER_USER];
 * 400 `invalidName` / `invalidExpiry`.
 */
@Serializable
data class CreateAgentRequest(val name: String, val keyName: String? = null, val keyExpiry: String = AgentKeyExpiries.NEVER)

/** One key of an agent ("Claude Code · created 3 November · last used 2 hours ago", "expires 1 December"). */
@Serializable
data class AgentKeySummary(
    val keyId: String,
    val name: String,
    val createdAt: Long,
    val expiresAt: Long? = null,
    val lastUsedAt: Long? = null,
    val revokedAt: Long? = null,
    /** [AgentKeyStatuses]. */
    val status: String = AgentKeyStatuses.ACTIVE,
)

/**
 * The created agent and its first key: [secret] (`hiki_agent_…`) is shown **once** and never again; [mcpUrl] is
 * `https://<public origin>/mcp`; [mcpConfig] a ready-to-paste client snippet (JSON) naming both.
 */
@Serializable
data class CreateAgentResponse(val agent: AgentSummary, val key: AgentKeySummary, val secret: String, val mcpUrl: String, val mcpConfig: String)

/** `PATCH /api/v1/account/agents/{agentId}`: rename (1–60 characters). */
@Serializable
data class RenameAgentRequest(val name: String)

/** `GET …/agents/{agentId}/keys`: every key, working ones first, newest first. */
@Serializable
data class AgentKeysResponse(val keys: List<AgentKeySummary>)

/** `POST …/agents/{agentId}/keys`: a new key; 409 `notPossible` + `tooManyKeys` at [AgentLimits.MAX_KEYS_PER_AGENT] working keys. */
@Serializable
data class CreateAgentKeyRequest(val name: String, val expiry: String = AgentKeyExpiries.NEVER)

/** The new key; [secret] is shown **once**. */
@Serializable
data class CreateAgentKeyResponse(val key: AgentKeySummary, val secret: String, val mcpUrl: String, val mcpConfig: String)

/** One page an agent reaches ([AgentPlacesResponse], [AgentRootAccess] is the agent's own view). */
@Serializable
data class AgentPageRow(
    val pageId: String,
    /** Null for a page without a title ("Untitled"). */
    val title: String? = null,
    /** `view` or `edit`, after every cap. */
    val level: String,
    /** An entry for the agent on this page itself (not inherited, not the workspace grant). */
    val explicit: Boolean = false,
    /** The owner's own access is what limits it here ("Never more than you can do here"). */
    val cappedByOwner: Boolean = false,
)

/** An agent's access in one workspace: its workspace-level grant ([wholeWorkspace], a level or null) and its pages. */
@Serializable
data class AgentWorkspacePlaces(
    val workspaceId: String,
    val workspaceName: String,
    val personal: Boolean = false,
    val wholeWorkspace: String? = null,
    val pages: List<AgentPageRow> = emptyList(),
)

/**
 * `GET /api/v1/account/agents/{agentId}/access` (ui-agents.md §4 "Where it has access"): per workspace and page with
 * its level, bounded by what the owner can see (the owner cap), so it names nothing the owner doesn't see.
 */
@Serializable
data class AgentPlacesResponse(val agentId: String, val workspaces: List<AgentWorkspacePlaces>)

// ---------------------------------------------------------------------------------------------------------------------
// The share dialog (ui-agents.md §3)
// ---------------------------------------------------------------------------------------------------------------------

/**
 * One agent row ("Claude · Agent", "Jan’s agent · via Projects"): [level] its entry here (own or inherited, as
 * [ShareSubjectRow]), [effectiveLevel] what it really gets after the Agents row and its owner's cap, [ownerLevel] the
 * owner's level (the Why: "Never more than Jan can do here"). [yours]: the caller's own agent. [editable] null when the
 * caller may change it (its owner, or anyone with Full lowering or removing it), else a refusal reason.
 */
@Serializable
data class ShareAgentRow(
    val agentId: String,
    val name: String,
    val ownerUserId: String,
    val ownerName: String,
    val yours: Boolean = false,
    val level: String,
    val source: EntrySourceRef,
    val changedHere: Boolean = false,
    val inheritedLevel: String? = null,
    val inheritedSource: EntrySourceRef? = null,
    val effectiveLevel: String,
    val ownerLevel: String,
    val cappedByOwner: Boolean = false,
    val cappedByAgentsRow: Boolean = false,
    val editable: String? = null,
)

/**
 * The Agents row ("Agents · Any agent people bring · via Projects"): [level] the cap (`edit`, `view`, `none` = "No
 * agents here or in subpages"), null: no cap. Changing it needs Full (`setEntry` with `SubjectKinds.AGENTS`).
 */
@Serializable
data class ShareAgentsRow(
    val level: String? = null,
    val source: EntrySourceRef? = null,
    val changedHere: Boolean = false,
    val inheritedLevel: String? = null,
    val inheritedSource: EntrySourceRef? = null,
    val editable: String? = null,
)

/** One of the caller's agents in the Add agent menu; [here] disables it with "Here". */
@Serializable
data class MyAgentChoice(val agentId: String, val name: String, val here: Boolean = false)

// ---------------------------------------------------------------------------------------------------------------------
// Workspace-level grants and Members (ui-agents.md §2)
// ---------------------------------------------------------------------------------------------------------------------

/**
 * `PUT /api/v1/w/{id}/agents/{agentId}/workspace-grant`: the role-like workspace-level grant (accounts.md 17: "share
 * the whole workspace with my agent so it can create top-level pages"): [level] `view` or `edit`, or null to remove it.
 * Its owner adds or raises it (with a role and "may add agents" here; in a personal workspace only its owner's own
 * agents); workspace Admins may lower or remove it.
 */
@Serializable
data class AgentWorkspaceGrantRequest(val level: String? = null)

@Serializable
data class AgentWorkspaceGrantResponse(val agentId: String, val level: String? = null)

/**
 * `GET /api/v1/w/{id}/members/{userId}/agents` (who may read Members & Groups' details: workspace Admins, the owner of
 * a personal workspace): that member's agents with access here, as [HolderAgent] rows.
 */
@Serializable
data class MemberAgentsResponse(val agents: List<HolderAgent>)

// ---------------------------------------------------------------------------------------------------------------------
// For agents themselves (M9.5's MCP `get_access` builds on it)
// ---------------------------------------------------------------------------------------------------------------------

/** One root the agent reaches (a visible page whose parent it doesn't see): its level and whether it may add subpages. */
@Serializable
data class AgentRootAccess(
    val pageId: String,
    val title: String? = null,
    val level: String,
    val canEdit: Boolean,
    val canCreateSubpages: Boolean,
)

/** A workspace the agent reaches: its roots, whether it may create top-level pages, its workspace-level grant. */
@Serializable
data class AgentWorkspaceAccess(
    val workspaceId: String,
    val name: String,
    val personal: Boolean = false,
    val canCreateTopLevel: Boolean = false,
    val wholeWorkspace: String? = null,
    val roots: List<AgentRootAccess> = emptyList(),
    /** Pages it can view in all, and how many of them it can edit. */
    val pageCount: Int = 0,
    val editableCount: Int = 0,
)

/** `GET /api/v1/agent/access` (an agent key only): who it is, whose it is, and what it may reach now. */
@Serializable
data class AgentAccessResponse(
    val agentId: String,
    val name: String,
    val ownerUserId: String,
    val ownerName: String,
    val workspaces: List<AgentWorkspaceAccess>,
)
