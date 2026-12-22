package io.hiki.core.publish

/**
 * How readers reach a custom address (docs/publish.md §11.7): `https://<host>` in production. A development server
 * whose public origin is plain http with a port on a private host (`HIKI_PUBLIC_ORIGIN=http://localhost:18760`) serves
 * its custom addresses on that same port without TLS, so their URLs are `http://<host>:<port>` there (2026-12-22).
 * The server and the app build custom-address URLs with this one rule.
 */
object PublishOrigins {
    private val devOrigin = Regex("""^http://([^/:@]+):(\d{1,5})/?$""")

    /** `https://docs.example.com`, or `http://wiki.localhost:18760` behind a private http development origin. */
    fun customAddressOrigin(host: String, publicOrigin: String): String {
        val match = devOrigin.matchEntire(publicOrigin.trim()) ?: return "https://$host"
        val (originHost, port) = match.destructured
        return if (isPrivateHost(originHost.lowercase())) "http://$host:$port" else "https://$host"
    }

    /** A custom address's site URL (`https://docs.example.com/one/`, the bare host's `https://docs.example.com/`). */
    fun customSiteUrl(host: String, path: String, publicOrigin: String): String =
        customAddressOrigin(host, publicOrigin) + "/" + if (path.isEmpty()) "" else "$path/"

    /** Only a development machine's or private network's host: never a public name. */
    private fun isPrivateHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".test") || host.endsWith(".local")) return true
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4) return false
        return parts[0] == 127 || parts[0] == 10 || (parts[0] == 192 && parts[1] == 168) || (parts[0] == 172 && parts[1] in 16..31)
    }
}
