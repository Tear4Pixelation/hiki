package io.hiki.server.publish

import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.publish.MakeLiveBody
import io.hiki.core.publish.MathCheckBody
import io.hiki.core.publish.MathCheckResponse
import io.hiki.core.publish.PageAddressBody
import io.hiki.core.publish.PathCheckReasons
import io.hiki.core.publish.PathCheckResponse
import io.hiki.core.publish.SiteAddressBody
import io.hiki.core.publish.PublicationWire
import io.hiki.core.publish.PublishApi
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishResultResponse
import io.hiki.core.publish.PublishSettingsBody
import io.hiki.core.publish.PublishStateResponse
import io.hiki.core.publish.SlugCheckResponse
import io.hiki.core.publish.UpdatePublicationBody
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.Principal
import io.hiki.server.accounts.Actor
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.Workspaces
import io.hiki.server.workspaces.receiveJson
import io.hiki.server.workspaces.respondRefusal
import io.hiki.server.workspaces.respondWorkspaceJson
import io.hiki.server.workspaces.withWorkspace
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer

/**
 * The publish API (docs/publish.md §2; the app's `PublishBackend`), hosted mode, signed-in users, behind
 * authentication and [withWorkspace]. Bodies are `io.hiki.core.publish` types; refusals [AccessRefusalBody] with the
 * reasons of [io.hiki.core.publish.PublishRefusals] (hidden things 404 without a reason).
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /api/v1/w/{id}/publish?page=<id>` | sees the page | [PublishStateResponse] |
 * | `POST /api/v1/w/{id}/publish` [PublishBody] | Full on the root (Admin for the workspace) | [PublishResultResponse] |
 * | `PUT …/publish/settings` [PublishSettingsBody] | workspace Admin | 204 |
 * | `GET …/publish/sites/{site}/versions/{version}/model` | manages the site | the version's bundle (JSON) |
 * | `PATCH …/publish/sites/{site}` [UpdatePublicationBody] | manages the site | [PublicationWire] |
 * | `POST …/sites/{site}/live` [MakeLiveBody] | manages the site | [PublicationWire] (rollback) |
 * | `POST …/sites/{site}/unpublish` | manages the site | [PublicationWire] |
 * | `DELETE …/sites/{site}/versions/{version}` | manages the site | [PublicationWire] |
 * | `POST …/sites/{site}/versions/{version}/restore` | manages the site | [PublicationWire] (Undo) |
 * | `GET /api/v1/publish/slug?slug=&publication=` | signed in | [SlugCheckResponse] |
 * | `GET …/publish/path-check?address=&path=&publication=&page=` | member | [PathCheckResponse] (§11) |
 * | `PUT …/sites/{site}/address` [SiteAddressBody] | manages the site | [PublicationWire] (moved; old URL 301) |
 * | `PUT …/sites/{site}/pages/{page}/address` [PageAddressBody] | manages the site | [PublicationWire] (at once; pinned, or address null: follows the title again) |
 */
internal fun Route.publishRoutes(service: PublishService, workspaces: Workspaces) {
    get(PublishApi.SLUG_CHECK_PATH) {
        if (call.hikiPrincipal !is Principal.User) return@get call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val slug = call.request.queryParameters["slug"].orEmpty()
        val publicationId = call.request.queryParameters["publication"]?.takeIf(::isValidUuid)
        call.respondWorkspaceJson(SlugCheckResponse.serializer(), service.checkSlug(slug, publicationId))
    }
    post(PublishApi.MATH_CHECK_PATH) {
        if (call.hikiPrincipal !is Principal.User) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val body = call.receiveJson(MathCheckBody.serializer()) ?: return@post
        if (body.formulas.size > MathCheckBody.MAX_FORMULAS) return@post call.respondError(HttpStatusCode.BadRequest, "tooMany")
        val unsupported = body.formulas.withIndex().filter { (_, formula) -> !MathMl.isSupported(formula.latex, formula.display) }.map { it.index }
        call.respondWorkspaceJson(MathCheckResponse.serializer(), MathCheckResponse(unsupported))
    }
    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/publish") {
        get {
            call.withPublisher(workspaces) { open, principalKey, _ ->
                val page = request.queryParameters["page"]
                val pageId = page?.let { if (isValidUuid(it)) PageId(it) else return@withPublisher respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND) }
                respondOutcome(service.state(open, principalKey, pageId), PublishStateResponse.serializer())
            }
        }
        post {
            call.withPublisher(workspaces) { open, principalKey, actor ->
                val body = receiveJson(PublishBody.serializer()) ?: return@withPublisher
                respondOutcome(service.publish(open, principalKey, actor, body), PublishResultResponse.serializer())
            }
        }
        put("settings") {
            call.withPublisher(workspaces) { open, principalKey, actor ->
                val body = receiveJson(PublishSettingsBody.serializer()) ?: return@withPublisher
                when (val outcome = service.setWorkspaceAllowed(open, principalKey, actor, body.allowPublishing)) {
                    is PublishOutcome.Ok -> respondText("", status = HttpStatusCode.NoContent)
                    is PublishOutcome.Refused -> respondPublishRefusal(outcome)
                }
            }
        }
        get("sites/{publicationId}/versions/{versionId}/model") {
            call.withSite(workspaces) { open, principalKey, _, publicationId ->
                val versionId = parameters["versionId"]?.takeIf(::isValidUuid) ?: return@withSite respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                when (val outcome = service.model(open, principalKey, publicationId, versionId)) {
                    is PublishOutcome.Ok -> respondText(outcome.value, ContentType.Application.Json)
                    is PublishOutcome.Refused -> respondPublishRefusal(outcome)
                }
            }
        }
        patch("sites/{publicationId}") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                val body = receiveJson(UpdatePublicationBody.serializer()) ?: return@withSite
                val listed = body.listed ?: return@withSite respondError(HttpStatusCode.BadRequest, "invalidBody")
                respondOutcome(service.setListed(open, principalKey, actor, publicationId, listed), PublicationWire.serializer())
            }
        }
        post("sites/{publicationId}/live") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                val body = receiveJson(MakeLiveBody.serializer()) ?: return@withSite
                val addressId = body.addressId?.let { it.takeIf(::isValidUuid) ?: return@withSite respondError(HttpStatusCode.BadRequest, "invalidBody") }
                respondOutcome(service.makeLive(open, principalKey, actor, publicationId, body.versionId, addressId, body.sitePath), PublicationWire.serializer())
            }
        }
        // docs/publish.md §11: the path check, moving a site, editing a page's address.
        get("path-check") {
            call.withPublisher(workspaces) { open, principalKey, _ ->
                val query = request.queryParameters
                val addressId = query["address"]?.takeIf { it.isNotEmpty() }
                val publicationId = query["publication"]?.takeIf(::isValidUuid)
                val pageId = query["page"]?.takeIf(::isValidUuid)
                val validAddress = addressId?.takeIf(::isValidUuid)
                val answer = service.checkPath(open, principalKey, validAddress, query["path"].orEmpty().take(400), publicationId, pageId)
                    ?: return@withPublisher respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (addressId != null && validAddress == null) return@withPublisher respondWorkspaceJson(PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.NOT_GRANTED))
                respondWorkspaceJson(PathCheckResponse.serializer(), answer)
            }
        }
        put("sites/{publicationId}/address") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                val body = receiveJson(SiteAddressBody.serializer()) ?: return@withSite
                val addressId = body.addressId?.let { it.takeIf(::isValidUuid) ?: return@withSite respondError(HttpStatusCode.BadRequest, "invalidBody") }
                respondOutcome(service.setAddress(open, principalKey, actor, publicationId, addressId, body.sitePath.take(400)), PublicationWire.serializer())
            }
        }
        put("sites/{publicationId}/pages/{pageId}/address") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                val pageId = parameters["pageId"]?.takeIf(::isValidUuid) ?: return@withSite respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val body = receiveJson(PageAddressBody.serializer()) ?: return@withSite
                respondOutcome(service.setPageAddress(open, principalKey, actor, publicationId, pageId, body.address?.take(400)), PublicationWire.serializer())
            }
        }
        post("sites/{publicationId}/unpublish") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                respondOutcome(service.unpublish(open, principalKey, actor, publicationId), PublicationWire.serializer())
            }
        }
        delete("sites/{publicationId}/versions/{versionId}") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                val versionId = parameters["versionId"]?.takeIf(::isValidUuid) ?: return@withSite respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOutcome(service.deleteVersion(open, principalKey, actor, publicationId, versionId), PublicationWire.serializer())
            }
        }
        post("sites/{publicationId}/versions/{versionId}/restore") {
            call.withSite(workspaces) { open, principalKey, actor, publicationId ->
                val versionId = parameters["versionId"]?.takeIf(::isValidUuid) ?: return@withSite respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondOutcome(service.restoreVersion(open, principalKey, actor, publicationId, versionId), PublicationWire.serializer())
            }
        }
    }
}

/** [withWorkspace] for a signed-in user: anyone else (link holders, agents) reads 404. */
private suspend fun ApplicationCall.withPublisher(
    workspaces: Workspaces,
    block: suspend ApplicationCall.(OpenWorkspace, String, Actor.Person) -> Unit,
) {
    val user = hikiPrincipal as? Principal.User ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    withWorkspace(workspaces, localMode = false) { open, principalKey -> block(open, principalKey, Actor.Person(user.userId, user.sessionId)) }
}

private suspend fun ApplicationCall.withSite(
    workspaces: Workspaces,
    block: suspend ApplicationCall.(OpenWorkspace, String, Actor.Person, String) -> Unit,
) {
    val publicationId = parameters["publicationId"]?.takeIf(::isValidUuid) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    withPublisher(workspaces) { open, principalKey, actor -> block(open, principalKey, actor, publicationId) }
}

private suspend fun ApplicationCall.respondPublishRefusal(refusal: PublishOutcome.Refused) {
    if (refusal.status == 404) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    val reason = refusal.reason ?: return respondError(HttpStatusCode.fromValue(refusal.status), refusal.error)
    respondRefusal(HttpStatusCode.fromValue(refusal.status), AccessRefusalBody(refusal.error, reason))
}

private suspend fun <Value> ApplicationCall.respondOutcome(outcome: PublishOutcome<Value>, serializer: KSerializer<Value>) {
    when (outcome) {
        is PublishOutcome.Ok -> respondWorkspaceJson(serializer, outcome.value)
        is PublishOutcome.Refused -> respondPublishRefusal(outcome)
    }
}
