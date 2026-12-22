package io.hiki.server.workspaces

import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.AddOrgMemberRequest
import io.hiki.core.accounts.ChangeOrgRoleRequest
import io.hiki.core.accounts.OrgDetails
import io.hiki.core.accounts.OrgGuestsResponse
import io.hiki.core.accounts.OrgMembersResponse
import io.hiki.core.accounts.OrgWorkspacesResponse
import io.hiki.core.accounts.OrganizationsResponse
import io.hiki.core.accounts.TemplateAudiences
import io.hiki.core.accounts.UpdateOrganizationRequest
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer

/**
 * The organization routes of M8.6 (docs/accounts.md A8, A9, A26, A32; "UI-facing API" Organization settings), hosted
 * mode only, all behind authentication. Every check is [Organizations]'s; an organization the caller isn't a member of
 * answers 404 `notFound`, exactly like one that doesn't exist. Refusals are [AccessRefusalBody] (`readOnly` +
 * `needsOrgAdmin` / `needsOrgOwner`, `notPossible` + `lastOwner`), bad names 400 `invalidName`. One server is one
 * organization (accounts.md item 14): there is no route that creates or deletes one.
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /api/v1/orgs` | signed in | [OrganizationsResponse]: the server's organization if the caller is in it (Owner, Admin, Member) |
 * | `GET /api/v1/orgs/{id}` | members | [OrgDetails] |
 * | `PATCH /api/v1/orgs/{id}` [UpdateOrganizationRequest] | Owners (name), Owners and Admins (switches) | [OrgDetails] |
 * | `GET /api/v1/orgs/{id}/members` | Owners, Admins | [OrgMembersResponse] |
 * | `POST /api/v1/orgs/{id}/members` [AddOrgMemberRequest] | Owners, Admins | [OrgMembersResponse]; 404 unknown username |
 * | `PATCH /api/v1/orgs/{id}/members/{userId}` [ChangeOrgRoleRequest] | Owners, Admins | [OrgMembersResponse] |
 * | `DELETE /api/v1/orgs/{id}/members/{userId}` | Owners, Admins | [OrgMembersResponse] (their access in the organization's workspaces goes too) |
 * | `GET /api/v1/orgs/{id}/guests` | Owners, Admins | [OrgGuestsResponse] |
 * | `DELETE /api/v1/orgs/{id}/guests/{userId}` | Owners, Admins | [OrgGuestsResponse] (every grant of theirs in the organization) |
 * | `GET /api/v1/orgs/{id}/workspaces` | Owners, Admins | [OrgWorkspacesResponse] |
 * | `POST /api/v1/orgs/{id}/owners/{userId}` | Owners, recent auth | [OrgMembersResponse]: makes an Owner (M9.7; a guest joins as one); 403 `reauthRequired` |
 * | `DELETE /api/v1/orgs/{id}/owners/{userId}` | Owners | [OrgMembersResponse]: the Owner stays as an Admin; 409 `notPossible` + `lastOwner` |
 * | `GET /api/v1/orgs/{id}/agents` | Owners, Admins | [io.hiki.core.accounts.OrgAgentsResponse]: every agent of its people (counts only, M9.7) |
 * | `POST /api/v1/orgs/{id}/agents/{agentId}/revoke-keys` (JSON) | Owners, Admins | [io.hiki.core.accounts.RevokedAgentKeysResponse] |
 * | `POST /api/v1/orgs/{id}/members/{userId}/revoke-agent-keys` (JSON) | Owners, Admins | [io.hiki.core.accounts.RevokedAgentKeysResponse] |
 * | `POST /api/v1/w/{id}/join` | members of its organization, Open workspaces | [WorkspaceSummary]; 403 `needsInvitation` (Closed); 404 Private, unknown, outsiders |
 * | `GET /api/v1/templates/{shareId}` | the share's audience, or holders of the template link with that id | [TemplateBundle]; 404 for anyone else |
 */
fun Route.organizationRoutes(organizations: Organizations, workspaces: Workspaces, accounts: Accounts, agents: AgentService? = null, templates: TemplateImports? = null) {
    route(ORGS_PATH) {
        get {
            val user = call.signedInUser() ?: return@get
            call.respondWorkspaceJson(OrganizationsResponse.serializer(), OrganizationsResponse(workspaces.listFor(user.principalKey).organizations))
        }
    }
    route("$ORGS_PATH/{orgId}") {
        get {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@get
            call.respondOrg(OrgDetails.serializer(), organizations.details(orgId, user.userId))
        }
        patch {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@patch
            val request = call.receiveJson(UpdateOrganizationRequest.serializer()) ?: return@patch
            call.respondOrg(OrgDetails.serializer(), organizations.update(orgId, actorOf(user), request))
        }
        get("members") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@get
            call.respondOrg(OrgMembersResponse.serializer(), organizations.members(orgId, user.userId))
        }
        post("members") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@post
            val request = call.receiveJson(AddOrgMemberRequest.serializer()) ?: return@post
            val role = OrgRole.ofWire(request.role) ?: return@post call.respondError(HttpStatusCode.BadRequest, "invalidRole")
            call.respondOrg(OrgMembersResponse.serializer(), organizations.addMember(orgId, actorOf(user), request.username, role))
        }
        patch("members/{userId}") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@patch
            val target = call.pathUser() ?: return@patch
            val request = call.receiveJson(ChangeOrgRoleRequest.serializer()) ?: return@patch
            val role = OrgRole.ofWire(request.role) ?: return@patch call.respondError(HttpStatusCode.BadRequest, "invalidRole")
            call.respondOrg(OrgMembersResponse.serializer(), organizations.changeRole(orgId, actorOf(user), target, role))
        }
        delete("members/{userId}") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@delete
            val target = call.pathUser() ?: return@delete
            call.respondOrg(OrgMembersResponse.serializer(), organizations.removeMember(orgId, actorOf(user), target))
        }
        get("guests") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@get
            call.respondOrg(OrgGuestsResponse.serializer(), organizations.guests(orgId, user.userId))
        }
        delete("guests/{userId}") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@delete
            val target = call.pathUser() ?: return@delete
            call.respondOrg(OrgGuestsResponse.serializer(), organizations.removeGuest(orgId, actorOf(user), target))
        }
        // guest-accounts.md §9: Make member (a guest account joins as a Member).
        post("guests/{userId}/make-member") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@post
            val target = call.pathUser() ?: return@post
            call.respondOrg(OrgMembersResponse.serializer(), organizations.makeMember(orgId, actorOf(user), target))
        }
        get("workspaces") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@get
            call.respondOrg(OrgWorkspacesResponse.serializer(), organizations.workspaceList(orgId, user.userId))
        }
        // M9.7 (accounts.md item 19): Owners make and remove Owners, never below one.
        post("owners/{userId}") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@post
            val target = call.pathUser() ?: return@post
            call.respondOrg(OrgMembersResponse.serializer(), organizations.makeOwner(orgId, actorOf(user), target))
        }
        delete("owners/{userId}") {
            val (user, orgId) = call.userAndOrg(organizations) ?: return@delete
            val target = call.pathUser() ?: return@delete
            call.respondOrg(OrgMembersResponse.serializer(), organizations.removeOwner(orgId, actorOf(user), target))
        }
        // M9.7 (ui-admin-merged.md §3): the agents overview of Owners and Admins, and revoking keys.
        if (agents != null) {
            get("agents") {
                val (user, orgId) = call.userAndOrg(organizations) ?: return@get
                if (organizations.roleOf(orgId, user.userId)?.administers != true) return@get call.respondOrgFailure(OrgResult.Refused("needsOrgAdmin"))
                call.respondWorkspaceJson(io.hiki.core.accounts.OrgAgentsResponse.serializer(), agents.organizationOverview(orgId))
            }
            post("agents/{agentId}/revoke-keys") {
                val (user, orgId) = call.userAndOrg(organizations) ?: return@post
                if (organizations.roleOf(orgId, user.userId)?.administers != true) return@post call.respondOrgFailure(OrgResult.Refused("needsOrgAdmin"))
                if (!call.request.contentType().match(io.ktor.http.ContentType.Application.Json)) return@post call.respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
                val agentId = call.parameters["agentId"]?.takeIf(::isValidUuid)?.let { io.hiki.core.access.AgentId(it) }
                    ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val revoked = agents.revokeAgentKeys(orgId, agentId, actorOf(user)) ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondWorkspaceJson(io.hiki.core.accounts.RevokedAgentKeysResponse.serializer(), io.hiki.core.accounts.RevokedAgentKeysResponse(revoked))
            }
            post("members/{userId}/revoke-agent-keys") {
                val (user, orgId) = call.userAndOrg(organizations) ?: return@post
                if (organizations.roleOf(orgId, user.userId)?.administers != true) return@post call.respondOrgFailure(OrgResult.Refused("needsOrgAdmin"))
                if (!call.request.contentType().match(io.ktor.http.ContentType.Application.Json)) return@post call.respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
                val target = call.pathUser() ?: return@post
                val revoked = agents.revokePersonsAgentKeys(orgId, target, actorOf(user)) ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                call.respondWorkspaceJson(io.hiki.core.accounts.RevokedAgentKeysResponse.serializer(), io.hiki.core.accounts.RevokedAgentKeysResponse(revoked))
            }
        }
    }
    post("${io.hiki.core.sync.SyncApi.WORKSPACE_PREFIX}/{workspaceId}/join") {
        val user = call.signedInUser() ?: return@post
        // A JSON body ({} is fine): a cross-site form can't send one (with the Origin rule, defence in depth).
        if (!call.request.contentType().match(io.ktor.http.ContentType.Application.Json)) return@post call.respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid) ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        when (val result = workspaces.join(user.principalKey, workspaceId)) {
            JoinResult.NotFound -> call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            JoinResult.NeedsInvitation -> call.respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", "needsInvitation"))
            is JoinResult.Joined -> {
                val summary = workspaces.listFor(user.principalKey).workspaces.firstOrNull { it.id == workspaceId }
                    ?: WorkspaceSummary(workspaceId, result.workspace.name, WorkspaceRelations.MEMBER, ownerKind = result.workspace.ownerKind)
                call.respondWorkspaceJson(WorkspaceSummary.serializer(), summary)
            }
        }
    }
    get("$TEMPLATES_PATH/{shareId}") {
        val user = call.signedInUser() ?: return@get
        val shareId = call.parameters["shareId"]?.takeIf(::isValidUuid) ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        // A template share (M8.6), else a template link the caller holds (A26: the same path serves both).
        val bundle = templateFor(shareId, user.userId, workspaces, accounts)
            ?: templates?.heldLink(user, io.hiki.core.access.LinkId(shareId))?.let { templates.bundleOfLink(it) }
            ?: return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.respondWorkspaceJson(TemplateBundle.serializer(), bundle)
    }
}

/**
 * The bundle of template share [shareId] for [userId], or null when it doesn't exist, was revoked, or [userId] is
 * outside its audience (`organization`: members of the workspace's organization; `signedIn`: anyone signed in here).
 */
private suspend fun templateFor(shareId: String, userId: UserId, workspaces: Workspaces, accounts: Accounts): TemplateBundle? {
    val share = accounts.organizations.templateShare(shareId) ?: return null
    val registered = accounts.workspaces.registered(share.workspaceId) ?: return null
    if (share.audience == TemplateAudiences.ORGANIZATION) {
        val orgId = registered.organizationId ?: return null
        if (accounts.organizations.ensureLoaded().roleOf(orgId, userId)?.isMember != true) return null
    } else if (share.audience != TemplateAudiences.SIGNED_IN) {
        return null
    }
    val use = workspaces.registry.withWorkspace(share.workspaceId) { open -> open.service.templateBundle(share.typeIds.map(::TypeId)) }
    return (use as? WorkspaceUse.Done)?.value
}

/** `/api/v1/orgs`. */
const val ORGS_PATH: String = "/api/v1/orgs"

/** `/api/v1/templates` (A26 template shares). */
const val TEMPLATES_PATH: String = "/api/v1/templates"

/** The signed-in user of a hosted request, or answers 404 (any other principal) and null. */
private suspend fun ApplicationCall.signedInUser(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

/**
 * The signed-in user and the path's organization, if they are in it (Owner, Admin or Member); else answers 404 before
 * any body is read (an outsider learns nothing, not even that a body was wrong) and null.
 */
private suspend fun ApplicationCall.userAndOrg(organizations: Organizations): Pair<Principal.User, OrgId>? {
    val user = signedInUser() ?: return null
    val orgId = parameters["orgId"]?.takeIf(::isValidUuid)?.let(::OrgId)
    if (orgId == null || organizations.roleOf(orgId, user.userId)?.isMember != true) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return user to orgId
}

private suspend fun ApplicationCall.pathUser(): UserId? {
    val userId = parameters["userId"]?.takeIf(::isValidUuid)?.let(::UserId)
    if (userId == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return userId
}

private fun actorOf(user: Principal.User): Actor.Person = Actor.Person(user.userId, user.sessionId)

/** Writes an [OrgResult]: the value, or 404 / 403 + reason / 409 + reason / 400 `invalidName` / 403 `reauthRequired`. */
internal suspend fun <Body> ApplicationCall.respondOrg(serializer: KSerializer<Body>, result: OrgResult<Body>, status: HttpStatusCode = HttpStatusCode.OK) {
    if (result is OrgResult.Done) respondWorkspaceJson(serializer, result.value, status) else respondOrgFailure(result)
}

/** Writes a refused [OrgResult] (anything but `Done`). */
internal suspend fun ApplicationCall.respondOrgFailure(result: OrgResult<*>) {
    when (result) {
        is OrgResult.Done -> respondError(HttpStatusCode.InternalServerError, "internal")
        OrgResult.NotFound -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        is OrgResult.Refused -> respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", result.reason))
        is OrgResult.NotPossible ->
            if (result.reason == "invalidName" || result.reason == "invalidRole") respondError(HttpStatusCode.BadRequest, result.reason)
            else respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody("notPossible", result.reason))
        OrgResult.ReauthRequired -> respondError(HttpStatusCode.Forbidden, "reauthRequired")
    }
}

/** An `orgAccess` wire name, or null. */
internal fun orgAccessOf(name: String?): OrgAccess? = OrgAccess.ofWire(name)
