package io.hiki.storage

import io.hiki.core.model.DeviceId
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.SocketLive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.time.Duration

/**
 * How [SyncClient] reaches the server (docs/operations.md §6.2, accounts.md A18). [HttpSyncTransport] is the real one;
 * tests and the convergence simulation plug in the server directly, with injected faults.
 *
 * Failures are [SyncTransportException]s.
 */
interface SyncTransport {
    /**
     * Pushes [operationJsons] (stored outbox JSON, in order) and returns one result each. [expectedWorkspaceId] is the
     * workspace the client's data belongs to (null for a fresh client): a server with another workspace refuses the
     * whole push with [SyncTransportException.WorkspaceChanged] and applies nothing.
     */
    suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult>

    /**
     * Streams the row feed (A18) after [cursor] (null: none, the whole state) for [deviceId] to [consume], line by
     * line, in order. [expectedWorkspaceId] as in [push]. A stream without its end line is incomplete: the caller
     * discards it.
     */
    suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit)

    /**
     * The feed's GET as [feed] would send it, for a [FeedStager] that fetches it itself (docs/web-load-perf.md P1), or
     * null when this transport can't hand it over (a bearer token, which never leaves the transport; tests).
     */
    suspend fun feedRequest(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?): FeedHttpRequest? = null

    /**
     * A nudge whenever the server has changes this device may see, once on connect and after commits (the WebSocket,
     * A18; no sequence). The flow ends or fails when the connection drops; [SyncClient] reconnects with backoff.
     */
    fun notifications(): Flow<Unit>

    /**
     * RTC R3 (docs/rtc.md §4.2): true while the socket carries the live path (pushes over the socket, other devices'
     * operations on open pages). A transport without a socket is never live.
     */
    val live: StateFlow<Boolean> get() = NOT_LIVE

    /**
     * RTC R3: pushes [operationJsons] over the live socket, as [push] would over HTTP. Null when that isn't possible now
     * (not live, too large, the socket dropped, no answer in time): the caller pushes over HTTP.
     */
    suspend fun pushLive(operationJsons: List<String>, expectedWorkspaceId: String?): LivePushOutcome? = null

    /** RTC R3: other devices' committed operations on pages open on this device, as the socket relays them. */
    fun liveOperations(): Flow<SocketLive> = emptyFlow()

    /**
     * A read of the workspace's HTTP API (iterations, docs/iterations.md §15): GET of `path(workspaceId)`, the body
     * text; null on 404 (missing, not viewable, or an older server). Failures are [SyncTransportException]s; a
     * transport without HTTP answers null.
     */
    suspend fun workspaceGet(workspaceId: String, path: (String) -> String): String? = null
}

/** The [SyncTransport.live] of a transport without a socket. */
private val NOT_LIVE: StateFlow<Boolean> = MutableStateFlow(false)

/** What a socket push ([SyncTransport.pushLive]) got back. */
sealed interface LivePushOutcome {
    /** One result per operation, as the HTTP push gives them. */
    data class Results(val results: List<PushResult>) : LivePushOutcome

    /** The server's push limit (`rateLimited`): wait [retryAfter]; nothing was applied. */
    data class RateLimited(val retryAfter: kotlin.time.Duration) : LivePushOutcome

    /** Refused for another reason ([error], e.g. `quotaExceeded`): nothing applied; the HTTP path handles it. */
    data class Refused(val error: String) : LivePushOutcome
}

/** A failed exchange with the server. Only [Network] and [Protocol] are retried with backoff. */
sealed class SyncTransportException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The server could not be reached or the connection broke; retry later. */
    class Network(message: String, cause: Throwable? = null) : SyncTransportException(message, cause)

    /** Wrong or missing credentials: sync stops until it gets new ones. */
    class Unauthorized : SyncTransportException("The server did not accept the credentials")

    /** The client's operation kinds are newer than the server's: the server needs an update. */
    class ServerTooOld : SyncTransportException("The server is older than this app")

    /** The server needs a newer app (426 `upgradeRequired`): this app must be updated. */
    class UpgradeRequired : SyncTransportException("The server needs a newer version of Hiki")

    /** The server holds another workspace than the client's data (a reset or a different server). */
    class WorkspaceChanged(val serverWorkspaceId: String?) : SyncTransportException("The server's workspace changed")

    /** An unexpected answer (status, body or a cut-off stream); retried with backoff. */
    class Protocol(message: String, cause: Throwable? = null) : SyncTransportException(message, cause)

    /**
     * 401 `sessionRevoked` (A3, M8.4b): the session ended ([reason] a `SessionEndReasons` value: expired, revoked by the
     * user or an admin, password changed, disabled, possible theft; null if the server didn't say). Sync stops; local
     * work continues and syncs after signing in again. [endedAt] is epoch milliseconds; [endedByDevice] names the device
     * that signed this one out ("Firefox on Linux"), when it was the user's own.
     */
    class SessionEnded(val reason: String?, val endedAt: Long? = null, val endedByDevice: String? = null) :
        SyncTransportException("The session ended (${reason ?: "no reason given"})")

    /**
     * 404 `notFound` on a `/w/{id}/…` route (A21, A27): the workspace is gone for this account (deleted, removed, never
     * visible: all read the same). The app offers "Export my changes" and deletes the local database.
     */
    class WorkspaceNotFound(val workspaceId: String) : SyncTransportException("The workspace is no longer available")

    /**
     * 404 on the single-workspace paths (`/api/v1/operations`, `/api/v1/feed`): the server has no such sync (a hosted
     * server has only the workspace paths). Never retried as if offline: sync stops, local work stays on the device.
     */
    class SyncPathNotFound : SyncTransportException("The server has no sync for this data")

    /** 503 `busy`: the server's caps are reached; retried with backoff like [Network]. */
    class Busy : SyncTransportException("The server is busy")

    /**
     * 429 `rateLimited` (A35's DoS limits): this device went too fast. Nothing was applied; the next request of the
     * kind waits at least [retryAfter] (the server's `Retry-After`). Not a failure: no backoff, no offline state.
     */
    class RateLimited(val retryAfter: Duration) : SyncTransportException("Too many requests; retry in $retryAfter")

    /**
     * 413 `quotaExceeded`: the workspace is over its storage quota. The push applied nothing; the operations stay in
     * the outbox (safe on the device) until a server admin raises the quota. The feed goes on.
     */
    class QuotaExceeded : SyncTransportException("The workspace is over its storage quota")
}
