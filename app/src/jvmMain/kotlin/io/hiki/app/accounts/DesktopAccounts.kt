package io.hiki.app.accounts

import io.hiki.app.data.KeyValueStorage
import io.hiki.app.sync.SyncTarget
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * The desktop's accounts (M8.4b): the real [HikiAccountBackend] over the data directory (registry in the UI settings
 * file, tokens in `accounts/`, databases next to each other), and the start-up choice of the database to open.
 */
object DesktopAccounts {
    fun create(dataDirectory: File, settings: KeyValueStorage, scope: CoroutineScope): HikiAccountBackend = HikiAccountBackend(
        settings = settings,
        tokenStore = FileTokenStore(dataDirectory),
        databaseFiles = DirectoryDatabaseFiles(dataDirectory),
        signInPlatform = DesktopSignInPlatform(),
        scope = scope,
        iconCache = FileIconCache(File(dataDirectory, "icons")),
    )

    /**
     * Registers the server the desktop syncs with today ([localTarget]: the built-in server when [embedded], or a
     * `sync.properties` server), moving `client.db` to `client-<serverKey>-<workspaceId>.db` once its workspace is known,
     * then picks the workspace to open: the last opened one (any server, hosted ones included), else the local server's.
     * Without any registered workspace it is `client.db` as before (local only, or a device that never synced).
     */
    suspend fun openInitial(backend: HikiAccountBackend, localTarget: SyncTarget?, embedded: Boolean): WorkspaceOpening {
        val serverKey = localTarget?.let { target ->
            backend.registerLocalServer(
                kind = if (embedded) ServerKind.Embedded else ServerKind.Local,
                baseUrl = target.baseUrl,
                credentials = target.credentials,
                legacyDatabaseName = ClientDatabaseNames.LEGACY_NAME,
                serverKey = if (embedded) ClientDatabaseNames.EMBEDDED_SERVER_KEY else null,
            )
        }
        return backend.startWorkspace(serverKey)
            ?: WorkspaceOpening(serverKey ?: ClientDatabaseNames.EMBEDDED_SERVER_KEY, null, null, ClientDatabaseNames.LEGACY_NAME, localTarget)
    }
}
