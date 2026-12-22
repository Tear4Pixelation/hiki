package io.hiki.server

import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer

/**
 * The sync server running inside the desktop app's JVM (VISION.md: local mode, no setup). Binds to 127.0.0.1 only;
 * the desktop client syncs with it through [baseUrl] and [token] like with any other server
 * (`HttpSyncTransport(baseUrl, SyncCredentials.Bearer(token))`).
 *
 * The token is never logged; [toString] leaves it out.
 */
class EmbeddedHikiServer private constructor(
    private val server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>,
    /** For example `http://127.0.0.1:41234`. */
    val baseUrl: String,
    val port: Int,
    /** The server's access token (also in `server-token` in the data directory). */
    val token: String,
    val dataDirectory: String,
) : AutoCloseable {
    /**
     * The running sync service: for the admin dashboard's [SyncService.health] in local mode, diagnostics and tests.
     *
     * Example: `val lagging = server.syncService.health().replicas.filter { it.lagOperations > 0 }`.
     */
    val syncService: SyncService get() = server.application.attributes[SyncServiceKey]

    /** Stops accepting connections, lets running calls finish for up to [gracePeriodMillis], then closes the database. */
    fun stop(gracePeriodMillis: Long = 500, timeoutMillis: Long = 2_000) {
        server.stop(gracePeriodMillis, timeoutMillis)
    }

    override fun close() = stop()

    override fun toString(): String = "EmbeddedHikiServer($baseUrl, data in $dataDirectory)"

    companion object {
        /**
         * Starts the server on 127.0.0.1. [port] 0 picks a free port (the default, so a second app instance or a
         * busy port never blocks startup); the Host and Origin checks follow the port actually bound.
         * [dataDirectory] must be absolute; by default the platform data directory, shared with the desktop
         * client's own database (`client.db` next to `hiki-server.db`). [webDirectory] (absolute, optional) is the web
         * app's bundle, served at `/` so a browser on this machine can use the same workspace (see [WebAppFiles]).
         */
        suspend fun start(
            dataDirectory: String = defaultDataDirectory(),
            port: Int = 0,
            webDirectory: String? = null,
        ): EmbeddedHikiServer {
            val config = ServerConfig(dataDirectory = dataDirectory, port = port, host = DEFAULT_HOST, webDirectory = webDirectory)
            prepareDataDirectory(dataDirectory)
            val token = loadOrCreateAccessToken(dataDirectory).token
            val server = embeddedServer(CIO, port = port, host = DEFAULT_HOST) { hikiModule(config) }
            // A failed start (e.g. the port is taken) stops the server again, which also closes its database.
            val boundPort = try {
                server.startSuspend(wait = false)
                server.engine.resolvedConnectors().first().port
            } catch (failure: Throwable) {
                server.stop(0, 0)
                throw failure
            }
            return EmbeddedHikiServer(server, "http://$DEFAULT_HOST:$boundPort", boundPort, token, dataDirectory)
        }
    }
}
