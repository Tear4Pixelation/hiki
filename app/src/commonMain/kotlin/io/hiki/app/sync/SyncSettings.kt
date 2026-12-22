package io.hiki.app.sync

import io.hiki.app.data.KeyValueStorage
import io.hiki.storage.SyncCredentials

/**
 * The device's sync configuration, read from a small settings file (`sync.properties`, see docs/ui-sync.md) until
 * there is a settings UI. Desktop: in the data directory next to `client.db`; Android: the app's external files
 * directory (writable with `adb push`).
 *
 * - [serverUrl] and [token]: a remote server (origin such as `https://hiki.example.com`) and its access token. When
 *   set, the desktop app does not start its embedded server.
 * - [embeddedServerPort]: the desktop's in-process server port (default [DEFAULT_EMBEDDED_PORT]); a fixed port keeps
 *   the browser's origin (its local database and sign-in) the same across restarts.
 * - [webDirectory]: the web app bundle the embedded server serves at `/`.
 */
data class SyncSettings(
    val serverUrl: String? = null,
    val token: String? = null,
    val embeddedServerPort: Int? = null,
    val webDirectory: String? = null,
) {
    /** A remote server is configured (URL and token). */
    val remoteTarget: SyncTarget?
        get() {
            val url = serverUrl ?: return null
            val accessToken = token ?: return null
            return SyncTarget(url.trimEnd('/'), SyncCredentials.Bearer(accessToken))
        }

    companion object {
        const val FILE_NAME = "sync.properties"
        const val SERVER_URL_KEY = "serverUrl"
        const val TOKEN_KEY = "token"
        const val EMBEDDED_PORT_KEY = "embeddedServerPort"
        const val WEB_DIRECTORY_KEY = "webDirectory"

        /** The desktop's embedded server port: next to the standalone server's 18740, so both can run. */
        const val DEFAULT_EMBEDDED_PORT = 18741

        /** The file's contents when the app creates it: every key, commented out, with what it does. */
        val TEMPLATE: String = """
            |# Hiki sync settings for this device (read at start; restart Hiki after editing).
            |#
            |# Remote server: its origin and access token (the server-token file in the server's data directory).
            |# Desktop: when set, the built-in server is not started. Android: without them, Hiki only saves locally.
            |#$SERVER_URL_KEY=https://hiki.example.com
            |#$TOKEN_KEY=
            |#
            |# Desktop only: the built-in server's port on 127.0.0.1 (default $DEFAULT_EMBEDDED_PORT) and the web app it
            |# serves at / (the folder app/build/dist/wasmJs/productionExecutable of a web build).
            |#$EMBEDDED_PORT_KEY=$DEFAULT_EMBEDDED_PORT
            |#$WEB_DIRECTORY_KEY=/path/to/hiki/app/build/dist/wasmJs/productionExecutable
            |
        """.trimMargin()

        fun read(storage: KeyValueStorage): SyncSettings = SyncSettings(
            serverUrl = storage.read(SERVER_URL_KEY)?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
            token = storage.read(TOKEN_KEY)?.trim()?.takeIf { it.isNotEmpty() },
            embeddedServerPort = storage.read(EMBEDDED_PORT_KEY)?.trim()?.toIntOrNull()?.takeIf { it in 0..65535 },
            webDirectory = storage.read(WEB_DIRECTORY_KEY)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}
