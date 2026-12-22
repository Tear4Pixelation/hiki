package io.hiki.storage

import io.hiki.core.accounts.SessionEndedBody
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.PushResponse
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.SocketAuthentication
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrorBody
import io.hiki.core.sync.SyncErrors
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlin.time.Duration.Companion.seconds

/** How [HttpSyncTransport] proves who it is (docs/operations.md §8). */
sealed interface SyncCredentials {
    /** API clients (desktop, Android) of a local-mode server: its access token as a bearer token; first WebSocket message. */
    data class Bearer(val token: String) : SyncCredentials {
        override fun toString(): String = "Bearer(…)"
    }

    /**
     * The web app served by the server itself: the browser sends the HttpOnly session cookie from `/login`.
     * [expectedUserId] (hosted mode, gap G-W1): the user this tab's account belongs to. Every request carries it
     * (`Hiki-Expect-User`; the socket's upgrade as `?expectUser=`), so when another user signs in in another tab and
     * the cookie changes under this one, the server refuses (401 `sessionRevoked`, reason `anotherAccount`) instead of
     * serving this tab as that user. Null: not pinned (local mode, or the start's `/me` that finds out who it is).
     */
    data class BrowserSession(val expectedUserId: String? = null) : SyncCredentials

    /**
     * A hosted server's app session (A3, A36, M8.4b): the bearer token comes from [tokens] for every request, so a
     * rotation (`POST /session/rotate`) takes effect at once and a rotated-away token is never presented again.
     */
    class AppSession(val tokens: BearerTokenSource) : SyncCredentials {
        override fun toString(): String = "AppSession(…)"
    }
}

/**
 * Where an app session's bearer token comes from ([SyncCredentials.AppSession]); implemented by
 * [io.hiki.storage.accounts.AppSessionTokens], which rotates and persists it.
 */
interface BearerTokenSource {
    /**
     * The token to present now. Rotates first when it is due (the new token is persisted before it is returned).
     * Throws [SyncTransportException.SessionEnded] when there is no session (signed out).
     */
    suspend fun currentToken(): String

    /**
     * A request that presented [token] was answered 401: [ended] is the `sessionRevoked` body (with its reason), null
     * for a bare 401 `unauthorized`. The source ends the session (signed-out state with the reason).
     */
    suspend fun onUnauthorized(token: String, ended: SessionEndedBody?)
}

/** The bearer token [credentials] present now, or null (the browser's cookie). */
internal suspend fun bearerTokenOf(credentials: SyncCredentials): String? = when (credentials) {
    is SyncCredentials.Bearer -> credentials.token
    is SyncCredentials.AppSession -> credentials.tokens.currentToken()
    is SyncCredentials.BrowserSession -> null
}

/** The user a web request must be served as ([SyncCredentials.BrowserSession.expectedUserId]), or null. */
internal fun expectedUserOf(credentials: SyncCredentials?): String? = (credentials as? SyncCredentials.BrowserSession)?.expectedUserId

/** Adds `Hiki-Expect-User` when [credentials] pin a user (G-W1). */
internal fun HttpRequestBuilder.expectUser(credentials: SyncCredentials?) {
    expectedUserOf(credentials)?.let { header(SyncApi.EXPECT_USER_HEADER, it) }
}

/** [socketUrl] with `?expectUser=` when [credentials] pin a user (G-W1; browsers can't set headers on a socket). */
internal fun socketUrlFor(socketUrl: String, credentials: SyncCredentials?): String =
    expectedUserOf(credentials)?.let { "$socketUrl?${SyncApi.EXPECT_USER_PARAMETER}=${it.encodeURLParameter()}" } ?: socketUrl

/** Decodes a 401 body: the [SessionEndedBody] of `sessionRevoked`, or null for anything else. */
internal fun sessionEndedOf(body: String): SessionEndedBody? = try {
    HikiJson.client.decodeFromString(SessionEndedBody.serializer(), body).takeIf { it.error == SyncErrors.SESSION_REVOKED }
} catch (failure: SerializationException) {
    null
} catch (failure: IllegalArgumentException) {
    null
}

/**
 * [SyncTransport] over HTTP and a WebSocket with Ktor's client (docs/operations.md §6.2, accounts.md A18). [baseUrl] is the server's
 * origin, e.g. `http://127.0.0.1:18740`. Tokens only travel in headers and in the first WebSocket message, never in
 * URLs (§8).
 *
 * [workspaceId] (M8.4b, A27): sync that one workspace through `/api/v1/w/{id}/operations` and `…/feed` (a hosted
 * server has only these); null keeps the single-workspace paths of a local-mode server. [socketHub]: the server's one
 * shared socket ([SyncSocketHub]); without it this transport opens a socket of its own.
 *
 * Errors: 401 `sessionRevoked` → [SyncTransportException.SessionEnded] (and the [BearerTokenSource] is told), 404 on a
 * workspace path → [SyncTransportException.WorkspaceNotFound] (on the single-workspace paths → [SyncTransportException.SyncPathNotFound], never retried), 503 `busy` → [SyncTransportException.Busy] (retried),
 * 429 → [SyncTransportException.RateLimited] with the `Retry-After`, 413 `quotaExceeded` →
 * [SyncTransportException.QuotaExceeded].
 */
class HttpSyncTransport(
    baseUrl: String,
    private val credentials: SyncCredentials,
    private val httpClient: HttpClient = createSyncHttpClient(),
    private val workspaceId: String? = null,
    private val socketHub: SyncSocketHub? = null,
) : SyncTransport {
    private val baseUrl = baseUrl.trimEnd('/')
    private val socketUrl = this.baseUrl.replaceFirst("http", "ws") + SyncApi.SYNC_SOCKET_PATH
    private val operationsUrl = this.baseUrl + (workspaceId?.let(SyncApi::workspaceOperationsPath) ?: SyncApi.OPERATIONS_PATH)
    private val feedUrl = this.baseUrl + (workspaceId?.let(SyncApi::workspaceFeedPath) ?: SyncApi.FEED_PATH)

    override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
        // The stored outbox JSON is sent as it is: no decode and re-encode round trip.
        val body = operationJsons.joinToString(separator = ",", prefix = "{\"operations\":[", postfix = "]}")
        val token = bearerToken()
        val response = exchange {
            httpClient.post(operationsUrl) {
                authenticate(token)
                header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
                header(SyncApi.APP_VERSION_HEADER, io.hiki.core.HikiRelease.VERSION)
                if (expectedWorkspaceId != null) header(SyncApi.WORKSPACE_HEADER, expectedWorkspaceId)
                contentType(ContentType.Application.Json)
                timeout { requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds }
                setBody(body)
            }
        }
        if (response.status == HttpStatusCode.Conflict) {
            val error = errorBody(response)
            when (error?.error) {
                SyncErrors.SERVER_TOO_OLD -> throw SyncTransportException.ServerTooOld()
                SyncErrors.WORKSPACE_CHANGED -> throw SyncTransportException.WorkspaceChanged(error.workspaceId)
            }
        }
        val results = decode(response, token) { HikiJson.client.decodeFromString(PushResponse.serializer(), it).results }
        if (results.size != operationJsons.size) {
            throw SyncTransportException.Protocol("${results.size} push results for ${operationJsons.size} operations")
        }
        return results
    }

    /** Only for the browser's cookie session: the request carries no token, the browser adds the cookie. */
    override suspend fun feedRequest(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?): FeedHttpRequest? {
        if (credentials !is SyncCredentials.BrowserSession) return null
        val headers = buildMap {
            put(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
            put(SyncApi.APP_VERSION_HEADER, io.hiki.core.HikiRelease.VERSION)
            put(SyncApi.DEVICE_HEADER, deviceId.value)
            if (expectedWorkspaceId != null) put(SyncApi.WORKSPACE_HEADER, expectedWorkspaceId)
            expectedUserOf(credentials)?.let { put(SyncApi.EXPECT_USER_HEADER, it) }
        }
        val url = if (cursor.isNullOrEmpty()) feedUrl else "$feedUrl?${SyncApi.CURSOR_PARAMETER}=${cursor.encodeURLParameter()}"
        return FeedHttpRequest(url, headers)
    }

    override suspend fun feed(
        cursor: String?,
        deviceId: DeviceId,
        expectedWorkspaceId: String?,
        consume: suspend (FeedLine) -> Unit,
    ) {
        val token = bearerToken()
        try {
            // No request timeout: a first feed of a large workspace streams for a while; the connection still times out.
            httpClient.prepareGet(feedUrl) {
                authenticate(token)
                header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
                header(SyncApi.APP_VERSION_HEADER, io.hiki.core.HikiRelease.VERSION)
                header(SyncApi.DEVICE_HEADER, deviceId.value)
                if (expectedWorkspaceId != null) header(SyncApi.WORKSPACE_HEADER, expectedWorkspaceId)
                if (!cursor.isNullOrEmpty()) parameter(SyncApi.CURSOR_PARAMETER, cursor)
            }.execute { response ->
                if (response.status == HttpStatusCode.Conflict) {
                    val error = errorBody(response)
                    when (error?.error) {
                        SyncErrors.SERVER_TOO_OLD -> throw SyncTransportException.ServerTooOld()
                        SyncErrors.WORKSPACE_CHANGED -> throw SyncTransportException.WorkspaceChanged(error.workspaceId)
                    }
                }
                checkStatus(response, token)
                val channel = response.bodyAsChannel()
                while (true) {
                    val line = channel.readUTF8Line() ?: break
                    if (line.isEmpty()) continue
                    val decoded = try {
                        HikiJson.client.decodeFromString(FeedLine.serializer(), line)
                    } catch (failure: SerializationException) {
                        throw SyncTransportException.Protocol("Undecodable feed line", failure)
                    } catch (failure: IllegalArgumentException) {
                        throw SyncTransportException.Protocol("Undecodable feed line", failure)
                    }
                    consume(decoded)
                }
            }
        } catch (failure: SyncTransportException) {
            throw failure
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw SyncTransportException.Network(failure.message ?: "feed failed", failure)
        }
    }

    override val live: kotlinx.coroutines.flow.StateFlow<Boolean>
        get() = socketHub?.live ?: super.live

    /** RTC R3: the shared socket's push (only with a [socketHub]; this transport's own socket carries nudges only). */
    override suspend fun pushLive(operationJsons: List<String>, expectedWorkspaceId: String?): LivePushOutcome? {
        val hub = socketHub ?: return null
        val target = workspaceId ?: expectedWorkspaceId ?: return null
        val ack = hub.pushOperations(target, operationJsons) ?: return null
        return when (val error = ack.error) {
            null -> if (ack.results.size == operationJsons.size) LivePushOutcome.Results(ack.results) else null
            SyncErrors.RATE_LIMITED -> LivePushOutcome.RateLimited((ack.retryAfterSeconds ?: 1).coerceAtLeast(1).seconds)
            else -> LivePushOutcome.Refused(error)
        }
    }

    /** RTC R3: the shared socket's live operations of this transport's workspace (all of them in local mode). */
    override fun liveOperations(): Flow<io.hiki.core.sync.SocketLive> {
        val hub = socketHub ?: return super.liveOperations()
        val target = workspaceId
        return if (target == null) hub.liveOperations else hub.liveOperations.filter { it.workspaceId == target }
    }

    /** The shared socket's nudges for this workspace when there is a [socketHub], else a socket of this transport's own. */
    override fun notifications(): Flow<Unit> = socketHub?.workspaceNudges(workspaceId) ?: flow {
        try {
            val token = bearerToken()
            httpClient.webSocket(socketUrlFor(socketUrl, credentials)) {
                if (token != null) {
                    send(Frame.Text(HikiJson.client.encodeToString(SocketAuthentication.serializer(), SocketAuthentication(token))))
                }
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    // `{"feed":{"workspaceId":…}}`: only that something changed matters.
                    frame.readText()
                    emit(Unit)
                }
            }
        } catch (failure: SyncTransportException) {
            throw failure
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw SyncTransportException.Network(failure.message ?: "WebSocket failed", failure)
        }
    }

    /** The token for one request (rotated first when due); a signed-out app session throws [SyncTransportException.SessionEnded]. */
    override suspend fun workspaceGet(workspaceId: String, path: (String) -> String): String? {
        val token = bearerToken()
        val response = exchange {
            httpClient.get(baseUrl + path(workspaceId)) {
                authenticate(token)
                header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
                header(SyncApi.APP_VERSION_HEADER, io.hiki.core.HikiRelease.VERSION)
                timeout { requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds }
            }
        }
        if (response.status == HttpStatusCode.NotFound) return null
        return decode(response, token) { it }
    }

    private suspend fun bearerToken(): String? = bearerTokenOf(credentials)

    private fun HttpRequestBuilder.authenticate(token: String?) {
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        expectUser(credentials)
    }

    /** Runs a request; connection problems become [SyncTransportException.Network]. */
    private suspend fun exchange(request: suspend () -> HttpResponse): HttpResponse = try {
        request()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        throw SyncTransportException.Network(failure.message ?: "request failed", failure)
    }

    private suspend fun checkStatus(response: HttpResponse, token: String?) {
        when {
            response.status == HttpStatusCode.Unauthorized -> {
                val ended = sessionEndedOf(bodyText(response))
                if (token != null && credentials is SyncCredentials.AppSession) credentials.tokens.onUnauthorized(token, ended)
                if (ended != null) throw SyncTransportException.SessionEnded(ended.reason, ended.endedAt, ended.endedByDevice)
                // An app session answered a bare 401: the session is gone (the token source signed out).
                if (credentials is SyncCredentials.AppSession) throw SyncTransportException.SessionEnded(reason = null)
                throw SyncTransportException.Unauthorized()
            }
            response.status == HttpStatusCode.NotFound && workspaceId != null ->
                throw SyncTransportException.WorkspaceNotFound(workspaceId)
            response.status == HttpStatusCode.NotFound -> throw SyncTransportException.SyncPathNotFound()
            response.status == HttpStatusCode.ServiceUnavailable && errorBody(response)?.error == SyncErrors.BUSY ->
                throw SyncTransportException.Busy()
            response.status == HttpStatusCode.UpgradeRequired -> throw SyncTransportException.UpgradeRequired()
            // A35: honour the server's Retry-After (whole seconds); a missing or odd one waits half a minute.
            response.status == HttpStatusCode.TooManyRequests -> throw SyncTransportException.RateLimited(
                response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)?.seconds
                    ?: DEFAULT_RETRY_AFTER,
            )
            response.status == HttpStatusCode.PayloadTooLarge && errorBody(response)?.error == SyncErrors.QUOTA_EXCEEDED ->
                throw SyncTransportException.QuotaExceeded()
            response.status != HttpStatusCode.OK ->
                throw SyncTransportException.Protocol("HTTP ${response.status.value}: ${errorBody(response)?.error ?: "no error body"}")
        }
    }

    private suspend fun <Result> decode(response: HttpResponse, token: String?, parse: (String) -> Result): Result {
        checkStatus(response, token)
        val text = try {
            response.bodyAsText()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw SyncTransportException.Network(failure.message ?: "response failed", failure)
        }
        return try {
            parse(text)
        } catch (failure: SerializationException) {
            throw SyncTransportException.Protocol("Undecodable response", failure)
        } catch (failure: IllegalArgumentException) {
            throw SyncTransportException.Protocol("Undecodable response", failure)
        }
    }

    /** The response body as text, or empty if it can't be read (only used to explain an error). */
    private suspend fun bodyText(response: HttpResponse): String = try {
        response.bodyAsText()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        ""
    }

    private suspend fun errorBody(response: HttpResponse): SyncErrorBody? = try {
        HikiJson.client.decodeFromString(SyncErrorBody.serializer(), response.bodyAsText())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        null
    }

    private companion object {
        val REQUEST_TIMEOUT = 60.seconds
        val DEFAULT_RETRY_AFTER = 30.seconds
        const val MAX_RETRY_AFTER_SECONDS = 3_600L
    }
}
