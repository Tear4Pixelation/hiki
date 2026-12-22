package io.hiki.server.accounts

import io.hiki.core.accounts.AppTokenRequest
import io.hiki.core.accounts.AppTokenResponse
import io.hiki.core.accounts.MeResponse
import io.hiki.core.accounts.RevokedResponse
import io.hiki.core.accounts.RotateResponse
import io.hiki.core.sync.SyncApi
import io.hiki.server.Authentication
import io.hiki.server.Credential
import io.hiki.server.JsonLimits
import io.hiki.server.SETUP_REQUIRED
import io.hiki.server.ServerSecurity
import io.hiki.server.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** `GET /api/v1/session`: the calling session. */
@Serializable
data class SessionResponse(
    val sessionId: String,
    val kind: SessionKind,
    val deviceName: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val expiresAt: Long,
    val idleExpiresAt: Long,
    /** Last password entry (the `recentAuthAt` window of A31): null for app sessions, which never enter passwords. */
    val recentAuthAt: Long?,
    /** App sessions: when to rotate. */
    val rotateAfter: Long?,
)

/** `GET /api/v1/sessions` ("Your devices"). */
@Serializable
data class SessionsResponse(val sessions: List<SessionSummary>)

/**
 * The identity JSON API of hosted mode (accounts.md §11.3 "JSON"), under `/api/v1`, for the apps (bearer app session)
 * and the web app (cookie, with `Origin` checked by `HostOriginGuard`). Bodies are JSON (`Content-Type:
 * application/json`). Before setup every route answers 503 `setupRequired`.
 *
 * | Route | Auth | Answers |
 * |---|---|---|
 * | `POST /auth/app/token` `{code, verifier, redirect}` | none | 200 [AppTokenResponse]; 400 `invalidGrant` (any problem with code, verifier or redirect); 429 `rateLimited` + `Retry-After` |
 * | `POST /session/rotate` | app | 200 [RotateResponse]; 409 `notPossible` for a browser session |
 * | `POST /session/logout` | any | 200 [RevokedResponse]; the session is revoked ("Sign out" on this device); a browser session's cookie is cleared (the web app's Sign out) |
 * | `GET /session` | any | 200 [SessionResponse] |
 * | `GET /me` | any | 200 [MeResponse] |
 * | `GET /sessions` | any | 200 [SessionsResponse] (`current` marks the caller) |
 * | `DELETE /sessions/{id}` | any | 200 [RevokedResponse]; 404 `notFound` for an id that isn't the caller's live session |
 * | `POST /sessions/revoke-others` | any | 200 [RevokedResponse] |
 *
 * Without a credential: 401 `unauthorized`; with an ended session: 401 `sessionRevoked` and its reason
 * ([SessionEndedBody]).
 */
internal fun Route.accountApiRoutes(accounts: Accounts, security: ServerSecurity) {
    suspend fun ApplicationCall.refuseBeforeSetup(): Boolean {
        if (!accounts.isSetupRequired()) return false
        respondError(HttpStatusCode.ServiceUnavailable, SETUP_REQUIRED)
        return true
    }

    /** The caller's session, or a 401 answer (and null). */
    suspend fun ApplicationCall.requireApiSession(): AuthenticatedSession? {
        if (refuseBeforeSetup()) return null
        when (val authentication = security.authenticateDetailed(this)) {
            is Authentication.Authenticated -> (authentication.credential as? Credential.Account)?.let { return it.authenticated }
            is Authentication.Ended -> {
                response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                respondSessionEnded(authentication.lookup)
                return null
            }
            Authentication.AnotherAccount -> {
                response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                respondAnotherAccount()
                return null
            }
            Authentication.AdminAccount -> {
                // M9.7: the admin account never uses the API (its cookie is scoped to /admin; defence in depth).
                response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                respondAdminAccountOnly()
                return null
            }
            Authentication.Missing -> Unit
        }
        response.header(HttpHeaders.WWWAuthenticate, "Bearer")
        respondError(HttpStatusCode.Unauthorized, "unauthorized")
        return null
    }

    suspend fun <Body> ApplicationCall.receiveJson(serializer: KSerializer<Body>): Body? {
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

    suspend fun me(session: AuthenticatedSession): MeResponse = accounts.guests.meOf(accounts.user(session.userId) ?: session.user)

    post("${SyncApi.PREFIX}/auth/app/token") {
        if (call.refuseBeforeSetup()) return@post
        val request = call.receiveJson(AppTokenRequest.serializer()) ?: return@post
        when (val result = accounts.appSignIn.exchange(request.code, request.verifier, request.redirect, security.clientAddress(call))) {
            is AppTokenResult.Issued -> {
                val session = result.session
                call.respondAuthJson(
                    AppTokenResponse.serializer(),
                    AppTokenResponse(
                        session.secret, session.sessionId, session.rotateAfter!!.toEpochMilliseconds(), session.idleExpiresAt.toEpochMilliseconds(),
                        accounts.guests.meOf(result.user),
                    ),
                )
            }
            is AppTokenResult.Failed -> {
                val refused = result.refused
                refused.retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it.inWholeSeconds.coerceAtLeast(1).toString()) }
                val status = if (refused.refusal == AuthRefusal.RateLimited) HttpStatusCode.TooManyRequests else HttpStatusCode.BadRequest
                call.respondError(status, refused.refusal.code)
            }
        }
    }

    post("${SyncApi.PREFIX}/session/rotate") {
        val session = call.requireApiSession() ?: return@post
        if (session.session.kind != SessionKind.App) return@post call.respondError(HttpStatusCode.Conflict, AuthRefusal.NotPossible.code)
        val rotated = accounts.sessions.rotate(session)
        call.respondAuthJson(
            RotateResponse.serializer(),
            RotateResponse(rotated.secret, rotated.rotateAfter!!.toEpochMilliseconds(), rotated.idleExpiresAt.toEpochMilliseconds()),
        )
    }

    post("${SyncApi.PREFIX}/session/logout") {
        val session = call.requireApiSession() ?: return@post
        accounts.sessions.revoke(session.sessionId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId)
        // The web app signs out through this route too (its fetch, with our Origin): its cookie goes, as with POST /logout.
        if (session.session.kind == SessionKind.Browser) call.response.header(HttpHeaders.SetCookie, security.sessionCookieHeader("", kotlin.time.Duration.ZERO))
        call.respondAuthJson(RevokedResponse.serializer(), RevokedResponse(1))
    }

    get("${SyncApi.PREFIX}/session") {
        val session = call.requireApiSession() ?: return@get
        val record = session.session
        call.respondAuthJson(
            SessionResponse.serializer(),
            SessionResponse(
                record.id, record.kind, record.deviceName, record.createdAt.toEpochMilliseconds(), record.lastSeenAt.toEpochMilliseconds(),
                record.expiresAt.toEpochMilliseconds(), record.idleExpiresAt.toEpochMilliseconds(), record.recentAuthAt?.toEpochMilliseconds(),
                if (record.kind == SessionKind.App) ((record.rotatedAt ?: record.createdAt) + AccountLimits.APP_ROTATE_AFTER).toEpochMilliseconds() else null,
            ),
        )
    }

    get("${SyncApi.PREFIX}/me") {
        val session = call.requireApiSession() ?: return@get
        call.respondAuthJson(MeResponse.serializer(), me(session))
    }

    get("${SyncApi.PREFIX}/sessions") {
        val session = call.requireApiSession() ?: return@get
        call.respondAuthJson(SessionsResponse.serializer(), SessionsResponse(accounts.sessions.listFor(session.userId, session.sessionId)))
    }

    delete("${SyncApi.PREFIX}/sessions/{id}") {
        val session = call.requireApiSession() ?: return@delete
        val target = accounts.sessions.liveSessionOf(session.userId, call.parameters["id"].orEmpty())
            ?: return@delete call.respondError(HttpStatusCode.NotFound, AuthRefusal.NotFound.code)
        accounts.sessions.revoke(target.sessionId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId)
        call.respondAuthJson(RevokedResponse.serializer(), RevokedResponse(1))
    }

    // guest-accounts.md ★Q9: a guest account deletes itself (re-auth within 10 minutes); ★Q11 "Also erase the name".
    delete("${SyncApi.PREFIX}/account") {
        val session = call.requireApiSession() ?: return@delete
        val request = if (call.request.contentType().match(ContentType.Application.Json)) {
            call.receiveJson(io.hiki.core.accounts.DeleteOwnAccountRequest.serializer()) ?: return@delete
        } else {
            io.hiki.core.accounts.DeleteOwnAccountRequest()
        }
        if (!session.user.isGuestAccount) return@delete call.respondError(HttpStatusCode.Conflict, AuthRefusal.NotPossible.code)
        if (!accounts.sessions.hasRecentAuth(session)) return@delete call.respondError(HttpStatusCode.Forbidden, AuthRefusal.ReauthRequired.code)
        when (val result = accounts.admin.deleteUser(session.userId, Actor.Person(session.userId, session.sessionId), request.eraseName, bySelf = true)) {
            is AdminResult.Done -> call.respondAuthJson(io.hiki.core.accounts.DeletedAccountResponse.serializer(), io.hiki.core.accounts.DeletedAccountResponse())
            is AdminResult.Failed -> call.respondError(HttpStatusCode.Conflict, result.refusals.byField.values.first().code)
        }
    }

    post("${SyncApi.PREFIX}/sessions/revoke-others") {
        val session = call.requireApiSession() ?: return@post
        val count = accounts.sessions.revokeAllOf(
            session.userId, SessionEndReason.RevokedByUser, Actor.Person(session.userId, session.sessionId), session.sessionId, session.sessionId,
        )
        call.respondAuthJson(RevokedResponse.serializer(), RevokedResponse(count))
    }
}
