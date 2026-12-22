package io.hiki.server.accounts

import io.hiki.core.notifications.NotificationKeys
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.notifications.accountEvent
import io.hiki.core.access.UserId
import io.hiki.core.model.newUuidV7
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.sha256
import io.ktor.http.encodeURLParameter
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A validated `/login/app` request (A36): the app's PKCE [challenge] (`S256` of its verifier), where the code goes
 * ([redirect]), the device's name, the app's opaque [state] (echoed back), and an optional username to prefill.
 */
data class AppRequest(
    val id: String,
    val challenge: String,
    val redirect: String,
    val deviceName: String,
    val state: String?,
    val loginHint: String?,
    val createdAt: Instant,
    val expiresAt: Instant,
) {
    /** The kind of callback, for the confirm page's wording ("Hiki for Linux", Android). */
    val callbackKind: AppCallbackKind get() = AppSignInService.callbackKindOf(redirect)
}

enum class AppCallbackKind {
    /** RFC 8252 loopback on the desktop: `http://127.0.0.1:<port>/callback` (or `[::1]`). */
    Loopback,

    /** Android App Link `https://<host>/app-callback`. */
    AppLink,

    /** Android custom scheme `io.hiki:/callback` where the host can't serve `assetlinks.json` (G13). */
    CustomScheme,
}

/** `GET /login/app` with parameters. */
sealed interface AppRequestOpening {
    /** Continue with [request] (its id goes into `/login/app?request=…` across the sign-in). */
    data class Opened(val request: AppRequest) : AppRequestOpening

    /** "This sign-in request isn't valid." No detail (bad challenge, redirect not allowed, device name, state). */
    data object Invalid : AppRequestOpening

    data class Failed(val refused: Refused) : AppRequestOpening
}

/** What the browser does after Approve or Cancel. */
sealed interface AppRedirect {
    /** 303 to [url] (the callback with `code` and `state`, or `error=access_denied`). */
    data class To(val url: String) : AppRedirect

    /** The request is older than 10 minutes or already used: "Requests last 10 minutes. Start again in the Hiki app." */
    data object Expired : AppRedirect
}

/** `POST /api/v1/auth/app/token`. */
sealed interface AppTokenResult {
    data class Issued(val session: NewSession, val user: User) : AppTokenResult

    /** [AuthRefusal.InvalidGrant] for anything wrong with code, verifier or redirect; or [AuthRefusal.RateLimited]. */
    data class Failed(val refused: Refused) : AppTokenResult
}

/**
 * App sign-in through the system browser with PKCE (A36, decided; RFC 7636, RFC 8252):
 *
 * 1. The app opens `/login/app?challenge=<S256(verifier)>&redirect=<callback>&device=<name>[&state=…][&login_hint=…]`.
 *    [open] validates it and stores it for 10 minutes; the page continues at `/login/app?request=<id>`, through `/login`
 *    and `/login/2fa` if the browser isn't signed in.
 * 2. Signed in, the page asks "Sign in to Hiki on <device>?"; [approve] issues a one-time code (60 s) bound to the user,
 *    the challenge, the device and the redirect, and the browser is sent to `<redirect>?code=…&state=…`; [cancel] sends
 *    `error=access_denied`.
 * 3. The app posts code, verifier and redirect to `/api/v1/auth/app/token`; [exchange] checks `S256(verifier)` against the
 *    challenge and returns an app session (bearer, A3). A code is deleted on its first exchange attempt, right or wrong.
 *
 * Only three callbacks are accepted ([callbackKindOf]): the loopback, the App Link on this server's origin, and
 * `io.hiki:/callback`. An attacker can send someone the `/login/app` URL, but the code only ever goes to the user's own
 * device; the confirm page says "Approve only if you just started signing in from the Hiki app".
 */
class AppSignInService internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock

    /** Validates and stores a request (`GET /login/app?challenge=…`). Rate-limited per network (A4). */
    suspend fun open(challenge: String?, redirect: String?, device: String?, state: String?, loginHint: String?, client: ClientAddress): AppRequestOpening {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return AppRequestOpening.Failed(Refused(AuthRefusal.RateLimited, it)) }
        if (challenge == null || !isS256Challenge(challenge)) return AppRequestOpening.Invalid
        if (redirect == null || callbackKindOrNull(redirect) == null) return AppRequestOpening.Invalid
        if (state != null && (state.length > 256 || state.any { it.isISOControl() })) return AppRequestOpening.Invalid
        val deviceName = DeviceNames.normalize(device, fallback = "Hiki app")
        val hint = loginHint?.let(Usernames::normalize)
        val now = clock.now()
        val request = AppRequest(newUuidV7(), challenge, redirect, deviceName, state, hint, now, now + REQUEST_LIFETIME)
        database.transaction {
            execute(
                """INSERT INTO app_requests(id, challenge, redirect, device_name, state, login_hint, created_at, expires_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                request.id, challenge, redirect, deviceName, state, hint, now.millis(), request.expiresAt.millis(),
            )
        }
        return AppRequestOpening.Opened(request)
    }

    /** The stored request [requestId] if it hasn't run out (`GET /login/app?request=…`), else null (the "expired" page). */
    suspend fun request(requestId: String): AppRequest? {
        val now = clock.now()
        return database.transaction { requestIn(requestId, now) }
    }

    private fun AccountsSql.requestIn(requestId: String, now: Instant): AppRequest? = queryOne(
        "SELECT id, challenge, redirect, device_name, state, login_hint, created_at, expires_at FROM app_requests WHERE id = ? AND expires_at > ?",
        requestId, now.millis(),
    ) { row ->
        AppRequest(row.text(0), row.text(1), row.text(2), row.text(3), row.textOrNull(4), row.textOrNull(5), instantOf(row.long(6)), instantOf(row.long(7)))
    }

    /** "Approve" on the confirm page (`POST /login/app/confirm`, CSRF-checked by the route): a 60-second code for [authenticated]'s user. */
    suspend fun approve(requestId: String, authenticated: AuthenticatedSession): AppRedirect {
        // M9.7: the admin account can't sign an app in (its cookie never reaches /login/app; defence in depth).
        if (authenticated.user.isAdminAccount) return cancel(requestId)
        val now = clock.now()
        val code = newSecret()
        return database.transaction {
            val request = requestIn(requestId, now) ?: return@transaction AppRedirect.Expired
            execute("DELETE FROM app_requests WHERE id = ?", requestId)
            execute(
                "INSERT INTO app_codes(code_hash, user_id, challenge, device_name, redirect, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
                hashSecret(code), authenticated.userId.value, request.challenge, request.deviceName, request.redirect,
                (now + AccountLimits.APP_CODE_LIFETIME).millis(),
            )
            AppRedirect.To(callbackUrl(request.redirect, listOf("code" to code, "state" to request.state)))
        }
    }

    /** "Cancel" on the confirm page: the app hears `error=access_denied` ("Sign-in cancelled"). */
    suspend fun cancel(requestId: String): AppRedirect {
        val now = clock.now()
        return database.transaction {
            val request = requestIn(requestId, now) ?: return@transaction AppRedirect.Expired
            execute("DELETE FROM app_requests WHERE id = ?", requestId)
            AppRedirect.To(callbackUrl(request.redirect, listOf("error" to "access_denied", "state" to request.state)))
        }
    }

    /** The token exchange (`POST /api/v1/auth/app/token`): an app session for a valid code, verifier and redirect. */
    suspend fun exchange(code: String, verifier: String, redirect: String, client: ClientAddress): AppTokenResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return AppTokenResult.Failed(Refused(AuthRefusal.RateLimited, it)) }
        val invalid = AppTokenResult.Failed(Refused(AuthRefusal.InvalidGrant))
        if (code.length > 128 || !isVerifier(verifier)) return invalid
        val now = clock.now()
        val codeHash = hashSecret(code)
        return database.transaction {
            val row = queryOne("SELECT user_id, challenge, device_name, redirect, expires_at FROM app_codes WHERE code_hash = ?", codeHash) { row ->
                CodeRow(UserId(row.text(0)), row.text(1), row.text(2), row.text(3), instantOf(row.long(4)))
            } ?: return@transaction invalid
            execute("DELETE FROM app_codes WHERE code_hash = ?", codeHash)
            val expected = base64Url.encode(sha256(verifier.encodeToByteArray()))
            val verified = constantTimeEquals(expected.encodeToByteArray(), row.challenge.encodeToByteArray())
            if (now >= row.expiresAt || !verified || redirect != row.redirect) return@transaction invalid
            // M9.7: the admin account never gets an app session (one answer for every refusal, as above).
            val user = userById(row.userId)?.takeIf { it.status == UserStatus.Active && !it.isAdminAccount } ?: return@transaction invalid
            val session = with(accounts.sessions) { insertSession(SessionKind.App, user, row.deviceName, client, recentAuth = false) }
            audit(Actor.Person(user.id, session.sessionId), "app.signedIn", now, "session", session.sessionId, client.coarse, mapOf("device" to row.deviceName))
            AppTokenResult.Issued(session, user)
        }.also { result ->
            if (result is AppTokenResult.Issued) {
                accounts.notifier.notify(result.user.id, accountEvent(NotificationKind.NewSignIn, NotificationKeys.signIn(result.session.sessionId), accounts.clock.now().millis(), sessionId = result.session.sessionId))
            }
        }
    }

    private class CodeRow(val userId: UserId, val challenge: String, val deviceName: String, val redirect: String, val expiresAt: Instant)

    /**
     * The CSP `form-action` source the confirm page must add (ui-login.md §3: Chrome applies `form-action` to the redirect
     * after the form post): the loopback origin with its port, `io.hiki:`, or nothing for the App Link (same origin).
     */
    fun formActionSource(request: AppRequest): String? = when (request.callbackKind) {
        AppCallbackKind.Loopback -> request.redirect.removeSuffix(LOOPBACK_PATH)
        AppCallbackKind.CustomScheme -> "io.hiki:"
        AppCallbackKind.AppLink -> null
    }

    private fun callbackKindOrNull(redirect: String): AppCallbackKind? = when {
        redirect == accounts.config.publicOrigin + APP_LINK_PATH -> AppCallbackKind.AppLink
        redirect == CUSTOM_SCHEME_CALLBACK -> AppCallbackKind.CustomScheme
        isLoopback(redirect) -> AppCallbackKind.Loopback
        else -> null
    }

    private fun callbackUrl(redirect: String, parameters: List<Pair<String, String?>>): String =
        redirect + "?" + parameters.filter { it.second != null }.joinToString("&") { (name, value) -> "$name=${value!!.encodeURLParameter()}" }

    companion object {
        /** ui-login.md §3 (proposed): a request lives 10 minutes; the code after Approve lives 60 s (A36). */
        val REQUEST_LIFETIME = 10.minutes

        const val APP_LINK_PATH = "/app-callback"
        const val LOOPBACK_PATH = "/callback"
        const val CUSTOM_SCHEME_CALLBACK = "io.hiki:/callback"

        internal fun callbackKindOf(redirect: String): AppCallbackKind = when {
            redirect == CUSTOM_SCHEME_CALLBACK -> AppCallbackKind.CustomScheme
            redirect.endsWith(APP_LINK_PATH) -> AppCallbackKind.AppLink
            else -> AppCallbackKind.Loopback
        }

        /** `http://127.0.0.1:<port>/callback` or `http://[::1]:<port>/callback`, port 1024–65535 (RFC 8252 §7.3; not "localhost", §8.3). */
        fun isLoopback(redirect: String): Boolean {
            val rest = when {
                redirect.startsWith("http://127.0.0.1:") -> redirect.removePrefix("http://127.0.0.1:")
                redirect.startsWith("http://[::1]:") -> redirect.removePrefix("http://[::1]:")
                else -> return false
            }
            if (!rest.endsWith(LOOPBACK_PATH)) return false
            val port = rest.removeSuffix(LOOPBACK_PATH)
            return port.length in 4..5 && port.all { it in '0'..'9' } && port.toInt() in 1024..65535
        }

        private fun isBase64Url(character: Char) = character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' || character == '-' || character == '_'

        /** An S256 challenge: base64url of 32 bytes, 43 characters (RFC 7636 §4.2). */
        fun isS256Challenge(challenge: String) = challenge.length == 43 && challenge.all(::isBase64Url)

        /** A code verifier: 43–128 characters of `[A-Za-z0-9-._~]` (RFC 7636 §4.1). */
        fun isVerifier(verifier: String) = verifier.length in 43..128 && verifier.all { isBase64Url(it) || it == '.' || it == '~' }
    }
}
