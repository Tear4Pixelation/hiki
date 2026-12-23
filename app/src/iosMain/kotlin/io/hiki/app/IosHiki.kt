package io.hiki.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.uikit.OnFocusBehavior
import androidx.compose.ui.window.ComposeUIViewController
import io.hiki.app.platform.AppKeysTextInput
import io.hiki.app.accounts.ClientDatabaseNames
import io.hiki.app.accounts.HikiAccountBackend
import io.hiki.app.accounts.IosDatabaseFiles
import io.hiki.app.accounts.IosIdentityPlatform
import io.hiki.app.accounts.IosKeychainTokenStore
import io.hiki.app.accounts.IosSignInPlatform
import io.hiki.app.accounts.WorkspaceHost
import io.hiki.app.accounts.WorkspaceOpening
import io.hiki.app.data.HikiSession
import io.hiki.app.export.IosFileSaver
import io.hiki.app.export.ProvideFileSaver
import io.hiki.app.identity.AppAccounts
import io.hiki.app.identity.FirstRunFlag
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sync.AppVisibility
import io.hiki.storage.openIosStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIBackgroundTaskInvalid
import platform.UIKit.UIViewController

/** The process-wide iOS session and accounts, as `AndroidHiki` does it. Main thread only. */
internal object IosHiki {
    private val processScope: CoroutineScope = MainScope()
    private var opening: Deferred<SessionState>? = null

    /** The accounts backend (M8.4b); set once the first session opened (it picks the database). */
    var accounts: HikiAccountBackend? = null
        private set

    /** The database of the open (or opening) session. */
    var openDatabaseName: String? = null
        private set

    init {
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            // A28: the app in the background withdraws the user's presence.
            AppVisibility.report(false)
            flushInBackground()
        }
        center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            AppVisibility.report(true)
        }
    }

    /** Opens the session on first use; later calls return the same one (or retry after a failure). */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun session(): Deferred<SessionState> {
        opening?.let { existing ->
            val failed = existing.isCompleted && existing.getCompleted() is SessionState.Failed
            if (!failed) return existing
        }
        return processScope.async { openSessionState { open(initialWorkspace()) } }.also { opening = it }
    }

    /** Closes the open session first (its queued writes flushed), then opens [workspace]'s database. */
    fun switchTo(workspace: WorkspaceOpening): Deferred<SessionState> {
        val previous = opening
        openDatabaseName = workspace.databaseName
        return processScope.async {
            closeSession(previous)
            openSessionState { open(workspace) }
        }.also { opening = it }
    }

    private suspend fun open(workspace: WorkspaceOpening): HikiSession {
        openDatabaseName = workspace.databaseName
        return HikiSession.open(
            store = openIosStore(workspace.databaseName),
            localStorage = IosFileStorage.shared,
            uiScope = processScope,
            syncTarget = workspace.syncTarget,
        )
    }

    private suspend fun initialWorkspace(): WorkspaceOpening {
        val backend = accounts ?: HikiAccountBackend(
            settings = IosFileStorage.shared,
            tokenStore = IosKeychainTokenStore(),
            databaseFiles = IosDatabaseFiles(),
            signInPlatform = IosSignInPlatform(),
            scope = processScope,
        ).also { created ->
            accounts = created
            created.workspaceHost = WorkspaceHost { databaseName -> release(databaseName) }
            // The accounts that aren't open check in with their servers every 15 minutes (multi-account).
            processScope.launch { created.runBackgroundRefresh() }
        }
        return backend.startWorkspace(null) ?: WorkspaceOpening("device", null, null, ClientDatabaseNames.LEGACY_NAME, null)
    }

    /** Closes the open session if its database is [databaseName] (before the accounts backend deletes it). */
    private suspend fun release(databaseName: String) {
        if (databaseName != openDatabaseName) return
        closeSession(opening)
        openDatabaseName = null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun closeSession(session: Deferred<SessionState>?) {
        val previous = session?.takeIf { it.isCompleted }?.getCompleted() as? SessionState.Ready ?: return
        withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { previous.session.close() }
    }

    /** Flush hook (docs/operations.md §5.3): iOS suspends the app seconds after this, so it asks for time to finish. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun flushInBackground() {
        val session = (opening?.takeIf { it.isCompleted }?.getCompleted() as? SessionState.Ready)?.session ?: return
        val application = UIApplication.sharedApplication
        var backgroundTask = UIBackgroundTaskInvalid
        val end = {
            if (backgroundTask != UIBackgroundTaskInvalid) application.endBackgroundTask(backgroundTask)
            backgroundTask = UIBackgroundTaskInvalid
        }
        backgroundTask = application.beginBackgroundTaskWithName("flush", expirationHandler = end)
        processScope.launch {
            try {
                session.flush()
            } finally {
                end()
            }
        }
    }

    private const val CLOSE_TIMEOUT_MILLIS = 2_000L
}

/** The iOS app's only screen; the Xcode project's `ContentView` shows it. */
@Suppress("FunctionName", "unused")
fun MainViewController(): UIViewController = ComposeUIViewController(
    configure = {
        // The editor scrolls and docks its bar above the keyboard itself (onScreenKeyboardBottomInset).
        onFocusBehavior = OnFocusBehavior.DoNothing
    },
) { AppKeysTextInput { IosHikiApp() } }

@Composable
private fun IosHikiApp() {
    val state by produceState<SessionState>(SessionState.Opening) {
        value = IosHiki.session().await()
        // Switching workspaces (the switcher, a sign-in): close the open session, open the other one.
        IosHiki.accounts?.currentWorkspace?.collect { opening ->
            if (opening != null && opening.databaseName != IosHiki.openDatabaseName) {
                value = SessionState.Opening
                value = IosHiki.switchTo(opening).await()
            }
        }
    }
    val accounts = remember(state) {
        IosHiki.accounts?.let { backend ->
            val firstRun = FirstRunFlag(IosFileStorage.shared)
            if (firstRun.pending.value && backend.servers.value.isNotEmpty()) firstRun.complete()
            AppAccounts(backend, IosIdentityPlatform(), firstRun)
        }
    }
    val preferences = remember { DevicePreferences(IosFileStorage.shared) }
    ProvideFileSaver(remember { IosFileSaver() }) {
        HikiApp(state, remember { ShellShortcuts() }, accounts = accounts, preferences = preferences)
    }
}
