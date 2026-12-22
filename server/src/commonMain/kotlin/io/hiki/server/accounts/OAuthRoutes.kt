package io.hiki.server.accounts

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AgentId
import io.hiki.core.accounts.OAuthScopes
import io.hiki.server.JsonLimits
import io.hiki.server.ServerSecurity
import io.hiki.server.crypto.constantTimeEquals
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** RFC 9728 protected resource metadata of `/mcp`. */
@Serializable
internal class ProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers") val authorizationServers: List<String>,
    @SerialName("scopes_supported") val scopesSupported: List<String>,
    @SerialName("bearer_methods_supported") val bearerMethodsSupported: List<String>,
    @SerialName("resource_name") val resourceName: String,
)

/** RFC 8414 authorization server metadata (with RFC 9207's and CIMD's fields). */
@Serializable
internal class AuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint") val authorizationEndpoint: String,
    @SerialName("token_endpoint") val tokenEndpoint: String,
    @SerialName("registration_endpoint") val registrationEndpoint: String,
    @SerialName("revocation_endpoint") val revocationEndpoint: String,
    @SerialName("scopes_supported") val scopesSupported: List<String>,
    @SerialName("response_types_supported") val responseTypesSupported: List<String>,
    @SerialName("response_modes_supported") val responseModesSupported: List<String>,
    @SerialName("grant_types_supported") val grantTypesSupported: List<String>,
    @SerialName("token_endpoint_auth_methods_supported") val tokenEndpointAuthMethodsSupported: List<String>,
    @SerialName("revocation_endpoint_auth_methods_supported") val revocationEndpointAuthMethodsSupported: List<String>,
    @SerialName("code_challenge_methods_supported") val codeChallengeMethodsSupported: List<String>,
    @SerialName("authorization_response_iss_parameter_supported") val authorizationResponseIssParameterSupported: Boolean,
    @SerialName("client_id_metadata_document_supported") val clientIdMetadataDocumentSupported: Boolean,
)

/** RFC 6749 §5.1. */
@Serializable
internal class OAuthTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String,
    @SerialName("expires_in") val expiresIn: Long,
    @SerialName("refresh_token") val refreshToken: String,
    val scope: String,
) {
    override fun toString(): String = "OAuthTokenResponse(scope=$scope)"
}

/** RFC 6749 §5.2 (and RFC 7591 §3.2.2). */
@Serializable
internal class OAuthErrorResponse(val error: String, @SerialName("error_description") val errorDescription: String? = null)

/** RFC 7591 §3.2.1: a public client, no secret. */
@Serializable
internal class ClientRegistrationResponse(
    @SerialName("client_id") val clientId: String,
    @SerialName("client_id_issued_at") val clientIdIssuedAt: Long,
    @SerialName("client_name") val clientName: String,
    @SerialName("redirect_uris") val redirectUris: List<String>,
    @SerialName("grant_types") val grantTypes: List<String>,
    @SerialName("response_types") val responseTypes: List<String>,
    @SerialName("token_endpoint_auth_method") val tokenEndpointAuthMethod: String,
    @SerialName("client_uri") val clientUri: String? = null,
)

@Serializable
internal class EmptyOAuthBody

/**
 * **The OAuth 2.1 authorization server of the MCP endpoint** (M9.8, docs/accounts.md "MCP" → "OAuth"; checked against
 * the MCP authorization spec 2025-11-25 and 2026-07-28, RFC 9728, RFC 8414, RFC 8707, RFC 9207, RFC 7591, RFC 7009,
 * draft-ietf-oauth-client-id-metadata-document, Anthropic's and OpenAI's connector docs). Hosted mode only.
 *
 * | Route | Who | What it does |
 * |---|---|---|
 * | `GET /.well-known/oauth-protected-resource/mcp` (and at the root) | any | RFC 9728 metadata of `/mcp` |
 * | `GET /.well-known/oauth-authorization-server` | any | RFC 8414 metadata |
 * | `GET /oauth/authorize?response_type=code&client_id&redirect_uri&code_challenge&code_challenge_method=S256[&state][&scope][&resource]` | any | validated: 303 `/oauth/authorize?request=<id>`; a bad client or redirect: 400 page (never a redirect); anything else: 303 to the redirect with `error`, `state`, `iss` |
 * | `GET /oauth/authorize?request=<id>` | person | signed out: 303 `/login?next=…`; the consent page; 410 expired |
 * | `GET /oauth/authorize?request=<id>&agent=choose` | person | the consent page with the person's agents listed ("Change" without script) |
 * | `POST /oauth/authorize` `request`, `csrf`, `action`, `agent`, `agentName`, `allowWrite`, `accessmode`, `access:<workspaceId>` | person (CSRF, `Origin`) | the Connected / Not connected page, which goes on to the client with `code`, `state`, `iss` (or `error=access_denied`): `refresh` and a link |
 * | `POST /oauth/token` (form) | client | `authorization_code` (PKCE S256) or `refresh_token` (rotating): tokens, or RFC 6749 errors |
 * | `POST /oauth/register` (JSON) | any | RFC 7591: a public client (201), deprecated but still used |
 * | `POST /oauth/revoke` (form) | client | RFC 7009: always 200 |
 */
internal fun Route.oauthRoutes(accounts: Accounts, security: ServerSecurity) {
    val oauth = accounts.oauth
    val host = Url(accounts.config.publicOrigin).hostWithPortIfSpecified

    suspend fun context(): AuthPages.Context {
        val setting = accounts.admin.serverNameSetting()
        return AuthPages.Context(setting ?: accounts.config.serverName, named = setting != null, host = host, iconUrl = accounts.serverIcon?.current()?.url)
    }

    fun ApplicationCall.client() = security.clientAddress(this)

    val protectedResource = ProtectedResourceMetadata(
        resource = oauth.resource,
        authorizationServers = listOf(oauth.issuer),
        scopesSupported = OAuthScopes.RESOURCE,
        bearerMethodsSupported = listOf("header"),
        resourceName = "Hiki",
    )
    get("/.well-known/oauth-protected-resource/mcp") { call.respondAuthJson(ProtectedResourceMetadata.serializer(), protectedResource) }
    get("/.well-known/oauth-protected-resource") { call.respondAuthJson(ProtectedResourceMetadata.serializer(), protectedResource) }
    get("/.well-known/oauth-authorization-server") {
        call.respondAuthJson(
            AuthorizationServerMetadata.serializer(),
            AuthorizationServerMetadata(
                issuer = oauth.issuer,
                authorizationEndpoint = "${oauth.issuer}$AUTHORIZE_PATH",
                tokenEndpoint = "${oauth.issuer}$TOKEN_PATH",
                registrationEndpoint = "${oauth.issuer}$REGISTER_PATH",
                revocationEndpoint = "${oauth.issuer}$REVOKE_PATH",
                scopesSupported = OAuthScopes.RESOURCE + OAuthScopes.OFFLINE_ACCESS,
                responseTypesSupported = listOf("code"),
                responseModesSupported = listOf("query"),
                grantTypesSupported = listOf("authorization_code", "refresh_token"),
                tokenEndpointAuthMethodsSupported = listOf("none"),
                revocationEndpointAuthMethodsSupported = listOf("none"),
                codeChallengeMethodsSupported = listOf("S256"),
                authorizationResponseIssParameterSupported = true,
                // Only when this server can fetch documents (accounts.md "OAuth": not the native build yet); else clients use DCR.
                clientIdMetadataDocumentSupported = oauth.clients.metadataDocumentsSupported,
            ),
        )
    }

    // ---- The authorization endpoint ----

    get(AUTHORIZE_PATH) {
        if (accounts.isSetupRequired()) return@get call.respondAuthPage(AuthPages.notSetUp(context()), HttpStatusCode.ServiceUnavailable)
        val query = call.request.queryParameters
        val requestId = query["request"]
        if (requestId == null) {
            val parameters = AUTHORIZE_PARAMETERS.associateWith { name -> query[name] }
            return@get when (val opening = oauth.open(parameters, call.client())) {
                is AuthorizeOpening.Opened -> call.respondSeeOther("$AUTHORIZE_PATH?request=${opening.request.id}")
                is AuthorizeOpening.Invalid -> call.respondAuthPage(OAuthPages.invalidRequest(context()), HttpStatusCode.BadRequest)
                is AuthorizeOpening.RedirectError -> call.respondSeeOther(opening.url)
                is AuthorizeOpening.Limited -> {
                    val refused = Refused(AuthRefusal.RateLimited, opening.retryAfter)
                    call.respondAuthPage(OAuthPages.limited(context(), refused), HttpStatusCode.TooManyRequests, retryAfter = opening.retryAfter)
                }
            }
        }
        val request = oauth.request(requestId)
            ?: return@get call.respondAuthPage(OAuthPages.expired(context(), oauth.expiredReturn(requestId)), HttpStatusCode.Gone)
        val consentPath = "$AUTHORIZE_PATH?request=${request.id}"
        val session = security.personSession(call) ?: return@get call.respondSeeOther("/login?next=" + consentPath.encodeURLParameter())
        if (session.user.isAdminAccount) {
            return@get call.respondAuthPage(OAuthPages.notForThisAccount(context(), request.client.name, consentPath), HttpStatusCode.Forbidden)
        }
        // A connection outlives the session that made it: its password must be fresh, as for other lasting grants
        // (security review 2026-11-28 O3: a stolen session could mint a 90-day connection).
        if (!accounts.sessions.hasRecentAuth(session)) return@get call.respondSeeOther("/reauth?next=" + consentPath.encodeURLParameter())
        // Decision 1 without script: "Change" loads the same page with the person's agents listed.
        val chooseAgent = query["agent"] == "choose"
        call.respondAuthPage(
            OAuthPages.consent(context(), session.session.csrfToken, oauth.consentView(request, session.user), chooseAgent = chooseAgent),
            formActionSource = originOf(request.redirectUri),
        )
    }

    post(AUTHORIZE_PATH) {
        if (!call.request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            return@post call.respondAuthPage(AuthPages.unsupportedForm(context()), HttpStatusCode.UnsupportedMediaType)
        }
        val parameters = call.receiveParameters()
        val requestId = parameters["request"].orEmpty()
        val session = security.personSession(call)
            ?: return@post call.respondSeeOther("/login?next=" + "$AUTHORIZE_PATH?request=$requestId".encodeURLParameter())
        // CSRF: the session's token (the `Origin` rule is HostOriginGuard's, as for every cookie POST, A35).
        if (!constantTimeEquals(parameters["csrf"].orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) {
            return@post call.respondAuthPage(AuthPages.formExpired(context()), HttpStatusCode.Forbidden)
        }
        if (session.user.isAdminAccount) return@post call.respondAuthPage(OAuthPages.notForThisAccount(context()), HttpStatusCode.Forbidden)
        // The client as the request names it, for the page after (the request is used up by Allow or Cancel).
        val pending = oauth.request(requestId)
        if (parameters["action"] == "allow" && !accounts.sessions.hasRecentAuth(session)) {
            return@post call.respondSeeOther("/reauth?next=" + "$AUTHORIZE_PATH?request=$requestId".encodeURLParameter())
        }
        val outcome = if (parameters["action"] == "allow") oauth.allow(requestId, session, decisionOf(parameters)) else oauth.deny(requestId)
        when (outcome) {
            // ui-oauth.md screen 4: "Connected" or "Not connected", then on to the client (refresh, and a link).
            is AuthorizeOutcome.Redirect -> {
                if (pending == null) return@post call.respondSeeOther(outcome.url)
                val trust = oauth.trustOf(pending, session.user.id)
                val connected = outcome.connected
                val page = if (connected != null) {
                    val names = if (connected.grantedWorkspaces.isEmpty()) emptyMap() else oauth.consentWorkspaces(session.user.id).associate { it.workspaceId to it.name }
                    OAuthPages.connected(context(), pending.client.name, trust, connected, names, outcome.url)
                } else {
                    OAuthPages.cancelled(context(), pending.client.name, trust, outcome.url)
                }
                call.respondAuthPage(page, formActionSource = originOf(pending.redirectUri))
            }
            AuthorizeOutcome.Expired -> call.respondAuthPage(OAuthPages.expired(context(), oauth.expiredReturn(requestId)), HttpStatusCode.Gone)
            is AuthorizeOutcome.Refused -> {
                val request = oauth.request(requestId) ?: return@post call.respondAuthPage(OAuthPages.expired(context()), HttpStatusCode.Gone)
                call.respondAuthPage(
                    OAuthPages.consent(context(), session.session.csrfToken, oauth.consentView(request, session.user), refusal = outcome.reason),
                    HttpStatusCode.UnprocessableEntity, formActionSource = originOf(request.redirectUri),
                )
            }
        }
    }

    // ---- The token endpoint ----

    post(TOKEN_PATH) {
        if (!call.request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            return@post call.respondOAuthError(TokenOutcome.Failed("invalid_request", "Send the parameters as application/x-www-form-urlencoded."))
        }
        val form = call.receiveParameters()
        val parameters = TOKEN_PARAMETERS.associateWith { name -> form.single(name) }
        if (TOKEN_PARAMETERS.any { form.getAll(it).orEmpty().size > 1 }) {
            return@post call.respondOAuthError(TokenOutcome.Failed("invalid_request", "A parameter was sent more than once."))
        }
        val outcome = when (parameters["grant_type"]) {
            "authorization_code" -> oauth.exchangeCode(parameters, call.client())
            "refresh_token" -> oauth.refresh(parameters, call.client())
            null -> TokenOutcome.Failed("invalid_request", "grant_type is required")
            else -> TokenOutcome.Failed("unsupported_grant_type", "Use authorization_code or refresh_token.")
        }
        when (outcome) {
            is TokenOutcome.Issued -> {
                call.response.header(HttpHeaders.Pragma, "no-cache")
                call.respondAuthJson(
                    OAuthTokenResponse.serializer(),
                    OAuthTokenResponse(outcome.accessToken, "Bearer", outcome.expiresIn, outcome.refreshToken, OAuthService.scopeText(outcome.scopes)),
                )
            }
            is TokenOutcome.Failed -> call.respondOAuthError(outcome)
        }
    }

    // ---- Dynamic Client Registration (RFC 7591) ----

    post(REGISTER_PATH) {
        oauth.registerLimiter.tryAcquire(call.client().limitKey)?.let { wait ->
            return@post call.respondOAuthError(TokenOutcome.Failed("temporarily_unavailable", "Too many registrations from your network; try again later.", 429, wait))
        }
        if (!call.request.contentType().match(ContentType.Application.Json)) {
            return@post call.respondOAuthError(TokenOutcome.Failed("invalid_client_metadata", "Send the client metadata as application/json."))
        }
        val text = call.receiveText()
        if (text.length > MAX_REGISTRATION_BYTES || JsonLimits.exceedsJsonDepth(text, maxDepth = 8)) {
            return@post call.respondOAuthError(TokenOutcome.Failed("invalid_client_metadata", "The client metadata is too large."))
        }
        val document = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: return@post call.respondOAuthError(TokenOutcome.Failed("invalid_client_metadata", "The body must be a JSON object."))
        when (val registration = oauth.clients.register(document)) {
            is ClientRegistration.Registered -> call.respondAuthJson(
                ClientRegistrationResponse.serializer(),
                ClientRegistrationResponse(
                    clientId = registration.client.clientId, clientIdIssuedAt = registration.issuedAt.epochSeconds, clientName = registration.client.name,
                    redirectUris = registration.client.redirectUris, grantTypes = registration.grantTypes, responseTypes = listOf("code"),
                    tokenEndpointAuthMethod = "none", clientUri = registration.client.clientUri,
                ),
                HttpStatusCode.Created,
            )
            is ClientRegistration.Refused -> call.respondOAuthError(
                TokenOutcome.Failed(registration.error, registration.description, if (registration.error == "temporarily_unavailable") 503 else 400),
            )
        }
    }

    // ---- Revocation (RFC 7009) ----

    post(REVOKE_PATH) {
        if (!call.request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            return@post call.respondOAuthError(TokenOutcome.Failed("invalid_request", "Send the parameters as application/x-www-form-urlencoded."))
        }
        val form = call.receiveParameters()
        val token = form.single("token") ?: return@post call.respondOAuthError(TokenOutcome.Failed("invalid_request", "token is required"))
        oauth.revoke(token, form.single("client_id"), call.client())?.let { wait ->
            return@post call.respondOAuthError(TokenOutcome.Failed("temporarily_unavailable", "Too many requests from your network; try again later.", 429, wait))
        }
        call.respondAuthJson(EmptyOAuthBody.serializer(), EmptyOAuthBody())
    }
}

private suspend fun ApplicationCall.respondOAuthError(failure: TokenOutcome.Failed) {
    failure.retryAfter?.let { response.header(HttpHeaders.RetryAfter, it.inWholeSeconds.coerceAtLeast(1).toString()) }
    response.header(HttpHeaders.Pragma, "no-cache")
    respondAuthJson(OAuthErrorResponse.serializer(), OAuthErrorResponse(failure.error, failure.description), HttpStatusCode.fromValue(failure.status))
}

/** A form parameter sent at most once (RFC 6749 §3.1: parameters MUST NOT be included more than once), else null. */
private fun Parameters.single(name: String): String? = getAll(name)?.singleOrNull()

/**
 * What the consent form decided (the [ConsentDecision] fields; see [OAuthPages.consent]). Whole-workspace access is
 * read only for a new agent (an existing one keeps its own, decision 2) and only while "Whole workspaces" is chosen
 * (`accessmode=pick`; a form without the field, as before the approved page, counts its picks too).
 */
private fun decisionOf(parameters: Parameters): ConsentDecision {
    val agentField = parameters["agent"]
    val agent = if (agentField == null || agentField == "new") {
        AgentChoice.New(parameters["agentName"].orEmpty())
    } else {
        AgentChoice.Existing(AgentId(agentField))
    }
    val picksWorkspaces = agent is AgentChoice.New && (parameters["accessmode"] ?: "pick") == "pick"
    val accessNow = if (!picksWorkspaces) emptyMap() else parameters.names().filter { it.startsWith(ACCESS_FIELD_PREFIX) }.take(MAX_ACCESS_FIELDS).mapNotNull { name ->
        val level = when (parameters[name]) {
            "view" -> AccessLevel.View
            "edit" -> AccessLevel.Edit
            else -> return@mapNotNull null
        }
        name.removePrefix(ACCESS_FIELD_PREFIX) to level
    }.toMap()
    return ConsentDecision(agent, allowWrite = parameters["allowWrite"] == "true", accessNow = accessNow)
}

/** The CSP source of a redirect URI (scheme and authority): the consent form's post redirects there (`form-action`). */
private fun originOf(redirectUri: String): String {
    val scheme = redirectUri.substringBefore("://")
    val authority = redirectUri.substringAfter("://").substringBefore('/').substringBefore('?')
    return "$scheme://$authority"
}

internal const val AUTHORIZE_PATH = "/oauth/authorize"
internal const val TOKEN_PATH = "/oauth/token"
internal const val REGISTER_PATH = "/oauth/register"
internal const val REVOKE_PATH = "/oauth/revoke"
private const val ACCESS_FIELD_PREFIX = "access:"
private const val MAX_ACCESS_FIELDS = 100
private const val MAX_REGISTRATION_BYTES = 20_000
private val AUTHORIZE_PARAMETERS = listOf("response_type", "client_id", "redirect_uri", "state", "code_challenge", "code_challenge_method", "scope", "resource")
private val TOKEN_PARAMETERS = listOf("grant_type", "code", "redirect_uri", "client_id", "code_verifier", "refresh_token", "scope", "resource")
