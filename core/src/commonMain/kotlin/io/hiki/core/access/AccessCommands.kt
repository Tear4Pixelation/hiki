package io.hiki.core.access

import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId

/**
 * A change of access (docs/accounts.md A13): not an operation. It arrives through the JSON API, is authorized with
 * [AccessPolicy.authorize], and is applied by the workspace's writer between operations ([AccessState.applying]). It is
 * never queued offline and never rebased.
 *
 * Membership, role and link commands (`SetMember`, `RemoveMember`, `OrgRolesChanged`, `LinkChanged`) are the server's
 * (M8.4–M8.6); they change [PrincipalFacts], not the access lists.
 */
@kotlinx.serialization.Serializable
sealed interface AccessCommand {
    /**
     * Grant, change or revoke one subject's explicit entry on one page. [level] null removes the entry (the page
     * inherits again); `AccessLevel.None` is an explicit restriction for that subject on this subtree.
     *
     * Examples:
     * - share a page with Ana for editing: `SetEntry(page, Subject.User(ana), AccessLevel.Edit)`;
     * - keep a subpage private from her: `SetEntry(subpage, Subject.User(ana), AccessLevel.None)`;
     * - cap members at View on a subtree: `SetEntry(page, Subject.WorkspaceMembers, AccessLevel.View)`;
     * - remove the override, inherit again: `SetEntry(subpage, Subject.User(ana), null)`;
     * - share with a guest who sees no property values: `SetEntry(page, Subject.User(guest), AccessLevel.View, PropertyAccess.Hidden)`.
     *
     * [propertyAccess] (A16 "Property access per share", 2026-11-21) travels with the entry: null stores none, so the
     * subject's default applies ([defaultPropertyAccess]); a "changed here" entry sends both values. Removing the entry
     * ([level] null) removes it too.
     *
     * [mayAddAgents] (accounts.md 17, page-level "May add agents", decided 2026-11-30): the entry's flag for people and
     * groups. Null keeps the flag the subject's own entry on this page has (none: off); true or false sets it. An entry
     * of No access, a removed entry, or a subject that can't hold it ([mayHoldAgentFlag]) stores none
     * ([AccessState.pageAgentFlagAfter]). Example: let a guest bring their agent onto Projects:
     * `SetEntry(projects, Subject.User(guest), AccessLevel.Edit, mayAddAgents = true)`.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("setEntry")
    data class SetEntry(
        val pageId: PageId,
        val subject: Subject,
        val level: AccessLevel?,
        val propertyAccess: PropertyAccess? = null,
        val mayAddAgents: Boolean? = null,
    ) : AccessCommand

    /**
     * Set or remove a type grant (proposed (26)); both facets None removes it. Workspace Admins only.
     * Example: "the reading club sees every Book": `SetTypeGrant(book, Subject.Group(club), SchemaLevel.View, AccessLevel.View)`.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("setTypeGrant")
    data class SetTypeGrant(val typeId: TypeId, val subject: Subject, val schema: SchemaLevel, val pages: AccessLevel) : AccessCommand

    /**
     * Make [userId] a workspace member with [role], or change their role (docs/accounts.md A9). Workspace Admins only.
     * The owner and organization admins are Admins implicitly and are not stored as members. Built in M8.3 for the
     * server's writer, its tests and the local-mode debug API; the members screen's JSON API comes with M8.4.
     *
     * Example: `SetMember(UserId("ana"), WorkspaceRole.Viewer)` → Ana sees every page (capped where members are capped).
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("setMember")
    data class SetMember(val userId: UserId, val role: WorkspaceRole) : AccessCommand

    /**
     * Remove [userId] from the workspace's members (docs/accounts.md A9): they keep only what explicit grants give
     * them (they become a guest, or lose the workspace). Workspace Admins only.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("removeMember")
    data class RemoveMember(val userId: UserId) : AccessCommand

    /**
     * Remove everything [userId] holds in this workspace in one step (docs/accounts.md A32): their membership, every
     * page entry for `User(userId)` and every type grant to them. An organization admin's "Remove guest" and "Remove
     * from organization" send one per workspace of the organization. Workspace Admins only.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("removeUserAccess")
    data class RemoveUserAccess(val userId: UserId) : AccessCommand

    /**
     * Give a group a workspace role here, or change it ([role] non-null), or remove it (null) (§7a GR1
     * `access_group_members`): every member of the group (organization members only, in an organization workspace) is
     * a member with at least that role. Workspace Admins only; the group must be usable here (the server checks).
     *
     * Example: "Engineering → Editor": `SetGroupRole(engineering, WorkspaceRole.Editor)`.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("setGroupRole")
    data class SetGroupRole(val groupId: GroupId, val role: WorkspaceRole?) : AccessCommand

    /**
     * Remove everything [groupId] holds in this workspace (§7a GR2 "Delete a group"): every page entry and type grant
     * for `Group(groupId)` and its workspace role. Sent to every workspace before the group itself is deleted.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("removeGroupAccess")
    data class RemoveGroupAccess(val groupId: GroupId) : AccessCommand

    /**
     * Block [userId] in this workspace (§7a GR13): an explicit deny that beats every grant (groups, roles, links, page
     * and type grants) while it lasts; what they hold stays and applies again after [Unblock]. Workspace Admins only;
     * exempt users (the personal workspace's owner, the organization's Owners and Admins) can't be blocked
     * ([BlockPolicy]). [note] is the admin's own reminder (≤ 200 characters; never audited as text).
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("block")
    data class Block(val userId: UserId, val note: String? = null) : AccessCommand

    /** Lift a workspace block: everything the person holds here applies again. Workspace Admins only. */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("unblock")
    data class Unblock(val userId: UserId) : AccessCommand

    /**
     * Give a person (`User(u)`) or a group (`Group(g)`) **May add agents** here ([allowed] true), or take it away
     * (accounts.md 17, M9.3): they may invite their own agents to pages they can edit. Separate from roles (someone
     * with no role may hold it); Admins always may and are never stored. Workspace Admins only; other subjects are
     * refused [CommandRefusalReason.NotAnAgentSubject]. The server refuses it in a personal workspace (only the owner's
     * agents there) and checks that a group is usable here.
     *
     * Example: "Engineering may add agents": `SetMayAddAgents(Subject.Group(engineering), true)`.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("setMayAddAgents")
    data class SetMayAddAgents(val subject: Subject, val allowed: Boolean) : AccessCommand

    /**
     * Give agent [agentId] a role-like **workspace-level grant** here (accounts.md 17, M9.4): [level] View or Edit on
     * every page (capped by Agents rows and its owner's access like any of its grants; Edit also lets it create
     * top-level pages while its owner may), or remove it (null or None). Only the agent's owner adds or raises it, and
     * only with a role and "may add agents" here ([authorizeAgentGrant]; the server applies it pre-authorized); workspace
     * Admins may lower or remove it.
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("setAgentGrant")
    data class SetAgentGrant(val agentId: AgentId, val level: AccessLevel?) : AccessCommand

    /**
     * Remove everything agent [agentId] holds in this workspace (accounts.md 17 "Delete agent"): every page entry and type
     * grant for `Agent(agentId)` and its workspace-level grant. Sent to every workspace when an agent (or its owner) is
     * deleted. Workspace Admins only (the server sends it pre-authorized on deletion).
     */
    @kotlinx.serialization.Serializable
    @kotlinx.serialization.SerialName("removeAgentAccess")
    data class RemoveAgentAccess(val agentId: AgentId) : AccessCommand
}

/** Limits on access lists (docs/accounts.md A35's DoS limits). */
object AccessLimits {
    /** Explicit entries on one page. */
    const val MAX_ENTRIES_PER_PAGE: Int = 200
}

/** Why an access command (or one row of the share dialog) can't be changed by this principal. */
enum class CommandRefusalReason(val refusal: Refusal) {
    /** The page or type is hidden from the principal (or doesn't exist). Shown as a generic "not found". */
    NotVisible(Refusal.NotFound),

    /** The page is visible, but the principal doesn't have Full on it: "Only people with full access can share this page". */
    NeedsFullAccess(Refusal.ReadOnly),

    /** Type grants, members and roles are for workspace Admins: "Only workspace admins can share a type". */
    NeedsWorkspaceAdmin(Refusal.ReadOnly),

    /** Links can't carry Full: "Links can give view or edit access". */
    LinkCannotHaveFull(Refusal.Invalid),

    /** A type description page's access follows its type: "Share the type instead". */
    DescriptionPage(Refusal.Invalid),

    /** [AccessLimits.MAX_ENTRIES_PER_PAGE] reached: "This page is shared with too many people and links". */
    TooManyEntries(Refusal.Invalid),

    /** Workspace Admins can't be restricted (proposed (25)); an entry for them changes nothing for them. Shown, not refused. */
    AdminsNotRestricted(Refusal.Invalid),

    /** The person can't be blocked here (an owner, an organization admin, oneself; §7a GR13): "cannotBlock". */
    CannotBlock(Refusal.ReadOnly),

    /** "May add agents" (workspace or page level) is for people and groups only (M9.3), never links or the members rows. */
    NotAnAgentSubject(Refusal.Invalid),

    /** Agents and the Agents row get Can edit, Can view or No access only (accounts.md 17): "Agents can view or edit". */
    AgentAtMostEdit(Refusal.Invalid),

    /** Only an agent's owner adds it or raises its level (anyone with Full may lower or remove it), M9.4. */
    AgentGrantNeedsOwner(Refusal.ReadOnly),

    /** The owner may not add agents here (M9.3's flag): "Admins decide who can add agents in <workspace>". */
    MayNotAddAgents(Refusal.ReadOnly),

    /** The page's Agents row is No access: "Agents are off on this page". */
    AgentsOffHere(Refusal.ReadOnly),

    /**
     * No longer produced (accounts.md 17, 2026-11-19: adding an agent needs only "may add agents" and access to the page);
     * kept so a refusal stored or sent by an older server still reads.
     */
    NeedsEditAccess(Refusal.ReadOnly),

    /** An agent never gets more than its owner can do here (accounts.md 17). */
    AgentAboveOwner(Refusal.Invalid),

    /** A workspace-level agent grant needs its owner's role here (in a personal workspace: its owner's own agents only). */
    AgentGrantNeedsRole(Refusal.ReadOnly),

    /** Agents get page entries and workspace-level grants, never type grants (M9.4). */
    AgentTypeGrant(Refusal.Invalid),

    /**
     * Guest accounts are capped at Can edit on pages and Editor in workspaces (guest-accounts.md §6, ★Q5): no Full entry
     * or type grant, no Admin role. Checked by the server's writer for every access command (409 `guestCap`).
     */
    GuestCap(Refusal.Invalid),
}

/** The answer to "may I do this access change?". */
sealed interface CommandVerdict {
    data object Allowed : CommandVerdict

    /** [reason] names what the UI explains; its [CommandRefusalReason.refusal] is what the API answers. */
    data class Refused(val reason: CommandRefusalReason) : CommandVerdict
}

/**
 * Whether this principal may apply [command] (docs/accounts.md A13, "Who may change access"):
 * - `SetEntry`: Full on the page (lowering other Full holders included); not on a type description page; a link
 *   never gets Full; at most [AccessLimits.MAX_ENTRIES_PER_PAGE] entries per page; its page-level "May add agents"
 *   ([AccessCommand.SetEntry.mayAddAgents]) goes with the share right (Full, so workspace Admins too), people and
 *   groups only;
 * - `SetTypeGrant`: workspace Admins; a link's pages facet at most Edit.
 *
 * A refusal on something hidden is always [CommandRefusalReason.NotVisible], whatever else is wrong, so a refusal never
 * confirms that a hidden page exists. Lowering one's own access is allowed; the UI asks first ([previewCommand]'s
 * `lowersOwnAccess`).
 *
 * Example:
 * ```
 * when (val verdict = policy.authorize(AccessCommand.SetEntry(page, Subject.User(ana), AccessLevel.Edit))) {
 *     CommandVerdict.Allowed -> api.setEntry(…)
 *     is CommandVerdict.Refused -> showHint(verdict.reason)          // e.g. NeedsFullAccess
 * }
 * ```
 */
fun AccessPolicy.authorize(command: AccessCommand): CommandVerdict {
    fun refused(reason: CommandRefusalReason) = CommandVerdict.Refused(reason)
    return when (command) {
        is AccessCommand.SetEntry -> when {
            !canView(command.pageId) -> refused(CommandRefusalReason.NotVisible)
            tree.descriptionOf(command.pageId) != null -> refused(CommandRefusalReason.DescriptionPage)
            !canShare(command.pageId) -> refused(CommandRefusalReason.NeedsFullAccess)
            command.subject is Subject.Link && command.level == AccessLevel.Full -> refused(CommandRefusalReason.LinkCannotHaveFull)
            // Page-level "May add agents": people and groups only (never links, the members rows or agents).
            command.mayAddAgents == true && !command.subject.mayHoldAgentFlag() -> refused(CommandRefusalReason.NotAnAgentSubject)
            (command.subject is Subject.Agent || command.subject == Subject.Agents) && command.level != null && command.level !in AGENT_LEVELS ->
                refused(CommandRefusalReason.AgentAtMostEdit)
            // Only the owner adds or raises an agent ([authorizeAgentGrant]); Full holders may lower or remove it.
            command.subject is Subject.Agent && agentEntryRaises(command.pageId, command.subject, command.level, tree) ->
                refused(CommandRefusalReason.AgentGrantNeedsOwner)
            command.level != null && command.subject !in tree.entries(command.pageId) &&
                tree.entries(command.pageId).size >= AccessLimits.MAX_ENTRIES_PER_PAGE -> refused(CommandRefusalReason.TooManyEntries)
            else -> CommandVerdict.Allowed
        }
        is AccessCommand.SetTypeGrant -> when {
            !canViewSchema(command.typeId) -> refused(CommandRefusalReason.NotVisible)
            !canAdministerWorkspace -> refused(CommandRefusalReason.NeedsWorkspaceAdmin)
            command.subject is Subject.Link && command.pages == AccessLevel.Full -> refused(CommandRefusalReason.LinkCannotHaveFull)
            command.subject is Subject.Agent || command.subject == Subject.Agents -> refused(CommandRefusalReason.AgentTypeGrant)
            else -> CommandVerdict.Allowed
        }
        is AccessCommand.SetMember, is AccessCommand.RemoveMember, is AccessCommand.RemoveUserAccess,
        is AccessCommand.SetGroupRole, is AccessCommand.RemoveGroupAccess, is AccessCommand.Block, is AccessCommand.Unblock ->
            if (canAdministerWorkspace) CommandVerdict.Allowed else refused(CommandRefusalReason.NeedsWorkspaceAdmin)
        is AccessCommand.SetMayAddAgents -> when {
            !canAdministerWorkspace -> refused(CommandRefusalReason.NeedsWorkspaceAdmin)
            !command.subject.mayHoldAgentFlag() -> refused(CommandRefusalReason.NotAnAgentSubject)
            else -> CommandVerdict.Allowed
        }
        is AccessCommand.SetAgentGrant -> when {
            command.level != null && command.level !in AGENT_LEVELS -> refused(CommandRefusalReason.AgentAtMostEdit)
            !canAdministerWorkspace -> refused(CommandRefusalReason.NeedsWorkspaceAdmin)
            // Admins lower or remove; adding or raising is the owner's ([authorizeAgentGrant]).
            (command.level ?: AccessLevel.None) > (tree.agentGrantOf(command.agentId) ?: AccessLevel.None) -> refused(CommandRefusalReason.AgentGrantNeedsOwner)
            else -> CommandVerdict.Allowed
        }
        is AccessCommand.RemoveAgentAccess -> if (canAdministerWorkspace) CommandVerdict.Allowed else refused(CommandRefusalReason.NeedsWorkspaceAdmin)
    }
}
