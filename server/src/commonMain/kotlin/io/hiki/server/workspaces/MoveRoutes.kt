package io.hiki.server.workspaces

import io.hiki.core.accounts.AccessRefusalBody
import io.hiki.core.accounts.AgentsAllowedSetting
import io.hiki.core.accounts.MoveCommitRequest
import io.hiki.core.accounts.MoveDestinationsResponse
import io.hiki.core.accounts.MovePreview
import io.hiki.core.accounts.MovePreviewRequest
import io.hiki.core.accounts.MoveResult
import io.hiki.core.accounts.MoveTargetsResponse
import io.hiki.core.accounts.MoveUndoResult
import io.hiki.core.accounts.PageLocation
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.AccessCommandResult
import io.hiki.server.Principal
import io.hiki.server.dosLimits
import io.hiki.server.hikiPrincipal
import io.hiki.server.refuseTooManyRequests
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.KSerializer

/**
 * Moving and copying pages to another workspace ([MoveCoordinator], docs/move-api.md), hosted mode only, behind
 * authentication, **signed-in users only** (agents and link holders get 404 everywhere).
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/move-targets?from=&roots=` | [MoveTargetsResponse] |
 * | `GET /api/v1/w/{id}/moves/destinations` | [MoveDestinationsResponse] |
 * | `POST /api/v1/w/{id}/moves/preview` [MovePreviewRequest] | [MovePreview] |
 * | `POST /api/v1/w/{id}/moves` [MoveCommitRequest] | [MoveResult]; 409 `moveChanged` / `conflictsUnresolved`; 413; 503 `busy` |
 * | `POST /api/v1/moves/{moveId}/undo` | [MoveUndoResult]; 409 `undoExpired` |
 * | `GET /api/v1/pages/{pageId}/location` | [PageLocation]; 404 hidden or missing (or over the rate limit) |
 * | `GET`/`PUT /api/v1/w/{id}/settings/agents` [AgentsAllowedSetting] | members read; Admins write |
 *
 * Refusals are [AccessRefusalBody] (`error`, `reason`); 404 is the plain `notFound` of every route.
 */
internal fun Route.moveRoutes(moves: MoveCoordinator, workspaces: Workspaces) {
    get("$API/move-targets") {
        val user = call.moveUser() ?: return@get
        val from = call.request.queryParameters["from"]?.takeIf(::isValidUuid) ?: return@get call.notFound()
        val roots = call.request.queryParameters["roots"].orEmpty().split(',').filter { it.isNotEmpty() }
        call.respondAnswer(MoveTargetsResponse.serializer(), moves.targets(user.userId, from, roots))
    }
    get("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/moves/destinations") {
        val user = call.moveUser() ?: return@get
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid) ?: return@get call.notFound()
        call.respondAnswer(MoveDestinationsResponse.serializer(), moves.destinations(user.userId, workspaceId))
    }
    post("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/moves/preview") {
        val user = call.moveUser() ?: return@post
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid) ?: return@post call.notFound()
        // §5.3: per user, before anything is read (the 429 is about the caller's own pace only).
        call.dosLimits?.takeMovePreview(MoveCoordinator.principalKeyOf(user.userId))?.let { return@post call.refuseTooManyRequests(it) }
        // The workspace first: a body is read only for someone it is listed for (an outsider learns nothing more).
        if (!moves.isListed(user.userId, workspaceId)) return@post call.notFound()
        val request = call.receiveJson(MovePreviewRequest.serializer()) ?: return@post
        call.respondAnswer(MovePreview.serializer(), moves.preview(user.userId, workspaceId, request))
    }
    post("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/moves") {
        val user = call.moveUser() ?: return@post
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid) ?: return@post call.notFound()
        // §5.3: 10 moves a minute per user (beside the server-wide one-move lock).
        call.dosLimits?.takeMove(MoveCoordinator.principalKeyOf(user.userId))?.let { return@post call.refuseTooManyRequests(it) }
        if (!moves.isListed(user.userId, workspaceId)) return@post call.notFound()
        val request = call.receiveJson(MoveCommitRequest.serializer()) ?: return@post
        call.respondAnswer(MoveResult.serializer(), moves.commit(user.userId, workspaceId, request))
    }
    post("$API/moves/{moveId}/undo") {
        val user = call.moveUser() ?: return@post
        val moveId = call.parameters["moveId"]?.takeIf(::isValidUuid) ?: return@post call.notFound()
        call.respondAnswer(MoveUndoResult.serializer(), moves.undo(user.userId, moveId))
    }
    get("$API/pages/{pageId}/location") {
        val user = call.moveUser() ?: return@get
        val pageId = call.parameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId) ?: return@get call.notFound()
        val location = moves.location(user.userId, pageId) ?: return@get call.notFound()
        call.respondWorkspaceJson(PageLocation.serializer(), location)
    }
    get("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/settings/agents") {
        call.moveUser() ?: return@get
        call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
            // Members only: a guest through a page share (no role) reads 404 like a stranger.
            if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace notFound()
            respondWorkspaceJson(AgentsAllowedSetting.serializer(), AgentsAllowedSetting(open.service.accessSnapshot.tree.settings.agentsAllowed))
        }
    }
    put("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/settings/agents") {
        call.moveUser() ?: return@put
        call.withWorkspace(workspaces, localMode = false) { open, principalKey ->
            if (open.service.visibilityOf(principalKey).role == null) return@withWorkspace notFound()
            val body = receiveJson(AgentsAllowedSetting.serializer()) ?: return@withWorkspace
            when (val result = open.service.setAgentsAllowed(principalKey, body.allowed)) {
                AccessCommandResult.Applied -> respondWorkspaceJson(AgentsAllowedSetting.serializer(), body)
                is AccessCommandResult.Refused -> respondCommandRefusal(result.reason)
            }
        }
    }
}

private const val API = "/api/v1"

private suspend fun ApplicationCall.notFound() = respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)

private suspend fun ApplicationCall.moveUser(): Principal.User? {
    val user = hikiPrincipal as? Principal.User
    if (user == null) notFound()
    return user
}

private suspend fun <Value> ApplicationCall.respondAnswer(serializer: KSerializer<Value>, answer: MoveCoordinator.Answer<Value>) = when (answer) {
    is MoveCoordinator.Answer.Ok -> respondWorkspaceJson(serializer, answer.value)
    MoveCoordinator.Answer.NotFound -> notFound()
    is MoveCoordinator.Answer.Refused -> respondRefusal(HttpStatusCode.fromValue(answer.status), AccessRefusalBody(answer.error, answer.reason))
}
