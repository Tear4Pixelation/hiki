package io.hiki.app

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import io.hiki.app.accounts.AndroidDatabaseFiles
import io.hiki.app.accounts.AndroidIdentityPlatform
import io.hiki.app.identity.AppAccounts
import io.hiki.app.identity.FirstRunFlag
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.accounts.AndroidKeystoreTokenStore
import io.hiki.app.accounts.AndroidSignInPlatform
import io.hiki.app.accounts.ClientDatabaseNames
import io.hiki.app.accounts.HikiAccountBackend
import io.hiki.app.accounts.ServerKind
import io.hiki.app.accounts.WorkspaceOpening
import io.hiki.app.sync.SyncTarget
import io.hiki.app.data.HikiSession
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.shell.ShellShortcuts
import io.hiki.storage.openAndroidStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import io.hiki.app.sync.SyncSettings
import java.io.File
import java.io.IOException
import java.util.Properties

/** Android [KeyValueStorage]: the app's private SharedPreferences file `hiki-ui-settings`. */
class SharedPreferencesStorage(context: Context) : KeyValueStorage {
    private val preferences = context.getSharedPreferences("hiki-ui-settings", Context.MODE_PRIVATE)

    override fun read(key: String): String? = try {
        preferences.getString(key, null)
    } catch (failure: ClassCastException) {
        null
    }

    override fun write(key: String, value: String?) {
        preferences.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

/**
 * The process-wide Android session: one database connection for the process, kept across activity
 * recreation (rotation, dark mode), so the undo history and the open page survive configuration changes.
 */
object AndroidHiki {
    private val processScope: CoroutineScope = MainScope()
    private var opening: Deferred<SessionState>? = null

    /** Opens the session on first use; later calls return the same one (or retry after a failure). */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun session(context: Context): Deferred<SessionState> {
        opening?.let { existing ->
            val failed = existing.isCompleted && existing.getCompleted() is SessionState.Failed
            if (!failed) return existing
        }
        val applicationContext = context.applicationContext
        io.hiki.app.spelling.AndroidSpelling.applicationContext = applicationContext
        // Time format "System" follows the system's 24-hour switch, which only a Context can read.
        io.hiki.app.settings.androidUses24HourTime = android.text.format.DateFormat.is24HourFormat(applicationContext)
        return processScope.async {
            openSessionState {
                val localStorage = SharedPreferencesStorage(applicationContext)
                val workspace = openInitialWorkspace(applicationContext, localStorage, readSyncSettings(applicationContext).remoteTarget)
                openDatabaseName = workspace.databaseName
                HikiSession.open(
                    store = openAndroidStore(applicationContext, workspace.databaseName),
                    localStorage = localStorage,
                    uiScope = processScope,
                    syncTarget = workspace.syncTarget,
                )
            }
        }.also { opening = it }
    }

    /** The database of the open (or opening) session. */
    var openDatabaseName: String? = null
        private set

    /**
     * Switches the process-wide session to [workspace] (the switcher, a sign-in, a lost workspace): closes the open
     * session first (its queued writes flushed), then opens the other database, as the desktop's `Main.kt` does.
     */
    fun switchTo(context: Context, workspace: WorkspaceOpening): Deferred<SessionState> {
        val applicationContext = context.applicationContext
        val previous = opening
        openDatabaseName = workspace.databaseName
        return processScope.async {
            closeSession(previous)
            openSessionState {
                HikiSession.open(
                    store = openAndroidStore(applicationContext, workspace.databaseName),
                    localStorage = SharedPreferencesStorage(applicationContext),
                    uiScope = processScope,
                    syncTarget = workspace.syncTarget,
                )
            }
        }.also { opening = it }
    }

    /** Closes the open session if its database is [databaseName] (before the accounts backend deletes it). */
    suspend fun release(databaseName: String) {
        if (databaseName != openDatabaseName) return
        closeSession(opening)
        openDatabaseName = null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun closeSession(session: Deferred<SessionState>?) {
        val previous = session?.takeIf { it.isCompleted }?.getCompleted() as? SessionState.Ready ?: return
        withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { previous.session.close() }
    }

    private const val CLOSE_TIMEOUT_MILLIS = 2_000L

    /**
     * The accounts backend (M8.4b): tokens in the AndroidKeyStore, the `io.hiki:/callback` sign-in, one database per
     * (server, workspace). Created once per process; the settings screens (later) use it through [AccountBackend].
     */
    var accounts: HikiAccountBackend? = null
        private set

    /**
     * Registers the `sync.properties` server (local mode, token), moves `client.db` to its per-workspace name once its
     * workspace is known, and picks the workspace to open (the last opened one, hosted ones included).
     */
    private suspend fun openInitialWorkspace(context: Context, localStorage: KeyValueStorage, remoteTarget: SyncTarget?): WorkspaceOpening {
        val backend = accounts ?: HikiAccountBackend(
            settings = localStorage,
            tokenStore = AndroidKeystoreTokenStore(context),
            databaseFiles = AndroidDatabaseFiles(context),
            signInPlatform = AndroidSignInPlatform(context),
            scope = processScope,
        ).also { created ->
            accounts = created
            created.workspaceHost = io.hiki.app.accounts.WorkspaceHost { databaseName -> release(databaseName) }
            // The accounts that aren't open check in with their servers every 15 minutes (multi-account).
            processScope.launch { created.runBackgroundRefresh() }
        }
        val serverKey = remoteTarget?.let { target ->
            backend.registerLocalServer(ServerKind.Local, target.baseUrl, target.credentials, ClientDatabaseNames.LEGACY_NAME)
        }
        return backend.startWorkspace(serverKey)
            ?: WorkspaceOpening(serverKey ?: "device", null, null, ClientDatabaseNames.LEGACY_NAME, remoteTarget)
    }

    /**
     * `sync.properties` in the app's external files directory (`Android/data/<package>/files/`, writable with
     * `adb push` and no root), created as a commented template. Android has no in-process server: without a server
     * URL and token the app works local only. Plain `http://` needs a network security config (Android blocks
     * cleartext traffic by default), so use an `https://` server.
     */
    private suspend fun readSyncSettings(context: Context): SyncSettings = withContext(Dispatchers.IO) {
        val directory = context.getExternalFilesDir(null) ?: return@withContext SyncSettings()
        val file = File(directory, SyncSettings.FILE_NAME)
        val properties = Properties()
        try {
            if (!file.exists()) file.writeText(SyncSettings.TEMPLATE)
            file.inputStream().use(properties::load)
        } catch (failure: IOException) {
            println("Hiki: could not read ${file.path}: $failure")
        }
        SyncSettings.read(
            object : KeyValueStorage {
                override fun read(key: String): String? = properties.getProperty(key)

                override fun write(key: String, value: String?) = Unit
            },
        )
    }

    /**
     * Flush hook for `onPause`/`onStop` (docs/operations.md §5.3): waits for queued writes in the process
     * scope, so it completes even if the activity is destroyed meanwhile.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun flushInBackground() {
        val existing = opening ?: return
        if (!existing.isCompleted) return
        val session = (existing.getCompleted() as? SessionState.Ready)?.session ?: return
        processScope.launch { session.flush() }
    }
}

/** The Android root: [HikiApp] over the process-wide session, with the account screens. */
@Composable
fun AndroidHikiApp(context: Context) {
    val state by produceState<SessionState>(SessionState.Opening, context) {
        value = AndroidHiki.session(context).await()
        // Switching workspaces (the switcher, a sign-in): close the open session, open the other one.
        AndroidHiki.accounts?.currentWorkspace?.collect { opening ->
            if (opening != null && opening.databaseName != AndroidHiki.openDatabaseName) {
                value = SessionState.Opening
                value = AndroidHiki.switchTo(context, opening).await()
            }
        }
    }
    // The backend exists once the session opened (it picks the database); first run is decided with it.
    val accounts = remember(state) {
        AndroidHiki.accounts?.let { backend ->
            val storage = SharedPreferencesStorage(context.applicationContext)
            val firstRun = FirstRunFlag(storage)
            // A device that already holds pages (an upgrade, sync.properties) never sees first run.
            if (firstRun.pending.value && backend.servers.value.isNotEmpty()) firstRun.complete()
            AppAccounts(backend, AndroidIdentityPlatform(context.applicationContext), firstRun)
        }
    }
    // No window-level key hook on Android: hardware-keyboard shortcuts reach the shell through focus.
    // Settings → Appearance and Editing, per device (SharedPreferences).
    val preferences = remember { DevicePreferences(SharedPreferencesStorage(context.applicationContext)) }
    val fileSaver = remember { io.hiki.app.export.AndroidFileSaver(context.applicationContext) }
    io.hiki.app.export.ProvideFileSaver(fileSaver) {
        // docs/update-flow.md §4.4: "Download update" (the server's APK) when sync stops because this app is too old.
        androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.update.LocalAppUpdater provides AndroidAppUpdater) {
            HikiApp(state, remember { ShellShortcuts() }, accounts = accounts, preferences = preferences)
        }
    }
}

/** Android: the too-old dialog offers the server's APK (docs/update-flow.md §4.4); Play Store once listed. */
private object AndroidAppUpdater : io.hiki.app.update.AppUpdater {
    override val platform: io.hiki.app.update.UpdatePlatform = io.hiki.app.update.UpdatePlatform.Android
}
