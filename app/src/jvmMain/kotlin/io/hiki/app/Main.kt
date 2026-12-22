package io.hiki.app

import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.hiki.app.accounts.ClientDatabaseNames
import io.hiki.app.accounts.DesktopAccounts
import io.hiki.app.accounts.DesktopIdentityPlatform
import io.hiki.app.identity.AppAccounts
import io.hiki.app.identity.FirstRunFlag
import io.hiki.app.accounts.WorkspaceHost
import io.hiki.app.accounts.WorkspaceOpening
import io.hiki.app.data.HikiSession
import io.hiki.app.data.PropertiesFileStorage
import io.hiki.app.platform.HikiDesktopContextMenuRepresentation
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.shell.ShellShortcuts
import io.hiki.storage.defaultDataDirectory
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.system.exitProcess

/** How long closing the window may wait for queued writes (docs/operations.md §5.3). */
private const val CLOSE_FLUSH_TIMEOUT_MILLIS = 2_000L

fun main() {
    recordCrashes()
    // Before anything touches AWT: the toolkit is chosen on first use.
    val wayland = enableWaylandIfAvailable()
    // Wayland without Vulkan stutters (WaylandWindow.kt): X11 instead, before any data is opened. HIKI_WAYLAND=1 keeps
    // Wayland anyway.
    if (wayland && System.getenv("HIKI_WAYLAND") == null && !waylandRendersOnGpu() && relaunchOnX11()) exitProcess(0)
    // One instance per data directory (after the relaunch: the X11 child takes the lock, not this parent). A second
    // one shows the first's window and exits: two shared the databases and crashed on "database is locked".
    if (!SingleInstance.claim(defaultDataDirectory())) exitProcess(0)
    // Debug only: preview a restricted viewer's page properties (overrides the real capabilities).
    io.hiki.app.properties.DebugPropertyAccess.override = io.hiki.app.properties.DebugPropertyAccess.of(System.getenv("HIKI_DEBUG_PROPERTY_ACCESS"))
    hikiApplication(wayland)
}

/**
 * Appends every uncaught exception, with its stack trace, to `crash.log` in the data directory before the previous
 * handler runs: an installed app has no console, so a crash otherwise leaves no trace (an export crash on 2026-12-14
 * couldn't be diagnosed). The file keeps its last [CRASH_LOG_MAX_BYTES] or so.
 */
private fun recordCrashes() {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
        runCatching {
            val log = File(defaultDataDirectory(), "crash.log")
            if (log.length() > CRASH_LOG_MAX_BYTES) log.writeText(log.readText().takeLast(CRASH_LOG_MAX_BYTES / 2))
            log.appendText("${java.time.Instant.now()} on ${thread.name}: ${failure.stackTraceToString()}\n")
        }
        if (previous != null) previous.uncaughtException(thread, failure) else failure.printStackTrace()
    }
}

private const val CRASH_LOG_MAX_BYTES = 256 * 1024

private fun hikiApplication(wayland: Boolean) = application {
    val appScope = rememberCoroutineScope()
    var sessionState by remember { mutableStateOf<SessionState>(SessionState.Opening) }
    var desktopSync by remember { mutableStateOf<DesktopSync?>(null) }
    var appAccounts by remember { mutableStateOf<AppAccounts?>(null) }
    // One settings file per data directory, shared by the session, the accounts and the device preferences: each
    // PropertiesFileStorage rewrites the whole file, so two instances would overwrite each other.
    val localStorage = remember { PropertiesFileStorage(File(defaultDataDirectory(), PropertiesFileStorage.FILE_NAME)) }
    val preferences = remember { DevicePreferences(localStorage) }
    val switchMotion = remember { io.hiki.app.shell.WorkspaceSwitchMotion() }
    LaunchedEffect(Unit) {
        val dataDirectory = defaultDataDirectory()
        // M8.4b: one database per (server, workspace); the accounts backend picks it (and moves client.db once).
        val accounts = DesktopAccounts.create(dataDirectory, localStorage, appScope)
        // The accounts that aren't open check in with their servers every 15 minutes (multi-account, 2026-11-17).
        appScope.launch { accounts.runBackgroundRefresh() }
        // First run (ui-login.md): never for a device that already holds pages (an upgrade, or servers registered).
        val firstRun = FirstRunFlag(localStorage)
        val hadPages = File(dataDirectory, ClientDatabaseNames.LEGACY_NAME).exists() || accounts.servers.value.isNotEmpty()
        if (firstRun.pending.value && hadPages) firstRun.complete()
        appAccounts = AppAccounts(accounts, DesktopIdentityPlatform(), firstRun)
        var openDatabaseName: String? = null
        suspend fun openWorkspace(opening: WorkspaceOpening) {
            openDatabaseName = opening.databaseName
            sessionState = openSessionState {
                HikiSession.open(
                    store = openDesktopStore(dataDirectory, opening.databaseName),
                    localStorage = localStorage,
                    uiScope = appScope,
                    syncTarget = opening.syncTarget,
                )
            }
        }
        suspend fun closeCurrent() {
            (sessionState as? SessionState.Ready)?.session?.let { session ->
                sessionState = SessionState.Opening
                withTimeoutOrNull(CLOSE_FLUSH_TIMEOUT_MILLIS) { session.close() }
            }
            openDatabaseName = null
        }
        accounts.workspaceHost = WorkspaceHost { databaseName -> if (databaseName == openDatabaseName) closeCurrent() }
        // The embedded server (or a remote one from sync.properties) before the session, which syncs at once.
        val sync = DesktopSync.start(dataDirectory).also { desktopSync = it }
        // A server configured in sync.properties is a choice already made.
        if (sync.embeddedServer == null && sync.target != null) firstRun.complete()
        openWorkspace(DesktopAccounts.openInitial(accounts, sync.target, embedded = sync.embeddedServer != null))
        // Switching workspaces (the switcher, a lost workspace): close the open session, open the new one.
        accounts.currentWorkspace.collect { opening ->
            if (opening != null && opening.databaseName != openDatabaseName) {
                // The shell stays: the old workspace's rows and page leave, the next one's enter (WorkspaceSwitchMotion).
                if (openDatabaseName != null) switchMotion.exit()
                closeCurrent()
                appScope.launch { switchMotion.enter() }
                openWorkspace(opening)
            }
        }
    }
    var isClosing by remember { mutableStateOf(false) }
    // Closing the window stops sync and flushes and closes the database first (at most 2 s), then stops the
    // embedded server (docs/operations.md §5.3).
    val closeWindow: () -> Unit = {
        if (!isClosing) {
            isClosing = true
            appScope.launch {
                val session = (sessionState as? SessionState.Ready)?.session
                if (session != null) {
                    val closed = withTimeoutOrNull(CLOSE_FLUSH_TIMEOUT_MILLIS) { session.close() } != null
                    if (!closed) println("Hiki: closing the database took longer than 2 s; exiting anyway")
                }
                desktopSync?.stopServer()
                exitApplication()
            }
        }
    }
    val shortcuts = remember { ShellShortcuts() }
    val content = @Composable {
        // Compose's own context menus (any text field without Hiki's menu) are drawn as Hiki menus.
        CompositionLocalProvider(
            LocalContextMenuRepresentation provides HikiDesktopContextMenuRepresentation,
            // docs/update-flow.md §4.4: "How to update" for the way this app was installed.
            io.hiki.app.update.LocalAppUpdater provides DesktopAppUpdater,
        ) {
            io.hiki.app.export.ProvideFileSaver(remember { io.hiki.app.export.DesktopFileSaver() }) {
                HikiApp(
                    sessionState,
                    shortcuts,
                    accounts = appAccounts,
                    preferences = preferences,
                    // TEMPORARY (M8.5): the share UI over the in-memory stub, until HttpShareBackend exists.
                    sharingFor = if (System.getenv("HIKI_DEBUG_SHARE_STUB") != null) {
                        { session -> io.hiki.app.sharing.DebugStubSharing("Ontic Labs", { session.pageTree.tree.value }) }
                    } else {
                        null
                    },
                    // TEMPORARY: the Inbox over its in-memory stub, until the account backend has the real repository.
                    inbox = remember { if (System.getenv("HIKI_DEBUG_INBOX_STUB") != null) io.hiki.app.inbox.InMemoryInboxRepository.sample() else null },
                    switchMotion = switchMotion,
                )
            }
        }
    }
    if (wayland) {
        WaylandWindow(title = "Hiki", onCloseRequest = closeWindow, shortcuts = shortcuts, content = content)
        return@application
    }
    val windowState = rememberWindowState(width = 1200.dp, height = 800.dp)
    // A28: a minimized window withdraws the user's presence (the web app's hidden tab; ui-presence.md question 6).
    LaunchedEffect(windowState) {
        snapshotFlow { windowState.isMinimized }.collect { minimized -> io.hiki.app.sync.AppVisibility.report(!minimized) }
    }
    Window(
        onCloseRequest = closeWindow,
        title = "Hiki",
        state = windowState,
        // Undo/redo work whatever has focus: the window sees every key event before focus dispatch.
        onPreviewKeyEvent = shortcuts::dispatch,
    ) {
        if (System.getenv("HIKI_DEBUG_WINDOW") != null) WindowSizeLog(window, windowState)
        content()
    }
}
