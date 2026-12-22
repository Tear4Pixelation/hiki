package io.hiki.server

import io.hiki.core.access.AccessCommand
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.FeedLevel
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.wireName
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

/** `POST` [DEBUG_ACCESS_PATH]: apply an access command as [actor] (a principal key, `u:local` by default). */
@Serializable
data class DebugAccessRequest(val command: AccessCommand, val actor: String = LOCAL_OWNER_PRINCIPAL)

/** The answer: `applied`, or `refused` with the share dialog's [reason] and the API's [refusal]. */
@Serializable
data class DebugAccessResponse(val result: String, val reason: String? = null, val refusal: String? = null)

/** `GET` [DEBUG_ACCESS_PATH]`?principal=…`: what that principal may see now (its own levels, never anyone's grants). */
@Serializable
data class DebugVisibility(val principal: String, val complete: Boolean, val role: String?, val capabilities: List<String>, val levels: List<FeedLevel>)

/** TEMPORARY local-mode debug API for access commands (docs/accounts.md §12 item 3: "driven by tests and a local-mode debug API first"). */
const val DEBUG_ACCESS_PATH: String = "${SyncApi.PREFIX}/debug/access"

/**
 * TEMPORARY (until M8.4–M8.6 serve access through the share dialog's JSON API with sessions): access commands and a
 * principal's visibility, **local mode only** and behind the access token, whose holder is the workspace's owner (an
 * Admin who sees everything). The desktop's debug actions ("Share with a test guest", "Open as link holder") and tests
 * use it together with [DEBUG_PRINCIPAL_HEADER] on feeds and pushes.
 *
 * Example:
 * ```
 * POST /api/v1/debug/access {"command":{"type":"setEntry","pageId":"…","subject":{"type":"user","userId":"ana"},"level":"Edit"}}
 *   → {"result":"applied"}
 * GET  /api/v1/feed  (Hiki-Debug-Principal: u:ana)   → only what Ana may see
 * ```
 */
internal fun Route.debugAccessRoutes(service: SyncService) {
    post(DEBUG_ACCESS_PATH) {
        val text = call.receiveText()
        if (JsonLimits.exceedsJsonDepth(text)) return@post call.respondError(HttpStatusCode.BadRequest, "invalidBody")
        val request = try {
            HikiJson.server.decodeFromString(DebugAccessRequest.serializer(), text)
        } catch (failure: SerializationException) {
            return@post call.respondError(HttpStatusCode.BadRequest, "invalidBody")
        } catch (failure: IllegalArgumentException) {
            return@post call.respondError(HttpStatusCode.BadRequest, "invalidBody")
        }
        val response = when (val result = service.applyAccessCommand(request.actor, request.command)) {
            AccessCommandResult.Applied -> DebugAccessResponse("applied")
            is AccessCommandResult.Refused -> DebugAccessResponse(
                "refused",
                result.reason.name.replaceFirstChar { it.lowercase() },
                result.refusal.name.replaceFirstChar { it.lowercase() },
            )
        }
        call.respondText(HikiJson.server.encodeToString(DebugAccessResponse.serializer(), response), ContentType.Application.Json)
    }
    get(DEBUG_ACCESS_PATH) {
        val principal = call.request.queryParameters["principal"] ?: LOCAL_OWNER_PRINCIPAL
        val visibility = service.visibilityOf(principal)
        val body = DebugVisibility(
            principal, visibility.complete, visibility.role?.wireName, visibility.capabilities.map { it.wireName },
            visibility.levels.entries.sortedWith(compareBy({ it.key.kind.storageName }, { it.key.id })).map { FeedLevel(it.key, it.value.storageName) },
        )
        call.respondText(HikiJson.server.encodeToString(DebugVisibility.serializer(), body), ContentType.Application.Json, HttpStatusCode.OK)
    }
}
