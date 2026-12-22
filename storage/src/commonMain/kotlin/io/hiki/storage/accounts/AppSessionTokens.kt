package io.hiki.storage.accounts

import io.hiki.core.accounts.RotateResponse
import io.hiki.core.accounts.SessionEndedBody
import io.hiki.storage.BearerTokenSource
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * An app session as the device keeps it (A3, A36): the bearer [token] and when to rotate it. Stored only through an
 * [AppSessionPersistence] (the OS keystore where there is one, else a `0600` file). [toString] never shows the token.
 */
@Serializable
data class AppSessionRecord(
    val token: String,
    val sessionId: String,
    /** Epoch milliseconds: rotate at the first request after this. */
    val rotateAfter: Long,
    /** Epoch milliseconds: the session idles out then (pushed forward by use). */
    val idleExpiresAt: Long,
    val userId: String,
    val username: String,
) {
    override fun toString(): String = "AppSessionRecord(sessionId=$sessionId, user=$username, rotateAfter=$rotateAfter)"
}

/** Where an [AppSessionRecord] is kept for one server. Implementations never log the token. */
interface AppSessionPersistence {
    /** Replaces the stored record; must be durable when it returns (the token is used only afterwards). */
    suspend fun save(record: AppSessionRecord)

    /** Deletes the stored record (signed out, session ended). */
    suspend fun clear()
}

/** Why a session ended, from 401 `sessionRevoked` ([SessionEndedBody]) or the socket's `{"session":"revoked"}`. */
data class SessionEnd(val reason: String?, val endedAt: Long? = null, val endedByDevice: String? = null) {
    companion object {
        fun of(body: SessionEndedBody): SessionEnd = SessionEnd(body.reason, body.endedAt, body.endedByDevice)
    }
}

/** The app session's state for one server; never carries the token. */
sealed interface AppSessionState {
    data class SignedIn(val sessionId: String, val userId: String, val username: String, val rotateAfter: Long, val idleExpiresAt: Long) :
        AppSessionState

    /** No session: [ended] says why it ended (null: never signed in, or signed out on this device). */
    data class SignedOut(val ended: SessionEnd?) : AppSessionState
}

/**
 * The bearer token of one hosted server's app session, with **rotation and reuse detection** (A3, M8.4b):
 *
 * - [currentToken] rotates when `rotateAfter` has passed (`POST /api/v1/session/rotate`), **persists the new token
 *   before returning it**, and never hands out the rotated-away token again. One lock: concurrent requests during a
 *   rotation wait for it and all get the new token (requests already in flight with the old one finish inside the
 *   server's 60 s grace).
 * - A lost rotate response (network error) keeps the old token and retries the rotation after [rotationRetryDelay]
 *   (15 s, well inside the 60 s grace in which the server still accepts the old token and rotates again).
 * - Any 401 `sessionRevoked` ([onUnauthorized], or the socket's revocation through [sessionEnded]) ends the session:
 *   the stored token is deleted and [state] becomes [AppSessionState.SignedOut] with the reason (`possibleTheft` when
 *   the server saw a rotated-away token presented after its grace).
 */
class AppSessionTokens(
    private val rotate: suspend (token: String) -> AccountApiResult<RotateResponse>,
    private val persistence: AppSessionPersistence,
    initial: AppSessionRecord?,
    private val clock: Clock = Clock.System,
    private val rotationRetryDelay: Duration = 15.seconds,
    /** A save that failed (the new token is still used in memory, since the old one dies after the grace). */
    private val onPersistFailure: (Throwable) -> Unit = { println("Hiki: could not store the rotated session token: ${it::class.simpleName}") },
) : BearerTokenSource {
    private val mutex = Mutex()
    private var record: AppSessionRecord? = initial
    private var nextRotationAttempt: Instant? = null
    private val mutableState = MutableStateFlow(stateOf(initial, ended = null))

    /** Signed in (with the session's public fields) or signed out with the reason. */
    val state: StateFlow<AppSessionState> = mutableState.asStateFlow()

    override suspend fun currentToken(): String = mutex.withLock {
        val current = record ?: throw ended()
        val now = clock.now()
        val retryAt = nextRotationAttempt
        if (now.toEpochMilliseconds() >= current.rotateAfter && (retryAt == null || now >= retryAt)) rotateLocked(current, now)
        record?.token ?: throw ended()
    }

    override suspend fun onUnauthorized(token: String, ended: SessionEndedBody?) {
        mutex.withLock {
            val current = record ?: return
            // A bare 401 for a token that isn't the current one says nothing about the current session.
            if (ended == null && token != current.token) return
            endLocked(SessionEnd.of(ended ?: SessionEndedBody(reason = null)))
        }
    }

    /** The socket said `{"session":"revoked"}` (the reason comes with the next request's 401; unknown until then). */
    suspend fun sessionEnded(end: SessionEnd) = mutex.withLock {
        if (record != null) endLocked(end)
    }

    /** A new session from the sign-in (or signing in again): stored first, then used. */
    suspend fun signIn(newRecord: AppSessionRecord) = mutex.withLock {
        persistence.save(newRecord)
        record = newRecord
        nextRotationAttempt = null
        mutableState.value = stateOf(newRecord, ended = null)
    }

    /** Signed out on this device (after `POST /session/logout`, or when the server can't be reached): the token is deleted. */
    suspend fun signOutLocally() = mutex.withLock {
        persistence.clear()
        record = null
        mutableState.value = AppSessionState.SignedOut(ended = null)
    }

    /** The current token without rotating, for `logout` (null when signed out). Never logged. */
    suspend fun tokenForLogout(): String? = mutex.withLock { record?.token }

    private suspend fun rotateLocked(current: AppSessionRecord, now: Instant) {
        val result = try {
            rotate(current.token)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            AccountApiResult.Unreachable(failure.message ?: "rotate failed")
        }
        when (result) {
            is AccountApiResult.Success -> {
                val rotated = current.copy(token = result.value.token, rotateAfter = result.value.rotateAfter, idleExpiresAt = result.value.idleExpiresAt)
                try {
                    persistence.save(rotated)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    onPersistFailure(failure)
                }
                record = rotated
                nextRotationAttempt = null
                mutableState.value = stateOf(rotated, ended = null)
            }
            is AccountApiResult.SessionEnded -> endLocked(SessionEnd.of(result.body))
            // `notPossible` (not an app session) or a server problem: keep the token, try again later.
            is AccountApiResult.Refused, is AccountApiResult.Unreachable -> nextRotationAttempt = now + rotationRetryDelay
        }
    }

    private suspend fun endLocked(end: SessionEnd) {
        try {
            persistence.clear()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            // The token is dead on the server anyway.
        }
        record = null
        mutableState.value = AppSessionState.SignedOut(end)
    }

    private fun ended(): SyncTransportException.SessionEnded {
        val end = (mutableState.value as? AppSessionState.SignedOut)?.ended
        return SyncTransportException.SessionEnded(end?.reason, end?.endedAt, end?.endedByDevice)
    }

    private fun stateOf(current: AppSessionRecord?, ended: SessionEnd?): AppSessionState = if (current == null) {
        AppSessionState.SignedOut(ended)
    } else {
        AppSessionState.SignedIn(current.sessionId, current.userId, current.username, current.rotateAfter, current.idleExpiresAt)
    }
}
