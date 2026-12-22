package io.hiki.server.accounts

import io.hiki.server.JsonLimits
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** How an OAuth client is known (M9.8): a Client ID Metadata Document URL, or a Dynamic Client Registration. */
enum class OAuthClientKind(val wireName: String) {
    MetadataDocument("cimd"),
    Registered("dcr"),
    ;

    companion object {
        fun ofWire(value: String): OAuthClientKind = entries.firstOrNull { it.wireName == value } ?: Registered
    }
}

/** A client the authorization server may send codes to: its id, its name as shown on the consent page, its redirects. */
data class OAuthClient(
    val clientId: String,
    val kind: OAuthClientKind,
    val name: String,
    val redirectUris: List<String>,
    val clientUri: String?,
) {
    /**
     * The host the consent page and Account → Agents name for the client: the metadata document's host, or the first
     * redirect's. Never a registered client's own `client_uri`: nothing verifies it (security review 2026-11-28 O4:
     * `client_uri: "https://claude.ai"` read "Connected via claude.ai").
     */
    val host: String
        get() = when (kind) {
            OAuthClientKind.MetadataDocument -> OAuthRedirects.hostOf(clientId)
            OAuthClientKind.Registered -> redirectUris.firstOrNull()?.let(OAuthRedirects::hostOf).orEmpty()
        }
}

/** What looking a `client_id` up gave. */
sealed interface ClientLookup {
    data class Found(val client: OAuthClient) : ClientLookup

    /** Unknown, unreachable, or a document that isn't valid: the authorization endpoint shows an error page (never redirects). */
    data class Refused(val reason: String) : ClientLookup
}

/**
 * The network seam of the Client ID Metadata Document fetch (M9.8). A platform implements it with **its own address
 * pinning**: [resolve] answers every address of a host, the caller checks them all ([SpecialUseAddresses]) and then
 * [get] connects **only to the address it was given** (no second resolution, so DNS rebinding can't swap it), sends
 * `Host` and SNI for the URL's host, verifies the certificate for that host, follows **no redirects**, reads at most
 * [get]'s `maxBytes` and gives up after its `timeout`. Tests use a fake; production has none yet (see accounts.md
 * "OAuth": the native server has no TLS client), so metadata documents aren't advertised there.
 */
interface ClientMetadataTransport {
    /** Every address [host] resolves to (IPv4 dotted or IPv6 text), or empty if it doesn't resolve. */
    suspend fun resolve(host: String): List<String>

    /** `GET` [url] from [address] only, with `Accept: application/json`; null on any network failure or timeout. */
    suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration): ClientMetadataResponse?
}

/** One HTTP answer of [ClientMetadataTransport.get]; [truncated] if the body was longer than allowed. */
class ClientMetadataResponse(
    val status: Int,
    val contentType: String?,
    val cacheControl: String?,
    val body: ByteArray,
    val truncated: Boolean = false,
    /** The `Location` header (redirects are never followed; the favicon fetcher reads it, docs/links.md §3.2). */
    val location: String? = null,
)

/**
 * RFC 6890's special-use addresses, which the metadata fetch must never reach (CIMD §10.7: no loopback, private,
 * link-local, shared, documentation, benchmarking, multicast or reserved address, IPv4 or IPv6, nor an IPv6 form that
 * embeds one: mapped, NAT64, 6to4, Teredo). Anything that isn't an address reads as forbidden.
 */
object SpecialUseAddresses {
    private val ipv4Forbidden: List<Pair<List<Int>, Int>> = listOf(
        listOf(0, 0, 0, 0) to 8, listOf(10, 0, 0, 0) to 8, listOf(100, 64, 0, 0) to 10, listOf(127, 0, 0, 0) to 8,
        listOf(169, 254, 0, 0) to 16, listOf(172, 16, 0, 0) to 12, listOf(192, 0, 0, 0) to 24, listOf(192, 0, 2, 0) to 24,
        listOf(192, 31, 196, 0) to 24, listOf(192, 52, 193, 0) to 24, listOf(192, 88, 99, 0) to 24, listOf(192, 168, 0, 0) to 16,
        listOf(192, 175, 48, 0) to 24, listOf(198, 18, 0, 0) to 15, listOf(198, 51, 100, 0) to 24, listOf(203, 0, 113, 0) to 24,
        listOf(224, 0, 0, 0) to 4, listOf(240, 0, 0, 0) to 4,
    )

    /** IPv6 networks as (first groups, prefix length in bits). Mapped and embedded IPv4 forms are refused outright. */
    private val ipv6Forbidden: List<Pair<List<Int>, Int>> = listOf(
        listOf(0, 0, 0, 0, 0, 0, 0, 0) to 96, // unspecified, loopback, the IPv4-compatible block and ::ffff:0:0/96
        listOf(0, 0, 0, 0, 0, 0xffff, 0, 0) to 96,
        listOf(0x64, 0xff9b, 0, 0, 0, 0, 0, 0) to 32, // NAT64 (both the well-known and the local-use prefix)
        listOf(0x100, 0, 0, 0, 0, 0, 0, 0) to 64, // discard-only
        listOf(0x2001, 0, 0, 0, 0, 0, 0, 0) to 23, // IETF protocol assignments (Teredo, ORCHID, benchmarking …)
        listOf(0x2001, 0xdb8, 0, 0, 0, 0, 0, 0) to 32, // documentation
        listOf(0x2002, 0, 0, 0, 0, 0, 0, 0) to 16, // 6to4
        listOf(0x3fff, 0, 0, 0, 0, 0, 0, 0) to 20, // documentation (RFC 9637)
        listOf(0x5f00, 0, 0, 0, 0, 0, 0, 0) to 16, // segment routing
        listOf(0xfc00, 0, 0, 0, 0, 0, 0, 0) to 7, // unique local
        listOf(0xfe80, 0, 0, 0, 0, 0, 0, 0) to 10, // link-local
        listOf(0xfec0, 0, 0, 0, 0, 0, 0, 0) to 10, // site-local (deprecated)
        listOf(0xff00, 0, 0, 0, 0, 0, 0, 0) to 8, // multicast
    )

    /** True unless [address] is an IPv4 or IPv6 address outside every special-use block. */
    fun isForbidden(address: String): Boolean {
        val text = address.trim().removeSurrounding("[", "]")
        ClientAddresses.parseIpv4(text)?.let { octets -> return inAny(octets, 8, ipv4Forbidden) }
        val groups = ClientAddresses.parseIpv6(text) ?: return true
        if ('%' in text) return true
        return inAny(groups, 16, ipv6Forbidden)
    }

    private fun inAny(parts: List<Int>, width: Int, networks: List<Pair<List<Int>, Int>>): Boolean =
        networks.any { (network, prefixLength) ->
            (0 until prefixLength).all { bit ->
                val index = bit / width
                val shift = width - 1 - bit % width
                (parts[index] ushr shift) and 1 == (network[index] ushr shift) and 1
            }
        }
}

/** Redirect URIs (RFC 6749 §3.1.2, OAuth 2.1 §2.3.1, RFC 8252 §7.3): what a client may register and how one matches. */
object OAuthRedirects {
    private val loopbackHosts = setOf("127.0.0.1", "[::1]", "localhost")

    /** A host name or IPv4 address, or a bracketed IPv6 literal, then an optional port. */
    private val plainAuthority = Regex("""(?:[A-Za-z0-9.-]{1,253}|\[[0-9A-Fa-f:.]{2,45}])(?::[0-9]{1,5})?""")

    /** The host of an absolute URL (lowercase, brackets kept for IPv6), or "" if it has none. */
    fun hostOf(url: String): String {
        val afterScheme = url.substringAfter("://", "")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        return host.lowercase()
    }

    /** `http://127.0.0.1`, `http://[::1]` or `http://localhost` with any port and path (RFC 8252 §7.3; Claude Code uses `localhost`). */
    fun isLoopback(uri: String): Boolean = uri.startsWith("http://") && hostOf(uri) in loopbackHosts

    /**
     * True if [uri] may be registered: at most 2000 characters, no fragment, no userinfo, no control or space characters,
     * and either `https://<host>/…` or a loopback `http://` URI. Custom schemes are refused (no MCP client of ours needs
     * one, and they can't be shown as a host). The authority must be a plain host (`[A-Za-z0-9.-]`, or a bracketed IPv6
     * literal) with an optional numeric port: browsers read `\` as `/`, so `https://evil.example\.claude.ai/` would
     * show as a claude.ai app but redirect to evil.example (security review O1); `;` and `,` would reach the consent
     * page's CSP. A `\` is refused anywhere.
     */
    fun isAcceptable(uri: String): Boolean {
        if (uri.isEmpty() || uri.length > 2000 || '#' in uri || '\\' in uri || uri.any { it.isISOControl() || it == ' ' }) return false
        val authority = uri.substringAfter("://", "").substringBefore('/').substringBefore('?')
        if ('@' in authority || authority.isEmpty() || !plainAuthority.matches(authority)) return false
        return when {
            uri.startsWith("https://") -> hostOf(uri).isNotEmpty()
            else -> isLoopback(uri)
        }
    }

    /**
     * True if [presented] matches the registered [registered] (OAuth 2.1 §2.3.1: exact string comparison), except that
     * a loopback redirect matches **with any port** (RFC 8252 §7.3): `http://localhost/callback` registered admits
     * `http://localhost:3118/callback`. Host, path and query must still be equal.
     */
    fun matches(registered: String, presented: String): Boolean {
        if (registered == presented) return true
        if (!isLoopback(registered) || !isLoopback(presented)) return false
        return withoutPort(registered) == withoutPort(presented)
    }

    private fun withoutPort(uri: String): String {
        val rest = uri.removePrefix("http://")
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        val path = rest.substring(authorityEnd).ifEmpty { "/" }
        return "http://${host.lowercase()}$path"
    }

    /** [redirectUri] with [parameters] added to its query (RFC 6749 §4.1.2), each value URL-encoded; nulls are left out. */
    fun withParameters(redirectUri: String, parameters: List<Pair<String, String?>>): String {
        val query = parameters.filter { it.second != null }.joinToString("&") { (name, value) -> "$name=${value!!.encodeURLParameter()}" }
        if (query.isEmpty()) return redirectUri
        return redirectUri + (if ('?' in redirectUri) "&" else "?") + query
    }
}

/** What [OAuthClientRegistry.register] answers (RFC 7591 §3.2): the client, or an error code and description. */
sealed interface ClientRegistration {
    data class Registered(val client: OAuthClient, val issuedAt: Instant, val grantTypes: List<String>) : ClientRegistration

    /** `invalid_redirect_uri`, `invalid_client_metadata` (400) or `temporarily_unavailable` (503, too many clients). */
    data class Refused(val error: String, val description: String) : ClientRegistration
}

/**
 * The clients of the authorization server (M9.8; MCP 2026-07-28 "Client Registration", in its order of preference):
 *
 * - **Client ID Metadata Documents** (draft-ietf-oauth-client-id-metadata-document): a `client_id` that is an `https`
 *   URL with a path is fetched through [transport] (only when one is set: [metadataDocumentsSupported]) with the SSRF
 *   defences of CIMD §10.7 (every resolved address checked by [SpecialUseAddresses], the connection pinned to it, no
 *   redirects, at most [MAX_DOCUMENT_BYTES] in [FETCH_TIMEOUT], [MAX_CONCURRENT_FETCHES] at once, a failed URL not
 *   fetched again for [FAILURE_BACKOFF]), validated (`client_id` equal to the URL, redirect URIs, public client only),
 *   and cached in `oauth_clients` for its `Cache-Control: max-age` within [MIN_CACHE]..[MAX_CACHE] (errors never).
 * - **Dynamic Client Registration** (RFC 7591, deprecated in 2026-07-28 but still used): [register], public clients
 *   only (`token_endpoint_auth_method: none`), `https` or loopback redirect URIs, at most [MAX_REGISTERED_CLIENTS].
 */
class OAuthClientRegistry internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock

    /** The metadata document fetch (tests set a fake); null: CIMD isn't offered (not advertised, URL client ids refused). */
    var transport: ClientMetadataTransport? = null

    /** True if this server can fetch Client ID Metadata Documents (the metadata's `client_id_metadata_document_supported`). */
    val metadataDocumentsSupported: Boolean get() = transport != null

    private val fetchPermits = Semaphore(MAX_CONCURRENT_FETCHES)
    private val failureMutex = Mutex()
    private val failedAt = LinkedHashMap<String, Instant>()

    /** The client [clientId] names: a cached or freshly fetched metadata document, or a registration. */
    suspend fun lookup(clientId: String): ClientLookup {
        if (clientId.isEmpty() || clientId.length > MAX_CLIENT_ID_LENGTH || clientId.any { it.isISOControl() }) return ClientLookup.Refused("invalidClientId")
        if (clientId.startsWith("https://")) return metadataDocument(clientId)
        if (!clientId.startsWith(REGISTERED_CLIENT_PREFIX)) return ClientLookup.Refused("unknownClient")
        val now = clock.now()
        val found = database.transaction { clientRow(clientId)?.takeIf { it.kind == OAuthClientKind.Registered } }
        if (found != null) database.transaction { execute("UPDATE oauth_clients SET last_used_at = ? WHERE id = ?", now.millis(), clientId) }
        return found?.let { ClientLookup.Found(it) } ?: ClientLookup.Refused("unknownClient")
    }

    private fun AccountsSql.clientRow(clientId: String, now: Instant? = null): OAuthClient? = queryOne(
        "SELECT id, kind, name, redirect_uris_json, client_uri, expires_at FROM oauth_clients WHERE id = ?", clientId,
    ) { row ->
        val expiresAt = row.longOrNull(5)
        if (now != null && expiresAt != null && now.millis() >= expiresAt) return@queryOne null
        OAuthClient(
            clientId = row.text(0), kind = OAuthClientKind.ofWire(row.text(1)), name = row.text(2),
            redirectUris = Json.parseToJsonElement(row.text(3)).let { it as JsonArray }.map { it.jsonPrimitive.content },
            clientUri = row.textOrNull(4),
        )
    }

    // ---- Client ID Metadata Documents ----

    private suspend fun metadataDocument(clientId: String): ClientLookup {
        val transport = transport ?: return ClientLookup.Refused("metadataDocumentsUnsupported")
        if (!isClientIdentifierUrl(clientId)) return ClientLookup.Refused("invalidClientId")
        val now = clock.now()
        database.transaction { clientRow(clientId, now)?.takeIf { it.kind == OAuthClientKind.MetadataDocument } }?.let { return ClientLookup.Found(it) }
        val backoff = failureMutex.withLock { failedAt[clientId]?.takeIf { now - it < FAILURE_BACKOFF } }
        if (backoff != null) return ClientLookup.Refused("fetchFailedRecently")
        val outcome = try {
            fetchPermits.withPermit { withTimeoutOrNull(FETCH_TIMEOUT + 2.seconds) { fetch(transport, clientId) } } ?: ClientLookup.Refused("fetchFailed")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            ClientLookup.Refused("fetchFailed")
        }
        failureMutex.withLock {
            if (outcome is ClientLookup.Refused) {
                failedAt[clientId] = now
                while (failedAt.size > MAX_REMEMBERED_FAILURES) failedAt.remove(failedAt.keys.first())
            } else {
                failedAt.remove(clientId)
            }
        }
        return outcome
    }

    private suspend fun fetch(transport: ClientMetadataTransport, clientId: String): ClientLookup {
        val host = OAuthRedirects.hostOf(clientId).removeSurrounding("[", "]")
        val addresses = if (ClientAddresses.parseIpv4(host) != null || ':' in host) listOf(host) else transport.resolve(host)
        // CIMD §10.7: never a special-use address; every address the name resolves to is checked, then only one is used.
        if (addresses.isEmpty() || addresses.any(SpecialUseAddresses::isForbidden)) return ClientLookup.Refused("forbiddenAddress")
        val response = transport.get(clientId, addresses.first(), MAX_DOCUMENT_BYTES, FETCH_TIMEOUT) ?: return ClientLookup.Refused("fetchFailed")
        if (response.status != 200) return ClientLookup.Refused("documentStatus")
        if (response.truncated || response.body.size > MAX_DOCUMENT_BYTES) return ClientLookup.Refused("documentTooLarge")
        val mediaType = response.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (mediaType == null || !(mediaType == "application/json" || mediaType.endsWith("+json"))) return ClientLookup.Refused("documentType")
        val text = response.body.decodeToString()
        if (JsonLimits.exceedsJsonDepth(text, maxDepth = 8)) return ClientLookup.Refused("invalidDocument")
        val document = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return ClientLookup.Refused("invalidDocument")
        val client = validateDocument(clientId, document) ?: return ClientLookup.Refused("invalidDocument")
        val now = clock.now()
        val lifetime = cacheLifetime(response.cacheControl)
        val redirectsJson = Json.encodeToString(JsonArray.serializer(), JsonArray(client.redirectUris.map(::JsonPrimitive)))
        database.transaction {
            execute(
                """INSERT OR REPLACE INTO oauth_clients(id, kind, name, client_uri, redirect_uris_json, created_at, expires_at, last_used_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                clientId, OAuthClientKind.MetadataDocument.wireName, client.name, client.clientUri, redirectsJson, now.millis(), (now + lifetime).millis(), now.millis(),
            )
        }
        return ClientLookup.Found(client)
    }

    /** The client a fetched document describes, or null if it isn't valid for us (CIMD §4, §6; MCP "Client Registration"). */
    private fun validateDocument(clientId: String, document: JsonObject): OAuthClient? {
        if (document.string("client_id") != clientId) return null
        // A metadata document client is public here: no shared secret may appear, and it must be able to use `none`.
        if (document["client_secret"] != null || document["client_secret_expires_at"] != null) return null
        val methods = document.stringList("token_endpoint_auth_methods_supported")
        val method = document.string("token_endpoint_auth_method")
        val canUseNone = if (methods != null) "none" in methods else method == null || method == "none"
        if (!canUseNone) return null
        document.stringList("grant_types")?.let { if ("authorization_code" !in it) return null }
        document.stringList("response_types")?.let { if ("code" !in it) return null }
        val redirectUris = document.stringList("redirect_uris")?.takeIf { it.isNotEmpty() && it.size <= MAX_REDIRECT_URIS } ?: return null
        if (!redirectUris.all(OAuthRedirects::isAcceptable)) return null
        val clientUri = document.string("client_uri")?.takeIf { it.startsWith("https://") && OAuthRedirects.isAcceptable(it) }
        return OAuthClient(clientId, OAuthClientKind.MetadataDocument, clientName(document.string("client_name"), OAuthRedirects.hostOf(clientId)), redirectUris, clientUri)
    }

    // ---- Dynamic Client Registration (RFC 7591) ----

    /** `POST /oauth/register`: a public client with [document]'s redirect URIs and name; its id is shown in the answer. */
    suspend fun register(document: JsonObject): ClientRegistration {
        val redirectUris = document.stringList("redirect_uris")
        if (redirectUris.isNullOrEmpty() || redirectUris.size > MAX_REDIRECT_URIS) return ClientRegistration.Refused("invalid_redirect_uri", "redirect_uris must list 1 to $MAX_REDIRECT_URIS URIs.")
        if (!redirectUris.all(OAuthRedirects::isAcceptable)) {
            return ClientRegistration.Refused("invalid_redirect_uri", "Redirect URIs must be https URLs or http loopback URLs (127.0.0.1, [::1], localhost), without fragments.")
        }
        val method = document.string("token_endpoint_auth_method")
        if (method != null && method != "none") return ClientRegistration.Refused("invalid_client_metadata", "Only public clients are supported: token_endpoint_auth_method must be none.")
        val grantTypes = document.stringList("grant_types") ?: listOf("authorization_code", "refresh_token")
        if (grantTypes.isEmpty() || !grantTypes.all { it in SUPPORTED_GRANT_TYPES } || "authorization_code" !in grantTypes) {
            return ClientRegistration.Refused("invalid_client_metadata", "grant_types must include authorization_code and may add refresh_token.")
        }
        document.stringList("response_types")?.let { if (it != listOf("code")) return ClientRegistration.Refused("invalid_client_metadata", "response_types must be [\"code\"].") }
        val clientUri = document.string("client_uri")?.takeIf { it.startsWith("https://") && OAuthRedirects.isAcceptable(it) }
        val name = clientName(document.string("client_name"), OAuthRedirects.hostOf(redirectUris.first()))
        val now = clock.now()
        val client = OAuthClient(REGISTERED_CLIENT_PREFIX + newSecret().take(32), OAuthClientKind.Registered, name, redirectUris, clientUri)
        val redirectsJson = Json.encodeToString(JsonArray.serializer(), JsonArray(redirectUris.map(::JsonPrimitive)))
        val registered = database.transaction {
            val count = count("SELECT COUNT(*) FROM oauth_clients WHERE kind = ?", OAuthClientKind.Registered.wireName)
            if (count >= MAX_REGISTERED_CLIENTS) return@transaction false
            execute(
                "INSERT INTO oauth_clients(id, kind, name, client_uri, redirect_uris_json, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                client.clientId, OAuthClientKind.Registered.wireName, client.name, client.clientUri, redirectsJson, now.millis(),
            )
            audit(Actor.System, "oauth.clientRegistered", now, "oauthClient", client.clientId, detail = mapOf("name" to client.name, "redirectHost" to OAuthRedirects.hostOf(redirectUris.first())))
            true
        }
        if (!registered) return ClientRegistration.Refused("temporarily_unavailable", "Too many registered clients; try again later.")
        return ClientRegistration.Registered(client, now, grantTypes)
    }

    /**
     * Removes expired metadata documents and registrations that were never used for a connection and are older than
     * [UNUSED_REGISTRATION_LIFETIME] (anyone may register, deploy.md S10: they must not pile up). Called by maintenance.
     */
    internal fun AccountsSql.pruneClients(now: Instant) {
        execute("DELETE FROM oauth_clients WHERE kind = ? AND expires_at IS NOT NULL AND expires_at <= ?", OAuthClientKind.MetadataDocument.wireName, now.millis())
        execute(
            """DELETE FROM oauth_clients WHERE kind = ? AND created_at < ?
               AND id NOT IN (SELECT client_id FROM oauth_connections WHERE revoked_at IS NULL)""",
            OAuthClientKind.Registered.wireName, (now - UNUSED_REGISTRATION_LIFETIME).millis(),
        )
    }

    companion object {
        /** The prefix of registered clients' ids (never an URL, so it can't be mistaken for a metadata document). */
        const val REGISTERED_CLIENT_PREFIX = "hiki_dcr_"
        const val MAX_DOCUMENT_BYTES = 10_000
        const val MAX_REDIRECT_URIS = 10
        const val MAX_CLIENT_ID_LENGTH = 2_000
        const val MAX_CLIENT_NAME_LENGTH = 80
        const val MAX_REGISTERED_CLIENTS = 1_000
        private const val MAX_CONCURRENT_FETCHES = 4
        private const val MAX_REMEMBERED_FAILURES = 1_000
        val FETCH_TIMEOUT: Duration = 5.seconds
        val FAILURE_BACKOFF: Duration = 30.seconds
        val MIN_CACHE: Duration = 5.minutes
        val DEFAULT_CACHE: Duration = 1.hours
        val MAX_CACHE: Duration = 24.hours
        val UNUSED_REGISTRATION_LIFETIME: Duration = 30.days
        private val SUPPORTED_GRANT_TYPES = setOf("authorization_code", "refresh_token")

        /**
         * True for a Client Identifier URL (CIMD §3): `https`, no userinfo, a path other than `/`, no `.` or `..` segment
         * (also percent-encoded), no fragment. A query is allowed (SHOULD NOT, not MUST NOT).
         */
        fun isClientIdentifierUrl(url: String): Boolean {
            if (!url.startsWith("https://") || '#' in url || url.any { it.isISOControl() || it == ' ' || it == '\\' }) return false
            val rest = url.removePrefix("https://")
            val authority = rest.substringBefore('/').substringBefore('?')
            if (authority.isEmpty() || '@' in authority) return false
            val path = rest.removePrefix(authority).substringBefore('?')
            if (path.isEmpty() || path == "/") return false
            val segments = path.split('/').map { it.lowercase().replace("%2e", ".") }
            return segments.none { it == "." || it == ".." }
        }

        /** How long a fetched document is cached: its `max-age` (`no-store`/`no-cache`: the minimum) within the bounds. */
        internal fun cacheLifetime(cacheControl: String?): Duration {
            val directives = cacheControl?.lowercase()?.split(',')?.map { it.trim() }.orEmpty()
            if (directives.any { it == "no-store" || it == "no-cache" }) return MIN_CACHE
            val maxAge = directives.firstOrNull { it.startsWith("max-age=") }?.removePrefix("max-age=")?.trim('"')?.toLongOrNull()
            val wanted = maxAge?.seconds ?: DEFAULT_CACHE
            return wanted.coerceIn(MIN_CACHE, MAX_CACHE)
        }

        /** A shown name: trimmed, no control characters, at most [MAX_CLIENT_NAME_LENGTH]; [fallback] (a host) otherwise. */
        internal fun clientName(name: String?, fallback: String): String {
            val cleaned = name?.filter { !it.isISOControl() }?.trim()?.take(MAX_CLIENT_NAME_LENGTH)
            return cleaned?.takeIf { it.isNotEmpty() } ?: fallback.ifEmpty { "Unnamed app" }
        }
    }
}

private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A JSON array of strings, or null if absent; an array holding anything else reads as an empty list (refused). */
private fun JsonObject.stringList(name: String): List<String>? {
    val element: JsonElement = this[name] ?: return null
    val array = element as? JsonArray ?: return emptyList()
    if (array.size > 50) return emptyList()
    return array.map { (it as? JsonPrimitive)?.takeIf { primitive -> primitive.isString }?.content ?: return emptyList() }
}
