package io.hiki.core.access

/*
 * Groups and blocks in the permission model (docs/accounts.md §7a, GR1–GR13). Pure, common code: the server's group
 * service and principal directory, the UI's stubs and the tests use the same rules.
 */

/** Where a group lives (§7a GR1): an organization group or a workspace group. */
sealed interface GroupScope {
    /** Managed by the organization's Owners and Admins (and per-group managers); usable in its workspaces only. */
    data class Org(val orgId: OrgId) : GroupScope

    /** Created by the workspace's Admins; usable only in that workspace. */
    data class Workspace(val workspaceId: String) : GroupScope

    /** The JSON kind: `org` or `workspace` (the `groups.scope_kind` column too). */
    val kindName: String get() = when (this) {
        is Org -> ORG
        is Workspace -> WORKSPACE
    }

    /** The scope's id: the organization's or the workspace's. */
    val scopeId: String get() = when (this) {
        is Org -> orgId.value
        is Workspace -> workspaceId
    }

    companion object {
        const val ORG: String = "org"
        const val WORKSPACE: String = "workspace"

        /** The scope of a stored kind and id, or null for an unknown kind. */
        fun of(kind: String, id: String): GroupScope? = when (kind) {
            ORG -> Org(OrgId(id))
            WORKSPACE -> Workspace(id)
            else -> null
        }
    }
}

/** How a group's members are managed (§7a GR9): in Hiki, or by an identity provider (read-only in Hiki). */
data class SsoGroupLink(val providerId: String, val externalId: String, val via: String, val syncedAt: Long? = null)

/** A group as the permission rules need it (§7a GR1); the server's `groups` row has more (timestamps, creator). */
data class GroupRecord(
    val id: GroupId,
    val scope: GroupScope,
    val name: String,
    val description: String? = null,
    /** Non-null: name and members are the provider's (GR9); access stays editable in Hiki. */
    val sso: SsoGroupLink? = null,
    val promotedFrom: String? = null,
)

/** Who a block comes from (§7a GR13): the owning organization (`org_blocks`) or this workspace (`access_blocks`). */
sealed interface BlockedBy {
    data class Org(val orgId: OrgId) : BlockedBy

    data object Workspace : BlockedBy
}

/**
 * Whether a group with [scope] may be used in the workspace [workspaceId] owned by [owner] (§7a GR2; GR-4 as reversed
 * by accounts.md 16, M9.2): a workspace group only in its own workspace; an organization group in the workspaces of
 * that organization, and in a **personal** workspace when [personalOrgGroups] names its organization. The caller passes
 * [personalOrgGroups] = the server's organization only while the server setting "Members may share personal pages with
 * groups" is on and the personal workspace's owner is a member of that organization (not blocked from it); null
 * otherwise. Never another organization's groups. An entry, type grant or role naming a group that isn't usable is
 * refused `notFound`, and the group never enters anyone's subjects there. In a personal workspace a usable group reaches
 * pages only: roles there count for nobody but the owner ([resolveMembership] rule 1).
 */
fun groupUsableIn(scope: GroupScope, owner: WorkspaceOwner, workspaceId: String, personalOrgGroups: OrgId? = null): Boolean = when (scope) {
    is GroupScope.Workspace -> scope.workspaceId == workspaceId
    is GroupScope.Org -> when (owner) {
        is WorkspaceOwner.Organization -> owner.orgId == scope.orgId
        is WorkspaceOwner.Person -> personalOrgGroups == scope.orgId
        WorkspaceOwner.Unregistered -> false
    }
}

/** Group names (GR11): 1–60 characters after trimming, unique per scope case-insensitively. */
object GroupNames {
    const val MAX_LENGTH: Int = 60
    const val MAX_DESCRIPTION_LENGTH: Int = 200

    /** The trimmed name, or null if it is empty or too long. */
    fun normalized(name: String): String? = name.trim().takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH && it.none { char -> char.isISOControl() } }

    /** The uniqueness key (`groups.name_key`): the trimmed name in lower case. */
    fun key(name: String): String = name.trim().lowercase()
}

/** Soft limits (GR11). */
object GroupLimits {
    const val MAX_MEMBERS: Int = 2_000
    const val MAX_GROUPS_PER_SCOPE: Int = 200
}

/**
 * Who may do what with groups (§7a GR2 `AccessPolicy` group capabilities, GR7). The caller supplies the facts it knows:
 * the actor's role in the scope's organization ([orgRole]), whether they administer the workspace ([workspaceAdmin],
 * implicit Admins included), whether they manage this group ([isManager]).
 */
object GroupPolicy {
    /**
     * Create a group in [scope]: an organization group by the organization's Owners and Admins, and by its Members when
     * `membersMayCreateGroups`; a workspace group by the workspace's Admins. Never guests.
     */
    fun canCreate(scope: GroupScope, orgRole: OrgRole?, membersMayCreateGroups: Boolean, workspaceAdmin: Boolean): Boolean = when (scope) {
        is GroupScope.Org -> orgRole?.administers == true || (orgRole == OrgRole.Member && membersMayCreateGroups)
        is GroupScope.Workspace -> workspaceAdmin
    }

    /** The scope's admins: the organization's Owners and Admins, or the workspace's Admins. */
    fun isScopeAdmin(scope: GroupScope, orgRole: OrgRole?, workspaceAdmin: Boolean): Boolean = when (scope) {
        is GroupScope.Org -> orgRole?.administers == true
        is GroupScope.Workspace -> workspaceAdmin
    }

    /** Rename, describe, add and remove managers: the group's managers and the scope's admins. */
    fun canManage(isManager: Boolean, isScopeAdmin: Boolean): Boolean = isManager || isScopeAdmin

    /** Change the name or the members: [canManage], and never for a group synced from an identity provider (GR9). */
    fun canEditMembers(group: GroupRecord, isManager: Boolean, isScopeAdmin: Boolean): Boolean =
        group.sso == null && canManage(isManager, isScopeAdmin)

    /** Delete: the scope's admins only (GR-5, decided): deleting cuts access everywhere the group reaches. */
    fun canDelete(isScopeAdmin: Boolean): Boolean = isScopeAdmin

    /**
     * Promote a workspace group to an organization group: the Owners and Admins of the organization that owns the
     * group's workspace ([workspaceOwner]).
     */
    fun canPromote(group: GroupRecord, workspaceOwner: WorkspaceOwner?, orgRoleInOwner: OrgRole?): Boolean =
        group.scope is GroupScope.Workspace && workspaceOwner is WorkspaceOwner.Organization && orgRoleInOwner?.administers == true

    /**
     * See a group's member list (GR7, GR12 q3): an organization group's members are visible to the organization's
     * members (not guests); a workspace group's to that workspace's members; managers and scope admins always.
     */
    fun canSeeMembers(scope: GroupScope, orgRole: OrgRole?, workspaceMember: Boolean, isManager: Boolean, isScopeAdmin: Boolean): Boolean =
        isManager || isScopeAdmin || when (scope) {
            is GroupScope.Org -> orgRole?.isMember == true
            is GroupScope.Workspace -> workspaceMember
        }

    /**
     * Who may join an organization group (GR-3): organization members only (Owner, Admin, Member), never guests. A
     * workspace group may hold anyone the workspace may share with (the server checks `allowGuests`).
     */
    fun mayBeInOrgGroup(orgRole: OrgRole?): Boolean = orgRole?.isMember == true
}

/** The answer of [BlockPolicy]. */
enum class BlockVerdict {
    Allowed,

    /** Only the scope's admins block (workspace Admins; organization Owners and Admins). */
    NeedsAdmin,

    /** An exempt person: a personal workspace's owner, an organization Owner, an organization Admin in a workspace. */
    Exempt,

    /** An organization Admin can be blocked from the organization only by an Owner. */
    NeedsOrgOwner,

    /** Nobody blocks themselves. */
    Self,
}

/** Who may block whom (§7a GR13's table); the invariant: an exempt user is never blocked. */
object BlockPolicy {
    /**
     * Block [target] in a workspace: [actorIsAdmin] (workspace Admins, implicit ones included); [targetMembership] is the
     * target's membership **without** a block. Exempt: the personal workspace's owner and the owning organization's
     * Owners and Admins ("admins can't be restricted", A13).
     */
    fun inWorkspace(actor: UserId, actorIsAdmin: Boolean, target: UserId, targetMembership: Membership): BlockVerdict = when {
        !actorIsAdmin -> BlockVerdict.NeedsAdmin
        actor == target -> BlockVerdict.Self
        targetMembership.source == MembershipSource.OwnerUser || targetMembership.source == MembershipSource.OrgAdmin -> BlockVerdict.Exempt
        else -> BlockVerdict.Allowed
    }

    /**
     * Block [target] in an organization: Owners and Admins block; Owners are never blocked (the last-owner rule holds);
     * an Admin only by an Owner (the block also ends their Admin role, in the same transaction).
     */
    fun inOrganization(actor: UserId, actorRole: OrgRole?, target: UserId, targetRole: OrgRole?): BlockVerdict = when {
        actorRole?.administers != true -> BlockVerdict.NeedsAdmin
        actor == target -> BlockVerdict.Self
        targetRole == OrgRole.Owner -> BlockVerdict.Exempt
        targetRole == OrgRole.Admin && actorRole != OrgRole.Owner -> BlockVerdict.NeedsOrgOwner
        else -> BlockVerdict.Allowed
    }
}

/**
 * Everything [resolveMembership] and [membershipFacts] read for one user in one workspace: what the server's directory
 * knows, as a value, so what-if questions (a group's role lowered, a group deleted, a block) can recompute the facts.
 */
data class MembershipInputs(
    val userId: UserId,
    val owner: WorkspaceOwner,
    val storedRole: WorkspaceRole?,
    val orgRole: OrgRole?,
    /** The user's usable groups here with their workspace roles (null: no role). */
    val groups: Map<GroupId, WorkspaceRole?> = emptyMap(),
    val blocked: BlockedBy? = null,
    val links: Set<LinkId> = emptySet(),
    val settings: WorkspaceSettings = WorkspaceSettings(),
    val active: Boolean = true,
    /** The workspace's stored "may add agents" flags ([AccessState.mayAddAgents]; M9.3). */
    val agentFlags: Set<Subject> = emptySet(),
    /** [PrincipalFacts.linkPropertyDefaults] of [links] (their audiences' defaults). */
    val linkPropertyDefaults: Map<LinkId, PropertyAccess> = emptyMap(),
) {
    fun membership(): Membership = resolveMembership(userId, owner, storedRole, orgRole, groups, blocked, agentFlags)

    fun facts(): PrincipalFacts = membershipFacts(membership(), settings, links, active, linkPropertyDefaults)

    /** These inputs after [command] (the parts of it that change a person's facts rather than the access lists). */
    fun after(command: AccessCommand): MembershipInputs = when (command) {
        is AccessCommand.SetGroupRole -> if (command.groupId in groups) copy(groups = groups + (command.groupId to command.role)) else this
        is AccessCommand.RemoveGroupAccess -> copy(groups = groups - command.groupId, agentFlags = agentFlags - Subject.Group(command.groupId))
        is AccessCommand.SetMember -> if (command.userId == userId) copy(storedRole = command.role) else this
        is AccessCommand.RemoveMember -> if (command.userId == userId) copy(storedRole = null, agentFlags = agentFlags - Subject.User(userId)) else this
        is AccessCommand.RemoveUserAccess -> if (command.userId == userId) copy(storedRole = null, agentFlags = agentFlags - Subject.User(userId)) else this
        is AccessCommand.Block -> if (command.userId == userId) copy(blocked = blocked ?: BlockedBy.Workspace) else this
        is AccessCommand.Unblock -> if (command.userId == userId && blocked == BlockedBy.Workspace) copy(blocked = null) else this
        is AccessCommand.SetMayAddAgents -> copy(agentFlags = if (command.allowed) agentFlags + command.subject else agentFlags - command.subject)
        is AccessCommand.SetEntry, is AccessCommand.SetTypeGrant, is AccessCommand.SetAgentGrant, is AccessCommand.RemoveAgentAccess -> this
    }
}

/**
 * What a change to a group's access would do before it is sent (§7a GR4 "Previews": delete a group, lower or remove its
 * workspace role, lower its page level): [command] is `SetEntry`/`SetTypeGrant` with `Group(g)`, `SetGroupRole(g, …)`
 * or `RemoveGroupAccess(g)` (a deletion). [affected] are the group's members (bounded by the server like
 * `previewCommand`'s); [actor]'s own impact counts, as they may be in the group. Counts include only pages the actor
 * can see before or after, so a preview never reveals hidden pages. Pure.
 *
 * Example: `previewGroupChange(SetGroupRole(engineering, Viewer), me, tree, members).affected.sumOf { it.pagesChanged }`.
 */
fun previewGroupChange(command: AccessCommand, actor: MembershipInputs, tree: AccessTree, affected: Collection<MembershipInputs>): AccessChangePreview {
    val treeAfter = CommandOverlayTree(tree, command)
    return previewWith(command, actor.facts(), actor.after(command).facts(), tree, treeAfter, affected.map { it.facts() to it.after(command).facts() })
}

/**
 * What a batch of membership commands would do (M9.3's one Add and its Undo: `SetMember`, `RemoveMember`,
 * `SetGroupRole`, `SetMayAddAgents` for several people and groups at once): like [previewGroupChange] over all of
 * [commands] applied in order. The verdict is the first refusal of a progressive authorization (each command against
 * the state after the ones before, as the writer's batch); the preview's `command` is the first one. Pure.
 */
fun previewMembershipChanges(commands: List<AccessCommand>, actor: MembershipInputs, tree: AccessTree, affected: Collection<MembershipInputs>): AccessChangePreview {
    require(commands.isNotEmpty()) { "no commands" }
    var treeAfter: AccessTree = tree
    var actorAfter = actor
    var affectedAfter = affected.toList()
    var verdict: CommandVerdict = CommandVerdict.Allowed
    for (command in commands) {
        if (verdict == CommandVerdict.Allowed) verdict = AccessPolicy(actorAfter.facts(), treeAfter).authorize(command)
        treeAfter = CommandOverlayTree(treeAfter, command)
        actorAfter = actorAfter.after(command)
        affectedAfter = affectedAfter.map { it.after(command) }
    }
    val pairs = affected.zip(affectedAfter).map { (before, after) -> before.facts() to after.facts() }
    return previewWith(commands.first(), actor.facts(), actorAfter.facts(), tree, treeAfter, pairs).copy(verdict = verdict)
}

/**
 * What blocking [target] in [scope] would do (§7a GR13 "Block dialog with What changes"): the target's impact (they
 * lose everything here), bounded by [actor]'s view. The verdict is [AccessPolicy.authorize]'s for a workspace block;
 * the server replaces it with [BlockPolicy]'s answer for exemptions and organization blocks.
 */
fun previewBlock(target: MembershipInputs, scope: BlockedBy, actor: PrincipalFacts, tree: AccessTree): AccessChangePreview {
    val command = AccessCommand.Block(target.userId)
    val before = target.copy(blocked = null).facts()
    val after = target.copy(blocked = scope).facts()
    return previewWith(command, actor, actor, tree, tree, listOf(before to after))
}

/** The shared core of the previews: impacts between two trees and two sets of facts, counted over the actor's view. */
internal fun previewWith(
    command: AccessCommand,
    actorBefore: PrincipalFacts,
    actorAfter: PrincipalFacts,
    treeBefore: AccessTree,
    treeAfter: AccessTree,
    affected: List<Pair<PrincipalFacts, PrincipalFacts>>,
): AccessChangePreview {
    val actorMapBefore = resolveAll(actorBefore, treeBefore)
    val actorMapAfter = resolveAll(actorAfter, treeAfter)
    val actorVisible = actorMapBefore.visiblePages + actorMapAfter.visiblePages
    val pageId = (command as? AccessCommand.SetEntry)?.pageId
    fun impact(facts: PrincipalFacts, before: AccessMap, after: AccessMap): PrincipalImpact {
        var gained = 0
        var lost = 0
        var changed = 0
        for (visiblePage in actorVisible) {
            val levelBefore = before.levelOf(visiblePage)
            val levelAfter = after.levelOf(visiblePage)
            when {
                levelBefore == levelAfter -> Unit
                levelBefore < AccessLevel.View && levelAfter >= AccessLevel.View -> gained++
                levelBefore >= AccessLevel.View && levelAfter < AccessLevel.View -> lost++
                else -> changed++
            }
        }
        return PrincipalImpact(facts, pageId?.let(before::levelOf), pageId?.let(after::levelOf), gained, lost, changed)
    }
    return AccessChangePreview(
        command = command,
        verdict = AccessPolicy(actorBefore, treeBefore).authorize(command),
        actor = impact(actorBefore, actorMapBefore, actorMapAfter),
        affected = affected.map { (before, after) -> impact(after, resolveAll(before, treeBefore), resolveAll(after, treeAfter)) },
    )
}
