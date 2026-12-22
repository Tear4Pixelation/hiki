package io.hiki.server

import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * `hiki-server healthcheck`: asks the server configured like this process (same data directory, URL, port) for
 * `GET /api/v1/health` on its listen address, with the `Host` it accepts, and returns true for a 200 within 5 seconds.
 * For a container's `HEALTHCHECK`: the image needs no curl or wget.
 */
internal suspend fun checkHealth(config: ServerConfig): Boolean {
    val connectHost = when (config.host.removeSurrounding("[", "]")) {
        "0.0.0.0", "" -> "127.0.0.1"
        "::" -> "::1"
        else -> config.host
    }
    val hostHeader = config.publicOrigin?.let { Url(it).hostWithPortIfSpecified } ?: "127.0.0.1:${config.port}"
    val selector = SelectorManager(Dispatchers.IO)
    return try {
        withTimeoutOrNull(5.seconds) {
            val socket = aSocket(selector).tcp().connect(connectHost, config.port)
            try {
                socket.openWriteChannel(autoFlush = true)
                    .writeStringUtf8("GET /api/v1/health HTTP/1.1\r\nHost: $hostHeader\r\nConnection: close\r\n\r\n")
                val reader = socket.openReadChannel()
                val statusLine = StringBuilder()
                while (statusLine.length < 128) {
                    val character = reader.readByte().toInt().toChar()
                    if (character == '\n') break
                    statusLine.append(character)
                }
                statusLine.split(' ').getOrNull(1) == "200"
            } finally {
                socket.close()
            }
        } ?: false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        false
    } finally {
        selector.close()
    }
}
