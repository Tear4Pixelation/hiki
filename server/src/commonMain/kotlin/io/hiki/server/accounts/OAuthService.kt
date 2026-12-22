package io.hiki.server.accounts

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.OAuthScopes
import io.hiki.core.accounts.OAuthTokenPrefixes
import io.hiki.core.model.newUuidV7
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.sha256
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The validated parameters of one authorization request (`GET /oauth/authorize`), stored for [OAuthService.REQUEST_LIFETIME]
 * across the sign-in: who asks ([client]), where the code goes ([redirectUri], matched against the client's), the
 * client's opaque [state], its PKCE [codeChallenge] (S256 only), the [scopes] asked for (normalized: `hiki:write`
 * implies `hiki:read`), and the [resource] (the canonical `https://<host>/mcp`).
 */
data class PendingAuthorization(
    val id: String,
    val client: OAuthClient,
    val redirectUri: String,
    val state: String?,
    val codeChallenge: String,
    val scopes: Set<String>,
    val resource: String,
    val createdAt: Instant,
) {
    val asksToWrite: Boolean get() = OAuthScopes.WRITE in scopes

    /** CIMD/MCP security: the consent page names the redirect's host and warns when it is only a loopback address. */
    val redirectHost: String get() = OAuthRedirects.hostOf(redirectUri)
    val loopbackRedirect: Boolean get() = OAuthRedirects.isLoopback(redirectUri)
}

/** What `GET /oauth/authorize` with parameters gave. */
sealed interface AuthorizeOpening {
    /** Valid: continue at `/oauth/authorize?request=<id>` (through `/login` when signed out). */
    data class Opened(val request: PendingAuthorization) : AuthorizeOpening

    /**
     * The client or its redirect URI isn't valid (RFC 6749 §4.1.2.1): an error page, **never a redirect** ([reason] is
     * for the page and the tests, never sent anywhere).
     */
    data class Invalid(val reason: String) : AuthorizeOpening

    /** Anything else wrong (RFC 6749 §4.1.2.1): 303 to the validated redirect with `error`, `state` and `iss`. */
    data class RedirectError(val url: String) : AuthorizeOpening

    data class Limited(val retryAfter: Duration) : AuthorizeOpening
}

/** Where the browser goes after Allow or Cancel. */
sealed interface AuthorizeOutcome {
    /**
     * Back to the client at [url]: its redirect with `code` (or `error=access_denied`), `state` and `iss`; [connected]
     * says what Allow set up (null for Cancel). The page shows it and goes on to [url] (ui-oauth.md screen 4).
     */
    data class Redirect(val url: String, val connected: ConnectedSummary? = null) : AuthorizeOutcome

    /** The request ran out or was used: "Start connecting again from the app". */
    data object Expired : AuthorizeOutcome

    /**
     * The decision can't be applied ([reason]: `agentNotFound`, `invalidName`, `tooManyAgents`, `adminAccount`,
     * `guestAccount` (guest-accounts.md Q7)): the consent page again.
     */
    data class Refused(val reason: String) : AuthorizeOutcome
}

/**
 * What Allow set up, for the "Connected" page: the agent ([agentName], [newAgent]), whether it may write, whether this
 * consent stepped a read-only connection up to write, and the whole workspaces opened to it now (id → level).
 */
data class ConnectedSummary(
    val agentName: String,
    val newAgent: Boolean,
    val write: Boolean,
    val steppedUp: Boolean,
    val grantedWorkspaces: Map<String, AccessLevel> = emptyMap(),
)

/** A token endpoint answer (RFC 6749 §5.1, §5.2). */
sealed interface TokenOutcome {
    data class Issued(val accessToken: String, val refreshToken: String, val expiresIn: Long, val scopes: Set<String>) : TokenOutcome {
        override fun toString(): String = "Issued(scopes=$scopes)"
    }

    /** [error] is the RFC 6749 code (`invalid_request`, `invalid_grant`, `unsupported_grant_type`, `invalid_scope`, …). */
    data class Failed(val error: String, val description: String, val status: Int = 400, val retryAfter: Duration? = null) : TokenOutcome
}

/** One connection: one consent of the owner, connecting [clientId] to [agentId]. */
data class OAuthConnection(
    val id: String,
    val agentId: AgentId,
    val clientId: String,
    val clientName: String,
    val clientHost: String,
    val redirectHost: String,
    val scopes: Set<String>,
    val createdAt: Instant,
    val lastUsedAt: Instant?,
)

/** One agent's live connections in the agents overview: how many, their last use, where they came from. */
data class ConnectionOverview(val count: Int, val lastUsedAt: Instant?, val via: List<String>)

/** A presented access token that works now: the agent it acts as, its owner, its connection and its [scopes]. */
data class OAuthAccess(val agentId: AgentId, val ownerUserId: UserId, val connectionId: String, val scopes: Set<String>) {
    /** `hiki:read` only: the agent is capped at View on top of every other cap. */
    val readOnly: Boolean get() = OAuthScopes.WRITE !in scopes
}

/**
 * **The authorization server's state in `accounts.db`** (M9.8, docs/accounts.md "MCP" → "OAuth"; MCP authorization
 * 2025-11-25 and 2026-07-28, OAuth 2.1, RFC 8707, RFC 9207, RFC 7009). Hiki is both the authorization server and the
 * resource (`/mcp`). Every consent is a **connection** on one of the person's agents: the token acts as that agent
 * ([io.hiki.server.Principal.Agent]), with its grants, its owner cap and at most Edit, and `hiki:read` caps it at View.
 *
 * - **Codes** live [CODE_LIFETIME], once: a second use revokes everything issued from the first (OAuth 2.1 §4.1.3).
 * - **Access tokens** are opaque (`hiki_oat_…`), live [ACCESS_TOKEN_LIFETIME], hashed at rest, bound to the [resource]
 *   they were issued for: [authenticate] refuses any other audience.
 * - **Refresh tokens** (`hiki_ort_…`) rotate on every use; a rotated one presented again more than [REUSE_GRACE] later
 *   revokes its whole family (all tokens of that consent's code); within the grace it is only refused, so a client's
 *   own concurrent refresh doesn't cut it off. They idle out after [REFRESH_TOKEN_IDLE].
 * - **Revocation:** disconnecting, deleting the agent or its owner, or disabling the owner revokes the connections; a
 *   token works only while its connection, agent and owner do ([authenticate] joins them on every request: no cache).
 *
 * Never logs or audits a secret; audit events: `oauth.consented`, `oauth.tokenIssued` (code exchanges only, not
 * refreshes), `oauth.refreshReused`, `oauth.codeReused`, `oauth.tokenRevoked`, `oauth.disconnected`.
 */
class OAuthService internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock

    /** The issuer (RFC 8414, RFC 9207 `iss`): the public origin without a trailing slash. */
    val issuer: String = accounts.config.publicOrigin.trimEnd('/')

    /** The one resource tokens are issued for (RFC 8707, RFC 9728): the MCP endpoint's canonical URI. */
    val resource: String = "$issuer/mcp"

    val clients = OAuthClientRegistry(accounts)

    /** A49-style per-network limits: authorization requests, the token and revocation endpoints, registrations. */
    internal val authorizeLimiter = AttemptLimiter(clock, listOf(30 to 1.minutes, 300 to 1.hours))
    internal val tokenLimiter = AttemptLimiter(clock, listOf(60 to 1.minutes, 1_000 to 1.hours))
    internal val registerLimiter = AttemptLimiter(clock, listOf(10 to 1.minutes, 50 to 1.hours))

    /**
     * The consent's "access now" (M9.4's rules: "may add agents", the owner's role, never above the owner or Edit):
     * applies a whole-workspace grant for [AgentId] in each workspace, as its owner. Set by the server (it opens the
     * workspaces); service tests leave it doing nothing. Answers the workspaces where it was applied.
     */
    var applyWorkspaceGrants: suspend (owner: UserId, agentId: AgentId, grants: Map<String, AccessLevel>) -> Set<String> = { _, _, _ -> emptySet() }

    /** The workspaces the consent page offers for "access now", each with the highest level allowed. Set by the server. */
    var consentWorkspaces: suspend (owner: UserId) -> List<ConsentWorkspace> = { emptyList() }

    // ---- The authorization endpoint ----

    /**
     * Validates `GET /oauth/authorize`'s parameters in RFC 6749 §4.1.2.1's order: first the client and the redirect URI
     * (failures never redirect), then everything else (failures redirect with `error`, `state`, `iss`).
     */
    suspend fun open(parameters: Map<String, String?>, client: ClientAddress): AuthorizeOpening {
        authorizeLimiter.tryAcquire(client.limitKey)?.let { return AuthorizeOpening.Limited(it) }
        val clientId = parameters["client_id"] ?: return AuthorizeOpening.Invalid("missingClientId")
        val found = when (val lookup = clients.lookup(clientId)) {
            is ClientLookup.Found -> lookup.client
            is ClientLookup.Refused -> return AuthorizeOpening.Invalid(lookup.reason)
        }
        val redirectUri = parameters["redirect_uri"] ?: return AuthorizeOpening.Invalid("missingRedirectUri")
        if (!OAuthRedirects.isAcceptable(redirectUri) || found.redirectUris.none { OAuthRedirects.matches(it, redirectUri) }) {
            return AuthorizeOpening.Invalid("redirectUriMismatch")
        }
        val state = parameters["state"]
        fun redirectError(error: String, description: String) = AuthorizeOpening.RedirectError(
            OAuthRedirects.withParameters(redirectUri, listOf("error" to error, "error_description" to description, "state" to state, "iss" to issuer)),
        )
        if (state != null && (state.length > MAX_STATE_LENGTH || state.any { it.isISOControl() })) return redirectError("invalid_request", "state is too long or has control characters")
        if (parameters["response_type"] != "code") return redirectError("unsupported_response_type", "only response_type=code is supported")
        val challenge = parameters["code_challenge"] ?: return redirectError("invalid_request", "PKCE is required: send code_challenge with code_challenge_method=S256")
        // OAuth 2.1 §4.1.1: S256 only; a missing method would mean "plain", which this server refuses.
        if (parameters["code_challenge_method"] != "S256") return redirectError("invalid_request", "code_challenge_method must be S256")
        if (!AppSignInService.isS256Challenge(challenge)) return redirectError("invalid_request", "code_challenge must be the base64url SHA-256 of the verifier (43 characters)")
        val resourceParameter = parameters["resource"]
        if (resourceParameter != null && !isOurResource(resourceParameter)) return redirectError("invalid_target", "resource must be $resource")
        val scopes = normalizeScopes(parameters["scope"])
        val now = clock.now()
        val requestId = newSecret()
        val request = PendingAuthorization(requestId, found, redirectUri, state, challenge, scopes, resource, now)
        database.transaction {
            execute(
                """INSERT INTO oauth_requests(id_hash, client_id, redirect_uri, state, code_challenge, scope, resource, created_at, expires_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                hashSecret(requestId), found.clientId, redirectUri, state, challenge, scopes.joinToString(" "), resource, now.millis(), (now + REQUEST_LIFETIME).millis(),
            )
        }
        return AuthorizeOpening.Opened(request)
    }

    /** The stored request [requestId] if it hasn't run out (its client looked up again, from the cache), else null. */
    suspend fun request(requestId: String): PendingAuthorization? {
        if (requestId.length > 128) return null
        val now = clock.now()
        val row = database.transaction {
            queryOne(
                "SELECT client_id, redirect_uri, state, code_challenge, scope, resource, created_at FROM oauth_requests WHERE id_hash = ? AND expires_at > ?",
                hashSecret(requestId), now.millis(),
            ) { row -> RequestRow(row.text(0), row.text(1), row.textOrNull(2), row.text(3), row.text(4), row.text(5), instantOf(row.long(6))) }
        } ?: return null
        val client = (clients.lookup(row.clientId) as? ClientLookup.Found)?.client ?: return null
        if (client.redirectUris.none { OAuthRedirects.matches(it, row.redirectUri) }) return null
        return PendingAuthorization(requestId, client, row.redirectUri, row.state, row.codeChallenge, scopesOf(row.scope), row.resource, row.createdAt)
    }

    /** What the consent page shows [user] for [request] (the seam the approved consent UI renders, [ConsentView]). */
    suspend fun consentView(request: PendingAuthorization, user: User): ConsentView {
        val agents = accounts.agents.agentsOf(user.id)
        val existing = database.transaction { liveConnectionsOfOwner(user.id) }.filter { it.clientId == request.client.clientId }
        val existingConnection = existing.maxByOrNull { it.createdAt }
        val trust = trustOf(request, user.id)
        return ConsentView(
            request = request,
            user = user,
            agents = agents,
            existingConnection = existingConnection,
            defaultAgentName = newAgentName(request.client.name, trust.domain, agents.map { it.name }),
            workspaces = if (user.isAdminAccount) emptyList() else consentWorkspaces(user.id),
            trust = trust,
        )
    }

    /**
     * What the consent page can vouch for (ui-oauth.md decisions 4–6): a metadata document's host was fetched over
     * https, so it is checked; a registered client's own claims are not, except that its codes can only go to its
     * redirect, so a known app's callback host counts as that app. A loopback redirect is a tool on this computer.
     * "First time" is per person: whether [userId] ever connected this domain (never what others connected).
     */
    internal suspend fun trustOf(request: PendingAuthorization, userId: UserId): ClientTrust {
        val client = request.client
        val local = request.loopbackRedirect
        val domain = if (client.kind == OAuthClientKind.MetadataDocument) client.host else request.redirectHost
        val domainApp = KnownOAuthApps.appOfDomain(domain)
        val verified = when (client.kind) {
            OAuthClientKind.MetadataDocument -> true
            OAuthClientKind.Registered -> !local && domainApp != null
        }
        val known = verified && domainApp != null
        val namedApp = KnownOAuthApps.appNamed(client.name)
        val nameMismatch = namedApp != null && namedApp !== domainApp
        val seenBefore = known || !verified || database.transaction {
            count(
                """SELECT COUNT(*) FROM oauth_connections JOIN agents ON agents.id = oauth_connections.agent_id
                   WHERE agents.owner_user_id = ? AND (oauth_connections.client_host = ? OR oauth_connections.redirect_host = ?)""",
                userId.value, domain, domain,
            ) > 0
        }
        return ClientTrust(domain, known = known, verified = verified, nameMismatch = nameMismatch, firstTime = !seenBefore, local = local)
    }

    /**
     * Where an expired request would have gone, to send the person back with `error=access_denied` ("Back to <client>"):
     * the client's name and that URL, while the run-out request is still stored and its client and redirect still
     * valid; else null (the plain expired page).
     */
    suspend fun expiredReturn(requestId: String): Pair<String, String>? {
        if (requestId.isEmpty() || requestId.length > 128) return null
        val row = database.transaction {
            queryOne("SELECT client_id, redirect_uri, state FROM oauth_requests WHERE id_hash = ?", hashSecret(requestId)) { row ->
                Triple(row.text(0), row.text(1), row.textOrNull(2))
            }
        } ?: return null
        val client = (clients.lookup(row.first) as? ClientLookup.Found)?.client ?: return null
        if (client.redirectUris.none { OAuthRedirects.matches(it, row.second) }) return null
        return client.name to OAuthRedirects.withParameters(
            row.second, listOf("error" to "access_denied", "error_description" to "The request expired.", "state" to row.third, "iss" to issuer),
        )
    }

    /**
     * "Allow" (`POST /oauth/authorize`, CSRF and `Origin` checked by the route): applies [decision] for [session]'s
     * person and sends the browser to the client with a one-time code. The admin account never consents.
     */
    suspend fun allow(requestId: String, session: AuthenticatedSession, decision: ConsentDecision): AuthorizeOutcome {
        val user = session.user
        if (user.isAdminAccount || user.status != UserStatus.Active) return AuthorizeOutcome.Refused("adminAccount")
        // guest-accounts.md Q7: a guest account connects agents only where a page share allows it.
        if (!accounts.guests.agentsAllowedFor(user.id)) return AuthorizeOutcome.Refused(io.hiki.core.accounts.GuestRefusals.GUEST_ACCOUNT)
        val request = request(requestId) ?: return AuthorizeOutcome.Expired
        val granted = if (decision.allowWrite && request.asksToWrite) setOf(OAuthScopes.READ, OAuthScopes.WRITE) else setOf(OAuthScopes.READ)
        val actor = Actor.Person(user.id, session.sessionId)
        // The agent: a new one named after the client (by default), or one of the person's own.
        var createdAgent = false
        val agent = when (val choice = decision.agent) {
            is AgentChoice.New -> when (val created = accounts.agents.createWithoutKey(user.id, choice.name, actor)) {
                is AgentChange.Done -> created.value.also { createdAgent = true }
                AgentChange.NotFound -> return AuthorizeOutcome.Refused("agentNotFound")
                is AgentChange.Refused -> return AuthorizeOutcome.Refused(created.code)
            }
            is AgentChoice.Existing -> accounts.agents.agentOf(user.id, choice.agentId) ?: return AuthorizeOutcome.Refused("agentNotFound")
        }
        val now = clock.now()
        val code = newSecret()
        val outcome = database.transaction {
            // Used up exactly once: a second Allow of the same request (a double click) finds nothing.
            val removed = update("DELETE FROM oauth_requests WHERE id_hash = ? AND expires_at > ?", hashSecret(requestId), now.millis())
            if (removed == 0L) return@transaction AuthorizeOutcome.Expired
            val existing = queryOne(
                "SELECT id, scope FROM oauth_connections WHERE agent_id = ? AND client_id = ? AND revoked_at IS NULL ORDER BY created_at DESC LIMIT 1",
                agent.id.value, request.client.clientId,
            ) { row -> row.text(0) to row.text(1) }
            val connectionId = existing?.first ?: newUuidV7()
            if (existing == null) {
                execute(
                    """INSERT INTO oauth_connections(id, agent_id, client_id, client_name, client_host, redirect_host, scope, created_at)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    connectionId, agent.id.value, request.client.clientId, request.client.name, request.client.host, request.redirectHost,
                    scopeText(granted), now.millis(),
                )
            } else {
                // A new consent of the same client and agent: its scope is what was granted now (step-up or down).
                execute(
                    "UPDATE oauth_connections SET scope = ?, client_name = ?, redirect_host = ? WHERE id = ?",
                    scopeText(granted), request.client.name, request.redirectHost, connectionId,
                )
            }
            execute(
                """INSERT INTO oauth_codes(code_hash, connection_id, family_id, client_id, redirect_uri, code_challenge, scope, resource, expires_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                hashSecret(code), connectionId, newUuidV7(), request.client.clientId, request.redirectUri, request.codeChallenge,
                scopeText(granted), request.resource, (now + CODE_LIFETIME).millis(),
            )
            val steppedUp = existing != null && OAuthScopes.WRITE !in existing.second.split(' ') && OAuthScopes.WRITE in granted
            audit(
                actor, "oauth.consented", now, "agent", agent.id.value,
                detail = mapOf(
                    "connectionId" to connectionId, "clientId" to request.client.clientId.take(200), "clientHost" to request.client.host,
                    "redirectHost" to request.redirectHost, "scope" to scopeText(granted), "newAgent" to createdAgent.toString(),
                    "stepUp" to steppedUp.toString(),
                ),
            )
            AuthorizeOutcome.Redirect(
                OAuthRedirects.withParameters(request.redirectUri, listOf("code" to code, "state" to request.state, "iss" to issuer)),
                ConnectedSummary(agent.name, createdAgent, write = OAuthScopes.WRITE in granted, steppedUp = steppedUp),
            )
        }
        if (outcome is AuthorizeOutcome.Redirect && decision.accessNow.isNotEmpty()) {
            val allowed = decision.accessNow.filterValues { it == AccessLevel.View || it == AccessLevel.Edit }
            if (allowed.isNotEmpty()) {
                val applied = applyWorkspaceGrants(user.id, agent.id, allowed)
                return outcome.copy(connected = outcome.connected?.copy(grantedWorkspaces = allowed.filterKeys { it in applied }))
            }
        }
        return outcome
    }

    /** "Cancel": the client hears `error=access_denied` (with `state` and `iss`); the request is used up. */
    suspend fun deny(requestId: String): AuthorizeOutcome {
        val request = request(requestId) ?: return AuthorizeOutcome.Expired
        val now = clock.now()
        val removed = database.transaction { update("DELETE FROM oauth_requests WHERE id_hash = ? AND expires_at > ?", hashSecret(requestId), now.millis()) }
        if (removed == 0L) return AuthorizeOutcome.Expired
        return AuthorizeOutcome.Redirect(
            OAuthRedirects.withParameters(request.redirectUri, listOf("error" to "access_denied", "error_description" to "The person declined.", "state" to request.state, "iss" to issuer)),
        )
    }

    // ---- The token endpoint ----

    /** `grant_type=authorization_code` (OAuth 2.1 §4.1.3): one-time code, same client and redirect, PKCE S256, same resource. */
    suspend fun exchangeCode(parameters: Map<String, String?>, client: ClientAddress): TokenOutcome {
        tokenLimiter.tryAcquire(client.limitKey)?.let { return limited(it) }
        val invalidGrant = TokenOutcome.Failed("invalid_grant", "The code is invalid, expired, used, or doesn't match this client, redirect URI or verifier.")
        val code = parameters["code"] ?: return TokenOutcome.Failed("invalid_request", "code is required")
        val clientId = parameters["client_id"] ?: return TokenOutcome.Failed("invalid_request", "client_id is required (public clients identify themselves)")
        val verifier = parameters["code_verifier"] ?: return TokenOutcome.Failed("invalid_request", "code_verifier is required (PKCE)")
        val redirectUri = parameters["redirect_uri"]
        val resourceParameter = parameters["resource"]
        if (resourceParameter != null && !isOurResource(resourceParameter)) return TokenOutcome.Failed("invalid_target", "resource must be $resource")
        if (code.length > 128 || !AppSignInService.isVerifier(verifier)) return invalidGrant
        val now = clock.now()
        val codeHash = hashSecret(code)
        return database.transaction {
            val row = queryOne(
                "SELECT connection_id, family_id, client_id, redirect_uri, code_challenge, scope, resource, expires_at, used_at FROM oauth_codes WHERE code_hash = ?",
                codeHash,
            ) { row -> CodeRow(row.text(0), row.text(1), row.text(2), row.text(3), row.text(4), row.text(5), row.text(6), instantOf(row.long(7)), row.longOrNull(8) != null) }
                ?: return@transaction invalidGrant
            if (row.used) {
                // OAuth 2.1 §4.1.3: a code used twice revokes what the first use issued.
                revokeFamily(row.familyId, now)
                audit(Actor.System, "oauth.codeReused", now, "oauthConnection", row.connectionId)
                return@transaction invalidGrant
            }
            execute("UPDATE oauth_codes SET used_at = ? WHERE code_hash = ?", now.millis(), codeHash)
            val expected = base64Url.encode(sha256(verifier.encodeToByteArray()))
            val verified = constantTimeEquals(expected.encodeToByteArray(), row.codeChallenge.encodeToByteArray())
            // The redirect URI of the request, exactly (RFC 6749 §4.1.3; RFC 8252: the loopback port too).
            val sameRedirect = redirectUri == row.redirectUri
            if (now >= row.expiresAt || !verified || clientId != row.clientId || !sameRedirect) return@transaction invalidGrant
            val connection = liveConnection(row.connectionId) ?: return@transaction invalidGrant
            val scopes = scopesOf(row.scope) intersect connection.scopes
            val issued = issueTokens(connection, row.familyId, scopes, row.resource, now)
            audit(
                Actor.Agent(connection.agentId, connection.ownerUserId, "oauth:${connection.id}"), "oauth.tokenIssued", now, "oauthConnection", connection.id,
                detail = mapOf("agentId" to connection.agentId.value, "grant" to "authorization_code", "scope" to scopeText(scopes)),
            )
            issued
        }
    }

    /** `grant_type=refresh_token` (OAuth 2.1 §4.3): rotation, reuse detection, the same client, at most the granted scope. */
    suspend fun refresh(parameters: Map<String, String?>, client: ClientAddress): TokenOutcome {
        tokenLimiter.tryAcquire(client.limitKey)?.let { return limited(it) }
        val invalidGrant = TokenOutcome.Failed("invalid_grant", "The refresh token is invalid, expired or revoked. Connect again.")
        val presented = parameters["refresh_token"] ?: return TokenOutcome.Failed("invalid_request", "refresh_token is required")
        val clientId = parameters["client_id"] ?: return TokenOutcome.Failed("invalid_request", "client_id is required (public clients identify themselves)")
        val resourceParameter = parameters["resource"]
        if (resourceParameter != null && !isOurResource(resourceParameter)) return TokenOutcome.Failed("invalid_target", "resource must be $resource")
        if (!presented.startsWith(OAuthTokenPrefixes.REFRESH_TOKEN_PREFIX) || presented.length > MAX_TOKEN_LENGTH) return invalidGrant
        val now = clock.now()
        val tokenHash = hashSecret(presented)
        return database.transaction {
            val row = queryOne(
                "SELECT connection_id, family_id, scope, resource, expires_at, rotated_at, revoked_at FROM oauth_tokens WHERE token_hash = ? AND kind = ?",
                tokenHash, REFRESH_KIND,
            ) { row -> RefreshRow(row.text(0), row.text(1), row.text(2), row.text(3), instantOf(row.long(4)), instantOrNull(row.longOrNull(5)), row.longOrNull(6) != null) }
                ?: return@transaction invalidGrant
            if (row.revoked || now >= row.expiresAt) return@transaction invalidGrant
            if (row.rotatedAt != null) {
                // Reuse of a rotated token: within the grace a client's own concurrent refresh, else theft (revoke the family).
                if (now - row.rotatedAt >= REUSE_GRACE) {
                    revokeFamily(row.familyId, now)
                    audit(Actor.System, "oauth.refreshReused", now, "oauthConnection", row.connectionId)
                }
                return@transaction invalidGrant
            }
            val connection = liveConnection(row.connectionId) ?: return@transaction invalidGrant
            if (connection.clientId != clientId) return@transaction invalidGrant
            val allowed = scopesOf(row.scope) intersect connection.scopes
            val requested = parameters["scope"]?.let { scopesOf(it).filter { scope -> scope in RESOURCE_SCOPES }.toSet() }
            if (requested != null && !allowed.containsAll(requested)) return@transaction TokenOutcome.Failed("invalid_scope", "A refresh can't widen the granted scope.")
            val scopes = normalizeGranted(requested ?: allowed)
            execute("UPDATE oauth_tokens SET rotated_at = ? WHERE token_hash = ?", now.millis(), tokenHash)
            issueTokens(connection, row.familyId, scopes, row.resource, now)
        }
    }

    private fun AccountsSql.issueTokens(connection: LiveConnection, familyId: String, scopes: Set<String>, tokenResource: String, now: Instant): TokenOutcome.Issued {
        val accessToken = OAuthTokenPrefixes.ACCESS_TOKEN_PREFIX + newSecret()
        val refreshToken = OAuthTokenPrefixes.REFRESH_TOKEN_PREFIX + newSecret()
        val insert = """INSERT INTO oauth_tokens(token_hash, kind, connection_id, family_id, scope, resource, created_at, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)"""
        execute(insert, hashSecret(accessToken), ACCESS_KIND, connection.id, familyId, scopeText(scopes), tokenResource, now.millis(), (now + ACCESS_TOKEN_LIFETIME).millis())
        execute(insert, hashSecret(refreshToken), REFRESH_KIND, connection.id, familyId, scopeText(scopes), tokenResource, now.millis(), (now + REFRESH_TOKEN_IDLE).millis())
        return TokenOutcome.Issued(accessToken, refreshToken, ACCESS_TOKEN_LIFETIME.inWholeSeconds, scopes)
    }

    private fun limited(wait: Duration) = TokenOutcome.Failed("temporarily_unavailable", "Too many requests from your network; try again later.", status = 429, retryAfter = wait)

    // ---- Revocation (RFC 7009) ----

    /**
     * `POST /oauth/revoke`: a refresh token revokes its whole family (and the access tokens issued with it); an access
     * token itself. Unknown tokens and another client's tokens are ignored (RFC 7009 §2.2: always 200).
     */
    suspend fun revoke(token: String, clientId: String?, client: ClientAddress): Duration? {
        tokenLimiter.tryAcquire(client.limitKey)?.let { return it }
        if (token.length > MAX_TOKEN_LENGTH) return null
        val now = clock.now()
        database.transaction {
            val row = queryOne(
                """SELECT oauth_tokens.kind, oauth_tokens.family_id, oauth_connections.client_id, oauth_connections.id
                   FROM oauth_tokens JOIN oauth_connections ON oauth_connections.id = oauth_tokens.connection_id
                   WHERE oauth_tokens.token_hash = ? AND oauth_tokens.revoked_at IS NULL""",
                hashSecret(token),
            ) { row -> listOf(row.text(0), row.text(1), row.text(2), row.text(3)) } ?: return@transaction
            if (clientId != null && clientId != row[2]) return@transaction
            if (row[0] == REFRESH_KIND) revokeFamily(row[1], now) else execute("UPDATE oauth_tokens SET revoked_at = ? WHERE token_hash = ?", now.millis(), hashSecret(token))
            audit(Actor.System, "oauth.tokenRevoked", now, "oauthConnection", row[3], detail = mapOf("kind" to row[0], "by" to "client"))
        }
        return null
    }

    private fun AccountsSql.revokeFamily(familyId: String, now: Instant) {
        execute("UPDATE oauth_tokens SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL", now.millis(), familyId)
    }

    // ---- The resource: `/mcp` ----

    /**
     * The agent a presented access token acts as, or null (401): unknown, expired or revoked token; issued for another
     * audience than [expectedResource] (RFC 8707: "MUST validate tokens were issued specifically for them"); its
     * connection revoked; the agent deleted; its owner not an active person. Scopes are the token's within the
     * connection's current ones (a later consent that lowers them takes effect at once).
     */
    suspend fun authenticate(accessToken: String, expectedResource: String = resource): OAuthAccess? {
        if (!accessToken.startsWith(OAuthTokenPrefixes.ACCESS_TOKEN_PREFIX) || accessToken.length > MAX_TOKEN_LENGTH) return null
        val now = clock.now()
        val tokenHash = hashSecret(accessToken)
        return database.transaction {
            val row = queryOne(
                """SELECT oauth_tokens.token_hash, oauth_tokens.scope, oauth_tokens.resource, oauth_tokens.expires_at, oauth_connections.id,
                   oauth_connections.scope, oauth_connections.last_used_at, agents.id, agents.owner_user_id
                   FROM oauth_tokens
                   JOIN oauth_connections ON oauth_connections.id = oauth_tokens.connection_id
                   JOIN agents ON agents.id = oauth_connections.agent_id
                   JOIN users ON users.id = agents.owner_user_id
                   WHERE oauth_tokens.token_hash = ? AND oauth_tokens.kind = ? AND oauth_tokens.revoked_at IS NULL
                   AND oauth_connections.revoked_at IS NULL AND agents.deleted_at IS NULL
                   AND users.status = 'Active' AND users.kind = 'person'""",
                tokenHash, ACCESS_KIND,
            ) { row ->
                AccessRow(
                    row.text(0), row.text(1), row.text(2), instantOf(row.long(3)), row.text(4), row.text(5), instantOrNull(row.longOrNull(6)),
                    AgentId(row.text(7)), UserId(row.text(8)),
                )
            } ?: return@transaction null
            if (!constantTimeEquals(row.storedHash.encodeToByteArray(), tokenHash.encodeToByteArray()) || now >= row.expiresAt) return@transaction null
            if (!sameResource(row.resource, expectedResource)) return@transaction null
            if (row.lastUsedAt == null || now - row.lastUsedAt >= LAST_USED_GRANULARITY) {
                execute("UPDATE oauth_connections SET last_used_at = ? WHERE id = ?", now.millis(), row.connectionId)
            }
            OAuthAccess(row.agentId, row.ownerUserId, row.connectionId, normalizeGranted(scopesOf(row.tokenScope) intersect scopesOf(row.connectionScope)))
        }
    }

    // ---- Connections (Account → Agents; the agents overviews) ----

    /** [ownerUserId]'s agent [agentId]'s live connections, newest first; null if it isn't their live agent. */
    suspend fun connectionsOf(ownerUserId: UserId, agentId: AgentId): List<OAuthConnection>? {
        accounts.agents.agentOf(ownerUserId, agentId) ?: return null
        return database.transaction { liveConnectionsOfOwner(ownerUserId) }.filter { it.agentId == agentId }
    }

    /** Live connection counts and their last use, per agent (Account → Agents, the Owners'/Admins' agents overview). */
    suspend fun connectionStats(agentIds: Collection<AgentId>): Map<AgentId, Pair<Int, Instant?>> {
        if (agentIds.isEmpty()) return emptyMap()
        val wanted = agentIds.map { it.value }.toSet()
        return database.transaction {
            query("SELECT agent_id, COUNT(*), MAX(last_used_at) FROM oauth_connections WHERE revoked_at IS NULL GROUP BY agent_id") { row ->
                Triple(row.text(0), row.long(1).toInt(), instantOrNull(row.longOrNull(2)))
            }
        }.filter { it.first in wanted }.associate { AgentId(it.first) to (it.second to it.third) }
    }

    /**
     * Live connections per agent for the Owners'/Admins' agents overview (ui-oauth.md screen 6): how many, their last
     * use, and the checked domains they came from ("Connected via claude.ai"; a loopback one by its client's name).
     */
    suspend fun connectionOverview(agentIds: Collection<AgentId>): Map<AgentId, ConnectionOverview> {
        if (agentIds.isEmpty()) return emptyMap()
        val wanted = agentIds.map { it.value }.toSet()
        val rows = database.transaction {
            query(
                "SELECT agent_id, client_name, client_host, redirect_host, last_used_at, client_id FROM oauth_connections WHERE revoked_at IS NULL ORDER BY created_at",
            ) { row -> listOf(row.text(0), row.text(1), row.text(2), row.text(3), row.text(5)) to instantOrNull(row.longOrNull(4)) }
        }.filter { it.first[0] in wanted }
        return rows.groupBy { AgentId(it.first[0]) }.mapValues { (_, connections) ->
            ConnectionOverview(
                count = connections.size,
                lastUsedAt = connections.mapNotNull { it.second }.maxOrNull(),
                via = connections.map { (fields, _) ->
                    val (_, clientName, clientHost, redirectHost, clientId) = fields
                    // A registered client's stored host may be its unchecked `client_uri` (connections made before the
                    // 2026-11-28 security review, O4): its redirect host is what was checked.
                    val registered = clientId.startsWith(OAuthClientRegistry.REGISTERED_CLIENT_PREFIX)
                    when {
                        OAuthRedirects.isLoopback("http://$redirectHost/") -> clientName
                        clientHost.isNotEmpty() && !registered -> clientHost
                        else -> redirectHost
                    }
                }.distinct(),
            )
        }
    }

    /** Disconnect: the connection ends and every token issued for it stops at once. False if it isn't the owner's. */
    suspend fun disconnect(ownerUserId: UserId, agentId: AgentId, connectionId: String, actor: Actor): Boolean {
        val now = clock.now()
        return database.transaction {
            val owned = queryOne(
                """SELECT oauth_connections.id FROM oauth_connections JOIN agents ON agents.id = oauth_connections.agent_id
                   WHERE oauth_connections.id = ? AND agents.id = ? AND agents.owner_user_id = ? AND agents.deleted_at IS NULL
                   AND oauth_connections.revoked_at IS NULL""",
                connectionId, agentId.value, ownerUserId.value,
            ) { it.text(0) } ?: return@transaction false
            revokeConnections(listOf(owned), now)
            audit(actor, "oauth.disconnected", now, "oauthConnection", owned, detail = mapOf("agentId" to agentId.value))
            true
        }
    }

    /** Revokes every live connection of [agentIds] in the caller's transaction (their agents were deleted). */
    internal fun AccountsSql.revokeConnectionsOfAgents(agentIds: Collection<AgentId>, now: Instant) {
        for (agentId in agentIds) {
            val ids = query("SELECT id FROM oauth_connections WHERE agent_id = ? AND revoked_at IS NULL", agentId.value) { it.text(0) }
            revokeConnections(ids, now)
        }
    }

    /** Revokes every live connection of [ownerUserId]'s agents in the caller's transaction (disabled or deleted). */
    internal fun AccountsSql.revokeConnectionsOfOwner(ownerUserId: UserId, actor: Actor, now: Instant) {
        val ids = query(
            """SELECT oauth_connections.id FROM oauth_connections JOIN agents ON agents.id = oauth_connections.agent_id
               WHERE agents.owner_user_id = ? AND oauth_connections.revoked_at IS NULL""",
            ownerUserId.value,
        ) { it.text(0) }
        revokeConnections(ids, now)
        if (ids.isNotEmpty()) audit(actor, "oauth.disconnected", now, "user", ownerUserId.value, detail = mapOf("count" to ids.size.toString(), "reason" to "owner"))
    }

    private fun AccountsSql.revokeConnections(connectionIds: List<String>, now: Instant) {
        for (connectionId in connectionIds) {
            execute("UPDATE oauth_connections SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", now.millis(), connectionId)
            execute("UPDATE oauth_tokens SET revoked_at = ? WHERE connection_id = ? AND revoked_at IS NULL", now.millis(), connectionId)
        }
    }

    private fun AccountsSql.liveConnectionsOfOwner(ownerUserId: UserId): List<OAuthConnection> = query(
        """SELECT oauth_connections.id, oauth_connections.agent_id, oauth_connections.client_id, oauth_connections.client_name,
           oauth_connections.client_host, oauth_connections.redirect_host, oauth_connections.scope, oauth_connections.created_at,
           oauth_connections.last_used_at FROM oauth_connections JOIN agents ON agents.id = oauth_connections.agent_id
           WHERE agents.owner_user_id = ? AND agents.deleted_at IS NULL AND oauth_connections.revoked_at IS NULL
           ORDER BY oauth_connections.created_at DESC""",
        ownerUserId.value,
    ) { row ->
        OAuthConnection(
            row.text(0), AgentId(row.text(1)), row.text(2), row.text(3), row.text(4), row.text(5), scopesOf(row.text(6)),
            instantOf(row.long(7)), instantOrNull(row.longOrNull(8)),
        )
    }

    private class LiveConnection(val id: String, val agentId: AgentId, val ownerUserId: UserId, val clientId: String, val scopes: Set<String>)

    /** The connection if it, its agent and its owner (an active person) are live. */
    private fun AccountsSql.liveConnection(connectionId: String): LiveConnection? = queryOne(
        """SELECT oauth_connections.id, agents.id, agents.owner_user_id, oauth_connections.client_id, oauth_connections.scope
           FROM oauth_connections JOIN agents ON agents.id = oauth_connections.agent_id JOIN users ON users.id = agents.owner_user_id
           WHERE oauth_connections.id = ? AND oauth_connections.revoked_at IS NULL AND agents.deleted_at IS NULL
           AND users.status = 'Active' AND users.kind = 'person'""",
        connectionId,
    ) { row -> LiveConnection(row.text(0), AgentId(row.text(1)), UserId(row.text(2)), row.text(3), scopesOf(row.text(4))) }

    /** Removes run-out requests, codes and tokens (an hour after expiry), and prunes clients. Called by [Accounts.maintenance]. */
    internal fun AccountsSql.maintenance(now: Instant) {
        execute("DELETE FROM oauth_requests WHERE expires_at <= ?", now.millis())
        execute("DELETE FROM oauth_codes WHERE expires_at <= ?", (now - 1.hours).millis())
        execute("DELETE FROM oauth_tokens WHERE expires_at <= ? OR revoked_at <= ?", (now - 1.hours).millis(), (now - 1.days).millis())
        with(clients) { pruneClients(now) }
    }

    /** True if [candidate] names our resource: the canonical URI, scheme and host compared without case (MCP "Canonical Server URI"). */
    fun isOurResource(candidate: String): Boolean = sameResource(candidate, resource)

    private fun sameResource(candidate: String, expected: String): Boolean {
        val schemeAndHost = expected.substringBefore("/mcp")
        if (!candidate.startsWith(schemeAndHost, ignoreCase = true)) return false
        return candidate.substring(schemeAndHost.length) == expected.substring(schemeAndHost.length)
    }

    private class RequestRow(
        val clientId: String, val redirectUri: String, val state: String?, val codeChallenge: String, val scope: String, val resource: String,
        val createdAt: Instant,
    )

    private class CodeRow(
        val connectionId: String, val familyId: String, val clientId: String, val redirectUri: String, val codeChallenge: String,
        val scope: String, val resource: String, val expiresAt: Instant, val used: Boolean,
    )

    private class RefreshRow(val connectionId: String, val familyId: String, val scope: String, val resource: String, val expiresAt: Instant, val rotatedAt: Instant?, val revoked: Boolean)

    private class AccessRow(
        val storedHash: String, val tokenScope: String, val resource: String, val expiresAt: Instant, val connectionId: String,
        val connectionScope: String, val lastUsedAt: Instant?, val agentId: AgentId, val ownerUserId: UserId,
    )

    companion object {
        val REQUEST_LIFETIME: Duration = 10.minutes
        val CODE_LIFETIME: Duration = 60.seconds
        val ACCESS_TOKEN_LIFETIME: Duration = 1.hours
        val REFRESH_TOKEN_IDLE: Duration = 90.days
        val REUSE_GRACE: Duration = 30.seconds
        private val LAST_USED_GRANULARITY = 1.minutes
        const val MAX_STATE_LENGTH = 2_000
        private const val MAX_TOKEN_LENGTH = 128
        private const val ACCESS_KIND = "access"
        private const val REFRESH_KIND = "refresh"
        private val RESOURCE_SCOPES = setOf(OAuthScopes.READ, OAuthScopes.WRITE)

        private fun scopesOf(text: String): Set<String> = text.split(' ').filter { it.isNotEmpty() }.toSet()

        /**
         * The name of a new agent for a client called [clientName] (ui-oauth.md decision 3): the client's name, or
         * "<name> (<domain>)" when the person already has an agent of that name ("Claude (claude.ai)").
         */
        internal fun newAgentName(clientName: String, domain: String, takenNames: List<String>): String {
            val maxLength = io.hiki.core.accounts.AgentLimits.MAX_NAME_LENGTH
            val base = AgentDirectory.normalizeName(clientName.take(maxLength)) ?: "Connected app"
            if (takenNames.none { it.equals(base, ignoreCase = true) } || domain.isEmpty()) return base
            val suffix = " ($domain)"
            return AgentDirectory.normalizeName(base.take((maxLength - suffix.length).coerceAtLeast(1)).trimEnd() + suffix) ?: base
        }

        /** `hiki:read`, plus `hiki:write` when granted (in that order). */
        fun scopeText(scopes: Set<String>): String = OAuthScopes.RESOURCE.filter { it in scopes }.joinToString(" ")

        /** [scopes] with `hiki:read` always present (write implies read). */
        private fun normalizeGranted(scopes: Set<String>): Set<String> =
            if (OAuthScopes.WRITE in scopes) setOf(OAuthScopes.READ, OAuthScopes.WRITE) else setOf(OAuthScopes.READ)

        /**
         * A request's `scope` (RFC 6749 §3.3): unknown values are ignored (the authorization server may), `offline_access`
         * is kept, `hiki:write` implies `hiki:read`, and without any Hiki scope it is `hiki:read` (least privilege).
         */
        fun normalizeScopes(requested: String?): Set<String> {
            val values = requested?.split(' ')?.filter { it.isNotEmpty() }?.toSet().orEmpty()
            val result = LinkedHashSet<String>()
            result += OAuthScopes.READ
            if (OAuthScopes.WRITE in values) result += OAuthScopes.WRITE
            if (OAuthScopes.OFFLINE_ACCESS in values) result += OAuthScopes.OFFLINE_ACCESS
            return result
        }
    }
}
