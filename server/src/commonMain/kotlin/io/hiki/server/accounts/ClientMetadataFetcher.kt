package io.hiki.server.accounts

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/*
 * **The production Client ID Metadata Document fetch** (M9.8, CIMD on): [ClientMetadataTransport] with Ktor's own
 * client engine of each platform ([metadataHttpClient]: **Curl** on linuxX64, **WinHttp** on mingwX64, the **Java**
 * engine on the JVM), each verifying the server's certificate for the URL's host with the platform's trust store.
 *
 * None of these engines lets the caller choose the address it connects to (no resolve or connect-to hook), and letting
 * the engine resolve the name again after the check would open the DNS-rebinding gap CIMD §10.7 warns about. So the
 * engine reaches the server **only through a one-shot tunnel** ([PinnedTunnel]): an HTTP `CONNECT` proxy on
 * `127.0.0.1`, on a fresh port, for this one request. It accepts one connection, answers only `CONNECT <host>:<port>`
 * for exactly the URL's authority, and opens the TCP connection itself **to the address the registry checked**
 * ([OAuthClientRegistry]: every resolved address against [SpecialUseAddresses]), never resolving the name. TLS runs end
 * to end between the engine and the server through the tunnel (SNI, certificate and hostname checks are the engine's),
 * so the tunnel never sees the document in clear. A response that didn't come through the tunnel is thrown away
 * ([PinnedTunnel.used]), so an engine that bypassed the proxy (an environment's `no_proxy`) can't deliver one.
 *
 * Caps: the whole fetch within its `timeout`; at most `maxBytes` + 1 of body read (then truncated); at most
 * [MAX_UPSTREAM_BYTES] through the tunnel (handshake, headers, body: a bound on what an engine buffers); no redirects
 * (Ktor's `followRedirects = false`, and the engines don't follow on their own: Curl's `FOLLOWLOCATION` is never set,
 * WinHttp's engine disables redirects, the Java engine's client never follows), and a redirect's target couldn't pass
 * the tunnel anyway. `Accept: application/json`, `Accept-Encoding: identity`.
 */

/** The platform's client for one metadata fetch through the HTTP proxy at [proxyUrl], or null where there is none. */
internal expect fun metadataHttpClient(proxyUrl: String): HttpClient?

/** Why this platform can't fetch metadata documents (logged once at startup), or null if it can. */
internal expect fun metadataFetchUnavailableReason(): String?

/** Every address [host] resolves to (IPv4 dotted, IPv6 text), through the platform resolver; blocking. */
internal expect fun resolveAllAddresses(host: String): List<String>

/** The production transport where the platform has a fetcher (see [metadataFetchUnavailableReason]), else null. */
fun platformClientMetadataTransport(): ClientMetadataTransport? =
    if (metadataFetchUnavailableReason() == null) PinnedMetadataTransport() else null

/**
 * A resolved `sockaddr` as address text, read by byte offset (the native resolvers): a `sockaddr_in` is 16 bytes with
 * the IPv4 address at 4, a `sockaddr_in6` 28 bytes with the IPv6 address at 8, on Linux and Windows alike. IPv6 comes
 * out uncompressed (`2001:db8:0:0:0:0:0:1`), which [ClientAddresses.parseIpv6] reads. Anything else: null.
 */
internal object SocketAddressText {
    fun of(length: Long, byteAt: (Int) -> Byte): String? = when (length) {
        16L -> (4 until 8).joinToString(".") { index -> (byteAt(index).toInt() and 0xff).toString() }
        28L -> (0 until 8).joinToString(":") { group ->
            val high = byteAt(8 + group * 2).toInt() and 0xff
            val low = byteAt(9 + group * 2).toInt() and 0xff
            ((high shl 8) or low).toString(16)
        }
        else -> null
    }
}

/** What a pinned fetch tunnels through, at most: the TLS handshake (certificate chains), the headers and the capped body. */
internal const val MAX_UPSTREAM_BYTES = 256L * 1024

/**
 * [ClientMetadataTransport] through [PinnedTunnel] (see the file comment). [clientFactory] makes the engine's client
 * for a proxy URL (tests give one that trusts their own certificate); [resolver] answers a name's addresses.
 */
class PinnedMetadataTransport internal constructor(
    private val clientFactory: (proxyUrl: String) -> HttpClient?,
    private val resolver: (host: String) -> List<String>,
) : ClientMetadataTransport {
    constructor() : this(::metadataHttpClient, ::resolveAllAddresses)

    /** Blocking resolvers run off the caller; a slow one is given up on after [RESOLVE_TIMEOUT] (its thread finishes alone). */
    override suspend fun resolve(host: String): List<String> {
        val lookup = resolverScope.async { runCatching { resolver(host) }.getOrDefault(emptyList()) }
        return withTimeoutOrNull(RESOLVE_TIMEOUT) { lookup.await() } ?: emptyList()
    }

    override suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration): ClientMetadataResponse? =
        get(url, address, maxBytes, timeout, accept = "application/json")

    /** [get] with another `Accept` header (the favicon fetch, docs/links.md §3.2); same pinning and caps. */
    suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration, accept: String): ClientMetadataResponse? {
        val target = runCatching { Url(url) }.getOrNull() ?: return null
        if (target.protocol != URLProtocol.HTTPS || target.host.isEmpty()) return null
        return try {
            withTimeoutOrNull(timeout) { fetchPinned(url, target.host, target.port, address, maxBytes, accept) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
    }

    private suspend fun fetchPinned(url: String, host: String, port: Int, address: String, maxBytes: Int, accept: String): ClientMetadataResponse? {
        val selector = SelectorManager(Dispatchers.IO)
        try {
            val listener = aSocket(selector).tcp().bind("127.0.0.1", 0)
            try {
                val proxyPort = (listener.localAddress as InetSocketAddress).port
                val tunnel = PinnedTunnel(host, port, address)
                return coroutineScope {
                    val serving = launch { tunnel.serveOnce(listener, selector) }
                    try {
                        val client = clientFactory("http://127.0.0.1:$proxyPort") ?: return@coroutineScope null
                        val response = client.use { read(it, url, maxBytes, accept) }
                        // Only what came through the pinned tunnel counts.
                        response.takeIf { tunnel.used }
                    } finally {
                        serving.cancel()
                    }
                }
            } finally {
                listener.close()
            }
        } finally {
            selector.close()
        }
    }

    private suspend fun read(client: HttpClient, url: String, maxBytes: Int, accept: String): ClientMetadataResponse =
        client.prepareGet(url) {
            header(HttpHeaders.Accept, accept)
            header(HttpHeaders.AcceptEncoding, "identity")
        }.execute { response ->
            val body = response.bodyAsChannel().readBuffer(maxBytes + 1L).readByteArray()
            ClientMetadataResponse(
                status = response.status.value,
                contentType = response.headers[HttpHeaders.ContentType],
                cacheControl = response.headers[HttpHeaders.CacheControl],
                body = if (body.size > maxBytes) body.copyOf(maxBytes) else body,
                truncated = body.size > maxBytes,
                location = response.headers[HttpHeaders.Location],
            )
        }

    private companion object {
        val RESOLVE_TIMEOUT: Duration = OAuthClientRegistry.FETCH_TIMEOUT
        val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/**
 * A one-shot HTTP `CONNECT` proxy that pins the connection (see the file comment): one accepted connection, only
 * `CONNECT [host]:[port]` (the URL's own authority, case-insensitive), then a TCP connection to [address] and bytes
 * copied both ways, at most [MAX_UPSTREAM_BYTES] from the server. Anything else is answered 403 and closed.
 */
internal class PinnedTunnel(private val host: String, private val port: Int, private val address: String) {
    /** True once a `CONNECT` for the expected authority was tunnelled to [address]. */
    @Volatile
    var used: Boolean = false
        private set

    suspend fun serveOnce(listener: ServerSocket, selector: SelectorManager) {
        val downstream = listener.accept()
        // One connection only: nobody else on this machine gets a second one through it.
        listener.close()
        try {
            val fromEngine = downstream.openReadChannel()
            val toEngine = downstream.openWriteChannel(autoFlush = true)
            val authority = readConnectAuthority(fromEngine)
            if (authority == null || !authorityMatches(authority)) {
                toEngine.writeStringUtf8("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                return
            }
            val upstream = withTimeout(OAuthClientRegistry.FETCH_TIMEOUT) { aSocket(selector).tcp().connect(InetSocketAddress(address, port)) }
            try {
                used = true
                toEngine.writeStringUtf8("HTTP/1.1 200 Connection established\r\n\r\n")
                val fromServer = upstream.openReadChannel()
                val toServer = upstream.openWriteChannel(autoFlush = true)
                coroutineScope {
                    val outbound = launch { copyAndFlush(fromEngine, toServer, Long.MAX_VALUE) }
                    copyAndFlush(fromServer, toEngine, MAX_UPSTREAM_BYTES)
                    outbound.cancel()
                }
            } finally {
                upstream.close()
            }
        } finally {
            downstream.close()
        }
    }

    private suspend fun copyAndFlush(from: ByteReadChannel, to: ByteWriteChannel, limit: Long) {
        from.copyTo(to, limit)
        to.flush()
    }

    /** The authority of a `CONNECT <authority> HTTP/1.x` head (its header lines read and ignored), or null. */
    private suspend fun readConnectAuthority(input: ByteReadChannel): String? {
        val requestLine = runCatching { input.readLineStrict(MAX_HEAD_LINE.toLong()) }.getOrNull() ?: return null
        val parts = requestLine.split(' ')
        if (parts.size != 3 || parts[0] != "CONNECT" || !parts[2].startsWith("HTTP/1.")) return null
        repeat(MAX_HEAD_LINES) {
            val line = runCatching { input.readLineStrict(MAX_HEAD_LINE.toLong()) }.getOrNull() ?: return null
            if (line.isEmpty()) return parts[1]
        }
        return null
    }

    private fun authorityMatches(authority: String): Boolean {
        val separator = authority.lastIndexOf(':')
        if (separator <= 0) return false
        val requestedHost = authority.substring(0, separator).removeSurrounding("[", "]")
        val requestedPort = authority.substring(separator + 1).toIntOrNull() ?: return false
        return requestedPort == port && requestedHost.equals(host.removeSurrounding("[", "]"), ignoreCase = true)
    }

    private companion object {
        const val MAX_HEAD_LINE = 4096
        const val MAX_HEAD_LINES = 50
    }
}
