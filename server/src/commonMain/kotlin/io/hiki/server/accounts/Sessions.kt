package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.model.newUuidV7
import io.hiki.core.sql.SqlRow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Instant

/** A session row (A3), without its secret (only the hash is stored, and not exposed here). */
data class SessionRecord(
    val id: String,
    val kind: SessionKind,
    val userId: UserId?,
    val linkId: String?,
    val deviceName: String,
    val createdAt: Instant,
    val lastSeenAt: Instant,
    val lastSeenIp: String?,
    val expiresAt: Instant,
    val idleExpiresAt: Instant,
    /** The last password (+ code) entry: sign-in or `/reauth` (A31's 10-minute window). */
    val recentAuthAt: Instant?,
    val rotatedAt: Instant?,
    /** The synchronizer token every HTML form of this session carries (A31, A35). */
    val csrfToken: String,
)

/** A valid session and its (active) user. */
data class AuthenticatedSession(val session: SessionRecord, val user: User) {
    val sessionId: String get() = session.id
    val userId: UserId get() = user.id
}

/** A session just created or rotated: [secret] goes to the client once (cookie or bearer) and is never stored. */
data class NewSession(
    val sessionId: String,
    val secret: String,
    val kind: SessionKind,
    val csrfToken: String,
    val expiresAt: Instant,
    val idleExpiresAt: Instant,
    /** App sessions: rotate after this (A3: every 7 days through `POST /api/v1/session/rotate`). */
    val rotateAfter: Instant?,
    /** M9.7: a session of the admin account; its secret goes only into the `/admin`-scoped admin cookie. */
    val adminAccount: Boolean = false,
)

/**
 * Why a session ended, as the 401 `sessionRevoked` body names it (ui-login.md question 8, proposed, behind
 * [SessionService.explainEndedSessions]). [code] is the wire value; the app turns it into "This device was signed out…".
 */
enum class SessionEndReason(val code: String) {
    /** Idle or absolute lifetime ran out (A3). */
    Expired("expired"),

    /** The user signed it out (`POST /logout`, this device) or from another of their devices (the account page, the app). */
    RevokedByUser("revokedByUser"),

    /** A server admin signed it out (`/admin/sessions`, A31). */
    RevokedByAdmin("revokedByAdmin"),

    /** The password was changed or reset (A1, A6). */
    PasswordChanged("passwordChanged"),

    /** The account was disabled or deleted, or its 2FA reset (A31). */
    Disabled("disabled"),

    /** A rotated-away app token was presented after its grace period (A3: "possible theft"); sign in again. */
    PossibleTheft("possibleTheft"),
}

/** What a presented session secret turned out to be. */
sealed interface SessionLookup {
    data class Valid(val authenticated: AuthenticatedSession) : SessionLookup

    /**
     * The secret belonged to a session that has ended. [endedByDevice] names the session that revoked it (its device
     * name), only for [SessionEndReason.RevokedByUser] from another of the user's own sessions.
     */
    data class Ended(
        val reason: SessionEndReason,
        val endedAt: Instant?,
        val endedByDevice: String?,
        /** Set when this lookup itself ended the session (theft detection), so its cache entries are dropped. */
        internal val endedNow: String? = null,
        /** False when [SessionService.explainEndedSessions] is off: the 401 then carries the bare code only. */
        val explained: Boolean = true,
    ) : SessionLookup

    /** Unknown secret (never existed, or so long ago that the row is gone), or the wrong kind for how it was sent. */
    data object Unknown : SessionLookup
}

/**
 * Sessions in `accounts.db` (A3): browser sessions (cookie `__Host-hiki_session`), app sessions (bearer, rotated with
 * reuse detection), link sessions later (M8.5). Secrets are 32 random bytes; only their SHA-256 is stored.
 *
 * **Lookup cost:** validated sessions are cached for [AccountLimits.SESSION_CACHE_TTL] (at most
 * [AccountLimits.SESSION_CACHE_SIZE]); revocations in this process evict at once, revocations by the CLI (another
 * process) take effect within the TTL. `last_seen_at` (and the idle expiry) is written at most once a TTL per session.
 */
class SessionService internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock

    /**
     * **Switch (ui-login.md question 8, proposed, not yet approved):** when true, a 401 `sessionRevoked` names a coarse
     * [SessionEndReason] and, for a revocation from another of the user's devices, that device's name. Only the
     * session's own holder ever sees it. False: the bare `sessionRevoked` code.
     */
    var explainEndedSessions: Boolean = true

    private class Cached(val authenticated: AuthenticatedSession, val cachedAt: Instant)

    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<String, Cached>()
    private val revokedSessions = MutableSharedFlow<String>(extraBufferCapacity = 256)

    /**
     * Session ids as they are revoked in this process. **Seam for the multiplexed socket (M8.4b, A27):** the socket
     * registry, keyed by session id, closes that session's sockets at once. Until then a revoked session's open socket
     * stays open but every request it would trigger answers 401.
     */
    val revocations: SharedFlow<String> = revokedSessions.asSharedFlow()

    /** Creates a session for [user] in the caller's transaction (sign-in, setup, invites, the app token exchange). */
    internal fun AccountsSql.insertSession(
        kind: SessionKind,
        user: User,
        deviceName: String,
        client: ClientAddress,
        recentAuth: Boolean,
    ): NewSession {
        // M9.7: the admin account signs in only to /admin, in a browser; never an app or link session.
        require(kind == SessionKind.Browser || !user.isAdminAccount) { "the admin account has browser sessions only" }
        val now = clock.now()
        val secret = newSecret()
        val csrfToken = newSecret()
        val (expiresAt, idleExpiresAt) = lifetimes(kind, user.serverRole, now)
        val sessionId = newUuidV7()
        execute(
            """INSERT INTO sessions(id, secret_hash, kind, user_id, device_name, created_at, last_seen_at, last_seen_ip,
               expires_at, idle_expires_at, recent_auth_at, csrf_token) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            sessionId, hashSecret(secret), kind.name, user.id.value, deviceName, now.millis(), now.millis(), client.coarse,
            expiresAt.millis(), idleExpiresAt.millis(), if (recentAuth) now.millis() else null, csrfToken,
        )
        execute("UPDATE users SET last_login_at = ?, failed_logins = 0, next_attempt_at = NULL WHERE id = ?", now.millis(), user.id.value)
        val rotateAfter = if (kind == SessionKind.App) now + AccountLimits.APP_ROTATE_AFTER else null
        return NewSession(sessionId, secret, kind, csrfToken, expiresAt, idleExpiresAt, rotateAfter, adminAccount = user.isAdminAccount)
    }

    private fun lifetimes(kind: SessionKind, role: ServerRole, now: Instant): Pair<Instant, Instant> = when (kind) {
        SessionKind.App -> (now + AccountLimits.NO_END) to (now + AccountLimits.APP_IDLE)
        else -> (now + AccountLimits.BROWSER_ABSOLUTE) to (now + idleLifetime(kind, role))
    }

    private fun idleLifetime(kind: SessionKind, role: ServerRole): Duration = when {
        kind == SessionKind.App -> AccountLimits.APP_IDLE
        role == ServerRole.Admin -> AccountLimits.ADMIN_BROWSER_IDLE
        else -> AccountLimits.BROWSER_IDLE
    }

    /**
     * Resolves a presented [secret] of [kind] (cookie: [SessionKind.Browser]; bearer: [SessionKind.App]; a secret of the
     * other kind is [SessionLookup.Unknown]). Refreshes `last_seen_at` and the idle expiry at most once a minute.
     *
     * **Rotation and theft (A3):** an app secret rotated away less than 60 s ago still works (a rotate response lost in
     * flight); presented later, it **revokes the whole session** ([SessionEndReason.PossibleTheft], audit event
     * `session.possibleTheft`): either the client or a thief holds a newer secret, and the server can't tell which.
     */
    suspend fun authenticate(secret: String, kind: SessionKind, client: ClientAddress): SessionLookup {
        if (secret.isEmpty() || secret.length > 128) return SessionLookup.Unknown
        val secretHash = hashSecret(secret)
        val now = clock.now()
        cacheMutex.withLock {
            val cached = cache[secretHash]
            if (cached != null) {
                val session = cached.authenticated.session
                val fresh = now - cached.cachedAt < AccountLimits.SESSION_CACHE_TTL
                if (fresh && session.kind == kind && now < session.expiresAt && now < session.idleExpiresAt) {
                    // Re-insert: the map's iteration order is the eviction order (least recently used first).
                    cache.remove(secretHash)
                    cache[secretHash] = cached
                    return SessionLookup.Valid(cached.authenticated)
                }
                cache.remove(secretHash)
            }
        }
        val (lookup, cacheable) = database.transaction { lookUp(secretHash, kind, client, now) }
        if (lookup is SessionLookup.Ended && lookup.endedNow != null) evict(setOf(lookup.endedNow))
        // A secret in its rotation grace is not cached: the grace must end on time, and reuse must be detected.
        if (lookup is SessionLookup.Valid && cacheable) {
            cacheMutex.withLock {
                cache[secretHash] = Cached(lookup.authenticated, now)
                while (cache.size > AccountLimits.SESSION_CACHE_SIZE) cache.remove(cache.keys.first())
            }
        }
        return lookup
    }

    private fun AccountsSql.lookUp(secretHash: String, kind: SessionKind, client: ClientAddress, now: Instant): Pair<SessionLookup, Boolean> {
        val record = sessionWhere("secret_hash = ?", secretHash)
        if (record != null) return validate(record, kind, client, now) to true
        val retired = queryOne("SELECT session_id, valid_until FROM retired_session_secrets WHERE secret_hash = ?", secretHash) {
            it.text(0) to it.long(1)
        } ?: return SessionLookup.Unknown to false
        val (sessionId, validUntil) = retired
        val owner = sessionWhere("id = ?", sessionId) ?: return SessionLookup.Unknown to false
        if (now.millis() > validUntil && owner.revokedAt == null) {
            revokeInTransaction(sessionId, SessionEndReason.PossibleTheft, Actor.System, byDeviceSession = null, now)
            audit(Actor.System, "session.possibleTheft", now, "session", sessionId, client.coarse)
            return ended(SessionEndReason.PossibleTheft, now, null).copy(endedNow = sessionId) to false
        }
        return validate(owner, kind, client, now) to false
    }

    private fun AccountsSql.validate(record: Row, kind: SessionKind, client: ClientAddress, now: Instant): SessionLookup {
        if (record.kind != kind) return SessionLookup.Unknown
        if (record.revokedAt != null) return ended(record.revokedReason ?: SessionEndReason.RevokedByUser, record.revokedAt, record.revokedBySession)
        val session = record.session
        if (now >= session.expiresAt || now >= session.idleExpiresAt) {
            return ended(SessionEndReason.Expired, minOf(session.expiresAt, session.idleExpiresAt), null)
        }
        val user = session.userId?.let { userById(it) } ?: return SessionLookup.Unknown
        if (user.status != UserStatus.Active) return ended(SessionEndReason.Disabled, null, null)
        if (now - session.lastSeenAt < AccountLimits.SESSION_CACHE_TTL) return SessionLookup.Valid(AuthenticatedSession(session, user))
        val idle = minOf(now + idleLifetime(session.kind, user.serverRole), session.expiresAt)
        execute(
            "UPDATE sessions SET last_seen_at = ?, last_seen_ip = ?, idle_expires_at = ? WHERE id = ?",
            now.millis(), client.coarse, idle.millis(), session.id,
        )
        return SessionLookup.Valid(AuthenticatedSession(session.copy(lastSeenAt = now, lastSeenIp = client.coarse, idleExpiresAt = idle), user))
    }

    private fun AccountsSql.ended(reason: SessionEndReason, at: Instant?, bySession: String?): SessionLookup.Ended {
        if (!explainEndedSessions) return SessionLookup.Ended(reason, null, null, explained = false)
        val device = if (reason == SessionEndReason.RevokedByUser && bySession != null) {
            queryOne("SELECT device_name FROM sessions WHERE id = ?", bySession) { it.text(0) }
        } else {
            null
        }
        return SessionLookup.Ended(reason, at, device)
    }

    private class Row(val session: SessionRecord, val revokedAt: Instant?, val revokedReason: SessionEndReason?, val revokedBySession: String?) {
        val kind get() = session.kind
    }

    private fun AccountsSql.sessionWhere(condition: String, argument: String): Row? = queryOne(
        """SELECT id, kind, user_id, link_id, device_name, created_at, last_seen_at, last_seen_ip, expires_at,
           idle_expires_at, recent_auth_at, rotated_at, csrf_token, revoked_at, revoked_reason, revoked_by_session
           FROM sessions WHERE $condition""",
        argument,
    ) { row -> Row(readSession(row), instantOrNull(row.longOrNull(13)), row.textOrNull(14)?.let(::reasonOf), row.textOrNull(15)) }

    private fun reasonOf(code: String): SessionEndReason = SessionEndReason.entries.firstOrNull { it.code == code } ?: SessionEndReason.RevokedByUser

    private fun readSession(row: SqlRow) = SessionRecord(
        id = row.text(0),
        kind = SessionKind.valueOf(row.text(1)),
        userId = row.textOrNull(2)?.let(::UserId),
        linkId = row.textOrNull(3),
        deviceName = row.text(4),
        createdAt = instantOf(row.long(5)),
        lastSeenAt = instantOf(row.long(6)),
        lastSeenIp = row.textOrNull(7),
        expiresAt = instantOf(row.long(8)),
        idleExpiresAt = instantOf(row.long(9)),
        recentAuthAt = instantOrNull(row.longOrNull(10)),
        rotatedAt = instantOrNull(row.longOrNull(11)),
        csrfToken = row.text(12),
    )

    /**
     * `POST /api/v1/session/rotate` (A3): gives an app session a new secret. The old one keeps working for
     * [AccountLimits.ROTATION_GRACE] (60 s); presented after that it revokes the session (see [authenticate]).
     */
    suspend fun rotate(current: AuthenticatedSession): NewSession {
        require(current.session.kind == SessionKind.App) { "only app sessions rotate" }
        val now = clock.now()
        val secret = newSecret()
        val oldHash = database.transaction {
            val oldHash = queryOne("SELECT secret_hash FROM sessions WHERE id = ?", current.sessionId) { it.text(0) }
                ?: error("session ${current.sessionId} vanished")
            execute("UPDATE sessions SET secret_hash = ?, rotated_at = ? WHERE id = ?", hashSecret(secret), now.millis(), current.sessionId)
            execute(
                "INSERT OR REPLACE INTO retired_session_secrets(secret_hash, session_id, valid_until) VALUES (?, ?, ?)",
                oldHash, current.sessionId, (now + AccountLimits.ROTATION_GRACE).millis(),
            )
            oldHash
        }
        cacheMutex.withLock { cache.remove(oldHash) }
        val session = current.session
        return NewSession(session.id, secret, session.kind, session.csrfToken, session.expiresAt, session.idleExpiresAt, now + AccountLimits.APP_ROTATE_AFTER)
    }

    /**
     * Ends [sessionId] (A3): sign-out, "Sign out" on another device, an admin's revoke. [bySessionId] is the session
     * that asked (its device is named to the revoked one, ui-login.md question 8). Idempotent.
     */
    suspend fun revoke(sessionId: String, reason: SessionEndReason, actor: Actor, bySessionId: String? = null) {
        val now = clock.now()
        database.transaction {
            if (revokeInTransaction(sessionId, reason, actor, bySessionId, now)) {
                audit(actor, "session.revoked", now, "session", sessionId, detail = mapOf("reason" to reason.code))
            }
        }
        evict(setOf(sessionId))
    }

    /** Ends every live session of [userId] except [exceptSessionId] (password change, reset, disable, "everywhere else"). */
    suspend fun revokeAllOf(userId: UserId, reason: SessionEndReason, actor: Actor, exceptSessionId: String? = null, bySessionId: String? = null): Int {
        val now = clock.now()
        val revoked = database.transaction { revokeAllInTransaction(userId, reason, actor, exceptSessionId, bySessionId, now) }
        evict(revoked.toSet())
        return revoked.size
    }

    internal fun AccountsSql.revokeAllInTransaction(
        userId: UserId,
        reason: SessionEndReason,
        actor: Actor,
        exceptSessionId: String?,
        bySessionId: String?,
        now: Instant,
    ): List<String> {
        val ids = query("SELECT id FROM sessions WHERE user_id = ? AND revoked_at IS NULL", userId.value) { it.text(0) }
            .filter { it != exceptSessionId }
        for (id in ids) revokeInTransaction(id, reason, actor, bySessionId, now)
        if (ids.isNotEmpty()) {
            audit(actor, "session.revokedAll", now, "user", userId.value, detail = mapOf("reason" to reason.code, "count" to ids.size.toString()))
        }
        return ids
    }

    /** True if it was live. The caller audits and, after the transaction, calls [evict]. */
    internal fun AccountsSql.revokeInTransaction(sessionId: String, reason: SessionEndReason, actor: Actor, byDeviceSession: String?, now: Instant): Boolean =
        update(
            "UPDATE sessions SET revoked_at = ?, revoked_reason = ?, revoked_by_session = ? WHERE id = ? AND revoked_at IS NULL",
            now.millis(), reason.code, byDeviceSession, sessionId,
        ) > 0

    /** Drops [sessionIds] from the cache and announces them on [revocations]. */
    internal suspend fun evict(sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        cacheMutex.withLock { cache.entries.removeAll { it.value.authenticated.session.id in sessionIds } }
        sessionIds.forEach { revokedSessions.tryEmit(it) }
    }

    /** Drops every cached session of [userId] (role or status changed: the next request reads them fresh). */
    internal suspend fun evictUser(userId: UserId) {
        cacheMutex.withLock { cache.entries.removeAll { it.value.authenticated.user.id == userId } }
    }

    /** Records a password (+ code) entry now: opens A31's 10-minute window for dangerous actions. */
    suspend fun markRecentAuth(sessionId: String) {
        val now = clock.now()
        database.transaction { execute("UPDATE sessions SET recent_auth_at = ? WHERE id = ?", now.millis(), sessionId) }
        cacheMutex.withLock { cache.entries.removeAll { it.value.authenticated.session.id == sessionId } }
    }

    /** True if [session] entered its password within [AccountLimits.RECENT_AUTH] (A31). */
    /** Forgets every cached lookup (a whole-server restore replaced `accounts.db`, A33). */
    internal suspend fun evictAll() = cacheMutex.withLock { cache.clear() }

    fun hasRecentAuth(session: AuthenticatedSession): Boolean {
        val recent = session.session.recentAuthAt ?: return false
        return clock.now() - recent <= AccountLimits.RECENT_AUTH
    }

    /** The account page's and the app's device list ("Where you're signed in", "Your devices"): live sessions, newest activity first. */
    suspend fun listFor(userId: UserId, currentSessionId: String?): List<SessionSummary> {
        val now = clock.now().millis()
        return database.transaction {
            query(
                """SELECT id, kind, device_name, created_at, last_seen_at, last_seen_ip FROM sessions
                   WHERE user_id = ? AND revoked_at IS NULL AND expires_at > ? AND idle_expires_at > ? ORDER BY last_seen_at DESC""",
                userId.value, now, now,
            ) { row ->
                SessionSummary(
                    sessionId = row.text(0), kind = SessionKind.valueOf(row.text(1)), deviceName = row.text(2),
                    createdAt = row.long(3), lastSeenAt = row.long(4), ipPrefix = row.textOrNull(5),
                    current = row.text(0) == currentSessionId,
                )
            }
        }
    }

    /**
     * Whether [sessionId] of [userId] is valid **now**: not revoked, not expired (absolute or idle), its user active.
     * Read from the database every time, never cached: the live socket's check before each message it acts on (RTC
     * §6), so a revocation by this process, by the CLI (another process), a password change or 2FA reset (which revoke
     * sessions), a disabled user and expiry all count from the next message on, with no window. One primary-key row.
     */
    suspend fun isCurrentlyValid(userId: UserId, sessionId: String): Boolean {
        val now = clock.now().millis()
        val status = database.transaction {
            queryOne(
                """SELECT u.status FROM sessions s JOIN users u ON u.id = s.user_id
                   WHERE s.id = ? AND s.user_id = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.idle_expires_at > ?""",
                sessionId, userId.value, now, now,
            ) { it.text(0) }
        }
        return status == UserStatus.Active.name
    }

    /** One of [userId]'s live sessions, or null (a foreign or ended id reads as not found, A4). */
    suspend fun liveSessionOf(userId: UserId, sessionId: String): SessionSummary? = listFor(userId, null).firstOrNull { it.sessionId == sessionId }
}
