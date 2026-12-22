package io.hiki.storage.accounts

import io.hiki.core.accounts.AddMemberRequest
import io.hiki.core.accounts.AppTokenRequest
import io.hiki.core.accounts.ChangeMemberRoleRequest
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.AppTokenResponse
import io.hiki.core.accounts.CreateWorkspaceRequest
import io.hiki.core.accounts.RenameWorkspaceRequest
import io.hiki.core.accounts.ImageRefusalBody
import io.hiki.core.accounts.WorkspaceMetadata
import io.hiki.core.accounts.WorkspaceStorage
import io.ktor.client.request.patch
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsBytes
import io.hiki.core.accounts.MeResponse
import io.hiki.core.accounts.RevokedResponse
import io.hiki.core.accounts.RotateResponse
import io.hiki.core.accounts.SessionEndedBody
import io.hiki.core.accounts.WorkspaceSummary
import io.hiki.core.accounts.WorkspacesResponse
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrorBody
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncTransportException
import io.hiki.storage.bearerTokenOf
import io.hiki.storage.expectUser
import io.hiki.storage.createSyncHttpClient
import io.hiki.storage.sessionEndedOf
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

/**
 * `GET /api/v1/health` (A36, ui-login.md §4 "Add server"; no credential, no workspace data). Older servers send fewer
 * fields, so every field but [status] is optional here.
 */
@Serializable
data class ServerHealth(
    val status: String,
    val platform: String? = null,
    /** `local` or `hosted`. */
    val mode: String? = null,
    /** The server's release ("0.8.0-dev"), for "The server runs Hiki 0.7.4, too old for this app". */
    val version: String? = null,
    val opsVersion: Int? = null,
    val minOpsVersion: Int? = null,
    val formatVersion: Int? = null,
    /** True until the first admin finished `/setup`: "This server isn't set up yet. Ask its admin". */
    val setupRequired: Boolean = false,
    /** Hosted mode's server name ("Hiki at home"). */
    val name: String? = null,
    /** The server image (ui-login.md "Server image"): `/server-icon?v=<hash>` and its hash; null when none is set. */
    val icon: ServerIconRef? = null,
    /** The day [version] was released, `yyyy-mm-dd` (docs/update-flow.md §4.1); null from older servers. */
    val releaseDate: String? = null,
    /** The web build the server serves (its `sw.js` version); null without a web app or from older servers. */
    val webBuild: String? = null,
    /** The app files the server offers for "Update Hiki": kind (`android`, `desktopLinux`) → server-relative path. */
    val downloads: Map<String, String> = emptyMap(),
    /** Capabilities of the server (`io.hiki.core.sync.ServerFeatures`); empty from servers older than the field. */
    val features: List<String> = emptyList(),
) {
    /** Whether the server reports [feature] (an `io.hiki.core.sync.ServerFeatures` constant), e.g. `/embed`'s gate. */
    fun supports(feature: String): Boolean = feature in features

    companion object {
        const val MODE_LOCAL = "local"
        const val MODE_HOSTED = "hosted"
    }
}

/** `icon` of [ServerHealth]: the server-relative [url] of the PNG and its [hash] (cache key). */
@Serializable
data class ServerIconRef(val url: String, val hash: String)

/**
 * One session of the signed-in user (`GET /api/v1/sessions`, "Your devices"). Mirrors the server's
 * `io.hiki.server.accounts.SessionSummary` (not in core, see the M8.4b report); [kind] is `Browser`, `App` or `Link`.
 */
@Serializable
data class DeviceSession(
    val sessionId: String,
    val kind: String,
    /** "Firefox on Linux" or the app's own device name. */
    val deviceName: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    /** Coarse address (/24 or /48), or null. */
    val ipPrefix: String? = null,
    /** This device: marked "This device", not offered for sign-out. */
    val current: Boolean = false,
)

@Serializable
data class DeviceSessionsResponse(val sessions: List<DeviceSession>)

/** Any JSON object (or an empty body) as a successful answer whose content doesn't matter. */
@Serializable
internal class EmptyAnswer

/** A refusal body: `{"error"}` with an image refusal's `bytes` or an access refusal's `reason` (M8.5 share API). */
@Serializable
internal data class RefusalAnswer(val error: String? = null, val reason: String? = null, val bytes: Long? = null)

/** The answer of an account API call: never throws for HTTP outcomes, so the screens map each case to a text. */
sealed interface AccountApiResult<out Value> {
    data class Success<Value>(val value: Value) : AccountApiResult<Value>

    /** 401 `sessionRevoked` (with the reason), or a bare 401 (reason null): the signed-out state. */
    data class SessionEnded(val body: SessionEndedBody) : AccountApiResult<Nothing>

    /**
     * Any other refusal: [status] and the body's `error` code (`invalidGrant`, `rateLimited`, `setupRequired`,
     * `notFound`, `notPossible`, …); [retryAfterSeconds] from `Retry-After` (429).
     */
    data class Refused(
        val status: Int,
        val error: String?,
        val retryAfterSeconds: Long? = null,
        val bytes: Long? = null,
        /**
         * An access refusal's `reason` (`AccessRefusalBody.reason`: `guestsNotAllowed`, `needsOrgAdmin`,
         * `needsWorkspaceAdmin`, `needsFullAccess`, `tooManyLinks` …), when the server names one.
         */
        val reason: String? = null,
    ) : AccountApiResult<Nothing>

    /** The server couldn't be reached or answered garbage; [certificateProblem]: TLS refused the server's certificate. */
    data class Unreachable(val message: String, val certificateProblem: Boolean = false) : AccountApiResult<Nothing>
}

/** The value of a [AccountApiResult.Success], or null. */
fun <Value> AccountApiResult<Value>.valueOrNull(): Value? = (this as? AccountApiResult.Success<Value>)?.value

/**
 * The apps' client of the identity and workspace JSON API (accounts.md "Apps: server check, sign-in and devices",
 * §11.3; M8.4a/M8.4b): health, the PKCE code exchange, rotation, the account, devices, sign-out and the workspaces.
 *
 * [credentials] authenticate the calls that need it: an app session ([SyncCredentials.AppSession], told about every
 * 401), a local-mode access token, or the browser's cookie. Tokens go in the `Authorization` header only, never in a
 * URL or a log line.
 */
class AccountHttpApi(
    baseUrl: String,
    private val credentials: SyncCredentials? = null,
    private val httpClient: HttpClient = createSyncHttpClient(),
) {
    val baseUrl: String = baseUrl.trimEnd('/')

    /** `GET /api/v1/health`: is it Hiki, which mode, set up, versions. */
    suspend fun health(): AccountApiResult<ServerHealth> =
        call(ServerHealth.serializer(), authenticated = false) { httpClient.get(baseUrl + SyncApi.HEALTH_PATH) { shortTimeout() } }

    /** `POST /api/v1/auth/app/token`: the browser's one-time code and the PKCE verifier for an app session. */
    suspend fun exchangeAppCode(request: AppTokenRequest): AccountApiResult<AppTokenResponse> =
        call(AppTokenResponse.serializer(), authenticated = false) {
            httpClient.post(baseUrl + APP_TOKEN_PATH) {
                shortTimeout()
                contentType(ContentType.Application.Json)
                setBody(HikiJson.client.encodeToString(AppTokenRequest.serializer(), request))
            }
        }

    /** `POST /api/v1/session/rotate` with [token] (explicit: the token source calls it while holding its lock). */
    suspend fun rotate(token: String): AccountApiResult<RotateResponse> =
        call(RotateResponse.serializer(), authenticated = false) {
            httpClient.post(baseUrl + ROTATE_PATH) {
                shortTimeout()
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }

    /** `GET /api/v1/me`. */
    suspend fun me(): AccountApiResult<MeResponse> = authenticatedCall(MeResponse.serializer()) { token ->
        httpClient.get(baseUrl + ME_PATH) { authorize(token) }
    }

    /** `GET /api/v1/sessions` ("Your devices"). */
    suspend fun sessions(): AccountApiResult<List<DeviceSession>> =
        authenticatedCall(DeviceSessionsResponse.serializer()) { token -> httpClient.get(baseUrl + SESSIONS_PATH) { authorize(token) } }
            .map { it.sessions }

    /** `DELETE /api/v1/sessions/{id}` (Sign out one device); 404 `notFound` for an id that isn't a live session of yours. */
    suspend fun revokeSession(sessionId: String): AccountApiResult<RevokedResponse> = authenticatedCall(RevokedResponse.serializer()) { token ->
        httpClient.delete(baseUrl + SESSIONS_PATH + "/" + sessionId.encodeURLPathPart()) { authorize(token) }
    }

    /** `POST /api/v1/sessions/revoke-others` (Sign out of all other devices). */
    suspend fun revokeOtherSessions(): AccountApiResult<RevokedResponse> = authenticatedCall(RevokedResponse.serializer()) { token ->
        httpClient.post(baseUrl + REVOKE_OTHERS_PATH) { authorize(token) }
    }

    /** `POST /api/v1/session/logout` (Sign out on this device). */
    suspend fun logout(): AccountApiResult<RevokedResponse> = authenticatedCall(RevokedResponse.serializer()) { token ->
        httpClient.post(baseUrl + LOGOUT_PATH) { authorize(token) }
    }

    /** `POST /api/v1/session/logout` with an explicit [token] (a session that must not be kept, e.g. a different account). */
    suspend fun logout(token: String): AccountApiResult<RevokedResponse> = call(RevokedResponse.serializer(), authenticated = false) {
        httpClient.post(baseUrl + LOGOUT_PATH) { authorize(token) }
    }

    /** `GET /api/v1/workspaces`: member and guest workspaces (a local-mode server answers its one). */
    suspend fun workspaces(): AccountApiResult<List<WorkspaceSummary>> = workspaceDirectory().map { it.workspaces }

    /**
     * `GET /api/v1/workspaces` whole (M8.6): the workspaces, the caller's organizations (the switcher's groups) and the
     * organization directory (`joinable` Open workspaces, `listed` Closed ones).
     */
    suspend fun workspaceDirectory(): AccountApiResult<WorkspacesResponse> =
        authenticatedCall(WorkspacesResponse.serializer()) { token -> httpClient.get(baseUrl + SyncApi.WORKSPACES_PATH) { authorize(token) } }

    /**
     * `POST /api/v1/workspaces` ("New workspace…"): a personal workspace owned by the caller, or with [organizationId] an
     * organization workspace (M8.6; 403 `readOnly` + `cannotCreateWorkspaces` when members may not create them) with
     * [orgAccess] (`open`, `closed`, `private`; the server's default is `closed`).
     */
    suspend fun createWorkspace(name: String, organizationId: String? = null, orgAccess: String? = null): AccountApiResult<WorkspaceSummary> = authenticatedCall(WorkspaceSummary.serializer()) { token ->
        httpClient.post(baseUrl + SyncApi.WORKSPACES_PATH) {
            authorize(token)
            contentType(ContentType.Application.Json)
            setBody(HikiJson.client.encodeToString(CreateWorkspaceRequest.serializer(), CreateWorkspaceRequest(name, organizationId, orgAccess)))
        }
    }

    /**
     * `POST /api/v1/w/{id}/join` (M8.6, "Browse <organization> workspaces"): joins an Open organization workspace with its
     * join role; 403 `readOnly` + `needsInvitation` for a Closed one; 404 for anything the caller may not see.
     */
    suspend fun joinWorkspace(workspaceId: String): AccountApiResult<WorkspaceSummary> = authenticatedCall(WorkspaceSummary.serializer()) { token ->
        httpClient.post(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart()) + "/join") {
            authorize(token)
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
    }

    /** `PATCH /api/v1/w/{id}` (Admins): renames the workspace; 200 [WorkspaceMetadata]; 400 `invalidName`; 403 `readOnly`. */
    suspend fun renameWorkspace(workspaceId: String, name: String): AccountApiResult<WorkspaceMetadata> = authenticatedCall(WorkspaceMetadata.serializer()) { token ->
        httpClient.patch(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart())) {
            authorize(token)
            contentType(ContentType.Application.Json)
            setBody(HikiJson.client.encodeToString(RenameWorkspaceRequest.serializer(), RenameWorkspaceRequest(name)))
        }
    }

    /** `GET /api/v1/w/{id}`: the workspace's metadata (name, organization, icon). */
    suspend fun workspace(workspaceId: String): AccountApiResult<WorkspaceMetadata> = authenticatedCall(WorkspaceMetadata.serializer()) { token ->
        httpClient.get(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart())) { authorize(token) }
    }

    /**
     * The icon at [iconUrl] (`/api/v1/w/{id}/icon?v=<hash>` from [io.hiki.core.accounts.WorkspaceIcon.url], relative to
     * the server) as PNG bytes, with this API's credential.
     */
    suspend fun iconBytes(iconUrl: String): AccountApiResult<ByteArray> {
        if (!iconUrl.startsWith("/")) return AccountApiResult.Refused(400, "notSameServer")
        val token = try {
            credentials?.let { bearerTokenOf(it) }
        } catch (ended: SyncTransportException.SessionEnded) {
            return AccountApiResult.SessionEnded(SessionEndedBody(reason = ended.reason, endedAt = ended.endedAt, endedByDevice = ended.endedByDevice))
        }
        val response = try {
            httpClient.get(baseUrl + iconUrl) { authorize(token) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            return AccountApiResult.Unreachable(failure.message ?: "icon failed")
        }
        return when (response.status) {
            HttpStatusCode.OK -> try {
                AccountApiResult.Success(response.bodyAsBytes())
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                AccountApiResult.Unreachable(failure.message ?: "icon failed")
            }
            HttpStatusCode.Unauthorized -> AccountApiResult.SessionEnded(sessionEndedOf(response.bodyAsText()) ?: SessionEndedBody(reason = null)).also { ended ->
                if (token != null) (credentials as? SyncCredentials.AppSession)?.tokens?.onUnauthorized(token, ended.body)
            }
            else -> AccountApiResult.Refused(response.status.value, null)
        }
    }

    /**
     * `PUT /api/v1/w/{id}/icon` with the prepared 256 × 256 pixels ([io.hiki.core.accounts.IconUploadFormat]; Admins;
     * deploy.md D1: the server never decodes image files): 200 [WorkspaceMetadata]; 422 with an
     * [io.hiki.core.accounts.ImageRefusals] code (and [AccountApiResult.Refused.bytes] for too large); 403 `readOnly`.
     */
    suspend fun setWorkspaceIcon(workspaceId: String, upload: ByteArray): AccountApiResult<WorkspaceMetadata> =
        authenticatedCall(WorkspaceMetadata.serializer()) { token ->
            httpClient.put(baseUrl + SyncApi.workspaceIconPath(workspaceId.encodeURLPathPart())) {
                authorize(token)
                contentType(ContentType.Application.OctetStream)
                setBody(upload)
            }
        }

    /** `DELETE /api/v1/w/{id}/icon` (Admins): back to initials; 200 [WorkspaceMetadata]; 403 for non-admins. */
    suspend fun removeWorkspaceIcon(workspaceId: String): AccountApiResult<WorkspaceMetadata> = authenticatedCall(WorkspaceMetadata.serializer()) { token ->
        httpClient.delete(baseUrl + SyncApi.workspaceIconPath(workspaceId.encodeURLPathPart())) { authorize(token) }
    }

    /**
     * `GET /api/v1/w/{id}/storage`: usage and quota (the full workspace's details). Only workspace Admins and server
     * admins get it; other members 403, guests 404 (a workspace's size would tell them how much they can't see).
     */
    suspend fun workspaceStorage(workspaceId: String): AccountApiResult<WorkspaceStorage> = authenticatedCall(WorkspaceStorage.serializer()) { token ->
        httpClient.get(baseUrl + SyncApi.workspaceStoragePath(workspaceId.encodeURLPathPart())) { authorize(token) }
    }

    /**
     * `GET /api/v1/w/{id}/members` (Settings → Members): members with roles; guests and last activity only for Admins;
     * [MembersResponse.canAdminister] gates the controls. 404 for guests.
     */
    suspend fun members(workspaceId: String): AccountApiResult<MembersResponse> = authenticatedCall(MembersResponse.serializer()) { token ->
        httpClient.get(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart()) + MEMBERS_SUFFIX) { authorize(token) }
    }

    /** `POST /api/v1/w/{id}/members` (Admins): adds the user with exactly [username] as [role]; 404 for an unknown username. */
    suspend fun addMember(workspaceId: String, username: String, role: String): AccountApiResult<MembersResponse> = authenticatedCall(MembersResponse.serializer()) { token ->
        httpClient.post(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart()) + MEMBERS_SUFFIX) {
            authorize(token)
            contentType(ContentType.Application.Json)
            setBody(HikiJson.client.encodeToString(AddMemberRequest.serializer(), AddMemberRequest(username, role)))

        }
    }

    /** `PATCH /api/v1/w/{id}/members/{userId}` (Admins): 409 `notPossible` for the owner, whose role can't change. */
    suspend fun changeMemberRole(workspaceId: String, userId: String, role: String): AccountApiResult<MembersResponse> = authenticatedCall(MembersResponse.serializer()) { token ->
        httpClient.patch(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart()) + MEMBERS_SUFFIX + "/" + userId.encodeURLPathPart()) {
            authorize(token)
            contentType(ContentType.Application.Json)
            setBody(HikiJson.client.encodeToString(ChangeMemberRoleRequest.serializer(), ChangeMemberRoleRequest(role)))
        }
    }

    /** `DELETE /api/v1/w/{id}/members/{userId}` (Admins): 409 `notPossible` for the owner. */
    suspend fun removeMember(workspaceId: String, userId: String): AccountApiResult<MembersResponse> = authenticatedCall(MembersResponse.serializer()) { token ->
        httpClient.delete(baseUrl + SyncApi.workspacePath(workspaceId.encodeURLPathPart()) + MEMBERS_SUFFIX + "/" + userId.encodeURLPathPart()) { authorize(token) }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.shortTimeout() {
        timeout { requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorize(token: String?) {
        shortTimeout()
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        expectUser(credentials)
    }

    /**
     * M8.5's share API (the share dialog, links, View as, link sessions): `GET` of the server-relative [path] (already
     * URL-encoded), answered as [serializer]. Authenticated like every call of this client.
     */
    suspend fun <Value> getJson(path: String, serializer: KSerializer<Value>): AccountApiResult<Value> = authenticatedCall(serializer) { token ->
        httpClient.get(baseUrl + path) { authorize(token) }
    }

    /**
     * M8.5's share API: [method] (`POST`, `PATCH`, `PUT`, `DELETE`) of [path] with an optional JSON [body], answered as
     * [serializer]; [emptyBodyAllowed]: a `204 No Content` is a success too (decoded from `{}`).
     */
    suspend fun <Body, Value> sendJson(
        method: io.ktor.http.HttpMethod,
        path: String,
        bodySerializer: KSerializer<Body>?,
        body: Body?,
        serializer: KSerializer<Value>,
        emptyBodyAllowed: Boolean = false,
    ): AccountApiResult<Value> = authenticatedCall(serializer, emptyBodyAllowed) { token ->
        httpClient.request(baseUrl + path) {
            this.method = method
            authorize(token)
            contentType(ContentType.Application.Json)
            setBody(if (bodySerializer != null && body != null) HikiJson.client.encodeToString(bodySerializer, body) else "{}")
        }
    }

    private suspend fun <Value> authenticatedCall(
        serializer: KSerializer<Value>,
        emptyBodyAllowed: Boolean = false,
        request: suspend (String?) -> HttpResponse,
    ): AccountApiResult<Value> {
        val token = try {
            credentials?.let { bearerTokenOf(it) }
        } catch (ended: SyncTransportException.SessionEnded) {
            return AccountApiResult.SessionEnded(SessionEndedBody(reason = ended.reason, endedAt = ended.endedAt, endedByDevice = ended.endedByDevice))
        }
        val result = call(serializer, authenticated = true, emptyBodyAllowed = emptyBodyAllowed) { request(token) }
        if (result is AccountApiResult.SessionEnded && token != null) {
            (credentials as? SyncCredentials.AppSession)?.tokens?.onUnauthorized(token, result.body)
        }
        return result
    }

    private suspend fun <Value> call(
        serializer: KSerializer<Value>,
        authenticated: Boolean,
        emptyBodyAllowed: Boolean = false,
        request: suspend () -> HttpResponse,
    ): AccountApiResult<Value> {
        val response = try {
            request()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            return AccountApiResult.Unreachable(failure.message ?: failure::class.simpleName.orEmpty(), certificateProblem = isCertificateProblem(failure))
        }
        val text = try {
            response.bodyAsText()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            return AccountApiResult.Unreachable(failure.message ?: "response failed")
        }
        if (response.status == HttpStatusCode.Unauthorized) {
            return AccountApiResult.SessionEnded(sessionEndedOf(text) ?: SessionEndedBody(reason = null))
        }
        val success = response.status == HttpStatusCode.OK || response.status == HttpStatusCode.Created ||
            (emptyBodyAllowed && response.status == HttpStatusCode.NoContent)
        if (!success) {
            // `{"error":…}`, with `bytes` for an image refused as too large.
            val refusal = try {
                HikiJson.client.decodeFromString(RefusalAnswer.serializer(), text)
            } catch (failure: SerializationException) {
                null
            } catch (failure: IllegalArgumentException) {
                null
            }
            return AccountApiResult.Refused(
                response.status.value, refusal?.error, response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(), refusal?.bytes, refusal?.reason,
            )
        }
        return try {
            AccountApiResult.Success(HikiJson.client.decodeFromString(serializer, if (emptyBodyAllowed && text.isBlank()) "{}" else text))
        } catch (failure: SerializationException) {
            AccountApiResult.Unreachable("Undecodable answer from the server")
        } catch (failure: IllegalArgumentException) {
            AccountApiResult.Unreachable("Undecodable answer from the server")
        }
    }

    companion object {
        const val APP_TOKEN_PATH = "${SyncApi.PREFIX}/auth/app/token"
        const val ROTATE_PATH = "${SyncApi.PREFIX}/session/rotate"
        const val LOGOUT_PATH = "${SyncApi.PREFIX}/session/logout"
        const val ME_PATH = "${SyncApi.PREFIX}/me"
        const val SESSIONS_PATH = "${SyncApi.PREFIX}/sessions"
        const val REVOKE_OTHERS_PATH = "${SyncApi.PREFIX}/sessions/revoke-others"
        private const val MEMBERS_SUFFIX = "/members"

        /** The browser page that starts the app sign-in (A36). */
        const val APP_LOGIN_PATH = "/login/app"
        private val REQUEST_TIMEOUT = 30.seconds

        /** TLS refused the certificate ("The server's certificate isn't trusted"): judged from the exception chain's names. */
        fun isCertificateProblem(failure: Throwable): Boolean {
            var current: Throwable? = failure
            var depth = 0
            while (current != null && depth < 8) {
                val name = current::class.simpleName.orEmpty()
                if ("SSL" in name || "Certificate" in name || "CertPath" in name || "Tls" in name) return true
                current = current.cause
                depth++
            }
            return false
        }
    }
}

/** Maps a successful value, keeping every failure as it is. */
fun <Value, Mapped> AccountApiResult<Value>.map(transform: (Value) -> Mapped): AccountApiResult<Mapped> = when (this) {
    is AccountApiResult.Success -> AccountApiResult.Success(transform(value))
    is AccountApiResult.SessionEnded -> this
    is AccountApiResult.Refused -> this
    is AccountApiResult.Unreachable -> this
}
