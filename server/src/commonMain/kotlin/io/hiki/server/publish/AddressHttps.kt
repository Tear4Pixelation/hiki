package io.hiki.server.publish

import io.hiki.server.accounts.PinnedMetadataTransport
import io.hiki.server.accounts.metadataFetchUnavailableReason
import io.ktor.http.Url
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTPS check of a Ready address (docs/publish.md §11.3): its result in `publish_addresses.https_state`. Null there
 * means not checked (DNS isn't Ready, or this server can't make HTTPS requests).
 */
object HttpsStates {
    /** The probe reached this Hiki server over HTTPS with a trusted certificate. */
    const val OK = "ok"

    /** Caddy asked for the certificate during the probe but has none yet (it's being fetched, or fetching fails). */
    const val PENDING = "pending"

    /** Port 443 answered, but without a certificate for the host, and Caddy never asked: on-demand TLS is off. */
    const val MISSING = "missing"

    /** No connection to port 443 of the host from this server. */
    const val UNREACHABLE = "unreachable"

    /** HTTPS works, but the answer didn't come from this Hiki server (another server or proxy answers). */
    const val ELSEWHERE = "elsewhere"
}

/** What one HTTPS request came back with: the HTTPS probe's network seam (tests use a fake, never the network). */
sealed interface HttpsAnswer {
    /** An answer over HTTPS, with a certificate the client trusted. [body] is at most a few kilobytes. */
    class Answered(val status: Int, val body: String) : HttpsAnswer

    /** No TCP connection to port 443: nothing listens there, or a firewall is in the way. */
    data object NoConnection : HttpsAnswer

    /** Connected, but no HTTPS answer: the TLS handshake failed (no certificate for the host) or it timed out. */
    data object NoHttps : HttpsAnswer
}

/** GETs an `https://` URL: certificate verified, no redirects followed. */
fun interface AddressHttpsClient {
    suspend fun get(url: String): HttpsAnswer
}

/**
 * The production client: the host's addresses from the system resolver, a plain TCP connect to port 443 first (so a
 * blocked port isn't mistaken for missing TLS), then [PinnedMetadataTransport]'s pinned, verified GET to that address.
 */
class PinnedAddressHttpsClient internal constructor(
    private val pinned: PinnedMetadataTransport = PinnedMetadataTransport(),
    private val timeout: Duration = REQUEST_TIMEOUT,
) : AddressHttpsClient {
    override suspend fun get(url: String): HttpsAnswer {
        val host = runCatching { Url(url).host }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return HttpsAnswer.NoConnection
        val reachable = pinned.resolve(host).filter { canConnect(it) }
        if (reachable.isEmpty()) return HttpsAnswer.NoConnection
        for (address in reachable) {
            val response = pinned.get(url, address, MAX_BODY_BYTES, timeout, accept = "text/plain") ?: continue
            return HttpsAnswer.Answered(response.status, response.body.decodeToString())
        }
        return HttpsAnswer.NoHttps
    }

    private suspend fun canConnect(address: String): Boolean {
        val selector = SelectorManager(Dispatchers.IO)
        return try {
            withTimeoutOrNull(CONNECT_TIMEOUT) { aSocket(selector).tcp().connect(InetSocketAddress(address, 443)).close(); true } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            false
        } finally {
            selector.close()
        }
    }

    private companion object {
        const val MAX_BODY_BYTES = 4096
        val CONNECT_TIMEOUT: Duration = 5.seconds

        /** Caddy fetches the certificate during the first handshake, which can take a while. */
        val REQUEST_TIMEOUT: Duration = 20.seconds
    }
}

/** The platform's client, or null where the server can't make HTTPS requests (then HTTPS isn't checked). */
fun platformAddressHttpsClient(): AddressHttpsClient? =
    if (metadataFetchUnavailableReason() == null) PinnedAddressHttpsClient() else null
