package io.hiki.server.workspaces

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.SchemaLevel
import io.hiki.core.accounts.CreateTemplateShareRequest
import io.hiki.core.accounts.SetTypeGrantRequest
import io.hiki.core.accounts.TemplateAudiences
import io.hiki.core.accounts.TemplateShareSummary
import io.hiki.core.accounts.TemplateSharesResponse
import io.hiki.core.accounts.TypeGrantSummary
import io.hiki.core.accounts.TypeGrantsResponse
import io.hiki.core.accounts.WorkspaceSettingsRequest
import io.hiki.core.model.TypeId
import io.hiki.server.accounts.Actor
import io.hiki.core.access.CommandRefusalReason
import io.hiki.core.access.Refusal
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.AddMemberRequest
import io.hiki.core.accounts.ChangeMemberRoleRequest
import io.hiki.core.accounts.CreateWorkspaceRequest
import io.hiki.core.accounts.RenameWorkspaceRequest
import io.hiki.core.accounts.GuestSummary
import io.hiki.core.accounts.MemberRoleSources
import io.hiki.core.accounts.MemberSummary
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.SetPageAccessRequest
import io.hiki.core.accounts.WorkspaceRelations
import io.hiki.core.accounts.ImageRefusalBody
import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.accounts.WorkspaceMetadata
import io.hiki.core.accounts.WorkspaceStorage
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.accounts.WorkspacesResponse
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.core.sync.wireName
import io.hiki.core.sync.workspaceRoleOfWire
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.User
import io.hiki.server.accounts.UserStatus
import io.hiki.server.images.ImageRules
import io.hiki.server.images.ImageUpload
import io.hiki.server.images.normalizeImage
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.request.receiveMultipart
import io.hiki.server.JsonLimits
import io.hiki.server.handleFeed
import io.hiki.server.handlePush
import io.hiki.server.respondError
import io.hiki.server.respondSyncHealth
import io.hiki.server.syncPrincipalOrRefuse
import io.hiki.server.hikiPrincipal
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytes
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

/**
 * The workspace routes of M8.4b (accounts.md §11.3, A9, A27; "UI-facing API" Members), all behind authentication and
 * all through [Workspaces.open], so an id the caller isn't listed for reads exactly like one that doesn't exist (404
 * `notFound`, proposal (93)). JSON bodies (`Content-Type: application/json`); errors `{"error": code}`; refused access
 * changes [AccessRefusalBody].
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /api/v1/workspaces` | anyone signed in | [WorkspacesResponse]: member workspaces (personal included; one is created on first use) then guest ones |
 * | `POST /api/v1/workspaces` [CreateWorkspaceRequest] | members of the server's organization (Members when it lets them) | 201 [WorkspaceSummary] of a new shared workspace of the server's organization (item 14); 400 `invalidName`; 403 `cannotCreateWorkspaces`; 404 another `organizationId`, or a guest; 409 `notPossible` at [Workspaces.MAX_ORGANIZATION_WORKSPACES] |
 * | `GET /api/v1/w/{id}` | listed | [WorkspaceMetadata] (the icon for members and guests alike) |
 * | `PATCH /api/v1/w/{id}` [RenameWorkspaceRequest] | Admins (local mode: the token's owner) | [WorkspaceMetadata]; 400 `invalidName` |
 * | `GET /api/v1/w/{id}/icon[?v=hash]` | listed (members and guests) | the 256 × 256 PNG; 404 when none is set, and for anyone else |
 * | `PUT /api/v1/w/{id}/icon[?x&y&size]` (raw image body) | Admins | [WorkspaceMetadata]; 422 [ImageRefusalBody]; 403 `needsWorkspaceAdmin` |
 * | `DELETE /api/v1/w/{id}/icon` | Admins | [WorkspaceMetadata] |
 * | `POST /api/v1/w/{id}/operations` | listed | as `POST /api/v1/operations` (push results through the gate) |
 * | `GET /api/v1/w/{id}/feed` | listed | as `GET /api/v1/feed` (the filtered row feed) |
 * | `GET /api/v1/w/{id}/sync/health` | the owner (hosted), the token (local) | `SyncHealth`; 404 for anyone else |
 * | `GET /api/v1/w/{id}/storage` | Admins and server admins (other members 403 `needsWorkspaceAdmin`, guests 404; hosted only) | [WorkspaceStorage]: usage, quota, the limit switch |
 * | `GET /api/v1/w/{id}/members` | members (guests get 404) | [MembersResponse]; guests and last activity only for Admins |
 * | `POST /api/v1/w/{id}/members` [AddMemberRequest] | Admins | [MembersResponse]; 404 unknown username; 403 `readOnly` + `needsWorkspaceAdmin`; organization workspaces: outsiders join as guests (403 `guestsNotAllowed`) |
 * | `PATCH /api/v1/w/{id}/members/{userId}` [ChangeMemberRoleRequest] | Admins | [MembersResponse]; 404 not a member; 409 `notPossible` + `ownerRole` |
 * | `DELETE /api/v1/w/{id}/members/{userId}` | Admins | [MembersResponse]; as PATCH |
 * | `PUT /api/v1/w/{id}/pages/{pageId}/access/{userId}` [SetPageAccessRequest] | Full on the page | [AccessChangeResponse]; 404 hidden page or unknown user; 403 `needsFullAccess` |
 * | `DELETE /api/v1/w/{id}/pages/{pageId}/access/{userId}` | Full on the page | as PUT (back to inherited) |
 * | `GET /api/v1/w/{id}/people?query=` | members | [PeopleResponse] (members by prefix, plus an exact username) |
 *
 * Local mode serves the same routes for its one workspace, its owner (the token) an Admin: the name (kept in
 * `workspaces/<id>.name`) and the icon change as in hosted mode (members: the owner and stored ids; changes that need
 * accounts answer 409 `notPossible`).
 */
fun Route.workspaceRoutes(workspaces: Workspaces, accounts: Accounts?, localMode: Boolean, organizations: Organizations? = null) {
    get(SyncApi.WORKSPACES_PATH) {
        val principalKey = call.syncPrincipalOrRefuse(localMode) ?: return@get
        call.respondWorkspaceJson(WorkspacesResponse.serializer(), workspaces.listFor(principalKey), withEtag = true)
    }
    post(SyncApi.WORKSPACES_PATH) {
        val principalKey = call.syncPrincipalOrRefuse(localMode) ?: return@post
        val request = call.receiveJson(CreateWorkspaceRequest.serializer()) ?: return@post
        val name = request.name.trim()
        if (name.isEmpty() || name.length > MAX_WORKSPACE_NAME_LENGTH || name.any { it.isISOControl() }) {
            return@post call.respondError(HttpStatusCode.BadRequest, "invalidName")
        }
        // guest-accounts.md §6: guest accounts can't create workspaces (personal or shared).
        val creatorId = Workspaces.userIdOf(principalKey)
        if (accounts != null && creatorId != null && accounts.guests.isGuest(creatorId)) {
            return@post call.respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", io.hiki.core.accounts.GuestRefusals.GUEST_ACCOUNT))
        }
        // Item 14: every new workspace is a shared workspace of the server's organization (personal workspaces are only
        // the one each user gets). `organizationId` may be left out; naming any other organization answers 404.
        val orgId = accounts?.organizations?.ensureLoaded()?.serverOrganizationId
            ?: return@post call.respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
        if (request.organizationId != null && request.organizationId != orgId.value) {
            return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        }
        val access = if (request.orgAccess == null) OrgAccess.DEFAULT else OrgAccess.ofWire(request.orgAccess)
            ?: return@post call.respondError(HttpStatusCode.BadRequest, "invalidAccess")
        when (val created = workspaces.createForOrganization(principalKey, orgId, name, access)) {
            OrganizationWorkspaceCreation.NotFound -> call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            OrganizationWorkspaceCreation.NotAllowed -> call.respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", "cannotCreateWorkspaces"))
            OrganizationWorkspaceCreation.TooMany -> call.respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
            is OrganizationWorkspaceCreation.Created -> {
                val summary = workspaces.listFor(principalKey).workspaces.firstOrNull { it.id == created.workspace.id }
                    ?: WorkspaceSummary(created.workspace.id, name, WorkspaceRelations.MEMBER, WorkspaceRole.Admin.wireName, ownerKind = "org", organizationId = orgId.value)
                call.respondWorkspaceJson(WorkspaceSummary.serializer(), summary, HttpStatusCode.Created)
            }
        }
    }

    route(WORKSPACE_ROUTE) {
        get {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                respondWorkspaceJson(WorkspaceMetadata.serializer(), workspaces.metadataFor(open, principalKey))
            }
        }
        patch {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val body = receiveJson(RenameWorkspaceRequest.serializer()) ?: return@withWorkspace
                val name = body.name.trim()
                if (name.isEmpty() || name.length > MAX_WORKSPACE_NAME_LENGTH || name.any { it.isISOControl() }) {
                    return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidName")
                }
                if (!workspaces.rename(open.id, name)) return@withWorkspace respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
                respondWorkspaceJson(WorkspaceMetadata.serializer(), workspaces.metadataFor(open, principalKey))
            }
        }
        get("icon") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                // Members and guests alike (the user, 2026-11-17: guests see the icon as they see the name); [withWorkspace]
                // already answered 404 to anyone the workspace doesn't list.
                val (png, hash) = workspaces.iconBytes(open.id) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondWorkspaceIcon(png, hash, immutable = request.queryParameters["v"] == hash)
            }
        }
        put("icon") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                // A35: the upload boundary's quota check, before the body is read (413 quotaExceeded).
                if (refuseOverQuota(open.service)) return@withWorkspace
                val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (declared != null && declared > ImageRules.MAX_BYTES) {
                    return@withWorkspace respondImageRefusal(ImageRefusalBody(ImageRefusals.TOO_LARGE, declared))
                }
                val bytes = receiveImage() ?: return@withWorkspace respondImageRefusal(ImageRefusalBody(ImageRefusals.UNDECODABLE))
                when (val upload = normalizeImage(bytes)) {
                    is ImageUpload.Refused -> respondImageRefusal(ImageRefusalBody(upload.error, upload.bytes))
                    is ImageUpload.Accepted -> {
                        workspaces.setIcon(open.id, upload.png, upload.hash)
                        respondWorkspaceJson(WorkspaceMetadata.serializer(), workspaces.metadataFor(open, principalKey))
                    }
                }
            }
        }
        delete("icon") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                workspaces.setIcon(open.id, null, null)
                respondWorkspaceJson(WorkspaceMetadata.serializer(), workspaces.metadataFor(open, principalKey))
            }
        }
        post("operations") { call.withWorkspace(workspaces, localMode) { open, principalKey -> handlePush(open.service, principalKey) } }
        get("feed") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                auditOrganizationAdminAccess(open, principalKey, accounts)
                handleFeed(open.service, principalKey)
            }
        }
        patch("settings") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val request = receiveJson(WorkspaceSettingsRequest.serializer()) ?: return@withWorkspace
                val user = hikiPrincipal as? io.hiki.server.Principal.User
                if (organizations == null || user == null) return@withWorkspace respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
                val registered = accounts?.workspaces?.registered(open.id)
                if (registered?.organizationId == null) return@withWorkspace respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
                val access = request.orgAccess?.let { OrgAccess.ofWire(it) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidAccess") }
                    ?: registered.orgAccess ?: OrgAccess.DEFAULT
                val joinRole = request.joinRole?.let { workspaceRoleOfWire(it) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidRole") }
                when (val result = organizations.setWorkspaceAccess(open.id, Actor.Person(user.userId, user.sessionId), access, joinRole, workspaceAdmin = true)) {
                    is OrgResult.Done -> respondWorkspaceJson(WorkspaceMetadata.serializer(), workspaces.metadataFor(open, principalKey))
                    else -> respondOrgFailure(result)
                }
            }
        }
        post("leave") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!request.contentType().match(ContentType.Application.Json)) return@withWorkspace respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
                if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (workspaces.leave(open, principalKey)) {
                    respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse())
                } else {
                    respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody(NOT_POSSIBLE, "cannotLeave"))
                }
            }
        }
        get("types/{typeId}/grants") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val typeId = parameters["typeId"]?.takeIf(::isValidUuid)?.let(::TypeId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondWorkspaceJson(TypeGrantsResponse.serializer(), typeGrantsOf(open, typeId, accounts))
            }
        }
        put("types/{typeId}/grants") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val typeId = parameters["typeId"]?.takeIf(::isValidUuid)?.let(::TypeId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val request = receiveJson(SetTypeGrantRequest.serializer()) ?: return@withWorkspace
                setTypeGrant(open, principalKey, workspaces, accounts, typeId, request)
            }
        }
        get("templates") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val shares = accounts?.organizations?.templateShares(open.id).orEmpty()
                respondWorkspaceJson(TemplateSharesResponse.serializer(), TemplateSharesResponse(shares.map { shareSummary(open, it) }))
            }
        }
        post("templates") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val request = receiveJson(CreateTemplateShareRequest.serializer()) ?: return@withWorkspace
                createTemplateShare(open, accounts, request)
            }
        }
        delete("templates/{shareId}") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (!requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val user = hikiPrincipal as? io.hiki.server.Principal.User ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val shareId = parameters["shareId"].orEmpty()
                val orgId = (open.principals as? AccountPrincipals)?.organization
                if (accounts?.organizations?.revokeTemplateShare(open.id, shareId, orgId, Actor.Person(user.userId, user.sessionId)) != true) {
                    return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                }
                respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse())
            }
        }
        get("sync/health") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val owner = open.principals as? AccountPrincipals
                if (owner != null && !owner.isOwner(principalKey)) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondSyncHealth(open.service)
            }
        }
        get("storage") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                // Hosted only (local mode has no quotas). A workspace's size tells how much exists that a restricted
                // member can't see, so only callers who see all of it get the numbers: workspace Admins (Full
                // everywhere, never restricted) and server admins (who see them in /admin/storage anyway).
                val quotas = application.attributes.getOrNull(StorageQuotasKey) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val serverAdmin = (hikiPrincipal as? io.hiki.server.Principal.User)?.serverRole == io.hiki.server.accounts.ServerRole.Admin
                if (!serverAdmin && !requireWorkspaceAdmin(open, principalKey)) return@withWorkspace
                val limitsOn = quotas.limitsOn()
                val storage = WorkspaceStorage(usedBytes = quotas.usageOf(open.service), quotaBytes = if (limitsOn) quotas.quotaOf(open.id) else 0L, limitsOn = limitsOn)
                respondWorkspaceJson(WorkspaceStorage.serializer(), storage)
            }
        }
        get("members") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val members = membersOf(open, principalKey, workspaces, accounts) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondWorkspaceJson(MembersResponse.serializer(), members)
            }
        }
        post("members") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val request = receiveJson(AddMemberRequest.serializer()) ?: return@withWorkspace
                val role = parseRole(request.role) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidRole")
                when (open.service.visibilityOf(principalKey).role) {
                    null -> return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                    // Before the lookup: only Admins may learn whether a username exists through this route.
                    WorkspaceRole.Admin -> Unit
                    else -> return@withWorkspace respondCommandRefusal(CommandRefusalReason.NeedsWorkspaceAdmin)
                }
                // M9.2 (accounts.md 15): a personal workspace gives roles to nobody but its owner; share pages instead.
                if (refusePersonal(open)) return@withWorkspace
                val user = accounts?.userByUsername(request.username)?.takeIf { it.status == UserStatus.Active }
                    ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val principals = open.principals as? AccountPrincipals
                val orgId = principals?.organization
                // M9.3: "May add agents" with the add (after the role, so the guest row counts for it too).
                val withAgents: List<AccessCommand> = if (request.mayAddAgents == true && role != WorkspaceRole.Admin) listOf(AccessCommand.SetMayAddAgents(Subject.User(user.id), true)) else emptyList()
                val caller = hikiPrincipal as? io.hiki.server.Principal.User
                if (orgId != null && organizations != null && caller != null) {
                    // Decided 2026-11-17: someone outside the organization joins as its guest (audited); making them a
                    // member is the organization's People → Make member / Add people (2026-12-01).
                    when (
                        val admitted = organizations.admitToWorkspace(
                            open, orgId, principalKey, Actor.Person(caller.userId, caller.sessionId), user.id, role,
                            preAuthorized = false, via = "api",
                        )
                    ) {
                        is OrgResult.Done -> when (val result = admitted.value) {
                            AccessCommandResult.Applied -> {
                                for (command in withAgents) workspaces.applyAccessCommand(open, principalKey, command)
                                val members = membersOf(open, principalKey, workspaces, accounts) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                                respondWorkspaceJson(MembersResponse.serializer(), members)
                            }
                            is AccessCommandResult.Refused -> respondCommandRefusal(result.reason)
                        }
                        else -> respondOrgFailure(admitted)
                    }
                    return@withWorkspace
                }
                changeMember(open, principalKey, workspaces, accounts, user.id, AccessCommand.SetMember(user.id, role), withAgents)
            }
        }
        patch("members/{userId}") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val request = receiveJson(ChangeMemberRoleRequest.serializer()) ?: return@withWorkspace
                val role = parseRole(request.role) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidRole")
                if (open.service.visibilityOf(principalKey).role != null && refusePersonal(open)) return@withWorkspace
                val userId = existingMember(open, principalKey) ?: return@withWorkspace
                changeMember(open, principalKey, workspaces, accounts, userId, AccessCommand.SetMember(userId, role))
            }
        }
        delete("members/{userId}") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val userId = existingMember(open, principalKey) ?: return@withWorkspace
                changeMember(open, principalKey, workspaces, accounts, userId, AccessCommand.RemoveMember(userId))
            }
        }
        put("pages/{pageId}/access/{userId}") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val request = receiveJson(SetPageAccessRequest.serializer()) ?: return@withWorkspace
                val level = AccessLevel.entries.firstOrNull { it.name.lowercase() == request.level }
                    ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidLevel")
                val propertyAccess = request.propertyAccess?.let {
                    io.hiki.core.access.PropertyAccess.ofWire(it) ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidPropertyAccess")
                }
                changePageAccess(open, principalKey, workspaces, accounts, level, propertyAccess, request.mayAddAgents)
            }
        }
        delete("pages/{pageId}/access/{userId}") {
            call.withWorkspace(workspaces, localMode) { open, principalKey -> changePageAccess(open, principalKey, workspaces, accounts, null) }
        }
        // guest-accounts.md §8: shown names of people related to this workspace (comment authors etc.), never arbitrary ids.
        get("names") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (accounts == null) return@withWorkspace respondWorkspaceJson(io.hiki.core.accounts.UserNamesResponse.serializer(), io.hiki.core.accounts.UserNamesResponse())
                val ids = request.queryParameters["ids"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (ids.size > io.hiki.core.accounts.UserNamesResponse.MAX_IDS) return@withWorkspace respondError(HttpStatusCode.BadRequest, "tooManyIds")
                respondWorkspaceJson(io.hiki.core.accounts.UserNamesResponse.serializer(), UserNames(accounts).namesFor(open, principalKey, ids))
            }
        }
        get("people") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val query = request.queryParameters["query"].orEmpty().trim().lowercase()
                val kind = request.queryParameters["kind"] ?: io.hiki.core.accounts.PeopleKinds.ALL
                if (kind !in listOf(io.hiki.core.accounts.PeopleKinds.ALL, io.hiki.core.accounts.PeopleKinds.PEOPLE, io.hiki.core.accounts.PeopleKinds.GROUPS)) {
                    return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidKind")
                }
                // An organization's guest (a role here since 2026-11-17) finds people by exact username only: no list of
                // the organization's people, and no groups (§7a GR11).
                val orgGuest = isOrganizationGuest(open, principalKey)
                val people = if (kind == io.hiki.core.accounts.PeopleKinds.GROUPS) PeopleResponse(emptyList()) else peopleFor(open, query, accounts, workspaces, membersByPrefix = !orgGuest)
                val groups = if (kind == io.hiki.core.accounts.PeopleKinds.PEOPLE || orgGuest || accounts == null) emptyList() else groupsFor(open, query, accounts)
                respondWorkspaceJson(PeopleResponse.serializer(), people.copy(groups = groups))
            }
        }
    }
}

private const val WORKSPACE_ROUTE = "${SyncApi.WORKSPACE_PREFIX}/{workspaceId}"
private const val NOT_POSSIBLE = "notPossible"
private const val MAX_PEOPLE = 20

/**
 * Runs [block] with the path's workspace open for the request's principal (a lease held until it returns, so a feed
 * streams with the workspace open), or answers 404 `notFound` / 503 `busy` / 400 `debugRefused`.
 */
internal suspend fun ApplicationCall.withWorkspace(
    workspaces: Workspaces,
    localMode: Boolean,
    block: suspend ApplicationCall.(OpenWorkspace, String) -> Unit,
) {
    val principalKey = syncPrincipalOrRefuse(localMode) ?: return
    val workspaceId = parameters["workspaceId"]
    if (workspaceId == null || !isValidUuid(workspaceId)) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    when (val opening = workspaces.open(principalKey, workspaceId)) {
        is WorkspaceOpening.Opened -> opening.lease.use { lease -> block(lease.workspace, principalKey) }
        WorkspaceOpening.NotFound -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        WorkspaceOpening.Busy -> respondError(HttpStatusCode.ServiceUnavailable, SyncErrors.BUSY)
    }
}

/** True for a workspace Admin; otherwise answers 404 (not a member) or 403 `readOnly` + `needsWorkspaceAdmin`. */
private suspend fun ApplicationCall.requireWorkspaceAdmin(open: OpenWorkspace, principalKey: String): Boolean {
    when (open.service.visibilityOf(principalKey).role) {
        WorkspaceRole.Admin -> return true
        null -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        else -> respondCommandRefusal(CommandRefusalReason.NeedsWorkspaceAdmin)
    }
    return false
}

/**
 * The uploaded icon: the prepared `HIKIRGBA` pixels (deploy.md D1) as the body (what the apps send) or as the first file
 * part of a `multipart/form-data` body. At most 1 MB + 1 byte is read, so a larger body is refused `imageTooLarge` by
 * [normalizeImage]. Null for a multipart body without a file.
 */
private suspend fun ApplicationCall.receiveImage(): ByteArray? {
    if (!request.contentType().match(ContentType.MultiPart.FormData)) {
        return receiveChannel().readRemaining(ImageRules.MAX_BYTES + 1L).readByteArray()
    }
    var file: ByteArray? = null
    receiveMultipart(formFieldLimit = ImageRules.MAX_BYTES + 1L).forEachPart { part ->
        if (part is PartData.FileItem && file == null) file = part.provider().readRemaining(ImageRules.MAX_BYTES + 1L).readByteArray()
        part.dispose()
    }
    return file
}

private suspend fun ApplicationCall.respondImageRefusal(body: ImageRefusalBody) =
    respondWorkspaceJson(ImageRefusalBody.serializer(), body, HttpStatusCode.UnprocessableEntity)

/**
 * Writes a workspace icon: a 256 × 256 PNG the server wrote itself from the uploaded pixels (`normalizeImage`), for a
 * member. Never sniffed by the browser, never run as a document (a sandboxed CSP that allows nothing; deploy.md D1);
 * cached for a year when asked by its hash (`?v=`), else 5 minutes with the hash as `ETag`.
 */
private suspend fun ApplicationCall.respondWorkspaceIcon(png: ByteArray, hash: String, immutable: Boolean) {
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", "default-src 'none'; sandbox")
    response.header(HttpHeaders.ContentDisposition, "inline; filename=\"icon.png\"")
    response.header(HttpHeaders.ETag, "\"$hash\"")
    response.header(HttpHeaders.CacheControl, if (immutable) "private, max-age=31536000, immutable" else "private, max-age=300")
    respondBytes(png, ContentType.Image.PNG)
}

/** A role name of the members API; `commenter` is reserved (A13) and refused until comments exist. */
private fun parseRole(name: String): WorkspaceRole? = workspaceRoleOfWire(name)?.takeIf { it != WorkspaceRole.Commenter }

/**
 * The path's `{userId}` if it names a stored member and the caller is a member, else answers 404 (or 409 `ownerRole` for
 * the owner, whose role is implicit and can't change) and null.
 */
private suspend fun ApplicationCall.existingMember(open: OpenWorkspace, principalKey: String): UserId? {
    val userId = parameters["userId"]?.let(::UserId)
    if (userId == null || open.service.visibilityOf(principalKey).role == null) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    if ((open.principals as? AccountPrincipals)?.owner == userId) {
        respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody(NOT_POSSIBLE, OWNER_ROLE))
        return null
    }
    if ((open.principals as? AccountPrincipals)?.orgRoleOf(userId)?.administers == true) {
        // "Admins via <organization>": their role comes from the organization (A30), changed there, not here.
        respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody(NOT_POSSIBLE, ORG_ADMIN_ROLE))
        return null
    }
    if (userId !in open.service.accessSnapshot.tree.access.members) {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    return userId
}

private const val OWNER_ROLE = "ownerRole"
private const val ORG_ADMIN_ROLE = "orgAdminRole"

/**
 * In a personal workspace (accounts.md 15, M9.2) answers 409 `notPossible` + `personalWorkspace` and true: nobody but
 * the owner has a role there. Removing a leftover row (DELETE) stays allowed.
 */
internal suspend fun ApplicationCall.refusePersonal(open: OpenWorkspace): Boolean {
    if ((open.principals as? AccountPrincipals)?.isPersonal != true) return false
    respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody(NOT_POSSIBLE, io.hiki.core.accounts.GroupRefusals.PERSONAL_WORKSPACE))
    return true
}

/**
 * Applies a member [command] for [userId] through the writer (then [then], as one batch with it) and answers the
 * members list after it, or the refusal.
 */
private suspend fun ApplicationCall.changeMember(
    open: OpenWorkspace,
    principalKey: String,
    workspaces: Workspaces,
    accounts: Accounts?,
    userId: UserId,
    command: AccessCommand,
    then: List<AccessCommand> = emptyList(),
) {
    if (accounts == null) return respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
    if ((open.principals as? AccountPrincipals)?.owner == userId) {
        return respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody(NOT_POSSIBLE, OWNER_ROLE))
    }
    when (val result = workspaces.applyAccessCommands(open, principalKey, listOf(command) + then)) {
        AccessCommandResult.Applied -> {
            val members = membersOf(open, principalKey, workspaces, accounts) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            respondWorkspaceJson(MembersResponse.serializer(), members)
        }
        is AccessCommandResult.Refused -> respondCommandRefusal(result.reason)
    }
}

/** `PUT`/`DELETE …/pages/{pageId}/access/{userId}`: an entry for an existing, active user ([level] null: remove it). */
private suspend fun ApplicationCall.changePageAccess(
    open: OpenWorkspace,
    principalKey: String,
    workspaces: Workspaces,
    accounts: Accounts?,
    level: AccessLevel?,
    propertyAccess: io.hiki.core.access.PropertyAccess? = null,
    mayAddAgents: Boolean? = null,
) {
    val pageId = parameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    val userId = parameters["userId"]?.let(::UserId) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    if (accounts == null) return respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
    if (accounts.user(userId)?.status != UserStatus.Active) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    if (level != null && level != AccessLevel.None && !guestsAllowed(open, userId, accounts)) {
        // A8: "refused if allowGuests is off" (checked after the share right below would be a leak: the writer's
        // authorization runs first on an unchanged command, so a caller without Full learns nothing here).
        when (val verdict = open.service.authorizeAccessCommand(principalKey, AccessCommand.SetEntry(pageId, Subject.User(userId), level))) {
            null -> return respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", "guestsNotAllowed"))
            else -> return respondCommandRefusal(verdict)
        }
    }
    // Without a property access the entry keeps its stored one (A16, 2026-11-21); a new entry gets the default.
    val keptAccess = propertyAccess ?: if (level == null) null else open.service.accessSnapshot.tree.access.propertyAccessOf(pageId, Subject.User(userId))
    // Page-level "May add agents" (accounts.md 17): missing keeps what the person has on this page, own or inherited,
    // as the share dialog's setEntry does (a new share on a subpage copies an inherited flag; a level change never drops it).
    val keptFlag = mayAddAgents ?: if (level != null && level != AccessLevel.None) {
        io.hiki.core.access.effectiveEntries(pageId, open.service.accessSnapshot.tree).firstOrNull { it.subject == Subject.User(userId) }?.mayAddAgents ?: false
    } else {
        null
    }
    when (val result = workspaces.applyAccessCommand(open, principalKey, AccessCommand.SetEntry(pageId, Subject.User(userId), level, keptAccess, keptFlag))) {
        AccessCommandResult.Applied -> respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse())
        is AccessCommandResult.Refused -> respondCommandRefusal(result.reason)
    }
}

/**
 * A refused command as [AccessRefusalBody]: hidden things read `notFound` without a reason (A19 (35)); everything else
 * names its reason so the UI can explain it ("Only workspace admins can change roles").
 */
internal suspend fun ApplicationCall.respondCommandRefusal(reason: CommandRefusalReason) {
    val reasonName = reason.name.replaceFirstChar { it.lowercase() }
    when (reason.refusal) {
        Refusal.NotFound -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        Refusal.ReadOnly -> respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", reasonName))
        else -> respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody(NOT_POSSIBLE, reasonName))
    }
}

/**
 * The members screen's data (A9, "UI-facing API" Members) for [principalKey], or null if it isn't a member (guests and
 * link holders get 404). The owner first ("Owner"), then stored members by role and name; Admins also get the guests
 * with what they reach and everyone's last activity.
 */
internal suspend fun membersOf(open: OpenWorkspace, principalKey: String, workspaces: Workspaces, accounts: Accounts?): MembersResponse? {
    val callerRole = open.service.visibilityOf(principalKey).role ?: return null
    // An organization's guest has a role here since 2026-11-17, but never the list of its people (404, as for guests).
    if (isOrganizationGuest(open, principalKey)) return null
    val isAdmin = callerRole == WorkspaceRole.Admin
    val access = open.service.accessSnapshot.tree.access
    val principals = open.principals as? AccountPrincipals
    val owner = principals?.owner
    val organization = principals?.organization
    // M8.6: "Admins via <organization>" (A30), listed after the owner; stored rows count only for organization members.
    val orgAdmins = organization?.let { accounts?.organizations?.current()?.administratorsOf(it) }.orEmpty().sortedBy { it.value }
    val details = open.service.memberDetails()
    // Stored rows count for the organization's members and guests (core resolveMembership); a leftover row of someone
    // removed from the organization counts for nothing and isn't listed.
    // M9.2: a personal workspace's leftover rows give no role (core resolveMembership) and aren't listed.
    val stored = if (principals?.isPersonal == true) emptyMap() else access.members.filterKeys { userId ->
        userId != owner && userId !in orgAdmins && (organization == null || principals.orgRoleOf(userId) != null) &&
            principals?.blockOf(userId, access) == null
    }
    // §7a GR2 (G-GR1): members only through a group's workspace role are members, listed with the groups.
    val groupOnly = LinkedHashMap<UserId, io.hiki.core.access.Membership>()
    if (principals != null && accounts != null) {
        val roster = accounts.groups.current()
        for (groupId in access.groupRoles.keys) {
            val group = roster.group(groupId) ?: continue
            if (!principals.isGroupUsable(group.scope)) continue
            for (userId in roster.membersOf(groupId)) {
                if (userId == owner || userId in orgAdmins || userId in stored || userId in groupOnly) continue
                val membership = principals.membershipOf(userId, access)
                if (membership.role != null && membership.source == io.hiki.core.access.MembershipSource.Group) groupOnly[userId] = membership
            }
        }
    }
    val everyone = listOfNotNull(owner) + orgAdmins + stored.keys + groupOnly.keys
    val lastActive = if (isAdmin && accounts != null) accounts.workspaces.lastActive(everyone) else emptyMap()
    val members = ArrayList<MemberSummary>()
    // M9.3: Admins always may add agents ("Always, as an admin").
    val adminAgents = io.hiki.core.accounts.MayAddAgentsSources.ADMIN
    if (owner != null) {
        val (username, name) = namesOf(owner, accounts)
        members += MemberSummary(
            owner.value, username, name, WorkspaceRole.Admin.wireName, MemberRoleSources.OWNER_USER, lastActiveAt = lastActive[owner]?.toEpochMilliseconds(),
            mayAddAgents = true, mayAddAgentsSource = adminAgents,
        )
    }
    for (admin in orgAdmins.map { it to namesOf(it, accounts) }.sortedBy { it.second.second.lowercase() }) {
        val (userId, names) = admin
        members += MemberSummary(
            userId.value, names.first, names.second, WorkspaceRole.Admin.wireName, MemberRoleSources.ORG_ADMIN, lastActiveAt = lastActive[userId]?.toEpochMilliseconds(),
            mayAddAgents = true, mayAddAgentsSource = adminAgents,
        )
    }
    val rest = ArrayList<Pair<WorkspaceRole, MemberSummary>>()
    for ((userId, storedRole) in stored) {
        val (username, name) = namesOf(userId, accounts)
        val detail = details[userId.value]
        // A group may give a higher role than the stored one (GR2: the highest wins); the member page shows both.
        val membership = principals?.membershipOf(userId, access)
        val viaGroup = membership?.source == io.hiki.core.access.MembershipSource.Group
        val role = membership?.role ?: storedRole
        rest += role to MemberSummary(
            userId.value, username, name, role.wireName, if (viaGroup) MemberRoleSources.GROUP else MemberRoleSources.DIRECT,
            addedBy = detail?.addedBy?.removePrefix(LocalPrincipals.USER_PREFIX),
            addedAt = detail?.addedAtMillis,
            lastActiveAt = lastActive[userId]?.toEpochMilliseconds(),
            orgGuest = organization != null && principals.orgRoleOf(userId)?.isMember != true,
            viaGroups = if (accounts != null && membership != null) groupRefsOf(accounts, membership.viaGroups) else emptyList(),
            directRole = if (viaGroup) storedRole.wireName else null,
            mayAddAgents = membership?.mayAddAgents == true,
            mayAddAgentsSource = membership?.let { WorkspaceAccess.sourceOf(it) },
        )
    }
    for ((userId, membership) in groupOnly) {
        val (username, name) = namesOf(userId, accounts)
        val role = membership.role ?: continue
        rest += role to MemberSummary(
            userId.value, username, name, role.wireName, MemberRoleSources.GROUP,
            lastActiveAt = lastActive[userId]?.toEpochMilliseconds(),
            viaGroups = if (accounts != null) groupRefsOf(accounts, membership.viaGroups) else emptyList(),
            mayAddAgents = membership.mayAddAgents,
            mayAddAgentsSource = WorkspaceAccess.sourceOf(membership),
        )
    }
    rest.sortedWith(compareBy({ it.first.ordinal }, { it.second.name.lowercase() })).forEach { members += it.second }
    val guests = if (!isAdmin) {
        emptyList()
    } else {
        // Guests through page and type grants (stored guest members are listed above, tagged).
        val accessNow = open.service.accessSnapshot.tree.access
        // §7a: the groups named here (entries, type grants), for a guest's "via Reviewers".
        val namedGroups = HashSet<io.hiki.core.access.GroupId>()
        for (entries in accessNow.entries.values) for (subject in entries.keys) if (subject is io.hiki.core.access.Subject.Group) namedGroups += subject.groupId
        for (grants in accessNow.typeGrants.values) for (subject in grants.keys) if (subject is io.hiki.core.access.Subject.Group) namedGroups += subject.groupId
        workspaces.relationsOf(open).filterValues { it == WorkspaceRelations.GUEST }.keys.filter { it !in stored && it !in groupOnly }.map { userId ->
            val (username, name) = namesOf(userId, accounts)
            val pageLevels = open.service.visibilityOf(LocalPrincipals.userKey(userId.value)).levels.filterKeys { it.kind == FeedScopeKind.Page }
            val via = if (accounts != null) groupRefsOf(accounts, principals?.groupsOf(userId, accessNow)?.keys.orEmpty().filter { it in namedGroups }) else emptyList()
            GuestSummary(
                userId.value, username, name, pageLevels.size, pageLevels.values.count { it == ScopeLevel.Edit || it == ScopeLevel.Full }, viaGroups = via,
                mayAddAgents = Subject.User(userId) in accessNow.mayAddAgents,
            )
        }.sortedBy { it.name.lowercase() }
    }
    val organizationName = organization?.let { accounts?.organizations?.current()?.nameOf(it) }
    val guestsAllowed = organization == null || accounts?.organizations?.organization(organization)?.settings?.allowGuests != false
    return MembersResponse(
        members, guests, canAdminister = isAdmin, organizationName = organizationName,
        guestsAllowed = guestsAllowed,
        blocked = if (isAdmin && accounts != null) workspaceBlockList(open, accounts) else emptyList(),
        personal = principals?.isPersonal == true,
    )
}

/** True if [principalKey] is a guest (not a member) of the organization that owns [open]. */
private fun isOrganizationGuest(open: OpenWorkspace, principalKey: String): Boolean {
    val principals = open.principals as? AccountPrincipals ?: return false
    if (principals.organization == null) return false
    val userId = Workspaces.userIdOf(principalKey) ?: return false
    return principals.orgRoleOf(userId)?.isMember != true
}

/** Username and shown name of [userId] ("Name (deleted)" for a tombstone, [User.shownName]); local mode: the id. */
private suspend fun namesOf(userId: UserId, accounts: Accounts?): Pair<String, String> {
    val user: User = accounts?.user(userId) ?: return userId.value to userId.value
    return user.username to user.shownName
}

/**
 * The people picker (A26, (49); ui-share.md §1.3, M8.5): workspace members whose username or name starts with
 * [query] (with their role), then the organization's members who aren't workspace members and the workspace's guests by
 * the same prefix, then the active user named exactly [query] (anyone else on the server, by exact username only: no
 * directory search). "Everyone in <organization>" when the query matches it. Members only call it (the route checks).
 * An organization's guest ([membersByPrefix] false, since 2026-11-17) finds people by **exact username only**: no list
 * of the organization's people, no "Everyone". Groups (later, accounts.md §7a) will be a further list of [PeopleResponse].
 */
private suspend fun peopleFor(open: OpenWorkspace, query: String, accounts: Accounts?, workspaces: Workspaces, membersByPrefix: Boolean = true): PeopleResponse {
    if (accounts == null || query.isEmpty()) return PeopleResponse(emptyList())
    val access = open.service.accessSnapshot.tree.access
    val principals = open.principals as? AccountPrincipals
    val organization = principals?.organization
    val roster = accounts.organizations.current()
    fun matches(user: User) = membersByPrefix && (user.username.startsWith(query) || user.displayName.lowercase().startsWith(query) ||
        user.displayName.lowercase().split(' ').any { it.startsWith(query) })
    val people = ArrayList<PersonSummary>()
    val listed = HashSet<UserId>()
    val memberIds = LinkedHashSet<UserId>()
    principals?.owner?.let { memberIds += it }
    organization?.let { memberIds += roster.administratorsOf(it) }
    memberIds += access.members.keys
    for (userId in memberIds) {
        val user = accounts.user(userId)?.takeIf { it.status == UserStatus.Active } ?: continue
        if (!matches(user)) continue
        val role = (if (principals != null) principals.membershipOf(userId, access).role else access.members[userId]) ?: continue
        people += PersonSummary(user.id.value, user.username, user.displayName, PersonKinds.MEMBER, role?.name)
        listed += userId
    }
    if (organization != null) {
        for (membership in accounts.organizations.members(organization)) {
            val user = membership.user
            if (user.id in listed || !membership.role.isMember || user.status != UserStatus.Active || !matches(user)) continue
            people += PersonSummary(user.id.value, user.username, user.displayName, PersonKinds.ORG_MEMBER)
            listed += user.id
        }
    }
    for ((userId, relation) in workspaces.relationsOf(open)) {
        if (relation != WorkspaceRelations.GUEST || userId in listed) continue
        val user = accounts.user(userId)?.takeIf { it.status == UserStatus.Active } ?: continue
        if (!matches(user)) continue
        people += PersonSummary(user.id.value, user.username, user.displayName, PersonKinds.GUEST)
        listed += userId
    }
    val exact = accounts.userByUsername(query)?.takeIf { it.status == UserStatus.Active }
    if (exact != null && exact.id !in listed) {
        val kind = if (organization != null && principals.orgRoleOf(exact.id)?.isMember == true) PersonKinds.ORG_MEMBER else PersonKinds.USER
        people += PersonSummary(exact.id.value, exact.username, exact.displayName, kind)
    }
    val everyone = organization?.takeIf { membersByPrefix }?.let { orgId ->
        val name = roster.nameOf(orgId) ?: return@let null
        val words = listOf("everyone", name.lowercase()) + name.lowercase().split(' ')
        if (words.none { it.startsWith(query) }) return@let null
        val count = accounts.organizations.members(orgId).count { it.role.isMember }
        io.hiki.core.accounts.EveryoneSummary(orgId.value, name, count)
    }
    val guestsAllowed = organization?.let { accounts.organizations.organization(it)?.settings?.allowGuests } ?: true
    return PeopleResponse(people.take(MAX_PEOPLE), everyone, guestsAllowed)
}

/**
 * The picker's groups (§7a GR4, GR11): groups **usable here** whose name starts with [query] (any word of it), the
 * workspace's own first, then the organization's; members only (the route checks), never another organization's.
 */
private suspend fun groupsFor(open: OpenWorkspace, query: String, accounts: Accounts): List<io.hiki.core.accounts.GroupSummary> {
    if (query.isEmpty()) return emptyList()
    val principals = open.principals as? AccountPrincipals ?: return emptyList()
    val roster = accounts.groups.ensureLoaded()
    val matching = roster.usableIn(principals.workspaceOwner, open.id, principals.personalOrgGroups).filter { group ->
        val name = group.record.name.lowercase()
        name.startsWith(query) || name.split(' ').any { it.startsWith(query) }
    }.sortedBy { if (it.scope is io.hiki.core.access.GroupScope.Workspace) 0 else 1 }
    val refs = groupRefsOf(accounts, matching.map { it.id }).associateBy { it.id }
    return matching.take(MAX_PEOPLE).mapNotNull { group ->
        val ref = refs[group.id.value] ?: return@mapNotNull null
        io.hiki.core.accounts.GroupSummary(group.id.value, ref.name, ref.scope, group.record.description, roster.membersOf(group.id).size)
    }
}

/** Workspace directory JSON: omits nulls, writes defaults. */
private val workspaceJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

/** Decodes the JSON body or answers 415 `jsonRequired` / 400 `invalidBody` and returns null. */
internal suspend fun <Body> ApplicationCall.receiveJson(serializer: KSerializer<Body>): Body? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
        return null
    }
    val text = receiveText()
    if (JsonLimits.exceedsJsonDepth(text)) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        return null
    }
    return try {
        workspaceJson.decodeFromString(serializer, text)
    } catch (failure: SerializationException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    } catch (failure: IllegalArgumentException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    }
}

internal suspend fun ApplicationCall.respondRefusal(status: HttpStatusCode, body: AccessRefusalBody) =
    respondWorkspaceJson(AccessRefusalBody.serializer(), body, status)

/**
 * Writes a workspace directory body: [WorkspacesResponse], [MembersResponse], [PeopleResponse], [WorkspaceSummary],
 * [AccessChangeResponse], [AccessRefusalBody] of `io.hiki.core.accounts`. They hold names, roles, ids and counts the
 * caller may see (computed above from `accounts.db` and the workspace's access state), never rows.
 */
internal suspend fun <Body> ApplicationCall.respondWorkspaceJson(
    serializer: KSerializer<Body>,
    body: Body,
    status: HttpStatusCode = HttpStatusCode.OK,
    withEtag: Boolean = false,
) {
    val text = workspaceJson.encodeToString(serializer, body)
    if (withEtag) {
        // The caller's own answer, hashed: 304 when the app's stored copy is current (G-ID2).
        val tag = "\"" + sha256(text.encodeToByteArray()).toHex() + "\""
        response.header(HttpHeaders.ETag, tag)
        response.header(HttpHeaders.CacheControl, "private, no-cache")
        if (request.headers[HttpHeaders.IfNoneMatch] == tag) return respondText("", status = HttpStatusCode.NotModified)
    } else {
        response.header(HttpHeaders.CacheControl, "no-store")
    }
    respondText(text, ContentType.Application.Json, status)
}

/**
 * A30: an organization admin's first feed of an organization workspace where they aren't a stored member writes
 * `org.adminAccess` once (visible in the organization's and the server's audit logs).
 */
private suspend fun auditOrganizationAdminAccess(open: OpenWorkspace, principalKey: String, accounts: Accounts?) {
    val organizations = accounts?.organizations ?: return
    val principals = open.principals as? AccountPrincipals ?: return
    val orgId = principals.organization ?: return
    if (!principals.isImplicitOrgAdmin(principalKey)) return
    val userId = Workspaces.userIdOf(principalKey) ?: return
    if (userId in open.service.accessSnapshot.tree.access.members) return
    organizations.auditAdminAccess(userId, orgId, open.id)
}

/**
 * A8: page and type grants to people outside the organization (guests) need the organization's `allowGuests`. True
 * for personal workspaces, for organization members, and for a removal or restriction.
 */
private suspend fun guestsAllowed(open: OpenWorkspace, userId: UserId, accounts: Accounts): Boolean {
    val principals = open.principals as? AccountPrincipals ?: return true
    val orgId = principals.organization ?: return true
    if (principals.orgRoleOf(userId)?.isMember == true) return true
    return accounts.organizations.organization(orgId)?.settings?.allowGuests ?: false
}

/** The type share dialog's list (A26): every grant on [typeId] with names for user subjects. */
private suspend fun typeGrantsOf(open: OpenWorkspace, typeId: TypeId, accounts: Accounts?): TypeGrantsResponse {
    val grants = open.service.accessSnapshot.tree.access.typeGrants[typeId].orEmpty()
    return TypeGrantsResponse(
        grants.values.mapNotNull { grant ->
            val schema = grant.schema.name.lowercase()
            val pages = grant.pages.name.lowercase()
            when (val subject = grant.subject) {
                is Subject.User -> {
                    val (_, name) = namesOf(subject.userId, accounts)
                    TypeGrantSummary("user", subject.userId.value, name, schema, pages)
                }
                is Subject.OrgMembers -> TypeGrantSummary("orgMembers", null, null, schema, pages)
                Subject.WorkspaceMembers -> TypeGrantSummary("workspaceMembers", null, null, schema, pages)
                else -> null
            }
        }.sortedWith(compareBy({ it.subject }, { it.name.orEmpty().lowercase() })),
    )
}

/**
 * `PUT …/types/{typeId}/grants` (A13 type grants, A26 "Its pages"): Admins only (the writer's authorization says so
 * too); a user must exist and be active, `orgMembers` is the owning organization's members (organization workspaces
 * only), and a grant to someone outside the organization needs `allowGuests`.
 */
private suspend fun ApplicationCall.setTypeGrant(
    open: OpenWorkspace,
    principalKey: String,
    workspaces: Workspaces,
    accounts: Accounts?,
    typeId: TypeId,
    request: SetTypeGrantRequest,
) {
    if (accounts == null) return respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
    val schema = SchemaLevel.entries.firstOrNull { it.name.lowercase() == request.schema } ?: return respondError(HttpStatusCode.BadRequest, "invalidLevel")
    val pages = AccessLevel.entries.firstOrNull { it.name.lowercase() == request.pages } ?: return respondError(HttpStatusCode.BadRequest, "invalidLevel")
    val principals = open.principals as? AccountPrincipals
    val subject: Subject = when (request.subject) {
        "user" -> {
            val userId = request.userId?.takeIf(::isValidUuid)?.let(::UserId) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            if (accounts.user(userId)?.status != UserStatus.Active) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val grants = schema != SchemaLevel.None || pages != AccessLevel.None
            if (grants && !guestsAllowed(open, userId, accounts)) return respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", "guestsNotAllowed"))
            Subject.User(userId)
        }
        "orgMembers" -> Subject.OrgMembers(principals?.organization ?: return respondError(HttpStatusCode.BadRequest, "invalidSubject"))
        "workspaceMembers" -> Subject.WorkspaceMembers
        else -> return respondError(HttpStatusCode.BadRequest, "invalidSubject")
    }
    when (val result = workspaces.applyAccessCommand(open, principalKey, AccessCommand.SetTypeGrant(typeId, subject, schema, pages))) {
        AccessCommandResult.Applied -> respondWorkspaceJson(TypeGrantsResponse.serializer(), typeGrantsOf(open, typeId, accounts))
        is AccessCommandResult.Refused -> respondCommandRefusal(result.reason)
    }
}

/** At most this many types per template share. */
private const val MAX_TEMPLATE_TYPES = 20

/**
 * `POST …/templates` (A26 "Its definition as a template"; Admins): 1–20 live types of this workspace, audience
 * `signedIn` or `organization` (organization workspaces only). Answers the [TemplateShareSummary].
 */
private suspend fun ApplicationCall.createTemplateShare(open: OpenWorkspace, accounts: Accounts?, request: CreateTemplateShareRequest) {
    val user = hikiPrincipal as? io.hiki.server.Principal.User
    if (accounts == null || user == null) return respondError(HttpStatusCode.Conflict, NOT_POSSIBLE)
    val typeIds = request.typeIds.distinct()
    if (typeIds.isEmpty() || typeIds.size > MAX_TEMPLATE_TYPES || !typeIds.all(::isValidUuid)) return respondError(HttpStatusCode.BadRequest, "invalidTypes")
    val orgId = (open.principals as? AccountPrincipals)?.organization
    when (request.audience) {
        TemplateAudiences.SIGNED_IN -> Unit
        TemplateAudiences.ORGANIZATION -> if (orgId == null) return respondError(HttpStatusCode.BadRequest, "invalidAudience")
        else -> return respondError(HttpStatusCode.BadRequest, "invalidAudience")
    }
    val bundle = open.service.templateBundle(typeIds.map(::TypeId))
    val live = bundle?.types?.map { it.type.id.value }?.toSet().orEmpty()
    if (!live.containsAll(typeIds)) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    val share = accounts.organizations.createTemplateShare(open.id, orgId, typeIds, request.audience, Actor.Person(user.userId, user.sessionId))
    respondWorkspaceJson(TemplateShareSummary.serializer(), shareSummary(open, share), HttpStatusCode.Created)
}

private suspend fun shareSummary(open: OpenWorkspace, share: io.hiki.server.accounts.TemplateShare): TemplateShareSummary {
    val names = open.service.templateBundle(share.typeIds.map(::TypeId))?.types?.associate { it.type.id.value to it.type.name }.orEmpty()
    return TemplateShareSummary(
        share.id, share.workspaceId, share.typeIds, share.typeIds.mapNotNull { names[it] }, share.audience,
        share.createdAt.toEpochMilliseconds(), "$TEMPLATES_PATH/${share.id}",
    )
}
