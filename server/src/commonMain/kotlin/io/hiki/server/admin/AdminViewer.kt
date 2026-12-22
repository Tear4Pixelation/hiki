package io.hiki.server.admin

import io.hiki.core.access.AgentId
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AgentKeyStatuses
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminAccountPaths
import io.hiki.server.accounts.AdminViewers
import io.hiki.server.accounts.AgentDirectory
import io.hiki.server.accounts.AgentKeyRecord
import io.hiki.server.accounts.AgentRecord
import io.hiki.server.accounts.AuthenticatedSession
import io.hiki.server.accounts.Organization
import io.hiki.server.accounts.User
import io.hiki.server.accounts.UserStatus
import io.hiki.server.workspaces.AgentService
import io.hiki.server.workspaces.OrgResult
import io.hiki.server.workspaces.Organizations
import kotlin.time.Instant
import io.hiki.server.accounts.AdminViewer as AccountsAdminViewer

/**
 * Who is looking at `/admin` (ui-admin-merged.md "Common rules": two kinds of viewer, never both). The account decides
 * the sections; there is no scope switcher.
 */
sealed interface AdminViewer {
    val session: AuthenticatedSession

    /**
     * The server's sections (§1): the admin account, or ([transitional]) a person's account that still holds the server
     * role because no admin account exists yet (§4 "Not now"): it sees the same sections with a warning saying so.
     */
    class AdminAccount(override val session: AuthenticatedSession, val transitional: Boolean = false) : AdminViewer

    /** An Owner or Admin of the server's one organization, with their normal account (§2, §3). */
    class OrganizationAdmin(override val session: AuthenticatedSession, val organization: Organization, val role: OrgRole) : AdminViewer {
        val isOwner: Boolean get() = role == OrgRole.Owner
    }
}

/** One agent of the overview (§3): counts only, never page titles. [pages] is null where only workspaces are known. */
class AgentOverview(
    val agentId: String,
    val name: String,
    val ownerUserId: UserId,
    val ownerName: String,
    val keys: List<AgentKeyOverview>,
    val workspaces: Int,
    val pages: Int?,
    /** M9.8: its live OAuth connections (counts only, and the checked domains: "Connected via claude.ai"). */
    val connections: Int = 0,
    val connectedVia: List<String> = emptyList(),
    val connectionLastUsedAt: Instant? = null,
) {
    val lastUsedAt: Instant? get() = (keys.mapNotNull { it.lastUsedAt } + listOfNotNull(connectionLastUsedAt)).maxOrNull()
}

/** One working key of an agent (revoked and expired keys are left out). */
class AgentKeyOverview(val id: String, val name: String, val lastUsedAt: Instant?, val expiresAt: Instant?)

/** What a change of [AdminDirectory] answered. */
sealed interface AdminChange {
    /** Done; [count] is what changed (keys revoked), 0 where nothing is counted. */
    data class Done(val count: Int = 0) : AdminChange

    /** The organization would be left without an Owner: "Make someone else Owner first". */
    data object LastOwner : AdminChange

    data object NotFound : AdminChange

    /** The actor may not do it (an Admin making an Owner). */
    data object Refused : AdminChange

    /** The actor's session entered no password in the last 10 minutes: the page asks "Confirm it's you" first. */
    data object ReauthRequired : AdminChange
}

/**
 * **What the admin pages ask of the accounts backend** (M9.7). The pages ask only this; [AccountsAdminDirectory]
 * answers from `io.hiki.server.accounts` ([AdminViewers], `Organizations`' Owners rules, [AgentService]).
 *
 * - [viewerOf]: the admin account (or a person still holding the server role) → [AdminViewer.AdminAccount]; a person who
 *   is Owner or Admin of the organization → [AdminViewer.OrganizationAdmin]; anyone else null (the pages answer 404).
 *   Never both for one session.
 * - [makeOwner] / [removeOwner]: by the admin account or an Owner (the pages check the viewer first); never below one Owner
 *   ([AdminChange.LastOwner]); audited in the server's and the organization's logs.
 * - [isOnlyOwner]: the last-Owner guard of Disable and Delete on an account page.
 * - [signOutPath]: where the admin account's footer button signs out (its own cookie only; a person's session stays).
 * - The agents: every live agent with its working keys; revoking stops keys at once and keeps the agents' access.
 */
interface AdminDirectory {
    suspend fun viewerOf(session: AuthenticatedSession): AdminViewer?

    /** Where [session]'s Sign out posts (with the CSRF token): the admin account's own `/admin/logout`, else `/logout`. */
    fun signOutPath(session: AuthenticatedSession): String = "/logout"

    /** The server's one organization (accounts.md item 14), or null before setup made it. */
    suspend fun organization(): Organization?

    /** The organization's Owners, by name. */
    suspend fun owners(): List<User>

    /** Every account's role in the organization (members only; guests and outsiders are missing). */
    suspend fun organizationRoles(): Map<UserId, OrgRole>

    suspend fun isOnlyOwner(userId: UserId): Boolean = owners().let { owners -> owners.size == 1 && owners.single().id == userId }

    /** True once the admin account exists (until then a person's account runs the server, §4 "Not now"). */
    suspend fun hasAdminAccount(): Boolean = true

    /**
     * True if [userId]'s own account ran the server until the admin account took over (§4: its Overview says where the
     * server pages went).
     */
    suspend fun ranTheServerBefore(userId: UserId): Boolean = false

    suspend fun makeOwner(actor: Actor.Person, target: UserId, ipCoarse: String?): AdminChange

    /** Removes [target] as Owner; they become [newRole] (Admin or Member). */
    suspend fun removeOwner(actor: Actor.Person, target: UserId, newRole: OrgRole, ipCoarse: String?): AdminChange

    /** Every live agent on the server with its working keys (the admin account's counts); [AgentOverview.pages] null. */
    suspend fun agents(): List<AgentOverview>

    /** The organization's people's agents with the workspaces and pages each reaches now (counts; §3). */
    suspend fun organizationAgents(): List<AgentOverview> = agents()

    /** Revokes every working key of one agent; [AdminChange.Done.count] is the keys revoked. */
    suspend fun revokeAgentKeys(actor: Actor, agentId: String): AdminChange

    /** Revokes every working key of [owner]'s agents. */
    suspend fun revokeAgentKeysOf(actor: Actor, owner: UserId): AdminChange

    /** Revokes every working agent key on the server (the admin account's "Revoke all agent keys"). */
    suspend fun revokeAllAgentKeys(actor: Actor): AdminChange
}

/**
 * The admin pages' [AdminDirectory] on M9.7's accounts work: viewers from [AdminViewers], Owners through
 * [Organizations.makeOwner] / [Organizations.removeOwner] (the admin account acts as the server admin), agents through
 * [AgentService] (the organization's overview with page counts; revoking as an administrator).
 */
class AccountsAdminDirectory(
    private val accounts: Accounts,
    private val organizations: Organizations,
    private val agentService: AgentService,
) : AdminDirectory {
    override suspend fun viewerOf(session: AuthenticatedSession): AdminViewer? = when (val viewer = AdminViewers.of(accounts, session)) {
        is AccountsAdminViewer.AdminAccount -> AdminViewer.AdminAccount(session)
        is AccountsAdminViewer.TransitionalServerAdmin -> AdminViewer.AdminAccount(session, transitional = true)
        is AccountsAdminViewer.OrganizationAdministrator -> organization()?.takeIf { it.id == viewer.orgId }?.let { AdminViewer.OrganizationAdmin(session, it, viewer.role) }
        is AccountsAdminViewer.Nobody -> null
    }

    override fun signOutPath(session: AuthenticatedSession): String = if (session.user.isAdminAccount) AdminAccountPaths.LOGOUT else "/logout"

    override suspend fun organization(): Organization? = accounts.organizations.serverOrganization()

    override suspend fun owners(): List<User> {
        val organization = organization() ?: return emptyList()
        return accounts.organizations.members(organization.id).filter { it.role == OrgRole.Owner && it.user.status != UserStatus.Deleted }
            .map { it.user }.sortedBy { it.displayName.lowercase() }
    }

    override suspend fun organizationRoles(): Map<UserId, OrgRole> {
        val organization = organization() ?: return emptyMap()
        return accounts.organizations.members(organization.id).associate { it.user.id to it.role }
    }

    override suspend fun hasAdminAccount(): Boolean = accounts.adminAccount() != null

    /** The transition moved the server role off this account (`user.roleChanged` with reason `adminAccount`). */
    override suspend fun ranTheServerBefore(userId: UserId): Boolean = accounts.database.transaction {
        count(
            "SELECT COUNT(*) FROM audit_events WHERE action = 'user.roleChanged' AND target_kind = 'user' AND target_id = ? AND detail_json LIKE ?",
            userId.value, "%\"reason\":\"adminAccount\"%",
        ) > 0
    }

    /** True if [actor] runs the server (the admin account, or a person still holding the server role). */
    private suspend fun runsTheServer(actor: Actor): Boolean {
        val person = actor as? Actor.Person ?: return actor == Actor.Cli || actor == Actor.System
        val user = accounts.user(person.userId) ?: return false
        return user.isAdminAccount || user.isTransitionalServerAdmin
    }

    override suspend fun makeOwner(actor: Actor.Person, target: UserId, ipCoarse: String?): AdminChange {
        val organization = organization() ?: return AdminChange.NotFound
        return changeOf(organizations.makeOwner(organization.id, actor, target, asServerAdmin = runsTheServer(actor), ipCoarse = ipCoarse))
    }

    override suspend fun removeOwner(actor: Actor.Person, target: UserId, newRole: OrgRole, ipCoarse: String?): AdminChange {
        if (newRole != OrgRole.Admin && newRole != OrgRole.Member) return AdminChange.Refused
        val organization = organization() ?: return AdminChange.NotFound
        val result = organizations.removeOwner(organization.id, actor, target, newRole, asServerAdmin = runsTheServer(actor), ipCoarse = ipCoarse)
        // Stepping down answers the member list to someone who may no longer read it: the role decides.
        if (result !is OrgResult.NotPossible && organizations.roleOf(organization.id, target) == newRole) return AdminChange.Done()
        return changeOf(result)
    }

    private fun changeOf(result: OrgResult<*>): AdminChange = when (result) {
        is OrgResult.Done -> AdminChange.Done()
        is OrgResult.NotPossible -> if (result.reason == "lastOwner") AdminChange.LastOwner else AdminChange.Refused
        OrgResult.NotFound -> AdminChange.NotFound
        OrgResult.ReauthRequired -> AdminChange.ReauthRequired
        else -> AdminChange.Refused
    }

    override suspend fun agents(): List<AgentOverview> {
        val agents = accounts.agents.ensureLoaded().all.toList()
        val keys = accounts.agents.keysOfAgents(agents.map { it.id }.toSet())
        val connections = accounts.oauth.connectionOverview(agents.map { it.id })
        val ownerNames = HashMap<UserId, String>()
        return agents.map { agent ->
            val ownerName = ownerNames.getOrPut(agent.ownerUserId) { accounts.user(agent.ownerUserId)?.displayName ?: "?" }
            overviewOf(agent, ownerName, keys[agent.id].orEmpty(), accounts.agents.workspacesOf(agent.id).size, pages = null, connections[agent.id])
        }.sortedWith(compareBy({ it.ownerName.lowercase() }, { it.name.lowercase() }))
    }

    override suspend fun organizationAgents(): List<AgentOverview> {
        val organization = organization() ?: return emptyList()
        val rows = agentService.organizationOverview(organization.id).agents
        val roster = accounts.agents.ensureLoaded()
        val keys = accounts.agents.keysOfAgents(rows.map { AgentId(it.agentId) }.toSet())
        val connections = accounts.oauth.connectionOverview(rows.map { AgentId(it.agentId) })
        return rows.mapNotNull { row ->
            val agent = roster.agent(AgentId(row.agentId)) ?: return@mapNotNull null
            overviewOf(agent, row.ownerDisplayName, keys[agent.id].orEmpty(), row.workspaceCount, row.pageCount, connections[agent.id])
        }
    }

    private fun overviewOf(
        agent: AgentRecord, ownerName: String, keys: List<AgentKeyRecord>, workspaces: Int, pages: Int?, connections: io.hiki.server.accounts.ConnectionOverview?,
    ): AgentOverview {
        val now = accounts.clock.now()
        return AgentOverview(
            agent.id.value, agent.name, agent.ownerUserId, ownerName,
            keys.filter { it.status(now) == AgentKeyStatuses.ACTIVE }.map { AgentKeyOverview(it.id, it.name, it.lastUsedAt, it.expiresAt) },
            workspaces, pages,
            connections = connections?.count ?: 0, connectedVia = connections?.via.orEmpty(), connectionLastUsedAt = connections?.lastUsedAt,
        )
    }

    /** The organization an Owner or Admin acts in (null: [actor] runs the server and acts on every agent). */
    private suspend fun organizationScopeOf(actor: Actor): OrgId? = if (runsTheServer(actor)) null else organization()?.id

    override suspend fun revokeAgentKeys(actor: Actor, agentId: String): AdminChange {
        val id = AgentId(agentId)
        accounts.agents.ensureLoaded().agent(id) ?: return AdminChange.NotFound
        val revoked = when (val orgId = organizationScopeOf(actor)) {
            null -> accounts.agents.revokeKeysAsAdministrator(AgentDirectory.KeyScope.OfAgent(id), actor)
            else -> agentService.revokeAgentKeys(orgId, id, actor)
        }
        return revoked?.let { AdminChange.Done(it) } ?: AdminChange.NotFound
    }

    override suspend fun revokeAgentKeysOf(actor: Actor, owner: UserId): AdminChange {
        accounts.user(owner) ?: return AdminChange.NotFound
        val revoked = when (val orgId = organizationScopeOf(actor)) {
            null -> accounts.agents.revokeKeysAsAdministrator(AgentDirectory.KeyScope.OfOwner(owner), actor)
            else -> agentService.revokePersonsAgentKeys(orgId, owner, actor)
        }
        return revoked?.let { AdminChange.Done(it) } ?: AdminChange.NotFound
    }

    override suspend fun revokeAllAgentKeys(actor: Actor): AdminChange {
        if (!runsTheServer(actor)) return AdminChange.Refused
        return AdminChange.Done(agentService.revokeAllAgentKeys(actor))
    }
}
