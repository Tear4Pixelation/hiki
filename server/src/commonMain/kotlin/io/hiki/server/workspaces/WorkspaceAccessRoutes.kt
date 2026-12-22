package io.hiki.server.workspaces

import io.hiki.core.access.GroupId
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessHoldersResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.AddToWorkspaceRequest
import io.hiki.core.accounts.AddToWorkspaceResponse
import io.hiki.core.accounts.HolderPagesResponse
import io.hiki.core.accounts.MayAddAgentsResponse
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.SetMayAddAgentsRequest
import io.hiki.core.accounts.SetWorkspaceAccessRequest
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

/**
 * The routes of M9.2 and M9.3 (docs/accounts.md items 15–18; ui-agents.md §1, §2), hosted mode only, behind
 * authentication; every check is [WorkspaceAccess]'s. Refusals are `AccessRefusalBody`: `notPossible` +
 * `personalWorkspace` (no roles or switches in a personal workspace), `notPossible` + `adminsAlways`, `readOnly` +
 * `needsWorkspaceAdmin` / `guestsNotAllowed` / `needsOrgAdmin`; 400 `invalidRole` / `invalidRequest`; 404 for anything
 * the caller may not see.
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `POST /api/v1/w/{id}/members/add` [AddToWorkspaceRequest] | Admins, shared workspaces | [AddToWorkspaceResponse] (with the Undo) |
 * | `POST /api/v1/w/{id}/members/set` [SetWorkspaceAccessRequest] | Admins, shared workspaces | [MembersResponse] (the Undo) |
 * | `POST /api/v1/w/{id}/members/add/preview`, `…/members/set/preview` | Admins, shared workspaces | [AccessPreviewResponse] |
 * | `PUT /api/v1/w/{id}/members/{userId}/may-add-agents` [SetMayAddAgentsRequest] | Admins, shared workspaces | [MayAddAgentsResponse] |
 * | `PUT /api/v1/w/{id}/members/groups/{groupId}/may-add-agents` [SetMayAddAgentsRequest] | Admins, shared workspaces | [MayAddAgentsResponse] |
 * | `GET /api/v1/w/{id}/agents/permission` | anyone listed | [MayAddAgentsResponse] for the caller |
 * | `GET /api/v1/w/{id}/access/holders` | Admins (the owner of a personal workspace) | [AccessHoldersResponse] |
 * | `GET /api/v1/w/{id}/access/holders/users/{userId}/pages`, `…/groups/{groupId}/pages` | as above | [HolderPagesResponse] |
 */
internal fun Route.workspaceAccessRoutes(access: WorkspaceAccess, groups: Groups, workspaces: Workspaces, accounts: Accounts) {
    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}") {
        post("members/add") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = signedInUser() ?: return@withWorkspace
                val request = receiveJson(AddToWorkspaceRequest.serializer()) ?: return@withWorkspace
                when (val result = access.add(open, principalKey, actorOf(user), request)) {
                    is OrgResult.Done -> {
                        val members = membersOf(open, principalKey, workspaces, accounts) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                        respondWorkspaceJson(AddToWorkspaceResponse.serializer(), AddToWorkspaceResponse(members, result.value.applied, result.value.undo, result.value.skipped))
                    }
                    else -> respondOrgFailure(result)
                }
            }
        }
        post("members/set") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = signedInUser() ?: return@withWorkspace
                val request = receiveJson(SetWorkspaceAccessRequest.serializer()) ?: return@withWorkspace
                when (val result = access.set(open, principalKey, actorOf(user), request.changes)) {
                    is OrgResult.Done -> {
                        val members = membersOf(open, principalKey, workspaces, accounts) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                        respondWorkspaceJson(MembersResponse.serializer(), members)
                    }
                    else -> respondOrgFailure(result)
                }
            }
        }
        post("members/add/preview") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val request = receiveJson(AddToWorkspaceRequest.serializer()) ?: return@withWorkspace
                respondOrg(AccessPreviewResponse.serializer(), access.previewAdd(open, principalKey, request))
            }
        }
        post("members/set/preview") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val request = receiveJson(SetWorkspaceAccessRequest.serializer()) ?: return@withWorkspace
                respondOrg(AccessPreviewResponse.serializer(), access.previewSet(open, principalKey, request.changes))
            }
        }
        put("members/groups/{groupId}/may-add-agents") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = signedInUser() ?: return@withWorkspace
                val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val request = receiveJson(SetMayAddAgentsRequest.serializer()) ?: return@withWorkspace
                respondOrg(MayAddAgentsResponse.serializer(), access.setMayAddAgents(open, principalKey, actorOf(user), Subject.Group(groupId), request.allowed))
            }
        }
        put("members/{userId}/may-add-agents") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val user = signedInUser() ?: return@withWorkspace
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val request = receiveJson(SetMayAddAgentsRequest.serializer()) ?: return@withWorkspace
                respondOrg(MayAddAgentsResponse.serializer(), access.setMayAddAgents(open, principalKey, actorOf(user), Subject.User(target), request.allowed))
            }
        }
        get("agents/permission") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                respondOrg(MayAddAgentsResponse.serializer(), access.myPermission(open, principalKey))
            }
        }
        get("access/holders") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                respondOrg(AccessHoldersResponse.serializer(), access.holders(open, principalKey))
            }
        }
        get("access/holders/users/{userId}/pages") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val target = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOrg(HolderPagesResponse.serializer(), access.holderPages(open, principalKey, Subject.User(target)))
            }
        }
        get("access/holders/groups/{groupId}/pages") {
            call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
                val groupId = parameters["groupId"]?.takeIf(::isValidUuid)?.let(::GroupId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOrg(HolderPagesResponse.serializer(), access.holderPages(open, principalKey, Subject.Group(groupId)))
            }
        }
    }
}

private fun actorOf(user: Principal.User): Actor.Person = Actor.Person(user.userId, user.sessionId)

private suspend fun ApplicationCall.signedInUser(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}
