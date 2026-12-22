package io.hiki.server

import io.ktor.http.Url

/** Default port of the sync server. Overridable with the `HIKI_PORT` environment variable. */
const val DEFAULT_PORT = 18740

/** Local mode binds to loopback only (docs/operations.md §8). */
const val DEFAULT_HOST = "127.0.0.1"

data class ServerConfig(
    /** Absolute path of the directory holding the database and the token file. */
    val dataDirectory: String,
    /** 0 picks a free port (the in-process desktop server); Host and Origin checks then use the bound port. */
    val port: Int = DEFAULT_PORT,
    val host: String = DEFAULT_HOST,
    /**
     * Null: **local mode** (accounts.md A36), `Host` must be `localhost:<port>` or `127.0.0.1:<port>` (§8), the access
     * token is the credential. Set (e.g. `https://hiki.example.com`): **hosted mode**, `Host` and `Origin` must match
     * this origin, and accounts sign in (`accounts.db`, A1–A7). An `http://` origin is accepted only for a private host
     * (see [isPrivateHttpOrigin]) or with [allowInsecure].
     */
    val publicOrigin: String? = null,
    /**
     * Absolute path of the web app's production bundle (`app/build/dist/wasmJs/productionExecutable`), served at `/`
     * for signed-in browsers (see [WebAppFiles]), or null: no web app, `/` is the plain signed-in page.
     */
    val webDirectory: String? = null,
    /** `HIKI_TRUSTED_PROXIES` (A4, A35): peers whose `X-Forwarded-For` is believed, e.g. `127.0.0.1`. */
    val trustedProxies: Set<String> = emptySet(),
    /** `HIKI_ALLOW_INSECURE=1` (A35 (61)): allow a hosted `http://` origin on a public host anyway. */
    val allowInsecure: Boolean = false,
    /** A35's DoS limits and the default storage quota (hosted mode; `HIKI_LIMIT_*`, `HIKI_WORKSPACE_QUOTA_MB`). */
    val limits: ServerLimits = ServerLimits(),
    /** `HIKI_FAVICONS=off`: no favicon fetching (docs/links.md §3); the route answers 503 `faviconsOff`, the apps show globes. */
    val favicons: Boolean = true,
) {
    init {
        require(isAbsolutePath(dataDirectory)) { "The data directory must be an absolute path: $dataDirectory" }
        require(webDirectory == null || isAbsolutePath(webDirectory)) { "The web directory must be an absolute path: $webDirectory" }
        require(publicOrigin == null || publicOrigin.startsWith("https://") || publicOrigin.startsWith("http://")) {
            "HIKI_PUBLIC_ORIGIN must start with https:// or http://"
        }
        require(publicOrigin == null || publicOrigin.startsWith("https://") || allowInsecure || isPrivateHttpOrigin(publicOrigin)) {
            "HIKI_PUBLIC_ORIGIN uses http:// on a public host: passwords and sessions would travel unencrypted. Use https:// " +
                "behind a TLS proxy, or set HIKI_ALLOW_INSECURE=1 to accept the risk."
        }
    }

    companion object {
        /**
         * The command line's [options], then `HIKI_PORT`, `HIKI_HOST`, `HIKI_DATA_DIR` (absolute; default
         * [defaultDataDirectory]), `HIKI_PUBLIC_ORIGIN`, `HIKI_WEB_DIR` (absolute; the web app to serve, default a
         * release's `web/` next to the binary), `HIKI_TRUSTED_PROXIES` (comma-separated addresses or CIDR networks;
         * unset: loopback when listening on loopback), `HIKI_ALLOW_INSECURE` (`1`) and the limits of
         * [ServerLimits.fromEnvironment], then the data directory's stored settings ([resolveServerConfig]).
         */
        internal fun fromEnvironment(options: ServerOptions = ServerOptions()) = resolveServerConfig(
            options,
            environment = ::environmentVariable,
            stored = ::readStoredSettings,
            defaultDataDirectory = ::defaultDataDirectory,
            bundledWebDirectory = ::bundledWebDirectory,
        )

        /**
         * True for an `http://` origin whose host is on a private network (ui-login.md question 7, proposed): loopback,
         * RFC 1918 (`10/8`, `172.16/12`, `192.168/16`), carrier-grade NAT `100.64/10` (NetBird, Tailscale), IPv6 ULA
         * `fc00::/7` and `::1`, and names ending in `.local`, `.home.arpa` or `.localhost`.
         */
        fun isPrivateHttpOrigin(origin: String): Boolean {
            if (!origin.startsWith("http://")) return false
            val host = try { Url(origin).host.lowercase().removeSurrounding("[", "]") } catch (failure: Exception) { return false }
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".home.arpa")) return true
            if (host == "::1" || host.startsWith("fc") || host.startsWith("fd")) return ':' in host
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            return when {
                octets[0] == 127 || octets[0] == 10 -> true
                octets[0] == 172 && octets[1] in 16..31 -> true
                octets[0] == 192 && octets[1] == 168 -> true
                octets[0] == 100 && octets[1] in 64..127 -> true
                else -> false
            }
        }
    }
}
