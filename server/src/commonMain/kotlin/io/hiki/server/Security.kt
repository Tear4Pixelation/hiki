package io.hiki.server

import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AuthenticatedSession
import io.hiki.server.accounts.ClientAddress
import io.hiki.server.accounts.ClientAddresses
import io.hiki.server.accounts.SessionKind
import io.hiki.server.accounts.SessionLookup
import io.hiki.server.accounts.respondAdminAccountOnly
import io.hiki.server.accounts.respondAnotherAccount
import io.hiki.server.accounts.respondSessionEnded
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.hostWithPort
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** File name of the access token inside the data directory (mode 0600). */
const val TOKEN_FILE_NAME = "server-token"

/** The browser session cookie set by `POST /login` (docs/operations.md §8); hosted mode over http uses it too. */
const val SESSION_COOKIE = "hiki_session"

/** Hosted mode's browser session cookie over https (accounts.md A3): `__Host-` binds it to this origin, `Secure`, `Path=/`. */
const val HOSTED_SESSION_COOKIE = "__Host-hiki_session"

/**
 * The admin account's session cookie (M9.7, accounts.md item 19): `Path=/admin`, so it never reaches the app, the API,
 * sync or MCP, and a person's own session in the same browser stays. `__Host-` requires `Path=/`, so over https it is
 * `__Secure-hiki_admin` (still `Secure`, never set from http).
 */
const val ADMIN_COOKIE = "hiki_admin"
const val HOSTED_ADMIN_COOKIE = "__Secure-hiki_admin"

/** The path the admin cookie is scoped to; every route of the admin area lies under it. */
const val ADMIN_COOKIE_PATH = "/admin"

/** True if [path] is the admin area (`/admin` or below): the only paths that read the admin cookie. */
fun isAdminAreaPath(path: String): Boolean = path == ADMIN_COOKIE_PATH || path.startsWith("$ADMIN_COOKIE_PATH/")

/** The anonymous link session cookie (M8.5, A25): plain http (development), and `__Host-` over https. */
const val LINK_COOKIE = "hiki_link"
const val HOSTED_LINK_COOKIE = "__Host-hiki_link"

/** How long a known-device cookie lasts (O2, 2026-11-28): a year. */
const val KNOWN_DEVICE_LIFETIME_SECONDS: Long = 365L * 24 * 3600

/**
 * [byteCount] bytes from the platform CSPRNG. Kotlin's `Uuid.random()` is specified to use the platform's
 * cryptographically secure generator on every target; each UUID carries 122 random bits (6 are fixed version and
 * variant bits), so 32 bytes from two UUIDs hold 244 random bits.
 */
@OptIn(ExperimentalUuidApi::class)
internal fun secureRandomBytes(byteCount: Int): ByteArray {
    val bytes = ByteArray(byteCount)
    var filled = 0
    while (filled < byteCount) {
        val random = Uuid.random().toByteArray()
        val count = minOf(random.size, byteCount - filled)
        random.copyInto(bytes, filled, 0, count)
        filled += count
    }
    return bytes
}

private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

/** A new random secret: 32 CSPRNG bytes as base64url without padding (43 characters). */
fun generateSecret(): String = base64Url.encode(secureRandomBytes(32))

/** The access token and where it lives. [created] is true on the first start. */
class AccessToken(val token: String, val path: String, val created: Boolean)

/**
 * Reads the token from [TOKEN_FILE_NAME] in [dataDirectory], or creates it on first start: the file is created empty,
 * limited to its owner (0600), and only then gets the secret (§8). Never logged.
 */
fun loadOrCreateAccessToken(dataDirectory: String): AccessToken {
    val path = Path(dataDirectory, TOKEN_FILE_NAME)
    if (SystemFileSystem.exists(path)) {
        tightenSecretFile(path)
        val token = SystemFileSystem.source(path).buffered().use { it.readString() }.trim()
        check(token.length >= 32) { "The token file $path is empty or too short; delete it to create a new token" }
        return AccessToken(token, path.toString(), created = false)
    }
    val token = generateSecret()
    SystemFileSystem.sink(path).close()
    restrictToOwner(path.toString(), isDirectory = false)
    SystemFileSystem.sink(path).buffered().use { it.writeString(token + "\n") }
    return AccessToken(token, path.toString(), created = true)
}

/**
 * Creates [dataDirectory] if needed and limits it to its owner (0700), also when it already existed (deploy.md S8: a
 * directory made by hand or by a package with 0755 would leave `accounts.db`, the workspaces and their WAL files, created
 * with the process umask, readable by every local user). Best effort for an existing directory the process can't chmod.
 */
fun prepareDataDirectory(dataDirectory: String) {
    val path = Path(dataDirectory)
    if (!SystemFileSystem.exists(path)) {
        SystemFileSystem.createDirectories(path)
        restrictToOwner(dataDirectory, isDirectory = true)
        return
    }
    runCatching { restrictToOwner(dataDirectory, isDirectory = true) }
}

/** [path] (an existing secret file) limited to its owner (0600) again, in case it was copied or restored with a looser mode. */
internal fun tightenSecretFile(path: Path) {
    runCatching { restrictToOwner(path.toString(), isDirectory = false) }
}

/** True for an OAuth access or refresh token of M9.8 (told by its prefix; never a session secret). */
internal fun isOAuthToken(secret: String): Boolean =
    secret.startsWith(io.hiki.core.accounts.OAuthTokenPrefixes.ACCESS_TOKEN_PREFIX) || secret.startsWith(io.hiki.core.accounts.OAuthTokenPrefixes.REFRESH_TOKEN_PREFIX)

/** Compares in time independent of where the strings differ. */
internal fun constantTimeEquals(left: String, right: String): Boolean {
    val leftBytes = left.encodeToByteArray()
    val rightBytes = right.encodeToByteArray()
    var difference = leftBytes.size xor rightBytes.size
    for (i in 0 until maxOf(leftBytes.size, rightBytes.size)) {
        difference = difference or (leftBytes.getOrElse(i) { 0 }.toInt() xor rightBytes.getOrElse(i) { 0 }.toInt())
    }
    return difference == 0
}

/** How a request proved who it is. [connectionKey] groups WebSocket connections for their limit. */
sealed interface Credential {
    val connectionKey: String

    data object Bearer : Credential {
        override val connectionKey: String = "token"
    }

    data class Session(val sessionId: String) : Credential {
        override val connectionKey: String = "session:$sessionId"
    }

    /** Hosted mode (accounts.md A3): a browser session (cookie) or an app session (bearer) of a signed-in user. */
    data class Account(val authenticated: AuthenticatedSession) : Credential {
        override val connectionKey: String = "session:${authenticated.sessionId}"

        val principal: Principal.User
            get() = Principal.User(authenticated.userId, authenticated.sessionId, authenticated.session.kind, authenticated.user.serverRole)
    }

    /** Hosted mode (M9.4, accounts.md 17): an agent key (`Authorization: Bearer hiki_agent_…`), fenced by [AgentRoutes]. */
    data class Agent(val agent: io.hiki.server.accounts.AuthenticatedAgent) : Credential {
        override val connectionKey: String = "agent:${agent.keyId}"

        val principal: Principal.Agent get() = Principal.Agent(agent.agentId, agent.ownerUserId, agent.keyId)
    }

    /** Hosted mode (M8.5, A25): an anonymous link session (the link cookie), valid only while its link works. */
    data class LinkSession(val session: io.hiki.server.accounts.LinkSession) : Credential {
        override val connectionKey: String = "session:${session.sessionId}"

        val principal: Principal.LinkHolder get() = Principal.LinkHolder(session.linkId, session.sessionId)
    }
}

/** What [ServerSecurity.authenticateDetailed] found. */
sealed interface Authentication {
    data class Authenticated(val credential: Credential) : Authentication

    /** Hosted: the secret belonged to a session that has ended: 401 `sessionRevoked` (with the reason, see [SessionLookup.Ended]). */
    data class Ended(val lookup: SessionLookup.Ended) : Authentication

    /** No credential, or one that is not valid: 401 `unauthorized`. */
    data object Missing : Authentication

    /**
     * Hosted (M9.7): a valid session of **the admin account** outside `/admin` (it never gets one in normal use: its
     * cookie is scoped to `/admin`). Deny by default: 401 `sessionRevoked` with reason `adminAccountOnly`, never served.
     */
    data object AdminAccount : Authentication

    /**
     * Hosted: a valid session, but of another user than the request's `Hiki-Expect-User` (gap G-W1: another account
     * signed in in this browser): 401 `sessionRevoked` with reason `anotherAccount` ([respondAnotherAccount]). The
     * request is never served as the session's user.
     */
    data object AnotherAccount : Authentication
}

/**
 * The server's security rules (docs/operations.md §8, PROTOTYPE.md §4.6, accounts.md A3, A35, A36): `Host` and
 * `Origin` checks, WebSocket connection limits, and authentication by mode:
 *
 * - **local** ([accounts] null): the access [token] as bearer, in-memory browser sessions from the token login, a
 *   server-wide login throttle;
 * - **hosted** ([accounts] set): app sessions as bearer and browser sessions as the `__Host-hiki_session` cookie, both in
 *   `accounts.db`; the token is never accepted.
 */
class ServerSecurity(
    private val token: String?,
    private val config: ServerConfig,
    private val clock: Clock = Clock.System,
    /** Hosted mode's identity backend (accounts.md M8.4a); null in local mode. */
    val accounts: Accounts? = null,
) {
    init {
        require(accounts != null || token != null) { "local mode needs the access token" }
    }

    val mode: ServerMode = if (accounts != null) ServerMode.Hosted(accounts.config.publicOrigin) else ServerMode.Local(token!!)

    private val sessions = SessionStore(clock)
    private val loginThrottle = LoginThrottle(clock)
    private val socketCounter = SocketCounter()

    /** Hosted mode: the one origin, e.g. `https://hiki.example.com`. */
    private val publicOrigin: String? = config.publicOrigin
    private val publicAuthorities: Set<String> = publicOrigin?.let { Url(it) }?.let { url -> setOf(url.hostWithPortIfSpecified, url.hostWithPort) }.orEmpty()

    /** True if the session cookie must only travel over https. */
    val secureCookies: Boolean = publicOrigin?.startsWith("https://") == true

    /** The browser session cookie's name: `__Host-hiki_session` in hosted mode over https, else `hiki_session`. */
    val sessionCookieName: String = if (accounts != null && secureCookies) HOSTED_SESSION_COOKIE else SESSION_COOKIE

    /**
     * The anonymous link session's cookie (M8.5, A25): `__Host-hiki_link` over https, else `hiki_link`. Separate from the
     * user session's cookie, so a link visit never replaces or reads like a sign-in; a user session always wins.
     */
    val linkCookieName: String = if (secureCookies) HOSTED_LINK_COOKIE else LINK_COOKIE

    /** The admin account's cookie (M9.7): `__Secure-hiki_admin` over https, else `hiki_admin`; `Path=/admin`. */
    val adminCookieName: String = if (secureCookies) HOSTED_ADMIN_COOKIE else ADMIN_COOKIE

    /** The access token; never in hosted mode (A12 (22)). */
    fun isValidToken(candidate: String): Boolean = accounts == null && token != null && constantTimeEquals(candidate, token)

    /** The caller's address for limits and session lists (A4): the peer, or `X-Forwarded-For` from a trusted proxy only. */
    fun clientAddress(call: ApplicationCall): ClientAddress =
        ClientAddresses.resolve(call.request.local.remoteAddress, call.request.headers["X-Forwarded-For"], config.trustedProxies)

    /** True if the request carries a browser session cookie (the `Origin` rule of [HostOriginGuard]). */
    fun carriesSessionCookie(call: ApplicationCall): Boolean =
        call.request.cookies[SESSION_COOKIE] != null || call.request.cookies[HOSTED_SESSION_COOKIE] != null ||
            call.request.cookies[LINK_COOKIE] != null || call.request.cookies[HOSTED_LINK_COOKIE] != null ||
            call.request.cookies[ADMIN_COOKIE] != null || call.request.cookies[HOSTED_ADMIN_COOKIE] != null

    /** The port the Host and Origin must name: the configured one, or the bound one when it was chosen at random. */
    private fun expectedPort(call: ApplicationCall): Int = if (config.port != 0) config.port else call.request.local.localPort

    fun isAllowedHost(hostHeader: String?, call: ApplicationCall): Boolean {
        if (hostHeader == null) return false
        if (publicOrigin != null) return publicAuthorities.any { hostHeader.equals(it, ignoreCase = true) }
        val port = expectedPort(call)
        return hostHeader == "localhost:$port" || hostHeader == "127.0.0.1:$port"
    }

    fun isAllowedOrigin(origin: String, call: ApplicationCall): Boolean {
        if (publicOrigin != null) return origin.equals(publicOrigin, ignoreCase = true)
        val port = expectedPort(call)
        return origin == "http://localhost:$port" || origin == "http://127.0.0.1:$port"
    }

    /** The request's credential: a bearer token or app session (never a query parameter), or a session cookie. */
    suspend fun authenticate(call: ApplicationCall): Credential? =
        (authenticateDetailed(call) as? Authentication.Authenticated)?.credential

    /** Like [authenticate], but says whether a presented session has ended (hosted: 401 `sessionRevoked` with its reason). */
    suspend fun authenticateDetailed(call: ApplicationCall): Authentication {
        val authorization = call.request.headers[HttpHeaders.Authorization]
        val presented = authorization?.let { header -> header.removePrefix("Bearer ").takeIf { it != header }?.trim() }
        if (authorization != null && presented == null) return Authentication.Missing
        if (accounts == null) {
            if (presented != null) return if (isValidToken(presented)) Authentication.Authenticated(Credential.Bearer) else Authentication.Missing
            val sessionId = call.request.cookies[SESSION_COOKIE] ?: return Authentication.Missing
            return if (sessions.isValid(sessionId)) Authentication.Authenticated(Credential.Session(sessionId)) else Authentication.Missing
        }
        // M9.8: OAuth tokens are for `/mcp` only (their audience, RFC 8707): anywhere else they are no credential.
        if (presented != null && isOAuthToken(presented)) return Authentication.Missing
        // M9.4: an agent key is told by its prefix before the app-session path; it never reads as a session.
        if (presented != null && presented.startsWith(io.hiki.core.accounts.AgentLimits.KEY_PREFIX)) {
            val agent = accounts.agents.authenticate(presented) ?: return Authentication.Missing
            return Authentication.Authenticated(Credential.Agent(agent))
        }
        val (secret, kind) = if (presented != null) {
            presented to SessionKind.App
        } else {
            (call.request.cookies[sessionCookieName] ?: return authenticateLinkSession(call)) to SessionKind.Browser
        }
        return when (val lookup = accounts.sessions.authenticate(secret, kind, clientAddress(call))) {
            is SessionLookup.Valid -> when {
                // M9.7: the admin account never acts on the app, the API, sync or the socket (deny by default).
                lookup.authenticated.user.isAdminAccount -> Authentication.AdminAccount
                expectsAnotherUser(call, lookup.authenticated.userId.value) -> Authentication.AnotherAccount
                else -> Authentication.Authenticated(Credential.Account(lookup.authenticated))
            }
            is SessionLookup.Ended -> Authentication.Ended(lookup)
            SessionLookup.Unknown -> if (presented == null) authenticateLinkSession(call) else Authentication.Missing
        }
    }

    /**
     * Hosted mode, no user session: the anonymous link session of the link cookie (A25), if it is live and its link
     * still works. A tab that expects another principal (`Hiki-Expect-User: l:<linkId>` of another link, or a user)
     * gets [Authentication.AnotherAccount], never this session. An ended one reads [Authentication.Ended].
     */
    private suspend fun authenticateLinkSession(call: ApplicationCall): Authentication {
        val accounts = accounts ?: return Authentication.Missing
        val secret = call.request.cookies[linkCookieName] ?: return Authentication.Missing
        return when (val lookup = accounts.links.authenticateSession(secret)) {
            is io.hiki.server.accounts.LinkSessionLookup.Valid -> {
                val credential = Credential.LinkSession(lookup.session)
                if (expectsAnotherUser(call, credential.principal.principalKey)) Authentication.AnotherAccount
                else Authentication.Authenticated(credential)
            }
            io.hiki.server.accounts.LinkSessionLookup.Ended ->
                Authentication.Ended(SessionLookup.Ended(io.hiki.server.accounts.SessionEndReason.RevokedByAdmin, null, null))
            io.hiki.server.accounts.LinkSessionLookup.Unknown -> Authentication.Missing
        }
    }

    /**
     * True if the request names another user than [userId] in `Hiki-Expect-User` (or, on a socket upgrade, the
     * `expectUser` query parameter): the web app's tab belongs to another account than the browser's cookie now
     * (gap G-W1). Requests without it (apps, browser navigations) aren't pinned.
     */
    private fun expectsAnotherUser(call: ApplicationCall, userId: String): Boolean {
        val expected = call.request.headers[SyncApi.EXPECT_USER_HEADER]
            ?: call.request.queryParameters[SyncApi.EXPECT_USER_PARAMETER]?.takeIf { isWebSocketUpgrade(call) }
            ?: return false
        return !constantTimeEquals(expected, userId)
    }

    /** A secret sent in a socket's first message (never in the URL): the token in local mode, an app session in hosted mode. */
    suspend fun authenticateSecret(secret: String): Credential? {
        if (accounts == null) return if (isValidToken(secret)) Credential.Bearer else null
        // M9.4: agents never use the socket (M9.8: nor their OAuth tokens).
        if (secret.startsWith(io.hiki.core.accounts.AgentLimits.KEY_PREFIX) || isOAuthToken(secret)) return null
        val lookup = accounts.sessions.authenticate(secret, SessionKind.App, ClientAddress.UNKNOWN)
        return (lookup as? SessionLookup.Valid)?.takeIf { !it.authenticated.user.isAdminAccount }?.let { Credential.Account(it.authenticated) }
    }

    /**
     * Hosted: the signed-in browser session of the request (cookie only), or null. Under `/admin` the admin account's
     * session ([adminSession]) comes first; everywhere else only a person's ([personSession]).
     */
    suspend fun browserSession(call: ApplicationCall): AuthenticatedSession? = adminSession(call) ?: personSession(call)

    /** Hosted: a person's signed-in browser session (the main session cookie), never the admin account's. */
    suspend fun personSession(call: ApplicationCall): AuthenticatedSession? =
        ((authenticate(call) as? Credential.Account)?.authenticated)?.takeIf { it.session.kind == SessionKind.Browser && !it.user.isAdminAccount }

    /**
     * Hosted (M9.7): the admin account's session from the admin cookie, only on `/admin` paths, or null. A session of any
     * other account presented in that cookie is ignored.
     */
    suspend fun adminSession(call: ApplicationCall): AuthenticatedSession? {
        val accounts = accounts ?: return null
        if (!isAdminAreaPath(call.request.path())) return null
        val secret = call.request.cookies[adminCookieName] ?: return null
        val lookup = accounts.sessions.authenticate(secret, SessionKind.Browser, clientAddress(call)) as? SessionLookup.Valid ?: return null
        return lookup.authenticated.takeIf { it.user.isAdminAccount }
    }

    /**
     * The `Set-Cookie` value of the admin account's session (M9.7): HttpOnly, `SameSite=Lax` like the person's (state
     * changes are POSTs behind the `Origin` check and CSRF tokens), `Secure` over https, `Path=/admin`. [maxAge] zero
     * clears it.
     */
    fun adminCookieHeader(secret: String, maxAge: Duration): String =
        "$adminCookieName=$secret; Path=$ADMIN_COOKIE_PATH; Max-Age=${maxAge.inWholeSeconds}; HttpOnly; SameSite=Lax" + if (secureCookies) "; Secure" else ""

    /** Checks a login attempt; null if throttled (too many failures in the last minute). */
    suspend fun login(candidate: String): LoginOutcome {
        if (loginThrottle.isThrottled()) return LoginOutcome.Throttled
        if (!isValidToken(candidate)) {
            loginThrottle.recordFailure()
            return LoginOutcome.WrongToken
        }
        return LoginOutcome.SignedIn(sessions.create())
    }

    suspend fun logout(sessionId: String) = sessions.remove(sessionId)

    /** Local mode: whether the cookie session [sessionId] is still valid (the socket's per-message check). */
    suspend fun isLocalSessionValid(sessionId: String): Boolean = sessions.isValid(sessionId)

    /**
     * The `Set-Cookie` value of an anonymous link session (A25): HttpOnly, `SameSite=Lax` (the session is set on the
     * `/s/<token>` navigation, which a chat app may open cross-site, and the redirect to `/s/l/<linkId>` must carry it),
     * `Secure` over https, `Path=/`. [maxAge] zero clears it.
     */
    fun linkCookieHeader(secret: String, maxAge: Duration): String =
        "$linkCookieName=$secret; Path=/; Max-Age=${maxAge.inWholeSeconds}; HttpOnly; SameSite=Lax" + if (secureCookies) "; Secure" else ""

    /** The known-device cookie (security review 2026-11-28 O2): `__Host-hiki_device` over https, else `hiki_device`. */
    val knownDeviceCookieName: String = if (secureCookies) "__Host-hiki_device" else "hiki_device"

    /** Its `Set-Cookie` value: a year, HttpOnly, `SameSite=Strict` (only the sign-in forms read it). */
    fun knownDeviceCookieHeader(proof: String): String =
        "$knownDeviceCookieName=$proof; Path=/; Max-Age=${KNOWN_DEVICE_LIFETIME_SECONDS}; HttpOnly; SameSite=Strict" + if (secureCookies) "; Secure" else ""

    suspend fun tryAcquireSocket(credential: Credential): Boolean = socketCounter.tryAcquire(credential.connectionKey)

    suspend fun releaseSocket(credential: Credential) = socketCounter.release(credential.connectionKey)

    /**
     * The `Set-Cookie` value of a browser session. Local: `hiki_session`, `SameSite=Strict`. Hosted (A3, proposal (7)):
     * `__Host-hiki_session` with `Secure` over https, `SameSite=Lax` (a share link clicked in a chat must arrive signed
     * in; every state change is a POST behind the `Origin` check and CSRF tokens), `HttpOnly`, `Path=/`.
     */
    fun sessionCookieHeader(sessionId: String, maxAge: Duration = SESSION_LIFETIME): String =
        if (accounts == null) {
            "$SESSION_COOKIE=$sessionId; Path=/; Max-Age=${maxAge.inWholeSeconds}; HttpOnly; SameSite=Strict" + if (secureCookies) "; Secure" else ""
        } else {
            "$sessionCookieName=$sessionId; Path=/; Max-Age=${maxAge.inWholeSeconds}; HttpOnly; SameSite=Lax" + if (secureCookies) "; Secure" else ""
        }

    companion object {
        val SESSION_LIFETIME: Duration = 30.days

        /** At most this many WebSocket connections per token or session (§7). */
        const val MAX_SOCKETS_PER_CREDENTIAL = 16
    }
}

sealed interface LoginOutcome {
    data class SignedIn(val sessionId: String) : LoginOutcome
    data object WrongToken : LoginOutcome
    data object Throttled : LoginOutcome
}

/**
 * Browser sessions in memory: a server restart signs everyone out, which is acceptable for a personal server.
 * At most [MAX_SESSIONS]; the oldest is dropped first.
 */
private class SessionStore(private val clock: Clock) {
    private val mutex = Mutex()
    private val createdAtById = LinkedHashMap<String, Instant>()

    suspend fun create(): String = mutex.withLock {
        val sessionId = generateSecret()
        createdAtById[sessionId] = clock.now()
        while (createdAtById.size > MAX_SESSIONS) createdAtById.remove(createdAtById.keys.first())
        sessionId
    }

    suspend fun isValid(sessionId: String): Boolean = mutex.withLock {
        val createdAt = createdAtById[sessionId] ?: return@withLock false
        if (clock.now() - createdAt > ServerSecurity.SESSION_LIFETIME) {
            createdAtById.remove(sessionId)
            false
        } else {
            true
        }
    }

    suspend fun remove(sessionId: String) {
        mutex.withLock { createdAtById.remove(sessionId) }
    }

    private companion object {
        const val MAX_SESSIONS = 64
    }
}

/** At most [MAX_FAILURES] wrong tokens per minute, server-wide; then logins answer 429 until the minute is over. */
private class LoginThrottle(private val clock: Clock) {
    private val mutex = Mutex()
    private val failures = ArrayDeque<Instant>()

    suspend fun isThrottled(): Boolean = mutex.withLock {
        val windowStart = clock.now() - WINDOW
        while (failures.isNotEmpty() && failures.first() < windowStart) failures.removeFirst()
        failures.size >= MAX_FAILURES
    }

    suspend fun recordFailure() {
        mutex.withLock { failures.addLast(clock.now()) }
    }

    private companion object {
        const val MAX_FAILURES = 10
        val WINDOW = 1.minutes
    }
}

private class SocketCounter {
    private val mutex = Mutex()
    private val counts = HashMap<String, Int>()

    suspend fun tryAcquire(key: String): Boolean = mutex.withLock {
        val current = counts[key] ?: 0
        if (current >= ServerSecurity.MAX_SOCKETS_PER_CREDENTIAL) return@withLock false
        counts[key] = current + 1
        true
    }

    suspend fun release(key: String) {
        mutex.withLock {
            val remaining = (counts[key] ?: 1) - 1
            if (remaining <= 0) counts.remove(key) else counts[key] = remaining
        }
    }
}

/**
 * True for a WebSocket handshake: `GET` with `Upgrade: websocket`. Browsers can't set `Upgrade` from scripts or forms,
 * but other clients can, so the header alone must never relax a rule (the Origin check, the body limit).
 */
internal fun isWebSocketUpgrade(call: ApplicationCall): Boolean =
    call.request.local.method == HttpMethod.Get && call.request.headers[HttpHeaders.Upgrade]?.trim().equals("websocket", ignoreCase = true)

class HostOriginGuardConfiguration {
    lateinit var security: ServerSecurity
}

/**
 * `Host` on every request (DNS rebinding), `Origin` on state-changing requests and WebSocket upgrades (CSRF and
 * cross-site WebSockets), docs/operations.md §8. A missing `Origin` is accepted only where no browser cookie can be
 * involved: with a bearer token, without a session cookie, or on a WebSocket upgrade (browsers always send `Origin`
 * there).
 */
val HostOriginGuard = createApplicationPlugin("HostOriginGuard", ::HostOriginGuardConfiguration) {
    val security = pluginConfig.security
    onCall { call ->
        if (!security.isAllowedHost(call.request.headers[HttpHeaders.Host], call)) {
            call.respondError(HttpStatusCode.Forbidden, "forbiddenHost")
            return@onCall
        }
        // M9.8: the OAuth endpoints a browser-based MCP client calls from script read no cookie: no `Origin` rule there
        // (they answer CORS, accounts.OAuthCors). `/oauth/authorize` and every other route keep it.
        if (io.hiki.server.accounts.OAuthCors.isCorsPath(call.request.path())) return@onCall
        val method = call.request.local.method
        // Only a real WebSocket handshake (GET + `Upgrade: websocket`) counts: any other request carrying an `Upgrade`
        // header is an ordinary request and gets the ordinary Origin rule (deploy.md S2).
        val isUpgrade = isWebSocketUpgrade(call)
        val isStateChanging = isUpgrade || (method != HttpMethod.Get && method != HttpMethod.Head)
        if (!isStateChanging) return@onCall
        val origin = call.request.headers[HttpHeaders.Origin]
        val allowed = when {
            origin != null -> security.isAllowedOrigin(origin, call)
            isUpgrade -> true
            call.request.headers[HttpHeaders.Authorization] != null -> true
            else -> !security.carriesSessionCookie(call)
        }
        if (!allowed) call.respondError(HttpStatusCode.Forbidden, "forbiddenOrigin")
    }
}

class RequireAuthenticationConfiguration {
    lateinit var security: ServerSecurity
}

/**
 * Answers 401 unless the request carries a valid credential, and records its [Principal] ([hikiPrincipal]). Hosted mode
 * adds: 503 `setupRequired` until the first admin exists (A12); 401 `sessionRevoked` (with a coarse reason, see
 * [respondSessionEnded]) for an ended session. Whether the principal may use a workspace is decided per workspace by the
 * `/w/{id}/…` routes ([io.hiki.server.workspaces.Workspaces.open]: 404 `notFound`, never 403, proposal (93)).
 */
val RequireAuthentication = createRouteScopedPlugin("RequireAuthentication", ::RequireAuthenticationConfiguration) {
    val security = pluginConfig.security
    onCall { call ->
        val accounts = security.accounts
        if (accounts != null && accounts.isSetupRequired()) {
            call.respondError(HttpStatusCode.ServiceUnavailable, SETUP_REQUIRED)
            return@onCall
        }
        when (val authentication = security.authenticateDetailed(call)) {
            is Authentication.Authenticated -> {
                val credential = authentication.credential
                if (credential is Credential.LinkSession && !LinkHolderRoutes.allows(call.request.local.method.value, call.request.path())) {
                    // An anonymous link session reaches only its scoped app's routes (A25); everything else reads as no credential.
                    call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                    call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
                    return@onCall
                }
                if (credential is Credential.Agent && !AgentRoutes.allows(call.request.local.method.value, call.request.path())) {
                    // M9.4: an agent key reaches only its allow-listed routes; everything else reads as no credential.
                    call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                    call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
                    return@onCall
                }
                val principal = when (credential) {
                    is Credential.Account -> credential.principal
                    is Credential.LinkSession -> credential.principal
                    is Credential.Agent -> credential.principal
                    else -> Principal.LocalOwner
                }
                call.attributes.put(PrincipalAttribute, principal)
            }
            is Authentication.Ended -> {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respondSessionEnded(authentication.lookup)
            }
            Authentication.AnotherAccount -> {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respondAnotherAccount()
            }
            Authentication.AdminAccount -> {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respondAdminAccountOnly()
            }
            Authentication.Missing -> {
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respondError(HttpStatusCode.Unauthorized, "unauthorized")
            }
        }
    }
}

/** 503 error code of hosted mode before the first admin exists (A12, §11.3). */
const val SETUP_REQUIRED = "setupRequired"

/** A transparent route node: its routes match as if it were not there, but get [RequireAuthentication]. */
private object AuthenticatedRouteSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        RouteSelectorEvaluation.Transparent

    override fun toString(): String = "(authenticated)"
}

/** Routes in [build] answer 401 without a valid bearer token or session cookie. */
fun Route.authenticated(security: ServerSecurity, build: Route.() -> Unit): Route =
    createChild(AuthenticatedRouteSelector).apply {
        install(RequireAuthentication) { this.security = security }
        build()
    }
