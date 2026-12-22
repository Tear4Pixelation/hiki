package io.hiki.server.iterations

import io.hiki.core.access.AccessPolicy
import io.hiki.core.iterations.IterationApi
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationListResponse
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.respondError
import io.hiki.server.respondOutgoing
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.Workspaces
import io.hiki.server.workspaces.withWorkspace
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlin.time.Clock

/**
 * The iterations HTTP API (docs/iterations.md §15, [IterationApi]): reads only. The app saves, restores, edits and
 * deletes with operations (the outbox); MCP has its own tools. Everything goes out through the [io.hiki.server.DeviceGate]
 * (`iterationBody`), already redacted for the caller ([IterationReads]); a page the caller can't view reads as missing.
 *
 * | Route | Answer |
 * |---|---|
 * | `GET …/pages/{pageId}/iterations` | [IterationListResponse] |
 * | `GET …/pages/{pageId}/iterations/{iterationId}` | [Snapshot], `ETag` = the manifest hash (304 when current) |
 * | `GET …/pages/{pageId}/iterations/{iterationId}/diff?to={iterationId\|now}` | [PageDiff] |
 */
internal fun Route.iterationRoutes(workspaces: Workspaces, localMode: Boolean, clock: Clock = Clock.System) {
    route("${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/pages/{pageId}/iterations") {
        get {
            call.withIterationReader(workspaces, localMode) { open, principalKey, policy, reads, pageId ->
                val rows = reads.list(policy, pageId) ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val body = IterationListResponse(rows, totalBytes = rows.sumOf { it.uniqueBytes })
                val outgoing = open.service.gateFor(principalKey).iterationBody(pageId, IterationListResponse.serializer(), body)
                    ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                response.header(HttpHeaders.CacheControl, "no-store")
                respondOutgoing(outgoing)
            }
        }
        get("{iterationId}") {
            call.withIterationReader(workspaces, localMode) { open, principalKey, policy, reads, pageId ->
                val iterationId = iterationIdParameter("iterationId") ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val (row, snapshot) = reads.read(policy, pageId, iterationId) ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val outgoing = open.service.gateFor(principalKey).iterationBody(pageId, Snapshot.serializer(), snapshot)
                    ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                // The snapshot never changes; what the caller may see of it can (access), so the tag says both.
                val tag = "\"" + row.manifestHash + "-" + snapshot.hashCode().toUInt().toString(16) + "\""
                response.header(HttpHeaders.ETag, tag)
                response.header(HttpHeaders.CacheControl, "private, no-cache")
                if (request.headers[HttpHeaders.IfNoneMatch] == tag) return@withIterationReader respondText("", status = HttpStatusCode.NotModified)
                respondOutgoing(outgoing)
            }
        }
        get("{iterationId}/diff") {
            call.withIterationReader(workspaces, localMode) { open, principalKey, policy, reads, pageId ->
                val from = iterationIdParameter("iterationId") ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val toText = request.queryParameters["to"] ?: IterationApi.NOW
                val to = if (toText == IterationApi.NOW) null else toText.takeIf(::isValidUuid)?.let(::IterationId)
                    ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val today = clock.now().toString().take(10)
                val diff = reads.diff(policy, pageId, from, to, today) ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val outgoing = open.service.gateFor(principalKey).iterationBody(pageId, PageDiff.serializer(), diff)
                    ?: return@withIterationReader respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                response.header(HttpHeaders.CacheControl, "no-store")
                respondOutgoing(outgoing)
            }
        }
    }
}

private suspend fun ApplicationCall.withIterationReader(
    workspaces: Workspaces,
    localMode: Boolean,
    block: suspend ApplicationCall.(OpenWorkspace, String, AccessPolicy, IterationReads, PageId) -> Unit,
) {
    withWorkspace(workspaces, localMode) { open, principalKey ->
        val pageId = parameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        val tree = open.service.accessSnapshot.tree
        val policy = AccessPolicy(open.principals.factsOf(principalKey, tree.access, tree.settings), tree)
        block(open, principalKey, policy, IterationReads(open.service), pageId)
    }
}

private fun ApplicationCall.iterationIdParameter(name: String): IterationId? = parameters[name]?.takeIf(::isValidUuid)?.let(::IterationId)
