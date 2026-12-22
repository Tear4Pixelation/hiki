package io.hiki.core.access

/**
 * Organizations in the permission model (docs/accounts.md A8–A10, A30): who a user is in one workspace before any page
 * entry is read. Pure, common code, like [resolveAccess]: the server's principal directory builds [PrincipalFacts] with
 * [membershipFacts], and the tests compare it with a naive oracle.
 */

/**
 * A user's role in an organization (A8):
 * - [Owner] (at least one): everything an Admin can, plus owners and admins, rename and delete the organization;
 * - [Admin]: members, guests, workspaces, settings, links; **an implicit Admin of every organization workspace** (A30);
 * - [Member]: sees Open and Closed organization workspaces in the directory, joins Open ones, may create workspaces if
 *   the organization allows it;
 * - [Guest]: nothing at organization level; access through page or type grants and through the workspaces they were
 *   added to as guests (a stored member row; the user's decision of 2026-11-17), tracked from both.
 */
enum class OrgRole {
    Owner,
    Admin,
    Member,
    Guest,
    ;

    /** Owners and Admins administer the organization and are implicit Admins of its workspaces. */
    val administers: Boolean get() = this == Owner || this == Admin

    /** Owner, Admin or Member: "everyone in <organization>" (the `OrgMembers` subject, A13). Guests are not. */
    val isMember: Boolean get() = this != Guest

    /** The JSON name: `owner`, `admin`, `member`, `guest`. */
    val wireName: String get() = name.lowercase()

    companion object {
        /** The role of a JSON name, or null. */
        fun ofWire(name: String?): OrgRole? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * Who lists an organization workspace (A9 `orgAccess`, Notion's teamspace types, proposed (18)):
 * - [Open]: listed to every organization member, who may join with the workspace's join role;
 * - [Closed] (the default): listed to every organization member; joining needs an invitation (an Admin adds them);
 * - [Private]: listed only to its own members; invisible to everyone else, organization members included.
 */
enum class OrgAccess {
    Open,
    Closed,
    Private,
    ;

    /** The JSON name: `open`, `closed`, `private`. */
    val wireName: String get() = name.lowercase()

    companion object {
        val DEFAULT: OrgAccess = Closed

        /** The value of a JSON name, or null. */
        fun ofWire(name: String?): OrgAccess? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * Who owns a workspace (A9, accounts.md 15): a user (a **personal** workspace: pages only, never workspace roles for
 * anyone but the owner) or an organization (a **shared** workspace: roles, groups with roles, the members row).
 */
sealed interface WorkspaceOwner {
    data class Person(val userId: UserId) : WorkspaceOwner

    data class Organization(val orgId: OrgId) : WorkspaceOwner

    /**
     * A file without a registry owner (tests and simulations of the server's directory, a half-registered file): stored
     * member and group roles count as they did before M9.2 (accounts.md 15 applies to [Person] workspaces only).
     */
    data object Unregistered : WorkspaceOwner
}

/** Why a user has their workspace role (the members screen's "Owner", "Admin via <organization>", a stored role). */
enum class MembershipSource {
    /** The owner of a personal workspace: implicit, irremovable Admin. */
    OwnerUser,

    /** A stored member row (`access_members`). */
    Direct,

    /** An Owner or Admin of the organization that owns the workspace (A30): implicit Admin, shown "Admins via <org>". */
    OrgAdmin,

    /**
     * A group's workspace role (§7a GR2), higher than any stored role: [Membership.viaGroups] names the groups that give
     * it. A member only through a group is a member (baseline, `WorkspaceMembers`, the members cap).
     */
    Group,
}

/** A user's place in one workspace before page entries: their role, why, and their subjects (A14 `PrincipalFacts`). */
data class Membership(
    /** Null for a guest (page or type grants only) or a stranger. */
    val role: WorkspaceRole?,
    val source: MembershipSource?,
    val subjects: Set<Subject>,
    /** The usable groups whose workspace role counts for the user here (any of them may give [role]); §7a GR2. */
    val viaGroups: Set<GroupId> = emptySet(),
    /** Non-null if the user is blocked here (§7a GR13): then [role] is null and [subjects] hold only `User(u)`. */
    val blocked: BlockedBy? = null,
    /**
     * May they invite their own agents to pages they can edit here (accounts.md 17 "May add agents", M9.3)? Admins
     * always; otherwise their own stored flag or a flag of one of their counting groups; never while blocked; in a
     * personal workspace only the owner. See [resolveMembership] rule 7.
     */
    val mayAddAgents: Boolean = false,
    /** Why [mayAddAgents] (the member page's Why): empty when false or for an Admin. */
    val mayAddAgentsVia: Set<Subject> = emptySet(),
)

/** The higher of two workspace roles ([WorkspaceRole]'s order is Admin first); null counts as none. */
fun higherRole(first: WorkspaceRole?, second: WorkspaceRole?): WorkspaceRole? = when {
    first == null -> second
    second == null -> first
    else -> if (first.ordinal <= second.ordinal) first else second
}

/**
 * Who [userId] is in a workspace owned by [owner], given their stored member role in its file ([storedRole], from
 * `access_members`) and their role in the organization that owns it ([orgRole], null for none). The rules (A8, A9,
 * A13, A30), in order:
 *
 * 1. The owner of a personal workspace is its Admin ([MembershipSource.OwnerUser]); organization roles play no part in
 *    a personal workspace (organization admins never read personal workspaces, A30). **Nobody else has a role in a
 *    personal workspace** (accounts.md 15, M9.2): stored member rows and groups' workspace roles there are ignored
 *    (kept rows of older files simply count for nothing); people and groups reach its pages through page entries only.
 *    A file without a registry owner ([WorkspaceOwner.Unregistered]) keeps the earlier rule: stored and group roles count.
 * 2. In an organization workspace, an Owner or Admin **of that organization** is an Admin
 *    ([MembershipSource.OrgAdmin]). A role in any other organization gives nothing here.
 * 3. A stored member role counts in an organization workspace only while the user is in that organization as a member
 *    (Owner, Admin or Member) **or a guest** (decided 2026-11-17: adding someone outside the organization to one of its
 *    workspaces makes them a guest with that role there). Removing someone from the organization (their row goes)
 *    ends their memberships at once, even before the clean-up commands reach each workspace. In a personal workspace a
 *    stored role never counts (rule 1).
 * 4. Subjects: always `User(userId)`; `WorkspaceMembers` with a role; `OrgMembers(o)` only for the organization `o`
 *    that owns this workspace and only for its members (not guests): an entry naming another organization's members
 *    can never reach anyone here.
 * 5. **Groups (§7a GR2):** [groups] are the user's groups **usable here** (the caller resolves usability,
 *    [groupUsableIn]) with each group's workspace role here (null: page and type grants only). Every one adds
 *    `Group(g)`; their roles never count in a personal workspace (rule 1), in an organization workspace only while the
 *    user is an organization member (not a guest: GR-3, A9's `notInOrganization` rule). The role is the **highest** of the
 *    stored role, the group roles and the implicit Admin; the source is the implicit one, else [MembershipSource.Direct]
 *    when the stored role is the highest (ties go to the person's own role), else [MembershipSource.Group].
 * 6. **Blocks (§7a GR13):** [blocked] non-null → no membership at all (role and source null, only `User(u)`), before the
 *    implicit Admin. Resolution then gives nothing ([PrincipalFacts.blocked]).
 * 7. **May add agents (accounts.md 17, M9.3):** [agentFlags] are the workspace's stored flags (`User(u)` and `Group(g)`
 *    subjects, `access_agent_adders`). True for every Admin (computed, never stored); otherwise `User(userId)`'s flag
 *    while a stored role of theirs would count (any user in an unregistered file; an organization member or guest in
 *    an organization workspace), or the flag of one of [groups] while group roles count (rule 5). Never in a personal
 *    workspace for anyone but the owner ("in a personal workspace only the owner's agents"), never while blocked
 *    (a block beats it). It is independent of the role: someone with no role may hold it.
 *
 * Example: Mira, Admin of Ontic, in Ontic's "Engineering" (no stored row) → `Membership(Admin, OrgAdmin, {User(mira),
 * WorkspaceMembers, OrgMembers(ontic)})`; in Tomás' personal workspace → `Membership(null, null, {User(mira)})`, even
 * with a stored Editor row there (M9.2). Gus, a
 * guest of Ontic stored as Editor in "Engineering" → `Membership(Editor, Direct, {User(gus), WorkspaceMembers})` (never
 * `OrgMembers`). Lea, a Member of Ontic in the group Design (→ Editor) with a stored Viewer row →
 * `Membership(Editor, Group, {User(lea), WorkspaceMembers, OrgMembers(ontic), Group(design)}, viaGroups = {design})`.
 */
fun resolveMembership(
    userId: UserId,
    owner: WorkspaceOwner,
    storedRole: WorkspaceRole?,
    orgRole: OrgRole?,
    groups: Map<GroupId, WorkspaceRole?> = emptyMap(),
    blocked: BlockedBy? = null,
    agentFlags: Set<Subject> = emptySet(),
): Membership {
    val subjects = LinkedHashSet<Subject>()
    subjects += Subject.User(userId)
    if (blocked != null) return Membership(null, null, subjects, blocked = blocked)
    val (implicitOrStored, baseSource) = when (owner) {
        is WorkspaceOwner.Person -> when {
            owner.userId == userId -> WorkspaceRole.Admin to MembershipSource.OwnerUser
            else -> null to null
        }
        is WorkspaceOwner.Organization -> when {
            orgRole?.administers == true -> WorkspaceRole.Admin to MembershipSource.OrgAdmin
            storedRole != null && orgRole != null -> storedRole to MembershipSource.Direct
            else -> null to null
        }
        WorkspaceOwner.Unregistered -> if (storedRole != null) storedRole to MembershipSource.Direct else null to null
    }
    val storedCounts = when (owner) {
        is WorkspaceOwner.Person -> false
        is WorkspaceOwner.Organization -> orgRole != null
        WorkspaceOwner.Unregistered -> true
    }
    val groupRolesCount = when (owner) {
        is WorkspaceOwner.Person -> false
        is WorkspaceOwner.Organization -> orgRole?.isMember == true
        WorkspaceOwner.Unregistered -> true
    }
    val countingGroups = if (groupRolesCount) groups.filterValues { it != null } else emptyMap()
    var groupRole: WorkspaceRole? = null
    for (role in countingGroups.values) groupRole = higherRole(groupRole, role)
    val implicit = baseSource == MembershipSource.OwnerUser || baseSource == MembershipSource.OrgAdmin
    val role = higherRole(implicitOrStored, groupRole)
    val source = when {
        role == null -> null
        implicit -> baseSource
        implicitOrStored != null && implicitOrStored == role -> MembershipSource.Direct
        else -> MembershipSource.Group
    }
    if (role != null) subjects += Subject.WorkspaceMembers
    if (owner is WorkspaceOwner.Organization && orgRole?.isMember == true) subjects += Subject.OrgMembers(owner.orgId)
    for (groupId in groups.keys) subjects += Subject.Group(groupId)
    val agentsVia = LinkedHashSet<Subject>()
    if (role != WorkspaceRole.Admin && agentFlags.isNotEmpty()) {
        if (storedCounts && Subject.User(userId) in agentFlags) agentsVia += Subject.User(userId)
        if (groupRolesCount) for (groupId in groups.keys) if (Subject.Group(groupId) in agentFlags) agentsVia += Subject.Group(groupId)
    }
    return Membership(
        role, source, subjects, viaGroups = countingGroups.keys,
        mayAddAgents = role == WorkspaceRole.Admin || agentsVia.isNotEmpty(),
        mayAddAgentsVia = agentsVia,
    )
}

/** The subjects that may hold a "may add agents" flag (accounts.md 17): a person or a group. */
fun Subject.mayHoldAgentFlag(): Boolean = this is Subject.User || this is Subject.Group

/**
 * The [PrincipalFacts] of a [membership] (A14): its subjects plus [links] (a signed-in holder's kept links, A25), its
 * role, the workspace's [settings]; [active] false for a disabled user; its block (§7a GR13). A blocked membership's
 * links are dropped too (a block beats a held link).
 */
fun membershipFacts(
    membership: Membership,
    settings: WorkspaceSettings,
    links: Set<LinkId> = emptySet(),
    active: Boolean = true,
    linkPropertyDefaults: Map<LinkId, PropertyAccess> = emptyMap(),
): PrincipalFacts =
    PrincipalFacts(
        if (membership.blocked != null) membership.subjects else membership.subjects + links.map { Subject.Link(it) },
        membership.role,
        settings,
        active,
        membership.blocked,
        linkPropertyDefaults = if (membership.blocked != null) emptyMap() else linkPropertyDefaults.filterKeys { it in links },
    )

/** How an organization workspace appears to one user in the organization's directory (the switcher's "Browse"). */
enum class DirectoryListing {
    /** Not listed at all: a Private workspace they aren't in, or they aren't an organization member. */
    Hidden,

    /** Listed with "Ask an admin to add you" (a Closed workspace they aren't in). */
    ListedClosed,

    /** Listed with "Join" (an Open workspace they aren't in). */
    Joinable,

    /** They are in it already (a member or an implicit admin): it is in their switcher, not in the directory. */
    AlreadyIn,
}

/**
 * Whether the organization directory lists a workspace with [access] to a user with [orgRole] in its organization who
 * [isIn] it already (a stored member or an implicit admin) (A9 `orgAccess`):
 * - not an organization member (no role, or Guest) → [DirectoryListing.Hidden], whatever the access;
 * - already in it → [DirectoryListing.AlreadyIn];
 * - Open → [DirectoryListing.Joinable]; Closed → [DirectoryListing.ListedClosed]; Private → [DirectoryListing.Hidden].
 */
fun directoryListing(orgRole: OrgRole?, access: OrgAccess, isIn: Boolean): DirectoryListing = when {
    orgRole == null || !orgRole.isMember -> DirectoryListing.Hidden
    isIn -> DirectoryListing.AlreadyIn
    access == OrgAccess.Open -> DirectoryListing.Joinable
    access == OrgAccess.Closed -> DirectoryListing.ListedClosed
    else -> DirectoryListing.Hidden
}

/** What an organization role may do at organization level (A8's table); the server's routes check these. */
object OrgPolicy {
    /** Members, guests, workspaces, settings, links, the organization's audit log. */
    fun canAdminister(role: OrgRole?): Boolean = role?.administers == true

    /** Rename or delete the organization; add, change or remove Owners. */
    fun canManageOwners(role: OrgRole?): Boolean = role == OrgRole.Owner

    /**
     * Create an organization workspace: Owners and Admins; Members if [membersMayCreateWorkspaces]; never Guests.
     */
    fun canCreateWorkspace(role: OrgRole?, membersMayCreateWorkspaces: Boolean): Boolean = when (role) {
        OrgRole.Owner, OrgRole.Admin -> true
        OrgRole.Member -> membersMayCreateWorkspaces
        OrgRole.Guest, null -> false
    }

    /**
     * Whether [actor] may give [target] the role [newRole] (or remove them, [newRole] null), given how many Owners the
     * organization has ([ownerCount]). Owners change anything (but the last Owner can't be demoted or removed); Admins
     * change Members and Guests and make Admins, never touch Owners or make one; nobody else changes roles.
     */
    fun canChangeRole(actor: OrgRole?, target: OrgRole?, newRole: OrgRole?, ownerCount: Int): RoleChangeVerdict = when {
        actor == null || !actor.administers -> RoleChangeVerdict.NeedsOrgAdmin
        actor == OrgRole.Admin && (target == OrgRole.Owner || newRole == OrgRole.Owner) -> RoleChangeVerdict.NeedsOrgOwner
        target == OrgRole.Owner && newRole != OrgRole.Owner && ownerCount <= 1 -> RoleChangeVerdict.LastOwner
        else -> RoleChangeVerdict.Allowed
    }
}

/** The answer of [OrgPolicy.canChangeRole]; the API answers the refusals as `readOnly` / `notPossible` with the name. */
enum class RoleChangeVerdict {
    Allowed,

    /** Only organization Owners and Admins change roles. */
    NeedsOrgAdmin,

    /** Only Owners add, change or remove Owners. */
    NeedsOrgOwner,

    /** The last Owner can't leave, be demoted or be removed (A8): add another Owner first. */
    LastOwner,
}
