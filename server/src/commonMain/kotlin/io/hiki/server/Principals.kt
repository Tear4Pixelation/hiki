package io.hiki.server

import io.hiki.core.access.AccessState
import io.hiki.core.access.BlockedBy
import io.hiki.core.access.GroupId
import io.hiki.core.access.LinkId
import io.hiki.core.access.Membership
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.WorkspaceOwner
import io.hiki.core.access.membershipFacts
import io.hiki.core.access.resolveMembership
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings

/**
 * Who a principal key is in one workspace (docs/accounts.md A14 `PrincipalFacts`, A18 `principal_key`): `u:<userId>`
 * for a signed-in user, `l:<linkId>` for an anonymous link holder. The facts are built from the same access snapshot
 * the request is filtered with, so a role change and a feed never mix two moments.
 *
 * **Seam for M8.4–M8.6:** sessions name the principal; organization roles add `OrgMembers` subjects and implicit
 * admins; links contribute only while their conditions hold (A24). Until then:
 * - [LOCAL_OWNER_PRINCIPAL] (`u:local`, the holder of the access token) is the workspace's owner: an Admin;
 * - `u:<id>` holds `User(id)`, plus `WorkspaceMembers` and its role if `access_members` lists it, plus the link
 *   subjects [linksOf] gives it (a signed-in user who kept links, A25);
 * - `l:<id>` holds `Link(id)` only, never a role;
 * - any other key holds nothing (an inactive principal: it sees nothing and may do nothing).
 */
fun interface PrincipalDirectory {
    fun factsOf(principalKey: String, access: AccessState, settings: WorkspaceSettings): PrincipalFacts

    /**
     * The pages [principalKey] hid from Shared with me in this workspace (§7a GR5): subtracted from its feed
     * (`feedVisibility(facts, tree, hidden)`), never added. Empty for everyone but signed-in users of a hosted server.
     */
    fun hiddenPagesOf(principalKey: String): Set<io.hiki.core.model.PageId> = emptySet()

    /**
     * A refusal for [command] that no authorization can lift, checked by the writer after the actor's authorization
     * (pre-authorized server commands included): guest accounts' caps (guest-accounts.md §6, ★Q5,
     * [io.hiki.core.access.CommandRefusalReason.GuestCap]). Null: nothing against it.
     */
    fun capRefusalOf(command: io.hiki.core.access.AccessCommand): io.hiki.core.access.CommandRefusalReason? = null

    companion object {
        /** The rules above, with no kept links. */
        val LOCAL: PrincipalDirectory = LocalPrincipals()
    }
}

/** [PrincipalDirectory] until accounts exist; [linksOf] stands in for M8.5's kept links (tests use it). */
class LocalPrincipals(private val linksOf: (UserId) -> Set<LinkId> = { emptySet() }) : PrincipalDirectory {
    override fun factsOf(principalKey: String, access: AccessState, settings: WorkspaceSettings): PrincipalFacts = when {
        principalKey == LOCAL_OWNER_PRINCIPAL ->
            PrincipalFacts(setOf(Subject.User(UserId(LOCAL_OWNER_USER))), WorkspaceRole.Admin, settings)
        principalKey.startsWith(USER_PREFIX) && principalKey.length > USER_PREFIX.length -> {
            val userId = UserId(principalKey.removePrefix(USER_PREFIX))
            // §7a GR13: a workspace block (the access state's) beats everything, here too.
            if (userId in access.blocked) {
                PrincipalFacts(setOf(Subject.User(userId)), null, settings, blocked = BlockedBy.Workspace)
            } else {
                val role = access.members[userId]
                val subjects = LinkedHashSet<Subject>()
                subjects += Subject.User(userId)
                if (role != null) subjects += Subject.WorkspaceMembers
                linksOf(userId).mapTo(subjects) { Subject.Link(it) }
                PrincipalFacts(subjects, role, settings)
            }
        }
        principalKey.startsWith(LINK_PREFIX) && principalKey.length > LINK_PREFIX.length ->
            PrincipalFacts(setOf(Subject.Link(LinkId(principalKey.removePrefix(LINK_PREFIX)))), null, settings)
        else -> PrincipalFacts(emptySet(), null, settings, active = false)
    }

    companion object {
        const val USER_PREFIX = "u:"
        const val LINK_PREFIX = "l:"

        /** The user id of the local owner (`u:local`). */
        const val LOCAL_OWNER_USER = "local"

        /** The principal key of user [userId] / of link [linkId]. */
        fun userKey(userId: String): String = USER_PREFIX + userId
        fun linkKey(linkId: String): String = LINK_PREFIX + linkId
    }
}

/**
 * Hosted mode's [PrincipalDirectory] for **one workspace** (M8.4b: `WorkspaceRegistry` builds one per open workspace):
 * the seam between M8.4a's sessions and M8.3's resolution. Principal keys come from the authenticated session
 * ([Principal.User.principalKey], `u:<userId>` of `accounts.db`), never from a header:
 *
 * - [owner], the user who owns this personal workspace in `accounts.db`, is its implicit, irremovable Admin (A9). After
 *   A12's migration that is the first admin for the workspace the server held before;
 * - [LOCAL_OWNER_PRINCIPAL] (`u:local`) is nobody: the access token stops working (A12 (22)), so it holds nothing;
 * - every other key follows [LocalPrincipals]' rules (`access_members` role, `User(id)` grants, `l:<id>` its link).
 *
 * [factsOf] runs on the sync service's threads and never queries. **Organizations (M8.6):** in a workspace owned by
 * [organization], users resolve through core `resolveMembership` with their role in that organization from [orgRoles]
 * (the in-memory roster): its Owners and Admins are implicit Admins ("Admins via <org>", A30), its members hold
 * `OrgMembers(organization)`, and a stored member row counts only while its user is still an organization member. A role
 * in any other organization is never looked up here.
 */
class AccountPrincipals(
    /** The owning user of a personal workspace; null for an organization workspace or none. */
    val owner: UserId?,
    private val rules: LocalPrincipals = LocalPrincipals(),
    /** The owning organization of an organization workspace; null for a personal one. */
    val organization: OrgId? = null,
    /** The role of a user in [organization] now (the roster in memory; never a query). */
    private val orgRoles: (OrgId, UserId) -> OrgRole? = { _, _ -> null },
    /** This workspace's id (M8.5: links are per workspace); null in tests without links. */
    val workspaceId: String? = null,
    /** Every share link's conditions now (M8.5, the in-memory `LinkRoster`; never a query). */
    private val links: () -> io.hiki.server.accounts.LinkRoster = { io.hiki.server.accounts.LinkRoster.EMPTY },
    private val clock: kotlin.time.Clock = kotlin.time.Clock.System,
    /** Every group's members and every organization block now (M8.7, the in-memory `GroupRoster`; never a query). */
    private val groups: () -> io.hiki.server.accounts.GroupRoster = { io.hiki.server.accounts.GroupRoster.EMPTY },
    /** A user's hidden page ids in a workspace (M8.7 GR-M6, the in-memory hidden sets; never a query). */
    private val hiddenPages: (UserId, String) -> Set<String> = { _, _ -> emptySet() },
    /** The server's one organization now (item 14, the in-memory `OrgRoster`; never a query); null before setup. */
    private val serverOrganization: () -> OrgId? = { null },
    /** Every live agent of an active owner now (M9.4, the in-memory `AgentRoster`; never a query). */
    private val agents: () -> io.hiki.server.accounts.AgentRoster = { io.hiki.server.accounts.AgentRoster.EMPTY },
    /** Every guest account now (guest-accounts.md, the in-memory set; never a query). */
    private val guestAccounts: () -> Set<UserId> = { emptySet() },
) : PrincipalDirectory {
    /** True if [userId] is a guest account (guest-accounts.md §1). */
    fun isGuestAccount(userId: UserId): Boolean = userId in guestAccounts()

    /**
     * Guest accounts' caps (guest-accounts.md §6, ★Q5): no Full entry or type grant for them, no workspace role above
     * Editor. Everything else (removals, restrictions, lower levels) is untouched.
     */
    override fun capRefusalOf(command: io.hiki.core.access.AccessCommand): io.hiki.core.access.CommandRefusalReason? {
        val guests = guestAccounts()
        if (guests.isEmpty()) return null
        val capped = when (command) {
            is io.hiki.core.access.AccessCommand.SetEntry ->
                (command.subject as? Subject.User)?.userId in guests && command.level == io.hiki.core.access.AccessLevel.Full
            is io.hiki.core.access.AccessCommand.SetTypeGrant ->
                (command.subject as? Subject.User)?.userId in guests && command.pages == io.hiki.core.access.AccessLevel.Full
            is io.hiki.core.access.AccessCommand.SetMember -> command.userId in guests && command.role == WorkspaceRole.Admin
            else -> false
        }
        return if (capped) io.hiki.core.access.CommandRefusalReason.GuestCap else null
    }

    override fun hiddenPagesOf(principalKey: String): Set<io.hiki.core.model.PageId> {
        val userId = userIdOf(principalKey) ?: return emptySet()
        val workspace = workspaceId ?: return emptySet()
        return hiddenPages(userId, workspace).mapTo(LinkedHashSet()) { io.hiki.core.model.PageId(it) }
    }

    private val ownerKey: String? = owner?.let { LocalPrincipals.userKey(it.value) }

    /** True if [principalKey] is this workspace's owner. */
    fun isOwner(principalKey: String): Boolean = ownerKey == principalKey

    /** [userId]'s role in the owning organization now, or null (personal workspaces, outsiders). */
    fun orgRoleOf(userId: UserId): OrgRole? = organization?.let { orgRoles(it, userId) }

    /** True if [principalKey] is an Owner or Admin of the owning organization: an implicit Admin here (A30). */
    fun isImplicitOrgAdmin(principalKey: String): Boolean {
        val userId = userIdOf(principalKey) ?: return false
        return orgRoleOf(userId)?.administers == true
    }

    /** Who owns this workspace, as core resolution names it. */
    val workspaceOwner: WorkspaceOwner
        get() = when {
            organization != null -> WorkspaceOwner.Organization(organization)
            owner != null -> WorkspaceOwner.Person(owner)
            // No registry owner (tests, a half-registered file): stored roles only, as before M8.6.
            else -> WorkspaceOwner.Unregistered
        }

    /** True for a personal workspace (a registry owner, no organization): pages only for everyone but the owner (M9.2). */
    val isPersonal: Boolean get() = organization == null && owner != null

    /**
     * The organization whose groups are usable for page entries here (accounts.md 16, M9.2), for core `groupUsableIn`:
     * in a personal workspace, the server's organization when the owner is a member of it (always: M9.7 removed M9.2's
     * setting "Members may share personal pages with groups"; the owner is a member of it (Owner, Admin or Member; not a guest) who isn't blocked from it; null otherwise (and
     * always null in shared workspaces, where the owning organization's groups are usable anyway).
     */
    val personalOrgGroups: OrgId?
        get() {
            if (!isPersonal) return null
            val orgId = serverOrganization() ?: return null
            val roster = groups()
            val ownerId = owner ?: return null
            if (orgRoles(orgId, ownerId)?.isMember != true || roster.isOrgBlocked(orgId, ownerId)) return null
            return orgId
        }

    /** Whether a group of [scope] is usable here (core `groupUsableIn` with [personalOrgGroups]). */
    fun isGroupUsable(scope: io.hiki.core.access.GroupScope): Boolean {
        val workspace = workspaceId ?: return false
        return io.hiki.core.access.groupUsableIn(scope, workspaceOwner, workspace, personalOrgGroups)
    }

    /**
     * Why [userId] is blocked here, or null (§7a GR13): the owning organization's block (`org_blocks`, from the roster)
     * first, then this workspace's (`access_blocks`, from the file's access state).
     */
    fun blockOf(userId: UserId, access: AccessState): BlockedBy? = when {
        organization != null && groups().isOrgBlocked(organization, userId) -> BlockedBy.Org(organization)
        userId in access.blocked -> BlockedBy.Workspace
        else -> null
    }

    /**
     * [userId]'s groups usable here with each one's workspace role (`access_group_members`; null: none) (§7a GR2): only
     * this workspace's own groups and, in an organization workspace, the owning organization's; in a personal workspace
     * also the server's organization groups ([personalOrgGroups], M9.2).
     *
     * **Organization blocks in a personal workspace (M9.2):** the workspace isn't the organization's, so an organization
     * block doesn't block anyone there ([blockOf]); but it ends everything the organization gives them, so a user blocked
     * from the server's organization never holds its groups' subjects here. Their direct shares and the owner's
     * personal groups still apply (only the owner decides those).
     */
    fun groupsOf(userId: UserId, access: AccessState): Map<GroupId, WorkspaceRole?> {
        val workspace = workspaceId ?: return emptyMap()
        val roster = groups()
        val personalOrg = personalOrgGroups
        val usable = roster.usableGroupsOf(userId, workspaceOwner, workspace, personalOrg)
        val kept = if (personalOrg != null && roster.isOrgBlocked(personalOrg, userId)) {
            usable.filterTo(LinkedHashSet()) { groupId -> roster.group(groupId)?.scope !is io.hiki.core.access.GroupScope.Org }
        } else {
            usable
        }
        return kept.associateWith { access.groupRoles[it] }
    }

    /**
     * May [userId] add their agents in this workspace (accounts.md 17, M9.3)? Core `resolveMembership` rule 7: Admins
     * always, else their own or a usable group's flag; a block beats it; in a personal workspace only the owner.
     */
    fun mayAddAgents(userId: UserId, access: AccessState): Boolean = membershipOf(userId, access).mayAddAgents

    /** Everything core resolution reads for [userId] here, as a value (core `MembershipInputs`: previews, what-ifs). */
    fun inputsOf(userId: UserId, access: AccessState, settings: WorkspaceSettings): io.hiki.core.access.MembershipInputs {
        val kept = workspaceId?.let { links().activeKeptLinks(userId, it, orgRoleOf(userId), clock.now()) }.orEmpty()
        return io.hiki.core.access.MembershipInputs(
            userId, workspaceOwner, access.members[userId], orgRoleOf(userId), groupsOf(userId, access), blockOf(userId, access), kept.toSet(), settings,
            agentFlags = access.mayAddAgents,
            linkPropertyDefaults = linkPropertyDefaults(kept),
        )
    }

    /** The audience defaults of [linkIds] where their entries store no property access (A16, 2026-11-21). */
    private fun linkPropertyDefaults(linkIds: Collection<LinkId>): Map<LinkId, io.hiki.core.access.PropertyAccess> {
        if (linkIds.isEmpty()) return emptyMap()
        val roster = links()
        return linkIds.associateWith { io.hiki.core.access.defaultLinkPropertyAccess(roster.link(it)?.audience) }
    }

    /** Who [userId] is here before page entries (core `resolveMembership`): stored role, organization role, groups, block. */
    fun membershipOf(userId: UserId, access: AccessState): Membership =
        resolveMembership(userId, workspaceOwner, access.members[userId], orgRoleOf(userId), groupsOf(userId, access), blockOf(userId, access), access.mayAddAgents)

    /**
     * M8.5 (A13, A24, A25): `l:<id>` holds `Link(id)` only while that link is a link of **this** workspace whose
     * conditions hold now (active, not expired, its audience allowed) and whose audience is Anyone (only Anyone links
     * have anonymous holders); otherwise it holds nothing. A signed-in user also holds `Link(id)` for every link they
     * kept here that works now and whose audience they meet (A25 proposed (45)).
     */
    override fun factsOf(principalKey: String, access: AccessState, settings: WorkspaceSettings): PrincipalFacts {
        if (principalKey == LOCAL_OWNER_PRINCIPAL) return PrincipalFacts(emptySet(), null, settings, active = false)
        if (principalKey.startsWith(LocalPrincipals.LINK_PREFIX)) return linkHolderFacts(principalKey, settings)
        if (principalKey.startsWith(AGENT_PREFIX)) return agentFacts(principalKey, access, settings)
        val userId = userIdOf(principalKey) ?: return rules.factsOf(principalKey, access, settings)
        val facts = membershipFacts(membershipOf(userId, access), settings).let { if (userId in guestAccounts()) guestCapped(it) else it }
        // A block beats a held link too (GR13): kept links are never added to a blocked principal.
        if (facts.blocked != null) return facts
        val workspace = workspaceId ?: return facts
        val kept = links().activeKeptLinks(userId, workspace, orgRoleOf(userId), clock.now())
        if (kept.isEmpty()) return facts
        return facts.copy(subjects = facts.subjects + kept.map { Subject.Link(it) }, linkPropertyDefaults = linkPropertyDefaults(kept))
    }

    /**
     * A guest account's facts (guest-accounts.md §6, ★Q5): every page level at most Can edit, a role at most Editor (a
     * stored Admin row, written before the cap or by hand, counts as Editor). Its agents inherit the cap (owner cap).
     */
    private fun guestCapped(facts: PrincipalFacts): PrincipalFacts = facts.copy(
        workspaceRole = if (facts.workspaceRole == WorkspaceRole.Admin) WorkspaceRole.Editor else facts.workspaceRole,
        levelCap = io.hiki.core.access.AccessLevel.Edit,
    )

    /**
     * M9.4 (accounts.md 17): `a:<id>` is a live agent of an active owner ([agents]); its facts carry its owner's facts
     * here (the owner cap) and its workspace-level grant (`access_agent_grants`). Anything else holds nothing.
     */
    private fun agentFacts(principalKey: String, access: AccessState, settings: WorkspaceSettings): PrincipalFacts {
        val agentId = io.hiki.core.access.AgentId(principalKey.removePrefix(AGENT_PREFIX))
        val agent = agents().agent(agentId) ?: return PrincipalFacts(emptySet(), null, settings, active = false)
        val owner = factsOf(LocalPrincipals.userKey(agent.ownerUserId.value), access, settings)
        return io.hiki.core.access.agentPrincipalFacts(agentId, agent.ownerUserId, owner, access.agentGrants[agentId], settings)
    }

    /** The agents of [userId] (live, owner active), for the share dialog's Add agent menu and the members' agent lists. */
    fun agentsOf(userId: UserId): List<io.hiki.server.accounts.AgentRecord> = agents().agentsOf(userId)

    /** One live agent, or null. */
    fun agent(agentId: io.hiki.core.access.AgentId): io.hiki.server.accounts.AgentRecord? = agents().agent(agentId)

    private fun linkHolderFacts(principalKey: String, settings: WorkspaceSettings): PrincipalFacts {
        val inactive = PrincipalFacts(emptySet(), null, settings, active = false)
        val workspace = workspaceId ?: return inactive
        val linkId = LinkId(principalKey.removePrefix(LocalPrincipals.LINK_PREFIX))
        val roster = links()
        val link = roster.link(linkId) ?: return inactive
        if (link.audience != io.hiki.core.accounts.LinkAudiences.ANYONE || !roster.contributes(linkId, workspace, clock.now())) return inactive
        return PrincipalFacts(
            setOf(Subject.Link(linkId)), null, settings,
            linkPropertyDefaults = mapOf(linkId to io.hiki.core.access.defaultLinkPropertyAccess(link.audience)),
        )
    }

    private fun userIdOf(principalKey: String): UserId? {
        if (!principalKey.startsWith(LocalPrincipals.USER_PREFIX) || principalKey == LOCAL_OWNER_PRINCIPAL) return null
        return UserId(principalKey.removePrefix(LocalPrincipals.USER_PREFIX)).takeIf { it.value.isNotEmpty() }
    }
}
