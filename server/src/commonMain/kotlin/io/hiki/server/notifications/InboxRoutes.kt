package io.hiki.server.notifications

import io.hiki.core.access.UserId
import io.hiki.core.model.isValidUuid
import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxIdsRequest
import io.hiki.core.notifications.InboxReadRequest
import io.hiki.core.notifications.PageFollowRequest
import io.hiki.core.notifications.ThreadMuteRequest
import io.hiki.core.sync.SyncErrors
import io.hiki.server.DeviceGate
import io.hiki.server.JsonLimits
import io.hiki.server.Outgoing
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.authJson
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.hiki.server.respondOutgoing
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

/**
 * The Inbox's API (notifications-api.md §8; hosted mode), registered inside `authenticated`. Only a signed-in user
 * ([Principal.User]) is answered, always about themselves; anyone else (agents, link sessions) gets the generic 404.
 * Every state change is idempotent and answers [io.hiki.core.notifications.InboxChanged] with the user's version.
 * Answers leave through [DeviceGate] (`OutgoingPathsTest`): an item of a page only when the user's gate in its
 * workspace admits the page.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/inbox?since=<version>&accessHash=<hash>` | `InboxDelta` ([DeviceGate.inboxDelta]) |
 * | `GET /api/v1/me/inbox/query?unread&mentions&workspace=&actor=…&page=…&q=&archived&before=&limit=` | `InboxQueryPage` ([DeviceGate.inboxQueryPage]) |
 * | `POST /api/v1/me/inbox/read` [InboxReadRequest] | `InboxChanged` ([DeviceGate.inboxChanged]) |
 * | `POST /api/v1/me/inbox/unread`, `read-all`, `archive`, `unarchive` [InboxIdsRequest] | `InboxChanged` |
 * | `POST /api/v1/me/follows` [PageFollowRequest] · `POST /api/v1/me/thread-mutes` [ThreadMuteRequest] | 204 |
 *
 * 400 `invalidBody` (also an unknown follow state or an id that isn't a UUID), 400 `tooMany` past
 * [SubscriptionStore.MAX_ROWS_PER_USER] follows or mutes, 404 `notFound` for following in a workspace the user isn't
 * listed in, 415 `jsonRequired`.
 */
internal fun Route.inboxRoutes(accounts: Accounts) {
    get(InboxApi.PATH) {
        val user = call.inboxUser() ?: return@get
        val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
        call.respondInbox(accounts.inbox.deltaOutgoing(user, since, call.request.queryParameters["accessHash"]))
    }
    get(InboxApi.QUERY_PATH) {
        val user = call.inboxUser() ?: return@get
        val parameters = call.request.queryParameters
        val query = InboxServerQuery(
            words = parameters["q"].orEmpty().take(MAX_WORDS_LENGTH),
            actorIds = parameters.getAll("actor").orEmpty().take(MAX_CHIPS).toSet(),
            pageIds = parameters.getAll("page").orEmpty().take(MAX_CHIPS).toSet(),
            workspaceId = parameters["workspace"]?.takeIf { it.isNotEmpty() },
            unread = parameters.flag("unread"),
            mentions = parameters.flag("mentions"),
            reminders = parameters.flag("reminders"),
            archived = parameters.flag("archived"),
        )
        val limit = parameters["limit"]?.toIntOrNull() ?: InboxApi.QUERY_LIMIT
        call.respondInbox(accounts.inbox.queryOutgoing(user, query, parameters["before"], limit))
    }
    post(InboxApi.READ_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(InboxReadRequest.serializer()) ?: return@post
        call.respondInbox(DeviceGate.inboxChanged(accounts.inbox.markRead(user, body)))
    }
    idsRoute(accounts, InboxApi.READ_ALL_PATH) { user, ids -> accounts.inbox.markAllRead(user, ids) }
    idsRoute(accounts, InboxApi.UNREAD_PATH) { user, ids -> accounts.inbox.markUnread(user, ids) }
    idsRoute(accounts, InboxApi.ARCHIVE_PATH) { user, ids -> accounts.inbox.archive(user, ids) }
    idsRoute(accounts, InboxApi.UNARCHIVE_PATH) { user, ids -> accounts.inbox.unarchive(user, ids) }
    post(InboxApi.FOLLOWS_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(PageFollowRequest.serializer()) ?: return@post
        val state = when (body.state) {
            "none" -> null
            else -> FollowState.entries.firstOrNull { it.wire == body.state } ?: return@post call.respondError(HttpStatusCode.BadRequest, "invalidBody")
        }
        // Security review 2026-11-28 S5: ids are UUIDs of a workspace the user is listed in, and rows are capped per user.
        if (!isValidUuid(body.workspaceId) || !isValidUuid(body.pageId)) return@post call.respondError(HttpStatusCode.BadRequest, "invalidBody")
        if (state != null && !accounts.workspaces.isListed(user, body.workspaceId)) return@post call.respondError(HttpStatusCode.NotFound, "notFound")
        if (!accounts.subscriptions.setPageState(user, body.workspaceId, body.pageId, state)) {
            return@post call.respondError(HttpStatusCode.BadRequest, "tooMany")
        }
        call.response.status(HttpStatusCode.NoContent)
    }
    post(InboxApi.THREAD_MUTES_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(ThreadMuteRequest.serializer()) ?: return@post
        if (!isValidUuid(body.workspaceId) || !isValidUuid(body.threadId)) return@post call.respondError(HttpStatusCode.BadRequest, "invalidBody")
        if (body.muted && !accounts.workspaces.isListed(user, body.workspaceId)) return@post call.respondError(HttpStatusCode.NotFound, "notFound")
        if (!accounts.subscriptions.setThreadMuted(user, body.workspaceId, body.threadId, body.muted)) {
            return@post call.respondError(HttpStatusCode.BadRequest, "tooMany")
        }
        call.response.status(HttpStatusCode.NoContent)
    }
}

private fun Route.idsRoute(accounts: Accounts, path: String, change: suspend (UserId, List<String>) -> Long) {
    post(path) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(InboxIdsRequest.serializer()) ?: return@post
        call.respondInbox(DeviceGate.inboxChanged(change(user, body.ids.take(InboxApi.MAX_IDS))))
    }
}

private const val MAX_WORDS_LENGTH = 200
private const val MAX_CHIPS = 20

/**
 * The user's own reminders (docs/scheduler.md §2.6, [io.hiki.core.reminders.RemindersApi]): the list with the user's
 * reminder tag, Snooze, Done, Not done and a date property's reminder. Only the caller's own reminders on pages they
 * can View now; another's id, and one whose page or workspace they lost, is 404. Answers leave through [DeviceGate]
 * ([DeviceGate.reminders], [DeviceGate.reminderItem], [DeviceGate.valueReminder]), never stored by a cache.
 */
internal fun Route.reminderRoutes(accounts: Accounts) {
    get(io.hiki.core.reminders.RemindersApi.PATH) {
        val user = call.inboxUser() ?: return@get
        call.respondInbox(accounts.reminders.listOutgoing(user))
    }
    post(io.hiki.core.reminders.RemindersApi.SNOOZE_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(io.hiki.core.reminders.ReminderSnoozeRequest.serializer()) ?: return@post
        call.respondReminder(accounts.reminders.snooze(user, body.id, body.until)?.let { accounts.reminders.itemOutgoing(user, it) })
    }
    post(io.hiki.core.reminders.RemindersApi.DONE_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(io.hiki.core.reminders.ReminderIdRequest.serializer()) ?: return@post
        call.respondReminder(accounts.reminders.done(user, body.id)?.let { accounts.reminders.itemOutgoing(user, it) })
    }
    post(io.hiki.core.reminders.RemindersApi.UNDONE_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(io.hiki.core.reminders.ReminderIdRequest.serializer()) ?: return@post
        call.respondReminder(accounts.reminders.undone(user, body.id)?.let { accounts.reminders.itemOutgoing(user, it) })
    }
    post(io.hiki.core.reminders.RemindersApi.VALUE_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(io.hiki.core.reminders.ValueReminderRequest.serializer()) ?: return@post
        val item = accounts.reminders.setValueReminder(user, body)
        if (body.on && item == null) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.respondReminder(accounts.reminders.valueOutgoing(user, item))
    }
}

/** A gate-made reminder answer, or the generic 404 when the gate dropped it (or there was none). */
private suspend fun ApplicationCall.respondReminder(outgoing: Outgoing?) {
    if (outgoing == null) return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    respondInbox(outgoing)
}

/** docs/scheduler.md §4.3: an action on a check's finding from the Inbox (Revoke, Keep, Set expiry, …). */
internal fun checkRoutes(route: Route, accounts: Accounts) = with(route) {
    post(io.hiki.core.checks.ChecksApi.ACTION_PATH) {
        val user = call.inboxUser() ?: return@post
        val body = call.receiveJson(io.hiki.core.checks.CheckActionRequest.serializer()) ?: return@post
        if (!accounts.checks.act(user, body)) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.response.status(HttpStatusCode.NoContent)
    }
}

private fun io.ktor.http.Parameters.flag(name: String): Boolean = this[name]?.let { it.isEmpty() || it == "true" || it == "1" } ?: false

/** Writes [outgoing] (gate-made, the user's own inbox), never stored by a cache. */
private suspend fun ApplicationCall.respondInbox(outgoing: Outgoing) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondOutgoing(outgoing)
}

private suspend fun ApplicationCall.inboxUser(): UserId? {
    val user = (hikiPrincipal as? Principal.User)?.userId
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

/** The body as [serializer]'s type: JSON only (a cross-site form can't send it), depth-limited; else 415 or 400. */
private suspend fun <Body> ApplicationCall.receiveJson(serializer: KSerializer<Body>): Body? {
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
        authJson.decodeFromString(serializer, text)
    } catch (failure: SerializationException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    } catch (failure: IllegalArgumentException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    }
}
