package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AgentId
import io.hiki.core.access.CommandVerdict
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.authorize
import io.hiki.core.access.authorizeAgentGrant
import io.hiki.core.accounts.AgentAccessResponse
import io.hiki.core.accounts.AgentConnectionSummary
import io.hiki.core.accounts.AgentConnectionsResponse
import io.hiki.core.accounts.OAuthScopes
import io.hiki.core.accounts.AgentKeyStatuses
import io.hiki.core.accounts.AgentKeySummary
import io.hiki.core.accounts.AgentPageRow
import io.hiki.core.accounts.AgentPlacesResponse
import io.hiki.core.accounts.AgentRootAccess
import io.hiki.core.accounts.AgentSummary
import io.hiki.core.accounts.AgentWorkspaceAccess
import io.hiki.core.accounts.AgentWorkspaceGrantResponse
import io.hiki.core.accounts.AgentWorkspacePlaces
import io.hiki.core.accounts.AgentsResponse
import io.hiki.core.accounts.CreateAgentKeyResponse
import io.hiki.core.accounts.CreateAgentResponse
import io.hiki.core.accounts.HolderAgent
import io.hiki.core.accounts.HolderPage
import io.hiki.core.accounts.MemberAgentsResponse
import io.hiki.core.model.PageId
import io.hiki.server.AGENT_PREFIX
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AgentChange
import io.hiki.server.accounts.AgentKeyRecord
import io.hiki.server.accounts.AgentRecord
import io.hiki.server.accounts.ConsentWorkspace
import io.hiki.server.accounts.UserStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * **Agents on the server** (docs/accounts.md 17, M9.4; ui-agents.md §2–§4): the account's agents and keys (over
 * [io.hiki.server.accounts.AgentDirectory]), where an agent has access, the agent's own "who am I", the workspace-level
 * grant, and removing an agent's grants in every workspace when it (or its owner) is deleted.
 *
 * Every level here is resolved on core's path (`resolveAll` with the agent's facts: its own grants, the Agents rows, its
 * owner's cap), never the feed's visibility cache: agents don't sync. Nothing names a page its owner can't see (the
 * owner cap bounds every agent level).
 */
class AgentService(private val accounts: Accounts, private val workspaces: Workspaces) {
    private val directory get() = accounts.agents

    /** The server's MCP address (`https://<public origin>/mcp`), the endpoint M9.5 builds. */
    val mcpUrl: String get() = accounts.config.publicOrigin.trimEnd('/') + "/mcp"

    /** A ready-to-paste MCP client snippet for [secret] (Streamable HTTP with a bearer header). */
    fun mcpConfig(secret: String): String = buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("hiki") {
                put("type", "http")
                put("url", mcpUrl)
                putJsonObject("headers") { put("Authorization", "Bearer $secret") }
            }
        }
    }.toString()

    private fun keySummary(key: AgentKeyRecord): AgentKeySummary {
        val now = accounts.clock.now()
        return AgentKeySummary(
            keyId = key.id, name = key.name, createdAt = key.createdAt.toEpochMilliseconds(), expiresAt = key.expiresAt?.toEpochMilliseconds(),
            lastUsedAt = key.lastUsedAt?.toEpochMilliseconds(), revokedAt = key.revokedAt?.toEpochMilliseconds(), status = key.status(now),
        )
    }

    // ---- Account → Agents ----

    /** `GET /api/v1/account/agents`. */
    suspend fun list(owner: UserId): AgentsResponse {
        val agents = directory.agentsOf(owner)
        val keys = directory.keysOfOwner(owner)
        val connections = accounts.oauth.connectionStats(agents.map { it.id })
        return AgentsResponse(agents.map { summaryOf(it, keys[it.id].orEmpty(), connections[it.id]) }, mcpUrl)
    }

    private suspend fun summaryOf(agent: AgentRecord, keys: List<AgentKeyRecord>, connections: Pair<Int, kotlin.time.Instant?>? = null): AgentSummary {
        val now = accounts.clock.now()
        val places = placesOf(agent)
        val connectionStats = connections ?: accounts.oauth.connectionStats(listOf(agent.id))[agent.id]
        return AgentSummary(
            agentId = agent.id.value,
            name = agent.name,
            createdAt = agent.createdAt.toEpochMilliseconds(),
            keyCount = keys.count { it.status(now) == AgentKeyStatuses.ACTIVE },
            lastUsedAt = (keys.mapNotNull { it.lastUsedAt } + listOfNotNull(connectionStats?.second)).maxOrNull()?.toEpochMilliseconds(),
            pageCount = places.sumOf { it.pages.size },
            workspaceCount = places.count { it.pages.isNotEmpty() || it.wholeWorkspace != null },
            wholeWorkspaceCount = places.count { it.wholeWorkspace != null },
            connectionCount = connectionStats?.first ?: 0,
            mayReadInbox = directory.mayReadInbox(agent.id),
        )
    }

    /** `PUT /api/v1/account/agents/{agentId}/inbox-access` (notifications-api.md §10). */
    suspend fun setMayReadInbox(owner: UserId, agentId: AgentId, allowed: Boolean, actor: Actor): AgentChange<AgentSummary> =
        when (val changed = directory.setMayReadInbox(owner, agentId, allowed, actor)) {
            is AgentChange.Done -> AgentChange.Done(summaryOf(changed.value, directory.keysOf(owner, agentId).orEmpty()))
            AgentChange.NotFound -> AgentChange.NotFound
            is AgentChange.Refused -> changed
        }

    // ---- OAuth connections (M9.8, accounts.md "MCP" → "OAuth") ----

    /** `GET /api/v1/account/agents/{agentId}/connections`; null: not the owner's agent. */
    suspend fun connections(owner: UserId, agentId: AgentId): AgentConnectionsResponse? {
        val connections = accounts.oauth.connectionsOf(owner, agentId) ?: return null
        return AgentConnectionsResponse(
            agentId.value,
            connections.map { connection ->
                AgentConnectionSummary(
                    connectionId = connection.id, clientName = connection.clientName, clientHost = connection.clientHost,
                    redirectHost = connection.redirectHost, scopes = OAuthScopes.RESOURCE.filter { it in connection.scopes },
                    createdAt = connection.createdAt.toEpochMilliseconds(), lastUsedAt = connection.lastUsedAt?.toEpochMilliseconds(),
                )
            },
        )
    }

    /** `DELETE /api/v1/account/agents/{agentId}/connections/{connectionId}`: its tokens stop at once. */
    suspend fun disconnect(owner: UserId, agentId: AgentId, connectionId: String, actor: Actor): Boolean =
        accounts.oauth.disconnect(owner, agentId, connectionId, actor)

    /**
     * The consent's "access now" choices for [owner] (the OAuth consent seam, [io.hiki.server.accounts.ConsentWorkspace]):
     * every workspace listed for them where core `authorizeAgentGrant` would let them give an agent a whole-workspace
     * grant, with the highest level it allows (Edit, else View): "may add agents", a role, at most their baseline. A
     * workspace where they may not add agents comes with no level (shown greyed out, ui-oauth.md screen 5).
     */
    suspend fun consentWorkspaces(owner: UserId): List<ConsentWorkspace> =
        accounts.workspaces.listedFor(owner).mapNotNull { listed ->
            val use = workspaces.registry.withWorkspace(listed.workspace.id) { open ->
                val principals = open.principals as? AccountPrincipals ?: return@withWorkspace null
                val tree = open.service.accessSnapshot.tree
                val ownerPolicy = AccessPolicy(principals.factsOf(io.hiki.server.LocalPrincipals.userKey(owner.value), tree.access, tree.settings), tree)
                val mayAdd = principals.mayAddAgents(owner, tree.access)
                val highest = listOf(AccessLevel.Edit, AccessLevel.View).firstOrNull { level ->
                    authorizeAgentGrant(AccessCommand.SetAgentGrant(PROBE_AGENT, level), ownerPolicy, mayAdd) == CommandVerdict.Allowed
                }
                // ui-oauth.md screen 5: where the person may not add agents, the workspace shows greyed out (no level).
                if (highest == null && mayAdd) return@withWorkspace null
                ConsentWorkspace(listed.workspace.id, listed.workspace.name, principals.isPersonal, highest)
            }
            (use as? WorkspaceUse.Done)?.value
        }

    /** Applies the consent's whole-workspace grants for [owner]'s [agentId] (each checked again by [setWorkspaceGrant]). */
    suspend fun applyConsentGrants(owner: UserId, agentId: AgentId, grants: Map<String, AccessLevel>): Set<String> {
        val applied = LinkedHashSet<String>()
        for ((workspaceId, level) in grants) {
            if (!accounts.workspaces.isListed(owner, workspaceId)) continue
            val use = workspaces.registry.withWorkspace(workspaceId) { open -> setWorkspaceGrant(open, io.hiki.server.LocalPrincipals.userKey(owner.value), agentId, level) }
            if ((use as? WorkspaceUse.Done)?.value is OrgResult.Done) applied += workspaceId
        }
        return applied
    }

    /** `POST /api/v1/account/agents`: the agent, its first key's secret once, the MCP address and snippet. */
    suspend fun create(owner: UserId, actor: Actor, name: String, keyName: String?, keyExpiry: String): AgentChange<CreateAgentResponse> {
        // guest-accounts.md Q7: a guest account has agents only where a page share allows it.
        if (!accounts.guests.agentsAllowedFor(owner)) return AgentChange.Refused(io.hiki.core.accounts.GuestRefusals.GUEST_ACCOUNT)
        return when (val created = directory.create(owner, name, keyName, keyExpiry, actor)) {
            is AgentChange.Done -> {
                val (agent, issued) = created.value
                AgentChange.Done(CreateAgentResponse(summaryOf(agent, listOf(issued.key)), keySummary(issued.key), issued.secret, mcpUrl, mcpConfig(issued.secret)))
            }
            AgentChange.NotFound -> AgentChange.NotFound
            is AgentChange.Refused -> created
        }
    }

    suspend fun rename(owner: UserId, agentId: AgentId, name: String, actor: Actor): AgentChange<AgentSummary> =
        when (val renamed = directory.rename(owner, agentId, name, actor)) {
            is AgentChange.Done -> AgentChange.Done(summaryOf(renamed.value, directory.keysOf(owner, agentId).orEmpty()))
            AgentChange.NotFound -> AgentChange.NotFound
            is AgentChange.Refused -> renamed
        }

    suspend fun delete(owner: UserId, agentId: AgentId, actor: Actor): AgentChange<Unit> = directory.delete(owner, agentId, actor)

    suspend fun keys(owner: UserId, agentId: AgentId): List<AgentKeySummary>? = directory.keysOf(owner, agentId)?.map(::keySummary)

    suspend fun createKey(owner: UserId, agentId: AgentId, name: String, expiry: String, actor: Actor): AgentChange<CreateAgentKeyResponse> {
        if (!accounts.guests.agentsAllowedFor(owner)) return AgentChange.Refused(io.hiki.core.accounts.GuestRefusals.GUEST_ACCOUNT)
        return when (val created = directory.createKey(owner, agentId, name, expiry, actor)) {
            is AgentChange.Done -> AgentChange.Done(CreateAgentKeyResponse(keySummary(created.value.key), created.value.secret, mcpUrl, mcpConfig(created.value.secret)))
            AgentChange.NotFound -> AgentChange.NotFound
            is AgentChange.Refused -> created
        }
    }

    suspend fun revokeKey(owner: UserId, agentId: AgentId, keyId: String, actor: Actor): AgentChange<AgentKeySummary> =
        when (val revoked = directory.revokeKey(owner, agentId, keyId, actor)) {
            is AgentChange.Done -> AgentChange.Done(keySummary(revoked.value))
            AgentChange.NotFound -> AgentChange.NotFound
            is AgentChange.Refused -> revoked
        }

    /** `GET /api/v1/account/agents/{agentId}/access` (ui-agents.md §4 "Where it has access"); null: not the owner's agent. */
    suspend fun places(owner: UserId, agentId: AgentId): AgentPlacesResponse? {
        val agent = directory.agentOf(owner, agentId) ?: return null
        return AgentPlacesResponse(agentId.value, placesOf(agent).filter { it.pages.isNotEmpty() || it.wholeWorkspace != null })
    }

    /** Per workspace where [agent] was granted something: its workspace-level grant and the pages it reaches now. */
    private suspend fun placesOf(agent: AgentRecord): List<AgentWorkspacePlaces> =
        directory.workspacesOf(agent.id).mapNotNull { workspaceId ->
            val registered = accounts.workspaces.registered(workspaceId) ?: return@mapNotNull null
            val use = workspaces.registry.withWorkspace(workspaceId) { open ->
                val principals = open.principals as? AccountPrincipals ?: return@withWorkspace null
                val tree = open.service.accessSnapshot.tree
                val facts = principals.factsOf(agentKeyOf(agent.id), tree.access, tree.settings)
                val agentFacts = facts.agent ?: return@withWorkspace null
                val levels = io.hiki.core.access.resolveAll(facts, tree)
                val visible = levels.visiblePages.filter { tree.descriptionOf(it) == null }
                // Nothing named where the agent reaches nothing (its owner may not even see the workspace).
                if (visible.isEmpty() && !AccessPolicy(facts, tree).canCreateTopLevel) return@withWorkspace null
                val titles = open.service.pageFacts(visible)
                val own = Subject.Agent(agent.id)
                AgentWorkspacePlaces(
                    workspaceId = workspaceId,
                    workspaceName = registered.name,
                    personal = principals.isPersonal,
                    wholeWorkspace = tree.access.agentGrants[agent.id]?.wire(),
                    pages = visible.map { pageId ->
                        val level = levels.levelOf(pageId)
                        AgentPageRow(
                            pageId.value, titles[pageId]?.first?.takeIf { it.isNotEmpty() }, level.wire(),
                            explicit = own in tree.entries(pageId),
                            cappedByOwner = io.hiki.core.access.explainAgentAccess(facts, agentFacts, pageId, tree).cappedByOwner,
                        )
                    }.sortedWith(compareBy({ it.title?.lowercase() ?: "" }, { it.pageId })),
                )
            }
            (use as? WorkspaceUse.Done)?.value
        }

    // ---- Administration (M9.7, ui-admin-merged.md §1, §3) ----

    /**
     * The agents overview of [orgId] for its Owners and Admins: every live agent of the organization's people (Owners,
     * Admins, Members), with its owner, working keys, last use and **counts** of the workspaces and pages it reaches now
     * (no titles, no names: an Owner or Admin sees no more than counts here).
     */
    suspend fun organizationOverview(orgId: io.hiki.core.access.OrgId): io.hiki.core.accounts.OrgAgentsResponse {
        val members = accounts.organizations.members(orgId).filter { it.role.isMember && it.user.status == UserStatus.Active }
        val people = members.associateBy { it.user.id }
        val agents = directory.agentsOfOwners(people.keys)
        val keys = directory.keysOfAgents(agents.map { it.id }.toSet())
        val connections = accounts.oauth.connectionStats(agents.map { it.id })
        val now = accounts.clock.now()
        val rows = agents.mapNotNull { agent ->
            val owner = people[agent.ownerUserId]?.user ?: return@mapNotNull null
            val agentKeys = keys[agent.id].orEmpty()
            val (workspaceCount, pageCount) = reachCounts(agent)
            val connectionStats = connections[agent.id]
            io.hiki.core.accounts.OrgAgentSummary(
                agentId = agent.id.value, name = agent.name, ownerUserId = owner.id.value, ownerUsername = owner.username,
                ownerDisplayName = owner.displayName,
                keyCount = agentKeys.count { it.status(now) == AgentKeyStatuses.ACTIVE },
                lastUsedAt = (agentKeys.mapNotNull { it.lastUsedAt } + listOfNotNull(connectionStats?.second)).maxOrNull()?.toEpochMilliseconds(),
                workspaceCount = workspaceCount, pageCount = pageCount,
                connectionCount = connectionStats?.first ?: 0,
            )
        }.sortedWith(compareBy({ it.ownerDisplayName.lowercase() }, { it.name.lowercase() }))
        return io.hiki.core.accounts.OrgAgentsResponse(rows)
    }

    /** In how many workspaces and pages [agent] has access now (its grants capped at its owner's access). */
    private suspend fun reachCounts(agent: AgentRecord): Pair<Int, Int> {
        var workspaceCount = 0
        var pageCount = 0
        for (workspaceId in directory.workspacesOf(agent.id)) {
            val use = workspaces.registry.withWorkspace(workspaceId) { open ->
                val principals = open.principals as? AccountPrincipals ?: return@withWorkspace null
                val tree = open.service.accessSnapshot.tree
                val facts = principals.factsOf(agentKeyOf(agent.id), tree.access, tree.settings)
                if (facts.agent == null) return@withWorkspace null
                val visible = io.hiki.core.access.resolveAll(facts, tree).visiblePages.count { tree.descriptionOf(it) == null }
                val whole = tree.access.agentGrants[agent.id] != null
                if (visible == 0 && !whole) null else visible
            }
            val pages = (use as? WorkspaceUse.Done)?.value ?: continue
            workspaceCount++
            pageCount += pages
        }
        return workspaceCount to pageCount
    }

    /**
     * "Revoke keys" of one agent of [orgId]'s people (Owners and Admins; the agent and its grants stay, its owner makes a
     * new key). Null when the agent isn't one of the organization's people's.
     */
    suspend fun revokeAgentKeys(orgId: io.hiki.core.access.OrgId, agentId: AgentId, actor: Actor): Int? {
        val agent = directory.agentsOfOwners(null).firstOrNull { it.id == agentId } ?: return null
        if (accounts.organizations.ensureLoaded().roleOf(orgId, agent.ownerUserId)?.isMember != true) return null
        return directory.revokeKeysAsAdministrator(io.hiki.server.accounts.AgentDirectory.KeyScope.OfAgent(agentId), actor, orgId.value)
    }

    /** "Revoke all keys" of one person of [orgId] (Owners and Admins). Null when [owner] isn't one of its people. */
    suspend fun revokePersonsAgentKeys(orgId: io.hiki.core.access.OrgId, owner: UserId, actor: Actor): Int? {
        if (accounts.organizations.ensureLoaded().roleOf(orgId, owner)?.isMember != true) return null
        return directory.revokeKeysAsAdministrator(io.hiki.server.accounts.AgentDirectory.KeyScope.OfOwner(owner), actor, orgId.value)
    }

    /**
     * The admin account's **"Revoke all agent keys"** on the server (ui-admin-merged.md §1, Sign-in & 2FA): every key of
     * every agent stops at once. The caller checks the admin account and "Confirm it's you".
     */
    suspend fun revokeAllAgentKeys(actor: Actor): Int =
        directory.revokeKeysAsAdministrator(io.hiki.server.accounts.AgentDirectory.KeyScope.All, actor)

    // ---- The agent's own view (`GET /api/v1/agent/access`) ----

    /** Who [agent] is, whose it is, and what it may reach now (MCP `get_access`, M9.5). Null: not a live agent. */
    suspend fun whoami(agent: Principal.Agent): AgentAccessResponse? {
        val record = directory.ensureLoaded().agent(agent.agentId)?.takeIf { it.ownerUserId == agent.ownerUserId } ?: return null
        val owner = accounts.user(record.ownerUserId)?.takeIf { it.status == UserStatus.Active } ?: return null
        val reachable = directory.workspacesOf(record.id).mapNotNull { workspaceId ->
            val registered = accounts.workspaces.registered(workspaceId) ?: return@mapNotNull null
            val use = workspaces.registry.withWorkspace(workspaceId) { open ->
                val principals = open.principals as? AccountPrincipals ?: return@withWorkspace null
                val tree = open.service.accessSnapshot.tree
                val ownFacts = principals.factsOf(agentKeyOf(record.id), tree.access, tree.settings)
                // M9.8: a `hiki:read` OAuth token caps the agent at View here too.
                val facts = ownFacts.agent?.takeIf { agent.readOnly }?.let { ownFacts.copy(agent = it.copy(levelCap = AccessLevel.View)) } ?: ownFacts
                val policy = AccessPolicy(facts, tree)
                val visible = policy.accessMap.visiblePages.filter { tree.descriptionOf(it) == null }.toSet()
                val pageFacts = open.service.pageFacts(visible)
                val live = visible.filter { pageFacts[it]?.second != true }.toSet()
                val roots = live.filter { pageId -> tree.parent(pageId).let { it == null || it !in live } }
                val canCreateTopLevel = policy.canCreateTopLevel
                if (live.isEmpty() && !canCreateTopLevel) return@withWorkspace null
                AgentWorkspaceAccess(
                    workspaceId = workspaceId,
                    name = registered.name,
                    personal = principals.isPersonal,
                    canCreateTopLevel = canCreateTopLevel,
                    wholeWorkspace = tree.access.agentGrants[record.id]?.wire(),
                    roots = roots.map { pageId ->
                        val capabilities = policy.capabilitiesOn(pageId)
                        AgentRootAccess(pageId.value, pageFacts[pageId]?.first?.takeIf { it.isNotEmpty() }, capabilities.level.wire(), capabilities.edit, capabilities.createSubpages)
                    }.sortedWith(compareBy({ it.title?.lowercase() ?: "" }, { it.pageId })),
                    pageCount = live.size,
                    editableCount = live.count { policy.canEdit(it) },
                )
            }
            (use as? WorkspaceUse.Done)?.value
        }
        return AgentAccessResponse(record.id.value, record.name, owner.id.value, owner.displayName, reachable)
    }

    // ---- In a workspace ----

    /**
     * `PUT /api/v1/w/{id}/agents/{agentId}/workspace-grant`: its owner adds or raises it (core `authorizeAgentGrant`:
     * a role and "may add agents" here, View or Edit at most their baseline; in a personal workspace only the owner's
     * own agents); workspace Admins may lower or remove it (core `authorize`). Anything else about an agent the caller
     * doesn't own and that holds nothing here: 404.
     */
    suspend fun setWorkspaceGrant(open: OpenWorkspace, principalKey: String, agentId: AgentId, level: AccessLevel?): OrgResult<AgentWorkspaceGrantResponse> {
        val principals = open.principals as? AccountPrincipals ?: return OrgResult.NotFound
        val callerId = Workspaces.userIdOf(principalKey) ?: return OrgResult.NotFound
        val tree = open.service.accessSnapshot.tree
        val record = principals.agent(agentId)
        val current = tree.access.agentGrants[agentId]
        if (record == null && current == null) return OrgResult.NotFound
        val command = AccessCommand.SetAgentGrant(agentId, level)
        val policy = AccessPolicy(principals.factsOf(principalKey, tree.access, tree.settings), tree)
        val generic = policy.authorize(command)
        val result = when {
            generic == CommandVerdict.Allowed -> workspaces.applyAccessCommand(open, principalKey, command).also {
                if (it == AccessCommandResult.Applied) workspaces.auditAgentGrant(open, principalKey, agentId, current, level)
            }
            record?.ownerUserId == callerId -> when (val verdict = authorizeAgentGrant(command, policy, principals.mayAddAgents(callerId, tree.access))) {
                CommandVerdict.Allowed -> workspaces.applyAgentGrant(open, principalKey, command)
                is CommandVerdict.Refused -> AccessCommandResult.Refused(verdict.reason)
            }
            current == null -> return OrgResult.NotFound
            else -> generic.let { AccessCommandResult.Refused((it as CommandVerdict.Refused).reason) }
        }
        return when (result) {
            AccessCommandResult.Applied -> OrgResult.Done(AgentWorkspaceGrantResponse(agentId.value, open.service.accessSnapshot.tree.access.agentGrants[agentId]?.wire()))
            is AccessCommandResult.Refused -> refusalOf(result.reason)
        }
    }

    /**
     * `GET /api/v1/w/{id}/members/{userId}/agents` (workspace Admins; in a personal workspace its owner): that member's
     * agents with access here.
     */
    suspend fun memberAgents(open: OpenWorkspace, principalKey: String, userId: UserId): OrgResult<MemberAgentsResponse> {
        if (!mayReadHolders(open, principalKey)) return OrgResult.NotFound
        return OrgResult.Done(MemberAgentsResponse(holderAgents(accounts, open, Workspaces.userIdOf(principalKey), ownerFilter = userId)))
    }

    private fun mayReadHolders(open: OpenWorkspace, principalKey: String): Boolean =
        open.service.visibilityOf(principalKey).role == io.hiki.core.access.WorkspaceRole.Admin

    /**
     * The [io.hiki.server.accounts.AgentDirectory.onAgentsDeleted] hook: `RemoveAgentAccess` in every workspace listed
     * for each deleted agent (pre-authorized: the deletion was), as the owner of the agent's grants is gone.
     */
    suspend fun removeGrants(deleted: List<Pair<AgentId, List<String>>>) {
        for ((agentId, workspaceIds) in deleted) {
            for (workspaceId in workspaceIds) {
                workspaces.registry.withWorkspace(workspaceId) { open ->
                    val access = open.service.accessSnapshot.tree.access
                    val holds = agentId in access.agentGrants || access.entries.values.any { Subject.Agent(agentId) in it } ||
                        access.typeGrants.values.any { Subject.Agent(agentId) in it }
                    if (holds) {
                        open.service.applyAccessCommand(agentKeyOf(agentId), AccessCommand.RemoveAgentAccess(agentId), preAuthorized = true)
                        workspaces.reconcile(open)
                    }
                }
            }
        }
    }

    private fun refusalOf(reason: io.hiki.core.access.CommandRefusalReason): OrgResult<Nothing> {
        val name = reason.name.replaceFirstChar { it.lowercase() }
        return when (reason.refusal) {
            io.hiki.core.access.Refusal.NotFound -> OrgResult.NotFound
            io.hiki.core.access.Refusal.ReadOnly -> OrgResult.Refused(name)
            else -> OrgResult.NotPossible(name)
        }
    }

    companion object {
        fun agentKeyOf(agentId: AgentId): String = AGENT_PREFIX + agentId.value

        /** An agent id no agent has: what the consent asks core whether a grant *would* be allowed (the agent isn't made yet). */
        private val PROBE_AGENT = AgentId("00000000-0000-0000-0000-000000000000")
    }
}

internal fun AccessLevel.wire(): String = name.lowercase()

/**
 * The agents with access in [open] (entries or a workspace-level grant), resolved on core's path, for "Who has access"
 * ([WorkspaceAccess.holders]) and a member's agents ([ownerFilter]). [callerId]'s own agents read "Your agent".
 */
internal suspend fun holderAgents(accounts: Accounts, open: OpenWorkspace, callerId: UserId?, ownerFilter: UserId? = null): List<HolderAgent> {
    val principals = open.principals as? AccountPrincipals ?: return emptyList()
    val tree = open.service.accessSnapshot.tree
    val named = LinkedHashSet<AgentId>()
    for (entries in tree.access.entries.values) for (subject in entries.keys) if (subject is Subject.Agent) named += subject.agentId
    named += tree.access.agentGrants.keys
    val rows = ArrayList<HolderAgent>()
    var titles: Map<PageId, Pair<String, Boolean>>? = null
    for (agentId in named) {
        val record = principals.agent(agentId) ?: continue
        if (ownerFilter != null && record.ownerUserId != ownerFilter) continue
        val facts = principals.factsOf(AgentService.agentKeyOf(agentId), tree.access, tree.settings)
        val levels = io.hiki.core.access.resolveAll(facts, tree)
        val visible = levels.visiblePages.filter { tree.descriptionOf(it) == null }
        val grant = tree.access.agentGrants[agentId]
        if (visible.isEmpty() && grant == null) continue
        val pageTitles = titles ?: open.service.pageFacts(tree.pageIds()).also { titles = it }
        val own = Subject.Agent(agentId)
        val owner = accounts.user(record.ownerUserId)
        rows += HolderAgent(
            agentId = agentId.value,
            name = record.name,
            ownerUserId = record.ownerUserId.value,
            ownerName = owner?.displayName ?: "Unknown user",
            pageCount = visible.size,
            editableCount = visible.count { levels.levelOf(it) >= AccessLevel.Edit },
            wholeWorkspace = grant != null,
            wholeWorkspaceLevel = grant?.wire(),
            pages = visible.map { pageId ->
                HolderPage(pageId.value, pageTitles[pageId]?.first?.takeIf { it.isNotEmpty() }, levels.levelOf(pageId).wire(), explicit = own in tree.entries(pageId))
            }.sortedWith(compareBy({ it.title?.lowercase() ?: "" }, { it.pageId })),
            yours = record.ownerUserId == callerId,
        )
    }
    return rows.sortedBy { it.name.lowercase() }
}
