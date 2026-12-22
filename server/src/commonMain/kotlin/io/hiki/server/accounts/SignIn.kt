package io.hiki.server.accounts

import io.hiki.core.access.UserId
import kotlin.time.Instant

/** The outcome of a sign-in step (`POST /login`, `POST /login/2fa`). */
sealed interface SignInResult {
    /**
     * Both factors done: a new browser session (set its cookie, then go to [nextPath] or `/`). [recoveryCodesLeft] is set
     * when a recovery code was used: with 3 or fewer left the UI shows "2 recovery codes left" before continuing
     * (ui-login.md §2).
     */
    data class SignedIn(val session: NewSession, val user: User, val nextPath: String?, val recoveryCodesLeft: Int? = null) : SignInResult

    /**
     * The password was right and TOTP is enrolled: keep [challengeToken] (an HttpOnly cookie, 5 minutes) and ask for a
     * code at `/login/2fa`. [user] may be named on that page (the "who" chip: the password was right, so it reveals
     * nothing).
     */
    data class SecondFactorRequired(val challengeToken: String, val user: User, val nextPath: String?) : SignInResult

    /** See [AuthRefusal] for each case's meaning and status. */
    data class Failed(val refused: Refused) : SignInResult
}

/** The outcome of a password change (`POST /account/password`). */
sealed interface PasswordChangeResult {
    /** Changed; every other session of the user was signed out ([otherSessionsSignedOut] of them, A1). */
    data class Changed(val otherSessionsSignedOut: Int) : PasswordChangeResult

    /** By field: `current` ([AuthRefusal.WrongPassword]), `password`, `confirm`, or `form` (rate limit, busy). */
    data class Failed(val refusals: FieldRefusals, val retryAfter: kotlin.time.Duration? = null) : PasswordChangeResult
}

/**
 * Sign-in (A1, A2, A4, A7), re-authentication (A31) and password changes (A1).
 *
 * The password step is a small state machine on a `login_challenges` row: a right password with TOTP enrolled creates
 * a challenge (5 minutes, 5 attempts), and the session exists only after both factors. Passkeys, SSO or a required 2FA
 * enrolment later are transitions on that row, not new flows (A7).
 *
 * **Limits (A4):** every attempt first takes a token from the per-network bucket (10 a minute, 100 an hour; refused
 * with [AuthRefusal.RateLimited] and a wait). Then the per-account delay: from the 5th consecutive failure (wrong
 * passwords and wrong codes both count; only a full sign-in resets it), each attempt must wait 1, 2, 4 … 60 minutes;
 * attempts during the delay are refused like a wrong password without checking it.
 *
 * **No enumeration (A4):** unknown username, wrong password, no password set, and an account in its delay all answer
 * [AuthRefusal.WrongCredentials] after exactly one Argon2id ([PasswordHasher.burn] where there is nothing to check).
 *
 * **Independent of the delivery** (the user, 2026-11-16: an in-app sign-in screen is still open): nothing here knows
 * about HTML, cookies or browsers. The served pages call it with [SessionKind.Browser]; a native credential endpoint
 * (server, username, password in the app) would call the same two steps with [SessionKind.App] and hand out the
 * resulting session like `POST /api/v1/auth/app/token` does. Not built (decided: system browser with PKCE, A36).
 */
class SignInService internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val hasher get() = accounts.hasher

    /**
     * The known-device proof for [user] (security review 2026-11-28 O2): a browser that signed in to this account before
     * keeps it in a cookie and skips the account's delay, so one wrong attempt an hour from elsewhere no longer locks
     * the owner out. Bound to the password's change time: a new password makes every earlier proof worthless. The
     * per-network limits still apply.
     */
    fun knownDeviceProof(user: User): String {
        val payload = "${user.id.value}.${user.passwordChangedAt?.millis() ?: 0}"
        return user.id.value + "." + base64Url.encode(io.hiki.server.crypto.hmacSha256(accounts.keys.knownDevices, payload.encodeToByteArray()))
    }

    private fun isKnownDevice(proof: String?, user: User): Boolean {
        if (proof == null || proof.length > 200) return false
        return io.hiki.server.crypto.constantTimeEquals(knownDeviceProof(user).encodeToByteArray(), proof.encodeToByteArray())
    }

    /** Password facts read before the (slow) check, outside the transaction. */
    private class Candidate(val user: User, val passwordHash: String?, val failedLogins: Int, val nextAttemptAt: Instant?)

    private fun AccountsSql.candidate(normalizedUsername: String): Candidate? = queryOne(
        "SELECT $USER_COLUMNS, failed_logins, next_attempt_at FROM users WHERE username = ?", normalizedUsername,
    ) { row -> Candidate(readUser(row), null, row.long(USER_COLUMN_COUNT).toInt(), instantOrNull(row.longOrNull(USER_COLUMN_COUNT + 1))) }
        ?.let { found -> Candidate(found.user, passwordHashOf(found.user.id), found.failedLogins, found.nextAttemptAt) }

    private fun AccountsSql.candidate(userId: UserId): Candidate? =
        userById(userId)?.let { user -> candidate(user.username) }

    /**
     * `POST /login`: the password step. [nextPath] (a same-origin path, see [safeNextPath]) is carried through the second
     * step. [deviceName] names the browser session ("Firefox on Linux").
     */
    suspend fun signIn(
        username: String,
        password: String,
        client: ClientAddress,
        deviceName: String,
        nextPath: String?,
        sessionKind: SessionKind = SessionKind.Browser,
        knownDevice: String? = null,
    ): SignInResult {
        require(sessionKind != SessionKind.Link) { "link sessions don't sign in with a password" }
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return SignInResult.Failed(Refused(AuthRefusal.RateLimited, it)) }
        val next = safeNextPath(nextPath)
        val now = clock.now()
        try {
            val normalized = Usernames.normalize(username)
            val candidate = normalized?.let { name -> database.transaction { candidate(name) } }
            val checkable = candidate?.takeIf { it.passwordHash != null && it.user.status != UserStatus.Deleted }
            if (checkable == null) {
                hasher.burn(password)
                return wrongCredentials()
            }
            if (checkable.nextAttemptAt != null && now < checkable.nextAttemptAt && !isKnownDevice(knownDevice, checkable.user)) {
                hasher.burn(password)
                return wrongCredentials()
            }
            val verification = hasher.verify(password, checkable.passwordHash!!)
            if (!verification.matches) {
                database.transaction { recordFailure(checkable.user.id, now) }
                return wrongCredentials()
            }
            when (checkable.user.status) {
                UserStatus.Disabled -> return SignInResult.Failed(Refused(AuthRefusal.AccountDisabled))
                UserStatus.Pending -> return SignInResult.Failed(Refused(AuthRefusal.AccountPending))
                else -> Unit
            }
            val rehash = if (verification.needsRehash) hasher.hash(password) else null
            return database.transaction {
                if (rehash != null) {
                    execute("UPDATE credentials SET data = ? WHERE user_id = ? AND kind = ?", rehash, checkable.user.id.value, CredentialKind.PASSWORD)
                }
                if (hasTotp(checkable.user.id)) {
                    val token = newSecret()
                    execute(
                        "INSERT INTO login_challenges(id, user_id, state, attempts, expires_at, next_path, session_kind) VALUES (?, ?, ?, 0, ?, ?, ?)",
                        hashSecret(token), checkable.user.id.value, CHALLENGE_SECOND_FACTOR,
                        (now + AccountLimits.CHALLENGE_LIFETIME).millis(), next, sessionKind.name,
                    )
                    SignInResult.SecondFactorRequired(token, checkable.user, next)
                } else {
                    val session = with(accounts.sessions) { insertSession(sessionKind, checkable.user, deviceName, client, recentAuth = sessionKind == SessionKind.Browser) }
                    audit(Actor.Person(checkable.user.id, session.sessionId), "signIn", now, "user", checkable.user.id.value, client.coarse)
                    SignInResult.SignedIn(session, checkable.user, next)
                }
            }
        } catch (busy: HasherBusyException) {
            return SignInResult.Failed(Refused(AuthRefusal.Busy))
        }
    }

    private fun wrongCredentials() = SignInResult.Failed(Refused(AuthRefusal.WrongCredentials))

    /** The account a pending second step belongs to (the "who" chip on `/login/2fa`), or null if it ran out. */
    suspend fun challengeUser(challengeToken: String): User? {
        val now = clock.now().millis()
        return database.transaction {
            val userId = queryOne(
                "SELECT user_id FROM login_challenges WHERE id = ? AND expires_at > ? AND attempts < ?",
                hashSecret(challengeToken), now, AccountLimits.CHALLENGE_ATTEMPTS,
            ) { it.text(0) } ?: return@transaction null
            userById(UserId(userId))
        }
    }

    /**
     * `POST /login/2fa`: the second step, with a TOTP code or a recovery code in [code]. Wrong codes count against the
     * challenge (5, then [AuthRefusal.ChallengeExpired]: sign in again) and the account's delay.
     */
    suspend fun completeSecondFactor(challengeToken: String, code: String, client: ClientAddress, deviceName: String, knownDevice: String? = null): SignInResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return SignInResult.Failed(Refused(AuthRefusal.RateLimited, it)) }
        val now = clock.now()
        return database.transaction {
            val challengeId = hashSecret(challengeToken)
            val challenge = queryOne(
                "SELECT user_id, attempts, expires_at, next_path, session_kind FROM login_challenges WHERE id = ? AND state = ?",
                challengeId, CHALLENGE_SECOND_FACTOR,
            ) { row -> ChallengeRow(UserId(row.text(0)), row.long(1).toInt(), instantOf(row.long(2)), row.textOrNull(3), SessionKind.valueOf(row.text(4))) }
            if (challenge == null || now >= challenge.expiresAt || challenge.attempts >= AccountLimits.CHALLENGE_ATTEMPTS) {
                execute("DELETE FROM login_challenges WHERE id = ?", challengeId)
                return@transaction SignInResult.Failed(Refused(AuthRefusal.ChallengeExpired))
            }
            val candidate = candidate(challenge.userId)
            if (candidate == null || candidate.user.status != UserStatus.Active) {
                execute("DELETE FROM login_challenges WHERE id = ?", challengeId)
                return@transaction SignInResult.Failed(Refused(AuthRefusal.ChallengeExpired))
            }
            val delayed = candidate.nextAttemptAt != null && now < candidate.nextAttemptAt && !isKnownDevice(knownDevice, candidate.user)
            val match = if (delayed) SecondFactorMatch.None else with(accounts.twoFactor) { matchSecondFactor(candidate.user.id, code, now) }
            if (match == SecondFactorMatch.None) {
                if (!delayed) recordFailure(candidate.user.id, now)
                val attempts = challenge.attempts + 1
                if (attempts >= AccountLimits.CHALLENGE_ATTEMPTS) {
                    execute("DELETE FROM login_challenges WHERE id = ?", challengeId)
                    return@transaction SignInResult.Failed(Refused(AuthRefusal.ChallengeExpired))
                }
                execute("UPDATE login_challenges SET attempts = ? WHERE id = ?", attempts, challengeId)
                return@transaction SignInResult.Failed(Refused(AuthRefusal.WrongCode))
            }
            execute("DELETE FROM login_challenges WHERE id = ?", challengeId)
            val session = with(accounts.sessions) {
                insertSession(challenge.sessionKind, candidate.user, deviceName, client, recentAuth = challenge.sessionKind == SessionKind.Browser)
            }
            audit(Actor.Person(candidate.user.id, session.sessionId), "signIn", now, "user", candidate.user.id.value, client.coarse,
                mapOf("secondFactor" to if (match is SecondFactorMatch.Recovery) "recovery" else "totp"))
            SignInResult.SignedIn(session, candidate.user, challenge.nextPath, (match as? SecondFactorMatch.Recovery)?.left)
        }
    }

    private class ChallengeRow(val userId: UserId, val attempts: Int, val expiresAt: Instant, val nextPath: String?, val sessionKind: SessionKind)

    /** Counts a failed password or code and sets the account's delay from the 5th on (A4). */
    private fun AccountsSql.recordFailure(userId: UserId, now: Instant) {
        val failures = (queryOne("SELECT failed_logins FROM users WHERE id = ?", userId.value) { it.long(0) } ?: 0L).toInt() + 1
        val delay = AccountDelay.after(failures)
        execute("UPDATE users SET failed_logins = ?, next_attempt_at = ? WHERE id = ?", failures, delay?.let { (now + it).millis() }, userId.value)
    }

    /**
     * True if "Confirm it's you" must ask [userId] for an authenticator code: only an account with 2FA (ui-admin-merged.md
     * "Common rules"; [reauthenticate] checks the code only then, too).
     */
    suspend fun reauthAsksForCode(userId: UserId): Boolean = database.transaction { hasTotp(userId) }

    /**
     * `POST /reauth` (A31 (55)): the signed-in user enters their password, and a code if TOTP is enrolled; on success the
     * session's `recentAuthAt` is now, so dangerous actions don't ask again for 10 minutes. Null on success, else
     * [AuthRefusal.WrongPassword], [AuthRefusal.WrongCode], [AuthRefusal.RateLimited] (with wait) or [AuthRefusal.Busy].
     * Failures count toward the account's delay like sign-in failures.
     */
    suspend fun reauthenticate(authenticated: AuthenticatedSession, password: String, code: String?, client: ClientAddress): Refused? {
        val refused = checkPassword(authenticated.userId, password, client, code = code, requireCode = true)
        if (refused == null) accounts.sessions.markRecentAuth(authenticated.sessionId)
        return refused
    }

    /**
     * `POST /account/password` (A1): needs the current password; revokes every other session of the user (audit
     * `password.changed`) and counts as a fresh password entry for this one.
     */
    suspend fun changePassword(
        authenticated: AuthenticatedSession,
        currentPassword: String,
        newPassword: String,
        confirmation: String,
        client: ClientAddress,
    ): PasswordChangeResult {
        val problems = LinkedHashMap<String, AuthRefusal>()
        val minLength = accounts.admin.passwordMinLengthFor(authenticated.user)
        PasswordPolicy.check(newPassword, authenticated.user.username, minLength)?.let { problems["password"] = it }
        if (newPassword != confirmation) problems["confirm"] = AuthRefusal.PasswordsDiffer
        val refused = checkPassword(authenticated.userId, currentPassword, client, code = null, requireCode = false)
        if (refused != null) {
            val field = if (refused.refusal == AuthRefusal.WrongPassword) "current" else "form"
            return PasswordChangeResult.Failed(FieldRefusals.of(mapOf(field to refused.refusal) + problems, minLength), refused.retryAfter)
        }
        if (problems.isNotEmpty()) return PasswordChangeResult.Failed(FieldRefusals.of(problems, minLength))
        val phc = try {
            hasher.hash(newPassword)
        } catch (busy: HasherBusyException) {
            return PasswordChangeResult.Failed(FieldRefusals(mapOf("form" to AuthRefusal.Busy)))
        }
        val now = clock.now()
        val revoked = database.transaction {
            setPassword(authenticated.userId, phc, now)
            audit(Actor.Person(authenticated.userId, authenticated.sessionId), "password.changed", now, "user", authenticated.userId.value, client.coarse)
            val ended = with(accounts.sessions) {
                revokeAllInTransaction(
                    authenticated.userId, SessionEndReason.PasswordChanged, Actor.Person(authenticated.userId, authenticated.sessionId),
                    exceptSessionId = authenticated.sessionId, bySessionId = authenticated.sessionId, now = now,
                )
            }
            // Security review 2026-11-28 O3: OAuth connections end with the old password too (made again by consenting);
            // agent keys stay (decided by default: an owner rotates them on the Agents page).
            with(accounts.oauth) { revokeConnectionsOfOwner(authenticated.userId, Actor.Person(authenticated.userId, authenticated.sessionId), now) }
            ended
        }
        accounts.sessions.evict(revoked.toSet())
        accounts.sessions.markRecentAuth(authenticated.sessionId)
        return PasswordChangeResult.Changed(revoked.size)
    }

    /** The password (and, with [requireCode] and TOTP enrolled, a code) of a signed-in user; null if right. */
    private suspend fun checkPassword(userId: UserId, password: String, client: ClientAddress, code: String?, requireCode: Boolean): Refused? {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return Refused(AuthRefusal.RateLimited, it) }
        val now = clock.now()
        try {
            val candidate = database.transaction { candidate(userId) }
            val passwordHash = candidate?.passwordHash
            if (candidate == null || passwordHash == null || (candidate.nextAttemptAt != null && now < candidate.nextAttemptAt)) {
                hasher.burn(password)
                return Refused(AuthRefusal.WrongPassword)
            }
            if (!hasher.verify(password, passwordHash).matches) {
                database.transaction { recordFailure(userId, now) }
                return Refused(AuthRefusal.WrongPassword)
            }
            return database.transaction {
                if (requireCode && hasTotp(userId)) {
                    val match = with(accounts.twoFactor) { matchSecondFactor(userId, code.orEmpty(), now) }
                    if (match == SecondFactorMatch.None) {
                        recordFailure(userId, now)
                        return@transaction Refused(AuthRefusal.WrongCode)
                    }
                }
                execute("UPDATE users SET failed_logins = 0, next_attempt_at = NULL WHERE id = ?", userId.value)
                null
            }
        } catch (busy: HasherBusyException) {
            return Refused(AuthRefusal.Busy)
        }
    }

    companion object {
        private const val CHALLENGE_SECOND_FACTOR = "secondFactor"

        /**
         * [path] if it is a same-origin path to continue to after sign-in (`/…`, not `//…`, no backslash, no control
         * characters, at most 2,000 characters), else null: never an open redirect.
         */
        fun safeNextPath(path: String?): String? {
            if (path.isNullOrEmpty() || path.length > 2_000) return null
            if (!path.startsWith("/") || path.startsWith("//") || '\\' in path) return null
            if (path.any { it.isISOControl() || it == ' ' }) return null
            return path
        }
    }
}
