package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * The JSON of groups and blocks (docs/accounts.md §7a GR4, GR13; ui-groups.md): what `/api/v1/orgs/{id}/groups`,
 * `/api/v1/w/{id}/groups`, `/api/v1/groups/{id}…`, `/api/v1/w/{id}/blocks…` and `/api/v1/orgs/{id}/blocks…` answer and
 * take. Group names and members are disclosed by GR7's table only: a caller who may not see a group's members gets
 * `members = null`, never an empty list in their place.
 */

/** Where a group lives: [kind] `org` or `workspace`, its id, and its name ("Ontic", "this workspace"'s name). */
@Serializable
data class GroupScopeRef(val kind: String, val id: String, val name: String)

/** A group named in a row ("Engineering · Ontic"). */
@Serializable
data class GroupRef(val id: String, val name: String, val scope: GroupScopeRef)

/**
 * A group synced from an identity provider (GR9): its name and members are read-only in Hiki. [providerName] is the
 * provider's display name for the tag ("Okta"; null when the provider is gone); [syncLock] is always true for a linked
 * group (the `sync_lock` tag and banner: no Add people, Remove, Rename or Managers); [via] is `claim` or `scim`.
 */
@Serializable
data class SsoRef(
    val providerId: String,
    val via: String,
    val syncedAt: Long? = null,
    val providerName: String? = null,
    val syncLock: Boolean = true,
)

/** One group in a list (the picker, Members & Groups, the organization's Groups page). */
@Serializable
data class GroupSummary(
    val id: String,
    val name: String,
    val scope: GroupScopeRef,
    val description: String? = null,
    val memberCount: Int,
    /** The caller manages it (a per-group manager or the scope's admin). */
    val managedByMe: Boolean = false,
    val sso: SsoRef? = null,
)

/**
 * A group with what it has in this workspace: its workspace role here (null: No role) and how many pages name it, and
 * whether its members may add agents here ([mayAddAgents], M9.3; every group row, workspace groups included).
 */
@Serializable
data class GroupWithRole(val group: GroupSummary, val role: String? = null, val pageCount: Int = 0, val mayAddAgents: Boolean = false)

/**
 * `GET /api/v1/w/{id}/groups`: the workspace's own groups ([own], with their role here), the organization's groups that
 * have access here ([organization]), and what the caller may create.
 */
@Serializable
data class WorkspaceGroupsResponse(
    val own: List<GroupWithRole>,
    val organization: List<GroupWithRole> = emptyList(),
    val canCreate: Boolean = false,
    val canCreateOrgGroups: Boolean = false,
    /** Organization workspaces: every organization group usable here, for "Give a group a role" (members of the organization only). */
    val usable: List<GroupSummary> = emptyList(),
)

/** `GET /api/v1/orgs/{id}/groups`: the organization's groups (its members only). */
@Serializable
data class OrgGroupsResponse(val groups: List<GroupSummary>, val canCreate: Boolean = false, val membersMayCreateGroups: Boolean = false)

/** One member of a group ([source] `manual`, `invite` or `sso`); [isGuestHere] for a workspace group's outsiders. */
@Serializable
data class GroupMemberSummary(
    val userId: String,
    val username: String,
    val name: String,
    val source: String,
    val addedAt: Long,
    val isGuestHere: Boolean = false,
    /** "Blocked: group access ignored" in the scope (GR13); only scope admins see it. */
    val blocked: Boolean = false,
)

/** A per-group manager. */
@Serializable
data class GroupManagerSummary(val userId: String, val username: String, val name: String)

/**
 * `GET /api/v1/groups/{id}`: a group's page. [members] and [managers] are null for callers who may not see them (GR7).
 */
@Serializable
data class GroupDetail(
    val summary: GroupSummary,
    val members: List<GroupMemberSummary>? = null,
    val managers: List<GroupManagerSummary>? = null,
    val canManage: Boolean = false,
    val canEditMembers: Boolean = false,
    val canDelete: Boolean = false,
    val canPromote: Boolean = false,
    val promotedFrom: String? = null,
    /** Who created it ("created by Mira Kovač, 4 November"); null for a creator who is gone or the system. */
    val createdBy: String? = null,
    val createdByName: String? = null,
    val createdAt: Long? = null,
)

/** One place a group reaches (GR7 "Where this group has access"): a workspace role, a page entry or a type grant. */
@Serializable
data class ReachEntry(
    /** `role`, `page` or `type`. */
    val kind: String,
    val workspaceId: String,
    val workspaceName: String,
    /** The page or type title; null for a role. */
    val title: String? = null,
    val targetId: String? = null,
    /** The role or level name. */
    val level: String,
    val subpageCount: Int = 0,
    /** A page entry: who shared it with the group ("shared by Mira"); null when unknown. */
    val sharedByName: String? = null,
)

/**
 * `GET /api/v1/groups/{id}/access`: where a group has access, bounded by the caller's own view. [hidden] is one boolean
 * ("And places you can't see"): never a count, a title or an id of a hidden place (GR3 `GroupReachLeakTest`).
 */
@Serializable
data class GroupReach(val entries: List<ReachEntry>, val hidden: Boolean = false)

/** `POST /api/v1/orgs/{id}/groups`, `POST /api/v1/w/{id}/groups`. */
@Serializable
data class CreateGroupRequest(val name: String, val description: String? = null)

/** `PATCH /api/v1/groups/{id}`: rename, describe (null leaves a field; [clearDescription] removes it). */
@Serializable
data class UpdateGroupRequest(val name: String? = null, val description: String? = null, val clearDescription: Boolean = false)

/** `POST /api/v1/groups/{id}/members` and `…/managers`: by user id (from the picker) or exact username. */
@Serializable
data class GroupMemberRequest(val userId: String? = null, val username: String? = null)

/**
 * `PUT /api/v1/w/{id}/members/groups/{groupId}`: a group's workspace role (`admin`, `editor`, `viewer`) and, optionally,
 * its "May add agents" switch (M9.3; null leaves it). Refused `notPossible` + `personalWorkspace` in a personal workspace.
 */
@Serializable
data class SetGroupRoleRequest(val role: String, val mayAddAgents: Boolean? = null)

/**
 * `PUT /api/v1/w/{id}/members/{userId}/may-add-agents` and `PUT /api/v1/w/{id}/members/groups/{groupId}/may-add-agents`
 * (workspace Admins, M9.3): the member page's and group page's "May add agents" switch. Answers [MayAddAgentsResponse]
 * for the person or group. Refused `notPossible` + `personalWorkspace` in a personal workspace (only the owner's agents
 * there) and `notPossible` + `adminsAlways` for an Admin (static "Always, as an admin").
 */
@Serializable
data class SetMayAddAgentsRequest(val allowed: Boolean)

/**
 * The "May add agents" state of one person or group ([SetMayAddAgentsRequest]'s answer), or of the caller
 * (`GET /api/v1/w/{id}/agents/permission`: may **I** add agents here; the share dialog's Add agent button). [source] is
 * a [MayAddAgentsSources] value when [mayAddAgents]; [reason] says why not when false (`noPermission`: "Admins decide who
 * can add agents in <workspace>"; `blocked`), null otherwise.
 */
@Serializable
data class MayAddAgentsResponse(val mayAddAgents: Boolean, val source: String? = null, val reason: String? = null)

/** `PUT /api/v1/w/{id}/blocks/{userId}`, `PUT /api/v1/orgs/{id}/blocks/{userId}`. [note] ≤ 200 characters. */
@Serializable
data class BlockRequest(val note: String? = null)

/** One blocked person (the Blocked list, GR13): who blocked them and when. The note only for the scope's admins. */
@Serializable
data class BlockedSummary(
    val userId: String,
    val username: String,
    val name: String,
    val blockedBy: String? = null,
    val blockedByName: String? = null,
    val blockedAt: Long,
    val note: String? = null,
    /** [BlockScopes]: `workspace` (this workspace's block) or `org` (the organization's, Unblock for its admins only). */
    val scope: String = BlockScopes.WORKSPACE,
    /**
     * The blocked person's groups usable where the block applies ("Engineering: group access ignored"), only for
     * callers who may see those groups' members (the scope's admins); empty otherwise.
     */
    val groups: List<GroupRef> = emptyList(),
)

/** Values of [BlockedSummary.scope]. */
object BlockScopes {
    const val WORKSPACE: String = "workspace"
    const val ORG: String = "org"
}

/** `GET /api/v1/w/{id}/blocks`, `GET /api/v1/orgs/{id}/blocks`. */
@Serializable
data class BlocksResponse(val blocked: List<BlockedSummary>)

/** A group in a member's detail: [canRemove] when the caller may take them out of it; [mayAddAgents] its switch here (M9.3). */
@Serializable
data class MemberGroupRow(val group: GroupRef, val role: String? = null, val canRemove: Boolean = false, val mayAddAgents: Boolean = false)

/**
 * `GET /api/v1/w/{id}/members/{userId}` (GR13): a member page with the Why of their role, their groups, their direct
 * role, what they reach (counts within the caller's view) and the actions the caller has.
 */
@Serializable
data class MemberDetail(
    val summary: MemberSummary,
    /** The reasons for their role here: `owner`, `orgAdmin`, `direct`, `group` (one per group giving a role). */
    val roleReasons: List<String>,
    val groups: List<MemberGroupRow>,
    val directRole: String? = null,
    val pagesVisible: Int = 0,
    val pagesEditable: Int = 0,
    /** The caller may block them here (workspace Admins; never the exempt). */
    val blockable: Boolean = false,
    /** The caller may also block them from the whole organization (its Owners and Admins; an Admin only by an Owner). */
    val orgBlockable: Boolean = false,
    val canAddToGroups: Boolean = false,
    val blocked: Boolean = false,
    /** "May add agents" (M9.3): the switch row's state; static for Admins ([mayAddAgentsSource] `admin`). */
    val mayAddAgents: Boolean = false,
    /** [MayAddAgentsSources] when [mayAddAgents]; null otherwise. */
    val mayAddAgentsSource: String? = null,
    /** Their own stored switch (what the switch row toggles; a group may give it while this is off). */
    val directMayAddAgents: Boolean = false,
    /** The groups whose switch gives it to them here ("via Engineering"). */
    val mayAddAgentsViaGroups: List<GroupRef> = emptyList(),
)

/** Refusal reasons of the group and block routes (`AccessRefusalBody.reason`). */
object GroupRefusals {
    const val NEEDS_GROUP_MANAGER: String = "needsGroupManager"
    const val SSO_MANAGED: String = "ssoManaged"
    const val GROUP_NAME_TAKEN: String = "groupNameTaken"
    const val GROUP_NOT_USABLE_HERE: String = "groupNotUsableHere"
    const val NOT_IN_ORGANIZATION: String = "notInOrganization"
    const val CANNOT_BLOCK: String = "cannotBlock"
    const val TOO_MANY_GROUPS: String = "tooManyGroups"
    const val TOO_MANY_MEMBERS: String = "tooManyMembers"
    const val BLOCKED: String = "blocked"

    /** M9.2 (accounts.md 15): a personal workspace gives no roles (and no "May add agents") to anyone but its owner. */
    const val PERSONAL_WORKSPACE: String = "personalWorkspace"

    /** M9.3: Admins always may add agents; their switch is static. */
    const val ADMINS_ALWAYS: String = "adminsAlways"
}

/** [GroupMemberSummary.source] values. */
object GroupMemberSources {
    const val MANUAL: String = "manual"
    const val INVITE: String = "invite"
    const val SSO: String = "sso"
}

/** [PeopleResponse] `kind` filter values (`GET /api/v1/w/{id}/people?kind=`). */
object PeopleKinds {
    const val ALL: String = "all"
    const val PEOPLE: String = "people"
    const val GROUPS: String = "groups"
}
