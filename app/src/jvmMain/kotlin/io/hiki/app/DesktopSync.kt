package io.hiki.app

import io.hiki.app.data.PropertiesFileStorage
import io.hiki.app.sync.SyncSettings
import io.hiki.app.sync.SyncTarget
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SyncCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/** System property with the web app bundle for the embedded server (set by `./gradlew :app:run`). */
private const val WEB_DIRECTORY_PROPERTY = "hiki.webDirectory"

/** The desktop's sync: where to sync to, and the in-process server if it started one (stopped on exit). */
internal class DesktopSync(val target: SyncTarget?, val embeddedServer: EmbeddedHikiServer?) {
    /** Stops the embedded server (after the session is closed, so the last pushes are done). */
    suspend fun stopServer() {
        val server = embeddedServer ?: return
        withContext(Dispatchers.IO) { server.stop(gracePeriodMillis = 200, timeoutMillis = 1_000) }
    }

    companion object {
        /**
         * Reads `sync.properties` in [dataDirectory] (created as a commented template if missing). A configured remote
         * server is used as is; otherwise the embedded server starts on 127.0.0.1 with the same data directory (its
         * database `hiki-server.db` next to `client.db`). If it cannot start, Hiki runs local only.
         */
        suspend fun start(dataDirectory: File): DesktopSync {
            val settingsFile = File(dataDirectory, SyncSettings.FILE_NAME)
            writeTemplateIfMissing(settingsFile)
            val settings = SyncSettings.read(PropertiesFileStorage(settingsFile))
            settings.remoteTarget?.let { remote ->
                println("Hiki: syncing with ${remote.baseUrl} (from ${settingsFile.path})")
                return DesktopSync(remote, embeddedServer = null)
            }
            val webDirectory = (settings.webDirectory ?: System.getProperty(WEB_DIRECTORY_PROPERTY))
                ?.let(::File)?.takeIf { it.isAbsolute }?.path
            val server = startEmbeddedServer(dataDirectory, settings.embeddedServerPort ?: SyncSettings.DEFAULT_EMBEDDED_PORT, webDirectory)
                ?: return DesktopSync(target = null, embeddedServer = null)
            val webNote = if (webDirectory != null && File(webDirectory, "index.html").isFile) {
                "; web app at ${server.baseUrl}/ (sign in with the token in ${File(dataDirectory, "server-token").path})"
            } else {
                "; no web app (build it with ./gradlew :app:wasmJsBrowserDistribution)"
            }
            println("Hiki: built-in sync server on ${server.baseUrl}$webNote")
            return DesktopSync(SyncTarget(server.baseUrl, SyncCredentials.Bearer(server.token)), server)
        }

        /**
         * On [port], or on a free port if it is taken (the browser's origin then changes; logged). The port is probed
         * first rather than retried after a failed start, so the server database is opened only once.
         */
        private suspend fun startEmbeddedServer(dataDirectory: File, port: Int, webDirectory: String?): EmbeddedHikiServer? {
            val chosenPort = if (port == 0 || isLoopbackPortFree(port)) {
                port
            } else {
                println("Hiki: port $port is taken; starting the built-in sync server on a free port")
                0
            }
            return try {
                EmbeddedHikiServer.start(dataDirectory.absolutePath, chosenPort, webDirectory)
            } catch (failure: Exception) {
                println("Hiki: the built-in sync server did not start ($failure); working local only")
                null
            }
        }

        private fun isLoopbackPortFree(port: Int): Boolean = try {
            ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
        } catch (failure: IOException) {
            false
        }

        private fun writeTemplateIfMissing(settingsFile: File) {
            if (settingsFile.exists()) return
            try {
                settingsFile.parentFile?.mkdirs()
                settingsFile.writeText(SyncSettings.TEMPLATE)
            } catch (failure: IOException) {
                println("Hiki: could not create ${settingsFile.path}: $failure")
            }
        }
    }
}
