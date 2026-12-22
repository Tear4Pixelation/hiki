package io.hiki.server.workspaces

import io.hiki.core.access.LinkId
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.AccessCommandsRequest
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.CreateLinkRequest
import io.hiki.core.accounts.LinkAddressResponse
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.LinksResponse
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.TypeShareDialogResponse
import io.hiki.core.accounts.UpdateLinkRequest
import io.hiki.core.accounts.ViewAsResponse
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.hikiPrincipal
import io.hiki.server.links.LinkResult
import io.hiki.server.links.LinkService
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlin.time.Instant

/**
 * The share dialog's JSON API (M8.5; ui-share.md §6, docs/accounts.md §11.3 and "UI-facing API" Share dialog), hosted
 * mode, behind authentication and [withWorkspace] (a workspace the caller isn't in reads 404). Signed-in users only:
 * anonymous link holders never reach these routes (`LinkHolderRoutes`). Bodies are `io.hiki.core.accounts` types;
 * refusals [AccessRefusalBody] (hidden things 404 without a reason).
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /api/v1/w/{id}/pages/{pageId}/share` | sees the page | [ShareDialogResponse] (links, rules only for Full) |
 * | `GET …/pages/{pageId}/access/explain?subject=me\|user:<id>\|link:<id>\|orgMembers` | sees the page (others: members) | [AccessExplanationResponse] |
 * | `POST /api/v1/w/{id}/access/preview-commands` [AccessCommandsRequest] | sees the pages | [AccessPreviewResponse] |
 * | `POST /api/v1/w/{id}/access/commands` [AccessCommandsRequest] | Full (entries) / Admin (type grants) | [AccessChangeResponse]; applied as one (G-SH3) |
 * | `GET /api/v1/w/{id}/access/preview?pageId=&subject=user:<id>\|link:<id>\|role:viewer\|role:editor` | Full on the page | [ViewAsResponse] |
 * | `GET /api/v1/w/{id}/types/{typeId}/share` | sees the type | [TypeShareDialogResponse] |
 * | `GET /api/v1/w/{id}/links[?pageId=]` | Full on each link's page, Admin for type links | [LinksResponse] |
 * | `GET /api/v1/w/{id}/links/overview` | workspace members: Admins every link, others their own (guests 403) | [io.hiki.core.accounts.WorkspaceLinksResponse] |
 * | `POST /api/v1/w/{id}/links` [CreateLinkRequest] | as A24 | 201 [LinkAddressResponse] |
 * | `PATCH /api/v1/w/{id}/links/{linkId}` [UpdateLinkRequest] | may manage it | [LinkSummary] |
 * | `POST …/links/{linkId}/reset` | may manage it | [LinkAddressResponse] (the new address) |
 * | `DELETE …/links/{linkId}` | may manage it | [AccessChangeResponse] (revoked: sessions end, sockets close) |
 * | `POST …/links/{linkId}/restore` | may manage it | [LinkSummary] (Undo of revoke) |
 * | `GET …/links/{linkId}/address` | may manage it | [LinkAddressResponse] (G-SH1) |
 */
internal fun Route.shareRoutes(workspaces: Workspaces, accounts: Accounts, linkService: LinkService) {
    val api = ShareApi(accounts, linkService)
    val origin = accounts.config.publicOrigin.trimEnd('/')
    fun addressOf(token: String) = "$origin/s/$token"

    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}") {
        get("pages/{pageId}/share") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val pageId = pageIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondAnswer(api.dialog(open, principalKey, pageId), ShareDialogResponse.serializer())
            }
        }
        get("pages/{pageId}/access/explain") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val pageId = pageIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val subject = request.queryParameters["subject"] ?: "me"
                respondAnswer(api.explain(open, principalKey, pageId, subject), AccessExplanationResponse.serializer())
            }
        }
        post("access/preview-commands") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val request = receiveJson(AccessCommandsRequest.serializer()) ?: return@withShareCaller
                respondAnswer(api.preview(open, principalKey, request.commands), AccessPreviewResponse.serializer())
            }
        }
        post("access/commands") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val request = receiveJson(AccessCommandsRequest.serializer()) ?: return@withShareCaller
                when (val answer = api.apply(open, principalKey, workspaces, request.commands)) {
                    is ShareAnswer.Ok -> respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse())
                    is ShareAnswer.Refused -> respondShareRefusal(answer.refusal)
                }
            }
        }
        get("access/preview") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val pageId = request.queryParameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId)
                    ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val subject = request.queryParameters["subject"].orEmpty()
                respondAnswer(api.viewAs(open, principalKey, pageId, subject), ViewAsResponse.serializer())
            }
        }
        get("types/{typeId}/share") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val typeId = parameters["typeId"]?.takeIf(::isValidUuid)?.let(::TypeId) ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondAnswer(api.typeDialog(open, principalKey, typeId), TypeShareDialogResponse.serializer())
            }
        }
        get("links") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val pageFilter = request.queryParameters["pageId"]
                val manageable = linkService.roster().ofWorkspace(open.id)
                    .filter { it.state != io.hiki.server.accounts.LinkState.Pending }
                    .filter { pageFilter == null || (it.target.kind == LinkTargetKinds.PAGE && it.target.id == pageFilter) }
                    .filter { linkService.mayManage(open, principalKey, it.target) == null }
                val summaries = manageable.map { api.summaryOf(it, api.levelOf(open, it), null, open.service.accessSnapshot.tree) }
                respondWorkspaceJson(LinksResponse.serializer(), LinksResponse(summaries))
            }
        }
        get("links/overview") {
            call.withShareCaller(workspaces) { open, principalKey, actor ->
                respondLinkResult(api.workspaceLinks(open, principalKey, actor)) { it }
            }
        }
        post("links") {
            call.withShareCaller(workspaces) { open, principalKey, actor ->
                val request = receiveJson(CreateLinkRequest.serializer()) ?: return@withShareCaller
                val result = linkService.create(
                    open, principalKey, actor, request.target, request.audience, request.level, request.password,
                    request.expiresAt?.let(Instant::fromEpochMilliseconds), request.showPreview, request.templateOptions, request.propertyAccess,
                )
                respondLinkResult(result, HttpStatusCode.Created) { (link, token) -> LinkAddressResponse(api.summaryOf(link, api.levelOf(open, link), null, open.service.accessSnapshot.tree), addressOf(token)) }
            }
        }
        patch("links/{linkId}") {
            call.withShareCaller(workspaces) { open, principalKey, actor ->
                val linkId = linkIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val request = receiveJson(UpdateLinkRequest.serializer()) ?: return@withShareCaller
                val result = linkService.update(
                    open, principalKey, actor, linkId, request.audience, request.level, request.password, request.removePassword,
                    request.expiresAt?.let(Instant::fromEpochMilliseconds), request.clearExpiry, request.showPreview, request.propertyAccess,
                )
                respondLinkResult(result) { link -> api.summaryOf(link, api.levelOf(open, link), null, open.service.accessSnapshot.tree) }
            }
        }
        post("links/{linkId}/reset") {
            call.withShareCaller(workspaces) { open, principalKey, actor ->
                val linkId = linkIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondLinkResult(linkService.reset(open, principalKey, actor, linkId)) { (link, token) ->
                    LinkAddressResponse(api.summaryOf(link, api.levelOf(open, link), null, open.service.accessSnapshot.tree), addressOf(token))
                }
            }
        }
        delete("links/{linkId}") {
            call.withShareCaller(workspaces) { open, principalKey, actor ->
                val linkId = linkIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondLinkResult(linkService.revoke(open, principalKey, actor, linkId)) { AccessChangeResponse() }
            }
        }
        post("links/{linkId}/restore") {
            call.withShareCaller(workspaces) { open, principalKey, actor ->
                val linkId = linkIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondLinkResult(linkService.restore(open, principalKey, actor, linkId)) { link -> api.summaryOf(link, api.levelOf(open, link), null, open.service.accessSnapshot.tree) }
            }
        }
        get("links/{linkId}/address") {
            call.withShareCaller(workspaces) { open, principalKey, _ ->
                val linkId = linkIdParameter() ?: return@withShareCaller respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondLinkResult(linkService.address(open, principalKey, linkId)) { (link, token) ->
                    LinkAddressResponse(api.summaryOf(link, api.levelOf(open, link), null, open.service.accessSnapshot.tree), addressOf(token))
                }
            }
        }
    }
}

/** [withWorkspace] for a signed-in user (the share API's callers): anyone else reads 404. */
private suspend fun ApplicationCall.withShareCaller(
    workspaces: Workspaces,
    block: suspend ApplicationCall.(OpenWorkspace, String, Actor.Person) -> Unit,
) {
    val user = hikiPrincipal as? Principal.User ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    withWorkspace(workspaces, localMode = false) { open, principalKey -> block(open, principalKey, Actor.Person(user.userId, user.sessionId)) }
}

private fun ApplicationCall.pageIdParameter(): PageId? = parameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId)

private fun ApplicationCall.linkIdParameter(): LinkId? = parameters["linkId"]?.takeIf(::isValidUuid)?.let(::LinkId)

private suspend fun ApplicationCall.respondShareRefusal(refusal: ShareRefusal) {
    if (refusal.status == 404) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    if (refusal.reason == null) return respondError(HttpStatusCode.fromValue(refusal.status), refusal.error)
    respondRefusal(HttpStatusCode.fromValue(refusal.status), AccessRefusalBody(refusal.error, refusal.reason))
}

private suspend fun <Value> ApplicationCall.respondAnswer(answer: ShareAnswer<Value>, serializer: kotlinx.serialization.KSerializer<Value>) {
    when (answer) {
        is ShareAnswer.Ok -> respondWorkspaceJson(serializer, answer.value)
        is ShareAnswer.Refused -> respondShareRefusal(answer.refusal)
    }
}

private suspend inline fun <Value, reified Body> ApplicationCall.respondLinkResult(
    result: LinkResult<Value>,
    status: HttpStatusCode = HttpStatusCode.OK,
    body: (Value) -> Body,
) {
    when (result) {
        is LinkResult.Done -> respondWorkspaceJson(kotlinx.serialization.serializer<Body>(), body(result.value), status)
        is LinkResult.Refused -> respondShareRefusal(ShareRefusal(result.refusal.status, result.refusal.error, result.refusal.reason))
    }
}
