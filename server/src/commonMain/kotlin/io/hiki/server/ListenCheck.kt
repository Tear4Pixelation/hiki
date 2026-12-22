package io.hiki.server

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.awaitClosed
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

/**
 * Why the server can't listen on [host]:[port], as the one line `hiki-server` prints before it exits, or null if it
 * can. Checked before anything else starts: Ktor's own bind failure surfaces on the native server as an uncaught
 * coroutine exception (a long stack trace, exit 134) and only after the setup link was printed. The port is bound and
 * released again; another process could still take it in between, which [isAddressInUse] then reports from the start.
 *
 * The probe binds with `SO_REUSEADDR` where [reusesListenAddress], like the real listener ([hikiEngine]): right after
 * a restart the previous server's connections still hold the port in FIN-WAIT-2 or TIME_WAIT, and only a socket that
 * is really listening must count as "in use" (`systemctl restart` failed with "Port … is already in use").
 */
internal suspend fun listenProblem(host: String, port: Int): String? {
    val selector = SelectorManager(Dispatchers.IO)
    return try {
        val probe = aSocket(selector).tcp().bind(host, port) { reuseAddress = reusesListenAddress }
        probe.close()
        // Closing is asynchronous on the native server: wait until the port is free again for the real bind.
        probe.awaitClosed()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (isAddressInUse(failure)) portInUseMessage(port)
        else "Hiki can't listen on $host:$port (${failure.message ?: failure::class.simpleName}). Check HIKI_HOST and HIKI_PORT."
    } finally {
        selector.close()
    }
}

/**
 * The CIO server `hiki-server` runs on [host]:[port], its listener bound with `SO_REUSEADDR` where
 * [reusesListenAddress] (Ktor CIO's default is off), so a restarted server can take the port while the previous one's
 * closed connections linger; a socket that is still listening on it keeps it taken all the same.
 */
internal fun hikiEngine(host: String, port: Int, module: Application.() -> Unit) =
    embeddedServer(CIO, configure = {
        connector {
            this.host = host
            this.port = port
        }
        reuseAddress = reusesListenAddress
    }, module = module)

internal fun portInUseMessage(port: Int): String =
    "Port $port is already in use. Is another Hiki server running? Set HIKI_PORT to use another port."

/** True if [failure] or one of its causes is "address already in use" (JVM `BindException`, POSIX `EADDRINUSE`). */
internal fun isAddressInUse(failure: Throwable): Boolean = generateSequence(failure) { it.cause }.take(16).any { cause ->
    val message = cause.message.orEmpty()
    "AddressAlreadyInUse" in (cause::class.simpleName ?: "") || "EADDRINUSE" in message ||
        message.contains("address already in use", ignoreCase = true)
}
