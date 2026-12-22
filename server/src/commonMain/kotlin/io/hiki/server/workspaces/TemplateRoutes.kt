package io.hiki.server.workspaces

import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.LinkId
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.TemplateImportRequest
import io.hiki.core.accounts.TemplateImportResponse
import io.hiki.core.accounts.TemplatePreviewResponse
import io.hiki.core.accounts.TemplateRefusals
import io.hiki.core.accounts.TemplateTargetsResponse
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/**
 * Importing type templates (docs/accounts.md A26, ui-share.md §2; [TemplateImports]), hosted mode only, behind
 * authentication, signed-in users only (anything else is 404). Template links are held per request (never kept).
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /api/v1/templates/targets` | signed in | [TemplateTargetsResponse]: their workspaces where they may create types |
 * | `GET /api/v1/templates/{linkId}/preview` | holders of the template link | [TemplatePreviewResponse]; 404 for anyone else |
 * | `POST /api/v1/templates/{linkId}/import` [TemplateImportRequest] | holders | [TemplateImportResponse]; 404 unknown link or target; 403 `readOnly` + `needsSchemaEdit` |
 * | `POST /api/v1/w/{id}/types/{typeId}/template/import` [TemplateImportRequest] | anyone who can see the type (2026-11-24; was Admins) | the same, with the dialog's dependencies, description and saved views, limited to what the caller may see |
 *
 * `GET /api/v1/templates/{linkId}` (the bundle, A26) is served by [organizationRoutes] next to template shares.
 */
internal fun Route.templateRoutes(templates: TemplateImports, workspaces: Workspaces) {
    get("$TEMPLATES_PATH/targets") {
        val user = call.templateUser() ?: return@get
        call.respondWorkspaceJson(TemplateTargetsResponse.serializer(), TemplateTargetsResponse(templates.targets(user.userId)))
    }
    get("$TEMPLATES_PATH/{linkId}/preview") {
        val user = call.templateUser() ?: return@get
        val bundle = call.heldBundle(templates, user) ?: return@get
        call.respondWorkspaceJson(TemplatePreviewResponse.serializer(), templates.previewOf(bundle))
    }
    post("$TEMPLATES_PATH/{linkId}/import") {
        val user = call.templateUser() ?: return@post
        // The link first: a body is read only for a holder (an outsider learns nothing, not even that a body was wrong).
        val bundle = call.heldBundle(templates, user) ?: return@post
        val request = call.receiveJson(TemplateImportRequest.serializer()) ?: return@post
        call.respondImport(templates.import(user.userId, bundle, request.workspaceId))
    }
    post("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/types/{typeId}/template/import") {
        val user = call.templateUser() ?: return@post
        val typeId = call.parameters["typeId"]?.takeIf(::isValidUuid)?.let(::TypeId) ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        var source: Pair<String, String>? = null
        call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
            val tree = open.service.accessSnapshot.tree
            val policy = AccessPolicy(open.principals.factsOf(principalKey, tree.access, tree.settings), tree)
            // Anyone who can see the type may copy it into a workspace of theirs (the user, 2026-11-24); creating a
            // template LINK still needs workspace Admin (LinkService).
            if (!policy.canViewSchema(typeId)) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND) else source = open.id to principalKey
        }
        val (sourceId, viewerKey) = source ?: return@post
        val request = call.receiveJson(TemplateImportRequest.serializer()) ?: return@post
        val options = request.options
        val bundle = templates.bundleOfType(sourceId, typeId, options?.dependencies.orEmpty(), options?.description == true, options?.savedViews == true, viewerKey)
            ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.respondImport(templates.import(user.userId, bundle, request.workspaceId))
    }
}

/** The bundle of the path's template link if [user] holds it; else answers 404 and null. */
private suspend fun ApplicationCall.heldBundle(templates: TemplateImports, user: Principal.User): TemplateBundle? {
    val linkId = parameters["linkId"]?.takeIf(::isValidUuid)?.let(::LinkId)
    val link = linkId?.let { templates.heldLink(user, it) }
    val bundle = link?.let { templates.bundleOfLink(it) }
    if (bundle == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return bundle
}

private suspend fun ApplicationCall.respondImport(outcome: TemplateImports.ImportOutcome) = when (outcome) {
    is TemplateImports.ImportOutcome.Done -> respondWorkspaceJson(TemplateImportResponse.serializer(), outcome.response)
    TemplateImports.ImportOutcome.NotFound -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    TemplateImports.ImportOutcome.NeedsSchemaEdit -> respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", TemplateRefusals.NEEDS_SCHEMA_EDIT))
    TemplateImports.ImportOutcome.OverQuota -> respondRefusal(HttpStatusCode.Forbidden, AccessRefusalBody("readOnly", "overQuota"))
    is TemplateImports.ImportOutcome.Refused -> respondRefusal(HttpStatusCode.Conflict, AccessRefusalBody("notPossible", if (outcome.partly) "partlyImported" else "refused"))
}

private suspend fun ApplicationCall.templateUser(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}
