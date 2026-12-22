package io.hiki.server.workspaces

import io.hiki.core.access.GroupId
import io.hiki.core.access.OrgId
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.BlockRequest
import io.hiki.core.accounts.BlocksResponse
import io.hiki.core.accounts.CreateGroupRequest
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupMemberRequest
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.MemberDetail
import io.hiki.core.accounts.OrgGroupsResponse
import io.hiki.core.accounts.SetGroupRoleRequest
import io.hiki.core.accounts.UpdateGroupRequest
import io.hiki.core.accounts.WorkspaceGroupsResponse
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.core.sync.workspaceRoleOfWire
import io.hiki.server.AccessCommandResult
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

/**
 * The group and block routes of M8.7 (docs/accounts.md §7a GR4, GR13), hosted mode only, behind authentication. Every
 * check is [Groups]'s; a group, organization or workspace the caller may not see answers 404 `notFound` before any body
 * is read. Refusals are `AccessRefusalBody` (`readOnly` + `needsGroupManager` / `ssoManaged` / `needsOrgAdmin` /
 * `needsWorkspaceAdmin` / `cannotBlock` / `notInOrganization` / `guestsNotAllowed`; `notPossible` + `groupNameTaken` /
 * `tooManyGroups` / `tooManyMembers`).
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET/POST /api/v1/orgs/{id}/groups` | members (list); Owners, Admins, Members when allowed (create) | [OrgGroupsResponse]; 201 [GroupSummary] |
 * | `GET/POST /api/v1/w/{id}/groups` | members, not the organization's guests (list); Admins (create) | [WorkspaceGroupsResponse]; 201 [GroupSummary] |
 * | `GET/PATCH/DELETE /api/v1/groups/{groupId}` | the scope's members; managers; the scope's admins | [GroupDetail]; 204-like `{applied}` |
 * | `POST /api/v1/groups/{groupId}/members`, `DELETE …/members/{userId}` | managers, scope admins | [GroupDetail] |
 * | `POST /api/v1/groups/{groupId}/managers`, `DELETE …/managers/{userId}` | managers, scope admins | [GroupDetail] |
 * | `GET /api/v1/groups/{groupId}/access?workspace=` | the scope's members | [GroupReach] (bounded by the caller's view) |
 * | `POST /api/v1/groups/{groupId}/promote` | the owning organization's Owners and Admins | [GroupDetail] |
 * | `PUT/DELETE /api/v1/w/{id}/members/groups/{groupId}` [SetGroupRoleRequest] | workspace Admins | `{applied}` |
 * | `GET /api/v1/w/{id}/members/{userId}` | members | [MemberDetail] |
 * | `GET /api/v1/w/{id}/blocks`, `PUT/DELETE …/blocks/{userId}` [BlockRequest], `GET …/blocks/{userId}/preview` | workspace Admins | [BlocksResponse]; `{applied}`; [AccessPreviewResponse] |
 * | `GET /api/v1/orgs/{id}/blocks`, `PUT/DELETE …/blocks/{userId}`, `GET …/blocks/{userId}/preview` | Owners, Admins | the same |
 * | `GET /api/v1/w/{id}/members/groups/{groupId}/preview?role=<role\|none>` | workspace Admins | [AccessPreviewResponse] |
 * | `GET /api/v1/w/{id}/members/{userId}/preview?role=<role\|none>` | workspace Admins | [AccessPreviewResponse] |
 * | `GET /api/v1/groups/{groupId}/preview?workspace=&delete=true` | the scope's admins | [AccessPreviewResponse] (one workspace) |
 * | `DELETE /api/v1/w/{id}/groups/{groupId}` | workspace Admins | `{applied}`: the group's role, entries and grants here go |
 * | `DELETE /api/v1/w/{id}/guests/{userId}` | workspace Admins | `{applied}`: a guest's entries and grants here go; 409 `notAGuest` |
 */
internal fun Route.groupRoutes(groups: Groups, workspaces: Workspaces, accounts: Accounts) {
    route("$ORGS_PATH/{orgId}") {
        get("groups") {
            val (user, orgId) = call.userAndOrgId() ?: return@get
            call.respondOrg(OrgGroupsResponse.serializer(), groups.orgGroups(orgId, user.userId))
        }
        post("groups") {
            val (user, orgId) = call.userAndOrgId() ?: return@post
            if (groups.orgGroups(orgId, user.userId) == OrgResult.NotFound) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val request = call.receiveJson(CreateGroupRequest.serializer()) ?: return@post
            call.respondOrg(GroupSummary.serializer(), groups.createOrgGroup(orgId, actorOf(user), request.name, request.description), HttpStatusCode.Created)
        }
        get("blocks") {
            val (user, orgId) = call.userAndOrgId() ?: return@get
            call.respondOrg(BlocksResponse.serializer(), groups.orgBlocks(orgId, user.userId))
        }
        get("blocks/{userId}/preview") {
            val (user, orgId) = call.userAndOrgId() ?: return@get
            val target = call.pathUserId() ?: return@get
            call.respondOrg(AccessPreviewResponse.serializer(), groups.orgBlockPreview(orgId, user.userId, target))
        }
        put("blocks/{userId}") {
            val (user, orgId) = call.userAndOrgId() ?: return@put
            val target = call.pathUserId() ?: return@put
            if (groups.orgBlocks(orgId, user.userId) == OrgResult.NotFound) return@put call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val request = call.receiveJson(BlockRequest.serializer()) ?: return@put
            call.respondApplied(groups.blockInOrg(orgId, actorOf(user), target, request.note))
        }
        delete("blocks/{userId}") {
            val (user, orgId) = call.userAndOrgId() ?: return@delete
            val target = call.pathUserId() ?: return@delete
            call.respondApplied(groups.unblockInOrg(orgId, actorOf(user), target))
        }
    }
    route(GROUPS_PATH + "/{groupId}") {
        get {
            val (user, groupId) = call.userAndGroup() ?: return@get
            call.respondOrg(GroupDetail.serializer(), groups.detail(groupId, user.userId))
        }
        patch {
            val (user, groupId) = call.userAndGroup() ?: return@patch
            if (groups.detail(groupId, user.userId) == OrgResult.NotFound) return@patch call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val request = call.receiveJson(UpdateGroupRequest.serializer()) ?: return@patch
            call.respondOrg(GroupDetail.serializer(), groups.update(groupId, actorOf(user), request.name, request.description, request.clearDescription))
        }
        delete {
            val (user, groupId) = call.userAndGroup() ?: return@delete
            call.respondApplied(groups.delete(groupId, actorOf(user)))
        }
        post("members") {
            val (user, groupId) = call.userAndGroup() ?: return@post
            if (groups.detail(groupId, user.userId) == OrgResult.NotFound) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val request = call.receiveJson(GroupMemberRequest.serializer()) ?: return@post
            call.respondOrg(GroupDetail.serializer(), groups.addMember(groupId, actorOf(user), request.userId?.takeIf(::isValidUuid), request.username))
        }
        delete("members/{userId}") {
            val (user, groupId) = call.userAndGroup() ?: return@delete
            val target = call.pathUserId() ?: return@delete
            call.respondOrg(GroupDetail.serializer(), groups.removeMember(groupId, actorOf(user), target))
        }
        post("managers") {
            val (user, groupId) = call.userAndGroup() ?: return@post
            if (groups.detail(groupId, user.userId) == OrgResult.NotFound) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val request = call.receiveJson(GroupMemberRequest.serializer()) ?: return@post
            call.respondOrg(GroupDetail.serializer(), groups.setManager(groupId, actorOf(user), request.userId?.takeIf(::isValidUuid), request.username, manager = true))
        }
        delete("managers/{userId}") {
            val (user, groupId) = call.userAndGroup() ?: return@delete
            val target = call.pathUserId() ?: return@delete
            call.respondOrg(GroupDetail.serializer(), groups.setManager(groupId, actorOf(user), target.value, null, manager = false))
        }
        get("access") {
            val (user, groupId) = call.userAndGroup() ?: return@get
            val workspace = call.request.queryParameters["workspace"]?.takeIf(::isValidUuid)
            call.respondOrg(GroupReach.serializer(), groups.reach(groupId, user.userId, workspace))
        }
        post("promote") {
            val (user, groupId) = call.userAndGroup() ?: return@post
            call.respondOrg(GroupDetail.serializer(), groups.promote(groupId, actorOf(user)))
        }
        get("preview") {
            val (user, groupId) = call.userAndGroup() ?: return@get
            // Only `delete=true` exists (a deletion's What changes); a group the caller may not see is 404 first, whatever else.
            val workspace = call.request.queryParameters["workspace"]?.takeIf(::isValidUuid).orEmpty()
            val result = groups.deletePreviewIn(groupId, user.userId, workspace)
            if (result is OrgResult.Done && call.request.queryParameters["delete"] != "true") return@get call.respondError(HttpStatusCode.BadRequest, "invalidPreview")
            call.respondOrg(AccessPreviewResponse.serializer(), result)
        }
    }
    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}") {
        get("groups") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                respondOrg(WorkspaceGroupsResponse.serializer(), groups.workspaceGroups(open, principalKey))
            }
        }
        post("groups") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val request = receiveJson(CreateGroupRequest.serializer()) ?: return@withWorkspace
                respondOrg(GroupSummary.serializer(), groups.createWorkspaceGroup(open, principalKey, actorOf(user), request.name, request.description), HttpStatusCode.Created)
            }
        }
        put("members/groups/{groupId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (open.service.visibilityOf(principalKey).role == null || !groups.usableHere(open, groupId)) {
                    return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                }
                val request = receiveJson(SetGroupRoleRequest.serializer()) ?: return@withWorkspace
                val role = workspaceRoleOfWire(request.role)?.takeIf { it != WorkspaceRole.Commenter } ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidRole")
                // M9.2 (accounts.md 15): no group roles in a personal workspace (its groups reach pages only).
                if (refusePersonal(open)) return@withWorkspace
                respondGroupRole(groups.setGroupRole(open, principalKey, actorOf(user), groupId, role, request.mayAddAgents))
            }
        }
        delete("members/groups/{groupId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondGroupRole(groups.setGroupRole(open, principalKey, actorOf(user), groupId, null))
            }
        }
        get("members/groups/{groupId}/preview") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val role = previewRoleOf(request.queryParameters["role"]) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidRole")
                respondOrg(AccessPreviewResponse.serializer(), groups.groupRolePreview(open, principalKey, groupId, role.role))
            }
        }
        get("members/{userId}/preview") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val role = previewRoleOf(request.queryParameters["role"]) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidRole")
                respondOrg(AccessPreviewResponse.serializer(), groups.memberRolePreview(open, principalKey, target, role.role))
            }
        }
        delete("groups/{groupId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondGroupRole(groups.removeFromWorkspace(open, principalKey, actorOf(user), groupId))
            }
        }
        delete("guests/{userId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondGroupRole(groups.removeGuest(open, principalKey, actorOf(user), target))
            }
        }
        get("members/{userId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOrg(MemberDetail.serializer(), groups.memberDetail(open, principalKey, target))
            }
        }
        get("blocks") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                when (open.service.visibilityOf(principalKey).role) {
                    null -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                    WorkspaceRole.Admin -> respondWorkspaceJson(BlocksResponse.serializer(), BlocksResponse(groups.workspaceBlocks(open)))
                    else -> respondOrgFailure(OrgResult.Refused("needsWorkspaceAdmin"))
                }
            }
        }
        get("blocks/{userId}/preview") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOrg(AccessPreviewResponse.serializer(), groups.workspaceBlockPreview(open, principalKey, target))
            }
        }
        put("blocks/{userId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                when (open.service.visibilityOf(principalKey).role) {
                    null -> return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                    WorkspaceRole.Admin -> Unit
                    else -> return@withWorkspace respondOrgFailure(OrgResult.Refused("needsWorkspaceAdmin"))
                }
                val request = receiveJson(BlockRequest.serializer()) ?: return@withWorkspace
                respondApplied(groups.blockInWorkspace(open, principalKey, actorOf(user), target, request.note))
            }
        }
        delete("blocks/{userId}") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = hikiPrincipal as? Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondApplied(groups.unblockInWorkspace(open, principalKey, actorOf(user), target))
            }
        }
    }
}

/** A preview's `role` parameter: `admin`, `editor`, `viewer`, or `none` (no role); null for anything else. */
private class PreviewRole(val role: WorkspaceRole?)

private fun previewRoleOf(value: String?): PreviewRole? = when (value) {
    "none" -> PreviewRole(null)
    else -> workspaceRoleOfWire(value)?.takeIf { it != WorkspaceRole.Commenter }?.let(::PreviewRole)
}

/** `/api/v1/groups`. */
const val GROUPS_PATH: String = "/api/v1/groups"

private suspend fun ApplicationCall.respondApplied(result: OrgResult<Unit>) {
    if (result is OrgResult.Done) respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse()) else respondOrgFailure(result)
}

private suspend fun ApplicationCall.respondGroupRole(result: OrgResult<AccessCommandResult>) {
    when (result) {
        is OrgResult.Done -> when (val applied = result.value) {
            AccessCommandResult.Applied -> respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse())
            is AccessCommandResult.Refused -> respondCommandRefusal(applied.reason)
        }
        else -> respondOrgFailure(result)
    }
}

private suspend fun ApplicationCall.signedIn(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

/** The signed-in user and the path's organization id (membership is checked by [Groups]; 404 for a malformed id). */
private suspend fun ApplicationCall.userAndOrgId(): Pair<Principal.User, OrgId>? {
    val user = signedIn() ?: return null
    val orgId = parameters["orgId"]?.takeIf(::isValidUuid)?.let(::OrgId)
    if (orgId == null) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return user to orgId
}

private suspend fun ApplicationCall.userAndGroup(): Pair<Principal.User, GroupId>? {
    val user = signedIn() ?: return null
    val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId)
    if (groupId == null) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return user to groupId
}

private suspend fun ApplicationCall.pathUserId(): UserId? {
    val userId = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId)
    if (userId == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return userId
}

private fun actorOf(user: Principal.User): Actor.Person = Actor.Person(user.userId, user.sessionId)
