package io.hiki.server.publish

import io.hiki.server.respondError
import io.hiki.server.accounts.ClientAddresses
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText

class CustomHostSitesConfiguration {
    internal lateinit var addresses: AddressService
    internal lateinit var sites: PublicSites
    /** `HIKI_TRUSTED_PROXIES`: Caddy on the host reaches a containerised Hiki from the bridge gateway, not loopback. */
    internal var trustedProxies: Set<String> = emptySet()
}

/**
 * docs/publish.md §11.3 and §11.7, installed **before** `HostOriginGuard` (whose `Host` rule would refuse these hosts):
 *
 * - **The TLS `ask` endpoint** `GET /_hiki/tls/allowed?domain=<host>`: Caddy's on-demand TLS asks it before getting a
 *   certificate; 200 only for a Ready address, else 404. Only Caddy on this machine may ask: the direct peer must be a
 *   loopback address or one of `HIKI_TRUSTED_PROXIES` (Caddy reaching a container through its bridge gateway), and the
 *   request must carry no forwarding header (every proxied request does), else 404.
 * - **Routing by `Host`**: a request whose host (port removed) is an added address is never the app's. A Ready address
 *   serves only its published sites ([PublicSites.serveAddress]); everything else there, every method but GET and HEAD,
 *   and every address that isn't Ready, answers 404, so no app route (`/api`, `/admin`, `/s/`, sign-in) ever answers on
 *   such a host, and no cookie is read or set there (cookies are host-only).
 * - **The HTTPS probe** `GET /_hiki/address-probe?nonce=` on a Ready address: the server's own HTTPS check (§11.3)
 *   proves the answer came from this server (an HMAC of host and nonce), never the content of anything.
 */
val CustomHostSites = createApplicationPlugin("CustomHostSites", ::CustomHostSitesConfiguration) {
    val addresses = pluginConfig.addresses
    val sites = pluginConfig.sites
    val trustedProxies = pluginConfig.trustedProxies
    onCall { call ->
        if (call.request.path() == TLS_ASK_PATH) {
            if (!isLocalCaddy(call, trustedProxies)) {
                call.respondError(HttpStatusCode.NotFound, "notFound")
                return@onCall
            }
            val allowed = addresses.allowsCertificate(call.request.queryParameters["domain"].orEmpty())
            if (allowed) call.respondText("ok", ContentType.Text.Plain) else call.respondError(HttpStatusCode.NotFound, "notFound")
            return@onCall
        }
        val host = hostOf(call.request.headers[HttpHeaders.Host]) ?: return@onCall
        if (host == addresses.ownHost) return@onCall
        val address = addresses.servingAddress(host)
        if (address == null) {
            // An added address that isn't Ready: nothing (and never the app); any other host goes on to HostOriginGuard.
            if (addresses.isAddedHost(host)) call.respondError(HttpStatusCode.NotFound, "notFound")
            return@onCall
        }
        val method = call.request.local.method
        if (method != HttpMethod.Get && method != HttpMethod.Head) {
            call.respondError(HttpStatusCode.NotFound, "notFound")
            return@onCall
        }
        call.response.header("X-Content-Type-Options", "nosniff")
        if (call.request.path() == ADDRESS_PROBE_PATH) {
            val proof = addresses.probeAnswer(host, call.request.queryParameters["nonce"])
            if (proof == null) {
                call.respondError(HttpStatusCode.NotFound, "notFound")
            } else {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondText(proof, ContentType.Text.Plain)
            }
            return@onCall
        }
        sites.serveAddress(call, address)
    }
}

internal const val TLS_ASK_PATH: String = "/_hiki/tls/allowed"

/** The HTTPS check's probe on a Ready address (§11.3): answers [AddressService.probeAnswer] for `?nonce=`. */
internal const val ADDRESS_PROBE_PATH: String = "/_hiki/address-probe"

/** The `Host` header's host, lowercase, without port or trailing dot; null when absent or malformed. */
internal fun hostOf(header: String?): String? {
    val value = header?.trim()?.lowercase() ?: return null
    if (value.isEmpty() || value.startsWith("[")) return null
    return value.substringBefore(':').removeSuffix(".").takeIf { it.isNotEmpty() }
}

private val LOOPBACK = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")

/** Caddy on this machine: a loopback or trusted-proxy peer, and none of the headers a proxied request carries. */
private fun isLocalCaddy(call: ApplicationCall, trustedProxies: Set<String>): Boolean {
    val peer = call.request.local.remoteAddress.removePrefix("/").removePrefix("[").removeSuffix("]")
    val isLoopback = peer in LOOPBACK || peer.startsWith("127.")
    if (!isLoopback && !ClientAddresses.isTrustedProxy(peer, trustedProxies)) return false
    val headers = call.request.headers
    return headers["X-Forwarded-For"] == null && headers["Forwarded"] == null && headers["X-Real-IP"] == null && headers["X-Forwarded-Host"] == null
}
