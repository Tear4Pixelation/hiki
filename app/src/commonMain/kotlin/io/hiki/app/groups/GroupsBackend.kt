package io.hiki.app.groups

import io.hiki.app.sharing.ShareCall
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.BlocksResponse
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.MemberDetail
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.WorkspaceGroupsResponse

/*
 * The seam between Settings → Members & Groups (hiki/docs/ui-groups.md §1) and the server's group, member and block
 * API (docs/accounts.md §7a GR4, GR13; server `GroupRoutes.kt`). The screens are built against [GroupsBackend] only:
 * `HttpGroupsBackend` is the real one (the workspace's server, its session); tests use the TEMPORARY in-memory stub of
 * the test sources. Every call answers a [ShareCall] (the sharing seam's answer type), nothing throws for a server's
 * answer, and the server bounds every answer to what the caller may see: the screens never filter anything themselves.
 */

/** Where a group lives when it is created: this workspace, or its organization (ui-groups.md §1.4 "Use it in"). */
enum class GroupHome { Workspace, Organization }

/** Where a block applies (ui-groups.md §1.7 "Block from"): this workspace, or every workspace of its organization. */
enum class BlockScope { Workspace, Organization }

/**
 * Members & Groups of **one workspace** on its server, as the signed-in caller. The app gets one per open workspace
 * from its account backend (`AccountBackend.groupsBackend`); null where the workspace has no accounts.
 */
interface GroupsBackend : InviteLinksBackend {
    /** The workspace these calls are about. */
    val workspaceId: String

    /**
     * The organization of an organization workspace (its id, for organization groups and organization blocks), or null
     * for a personal workspace.
     */
    val organizationId: String?

    /** `GET /api/v1/w/{id}/members`: members with their role's source and groups, guests and blocked people (Admins). */
    suspend fun members(): ShareCall<MembersResponse>

    /** `POST /api/v1/w/{id}/members`: adds the user with exactly [username] (no directory search, A26) as [role]. */
    suspend fun addMember(username: String, role: String): ShareCall<MembersResponse>

    /** `PATCH /api/v1/w/{id}/members/{userId}`: a direct role (for a member through a group: gives them one). */
    suspend fun setMemberRole(userId: String, role: String): ShareCall<MembersResponse>

    /** `DELETE /api/v1/w/{id}/members/{userId}`: ends the direct role (their groups still count). */
    suspend fun removeMember(userId: String): ShareCall<MembersResponse>

    /**
     * What changes when [userId]'s direct role becomes [role] (null: removed), counted over the caller's view. Needs
     * the server's member-role preview (`GET /api/v1/w/{id}/members/{userId}/preview?role=`); [ShareCall.NotFound]
     * until it exists, and the screens then confirm without the list.
     */
    suspend fun previewMemberRole(userId: String, role: String?): ShareCall<AccessPreviewResponse>

    /** `GET /api/v1/w/{id}/members/{userId}`: a member's page (Why, groups, direct role, reach, the caller's actions). */
    suspend fun memberDetail(userId: String): ShareCall<MemberDetail>

    /** `GET /api/v1/w/{id}/groups`: the workspace's groups, the organization's groups with access here, what may be created. */
    suspend fun workspaceGroups(): ShareCall<WorkspaceGroupsResponse>

    /** Creates a group named [name] here ([GroupHome.Workspace]) or in the organization (its Owners and Admins). */
    suspend fun createGroup(name: String, home: GroupHome): ShareCall<GroupSummary>

    /** `GET /api/v1/groups/{id}`: a group's page; members and managers are null for callers who may not see them. */
    suspend fun group(groupId: String): ShareCall<GroupDetail>

    /** `PATCH /api/v1/groups/{id}`: a new name (1–60 characters, unique in its scope). */
    suspend fun renameGroup(groupId: String, name: String): ShareCall<GroupDetail>

    /** `DELETE /api/v1/groups/{id}`: every entry naming it goes with it (no Undo, accounts.md GR2). */
    suspend fun deleteGroup(groupId: String): ShareCall<Unit>

    /**
     * What deleting [groupId] changes in this workspace, counted over the caller's view. Needs the server's group
     * preview (`GET /api/v1/groups/{id}/preview?workspace=&delete=true`); [ShareCall.NotFound] until it exists.
     */
    suspend fun previewDeleteGroup(groupId: String): ShareCall<AccessPreviewResponse>

    /** `POST /api/v1/groups/{id}/members` by user id (from the list) or by exact [username]. */
    suspend fun addGroupMember(groupId: String, userId: String?, username: String?): ShareCall<GroupDetail>

    /** `DELETE /api/v1/groups/{id}/members/{userId}`. */
    suspend fun removeGroupMember(groupId: String, userId: String): ShareCall<GroupDetail>

    /** `POST /api/v1/groups/{id}/managers`. */
    suspend fun addGroupManager(groupId: String, userId: String?, username: String?): ShareCall<GroupDetail>

    /** `DELETE /api/v1/groups/{id}/managers/{userId}`. */
    suspend fun removeGroupManager(groupId: String, userId: String): ShareCall<GroupDetail>

    /** `GET /api/v1/groups/{id}/access?workspace=`: where it has access, bounded by the caller's view ("And places you can't see"). */
    suspend fun groupReach(groupId: String): ShareCall<GroupReach>

    /** `POST /api/v1/groups/{id}/promote`: a workspace group becomes an organization group (Owners and Admins). */
    suspend fun promoteGroup(groupId: String): ShareCall<GroupDetail>

    /** `PUT /api/v1/w/{id}/members/groups/{groupId}` (a role) or `DELETE` ([role] null: no role here). */
    suspend fun setGroupRole(groupId: String, role: String?): ShareCall<Unit>

    /**
     * What a group's role here becoming [role] (null: none) changes, counted over the caller's view. Needs the
     * server's group preview (`GET /api/v1/w/{id}/members/groups/{groupId}/preview?role=`); [ShareCall.NotFound] until
     * it exists.
     */
    suspend fun previewGroupRole(groupId: String, role: String?): ShareCall<AccessPreviewResponse>

    /** `GET /api/v1/w/{id}/people?query=&kind=people`: the Add people picker (members, organization members, exact usernames). */
    suspend fun people(query: String): ShareCall<PeopleResponse>

    /** `GET /api/v1/w/{id}/blocks` (Admins): workspace blocks and the organization's. */
    suspend fun blocks(): ShareCall<BlocksResponse>

    /**
     * `GET /api/v1/orgs/{id}/blocks` (the organization's Owners and Admins): tells organization blocks apart in the
     * Blocked list ([io.hiki.core.accounts.BlockedSummary] carries no scope yet). [ShareCall.NotFound] for a personal
     * workspace.
     */
    suspend fun organizationBlocks(): ShareCall<BlocksResponse>

    /** `GET …/blocks/{userId}/preview` of the workspace or ([scope] organization) of its organization. */
    suspend fun blockPreview(userId: String, scope: BlockScope): ShareCall<AccessPreviewResponse>

    /** `PUT …/blocks/{userId}` with an optional [note] for admins (≤ 200 characters). */
    suspend fun block(userId: String, scope: BlockScope, note: String?): ShareCall<Unit>

    /** `DELETE …/blocks/{userId}`. */
    suspend fun unblock(userId: String, scope: BlockScope): ShareCall<Unit>

    /**
     * "Remove from <workspace>" of an organization group (§1.2): `DELETE /api/v1/w/{id}/groups/{groupId}`; its role
     * and every page share and type grant here go. Default: [ShareCall.NotFound].
     */
    suspend fun removeGroupHere(groupId: String): ShareCall<Unit> = ShareCall.NotFound

    /** A guest's Remove (§1.1): `DELETE /api/v1/w/{id}/guests/{userId}`; their shares and grants here go. */
    suspend fun removeGuest(userId: String): ShareCall<Unit> = ShareCall.NotFound

    // ---- M9.3: one Add, "May add agents" (ui-agents.md §1). The defaults answer as a server without the routes. ----

    /**
     * Who may add agents here besides the Admins (people and groups by their own switch, invite links), from
     * `mayAddAgents` on the members, groups and invite links the server lists; default: nobody (the screens still show
     * Admins on).
     */
    suspend fun agentPermissions(): ShareCall<AgentPermissions> = ShareCall.Ok(AgentPermissions())

    /**
     * Turns "May add agents" of a person or group here on or off (`PUT …/members/{userId}/may-add-agents`,
     * `PUT …/members/groups/{groupId}/may-add-agents`). Default: refused with [NOT_AVAILABLE_YET]. Admins always may
     * (the server refuses `adminsAlways`); the screens never ask for them.
     */
    suspend fun setMayAddAgents(holder: AccessHolder, mayAddAgents: Boolean): ShareCall<Unit> = ShareCall.Refused("notPossible", NOT_AVAILABLE_YET)

    /**
     * The Add dialog: every pick gets the request's role (null: No role) and May add agents, in one step, without an
     * invitation (`POST /api/v1/w/{id}/members/add`). Answers what the Undo needs. Default: refused with
     * [NOT_AVAILABLE_YET].
     */
    suspend fun add(request: AddRequest): ShareCall<AddResult> = ShareCall.Refused("notPossible", NOT_AVAILABLE_YET)

    /**
     * Sets exactly these roles and switches as one batch (`POST /api/v1/w/{id}/members/set`): the Add's Undo with
     * [AddResult.undo]. Default: refused with [NOT_AVAILABLE_YET].
     */
    suspend fun setWorkspaceAccess(changes: List<io.hiki.core.accounts.WorkspaceAccessChange>): ShareCall<Unit> =
        ShareCall.Refused("notPossible", NOT_AVAILABLE_YET)

    /** "<name>’s agents here" on a member's page: [userId]'s agents with access in this workspace. Default: none. */
    suspend fun agentsHere(userId: String): ShareCall<List<AgentHere>> = ShareCall.Ok(emptyList())

    // ---- M9.2: Who has access of a personal workspace (ui-agents.md §2) ----

    /** The people, groups and agents with access to any page of this personal workspace, with their page counts. */
    suspend fun whoHasAccess(): ShareCall<WhoHasAccess> = ShareCall.NotFound

    /** The Pages dialog: where [holder] has access here (pages and their levels, within the caller's view). */
    suspend fun pagesOf(holder: AccessHolder): ShareCall<GroupReach> = ShareCall.NotFound

    /** "Remove from all": every page share and grant of [holder] here goes. */
    suspend fun removeEverywhere(holder: AccessHolder): ShareCall<Unit> = ShareCall.NotFound
}
