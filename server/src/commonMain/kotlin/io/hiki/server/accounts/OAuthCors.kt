package io.hiki.server.accounts

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond

/**
 * **CORS for browser-based MCP clients** (M9.8; e.g. the MCP Inspector, whose OAuth flow runs in the page): exactly the
 * endpoints a public client calls from script, and nothing else:
 *
 * - the discovery documents (`GET`): `/.well-known/oauth-protected-resource[/mcp]`, `/.well-known/oauth-authorization-server`;
 * - `POST /oauth/token`, `POST /oauth/register`, `POST /oauth/revoke`.
 *
 * Every answer there carries `Access-Control-Allow-Origin: *` and **never** `Access-Control-Allow-Credentials`: these
 * endpoints read no cookie (codes, verifiers, refresh tokens and registrations are their own proof), so a page on any
 * origin learns nothing a server-side client couldn't. A preflight (`OPTIONS`) is answered here with 204, the one
 * method, `Content-Type` and `MCP-Protocol-Version` (the TypeScript SDK sends it on discovery), for 10 minutes.
 * [io.hiki.server.HostOriginGuard] still checks `Host` on them but skips its `Origin` rule ([isCorsPath]).
 *
 * Never on `/oauth/authorize` (a page the person navigates to, with their session), any session or API route, or
 * `/mcp`: there a foreign `Origin` stays 403 (MCP's DNS-rebinding rule), so a browser client reaches `/mcp` through
 * its own proxy (the Inspector's default "via proxy" connection; its "direct" mode is refused).
 */
internal object OAuthCors {
    private val discoveryPaths = setOf(
        "/.well-known/oauth-protected-resource",
        "/.well-known/oauth-protected-resource/mcp",
        "/.well-known/oauth-authorization-server",
    )
    private val clientPaths = setOf(TOKEN_PATH, REGISTER_PATH, REVOKE_PATH)

    /** True for the paths that answer cross-origin script (and so skip the `Origin` rule). */
    fun isCorsPath(path: String): Boolean = path in discoveryPaths || path in clientPaths

    const val ALLOWED_HEADERS = "Content-Type, MCP-Protocol-Version"
    const val MAX_AGE_SECONDS = 600

    /** Installed in hosted mode only (where the OAuth routes exist), after `HostOriginGuard`. */
    val Plugin = createApplicationPlugin("OAuthCors") {
        onCall { call ->
            val path = call.request.path()
            if (!isCorsPath(path)) return@onCall
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            if (call.request.local.method != HttpMethod.Options) return@onCall
            call.response.header(HttpHeaders.AccessControlAllowMethods, if (path in discoveryPaths) "GET" else "POST")
            call.response.header(HttpHeaders.AccessControlAllowHeaders, ALLOWED_HEADERS)
            call.response.header(HttpHeaders.AccessControlMaxAge, MAX_AGE_SECONDS.toString())
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
