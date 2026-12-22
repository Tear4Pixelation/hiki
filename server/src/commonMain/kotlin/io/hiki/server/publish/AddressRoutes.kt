package io.hiki.server.publish

import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgPolicy
import io.hiki.core.access.OrgRole
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.model.isValidUuid
import io.hiki.core.publish.GrantAddressBody
import io.hiki.core.publish.GrantChangeResponse
import io.hiki.core.publish.OrgAddressesResponse
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.accounts.Actor
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.hiki.server.workspaces.Organizations
import io.hiki.server.workspaces.receiveJson
import io.hiki.server.workspaces.respondRefusal
import io.hiki.server.workspaces.respondWorkspaceJson
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put

/**
 * The organization's side of custom addresses (docs/publish.md §11.4; the app's Organization settings → Publishing):
 * the organization's **Owners and Admins** list the addresses and grant each to one workspace. Anyone else, and any
 * other organization id, gets 404 before a body is read. Adding and removing addresses is the server admin's, in
 * `/admin` ([io.hiki.server.admin.AdminAddresses]).
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/orgs/{orgId}/publish/addresses` | [OrgAddressesResponse] |
 * | `PUT …/addresses/{addressId}/grant` [GrantAddressBody] | [GrantChangeResponse] (grant, or hand over: the old workspace's sites go offline) |
 * | `DELETE …/addresses/{addressId}/grant` | [GrantChangeResponse] (withdraw: the sites go offline) |
 */
internal fun Route.addressRoutes(addresses: AddressService, organizations: Organizations) {
    get("/api/v1/orgs/{orgId}/publish/addresses") {
        val (_, orgId, role) = call.orgAdministrator(organizations) ?: return@get
        call.respondWorkspaceJson(OrgAddressesResponse.serializer(), addresses.orgView(orgId, owner = role == OrgRole.Owner))
    }
    put("/api/v1/orgs/{orgId}/publish/addresses/{addressId}/grant") {
        val (actor, orgId, _) = call.orgAdministrator(organizations) ?: return@put
        val addressId = call.parameters["addressId"].orEmpty()
        val body = call.receiveJson(GrantAddressBody.serializer()) ?: return@put
        call.respondGrant(addresses.grant(orgId, addressId, body.workspaceId, actor))
    }
    delete("/api/v1/orgs/{orgId}/publish/addresses/{addressId}/grant") {
        val (actor, orgId, _) = call.orgAdministrator(organizations) ?: return@delete
        call.respondGrant(addresses.withdraw(orgId, call.parameters["addressId"].orEmpty(), actor))
    }
}

/** The caller as an Owner or Admin of the path's organization; else 404 (nothing learned) and null. */
private suspend fun ApplicationCall.orgAdministrator(organizations: Organizations): Triple<Actor.Person, OrgId, OrgRole>? {
    val user = hikiPrincipal as? Principal.User
    val orgId = parameters["orgId"]?.takeIf(::isValidUuid)?.let(::OrgId)
    val role = if (user != null && orgId != null) organizations.roleOf(orgId, user.userId) else null
    if (user == null || orgId == null || role == null || !OrgPolicy.canAdminister(role)) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return Triple(Actor.Person(user.userId, user.sessionId), orgId, role)
}

private suspend fun ApplicationCall.respondGrant(outcome: AddressService.GrantOutcome) {
    when (outcome) {
        is AddressService.GrantOutcome.Done -> respondWorkspaceJson(GrantChangeResponse.serializer(), outcome.response)
        AddressService.GrantOutcome.NotFound -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        is AddressService.GrantOutcome.NotPossible -> respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody("notPossible", outcome.reason))
    }
}
