@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.window.ComposeViewport
import io.hiki.app.fonts.FontResources
import io.hiki.app.accounts.AccountRegistry
import io.hiki.app.accounts.ClientDatabaseNames
import io.hiki.app.accounts.WorkspaceHost
import io.hiki.app.accounts.WorkspaceOpening
import io.hiki.app.accounts.databasesInUse
import io.hiki.app.data.BrowserLocalStorage
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.shell.FullWindowMessage
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.shell.shellShortcutFor
import io.hiki.app.theme.HikiTheme
import io.hiki.storage.DatabaseWorkerException
import io.hiki.storage.StaleSlotCleanup
import io.hiki.storage.TabLockState
import io.hiki.storage.TabSlots
import io.hiki.storage.UnusedDatabaseSweep
import io.hiki.storage.WebDatabaseFiles
import io.hiki.storage.WebTabLockPlatform
import io.hiki.storage.createWebTabLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.preloadFont

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    installStartupMarks()
    StartupMarks.mark("main")
    // browser-check.js (before this script) found that this page can't run Hiki and shows why in plain HTML.
    if (unsupportedBrowserReason() != null) return
    // Debug only: `?debugPropertyAccess=editView` previews a restricted viewer (overrides the real capabilities).
    io.hiki.app.properties.DebugPropertyAccess.override = io.hiki.app.properties.DebugPropertyAccess.of(debugPropertyAccess())
    // Debug only: `?debugIme=1` shows the on-screen keyboard log (docs/ime-web-research.md).
    io.hiki.app.platform.installImeDebugOverlayIfRequested()
    // The on-screen keyboard stays up from block to block, without the page jumping (docs/ime-web-research.md).
    io.hiki.app.platform.installOnScreenKeyboardBridge()
    // M8.5 (ui-share.md §4): `/s/l/<linkId>` is the scoped link view, everything else the normal app.
    val openedLink = io.hiki.app.sharing.linkPathOf(currentPathname()) as? io.hiki.app.sharing.LinkPath.Opened
    // Keys typed right after a click into a block, before its field has focus, are kept and replayed to it (TypingHold).
    // Before TypingHold: a field's key hold (the find bar opening) sees its keys first (window listeners run in order).
    io.hiki.app.platform.installFieldKeyHold()
    installTypingHold()
    installTextInputGuards()
    // Compose's web input can place a fast keystroke at an older caret; the editor's fields put it back (StaleWebCaret).
    io.hiki.app.editor.StaleWebCaret.enabled = true
    io.hiki.app.editor.TypingHold.holder = object : io.hiki.app.editor.TypingHold.Holder {
        override fun start() = startTypingHold()

        override fun release() = releaseTypingHold()
    }
    // No glyph fallback downloads from fonts.gstatic.com (Compose's default): the CSP blocks them and nothing may leave
    // this server. Symbols come from the bundled fallbacks (WhenFontsLoaded), colour emoji from InstallEmojiFallback.
    ComposeViewport(configure = { fontFallbackUrl = null }) {
        io.hiki.app.fonts.InstallEmojiFallback()
        WhenFontsLoaded {
            io.hiki.app.export.ProvideFileSaver(io.hiki.app.export.WebFileSaver) {
                if (openedLink != null) ScopedLinkWebApp(openedLink.linkId) else WebHikiApp()
            }
        }
    }
}

/**
 * Why `browser-check.js` found this page unable to run Hiki (`insecure`: not a secure context, so no OPFS or
 * `crypto.subtle`; `unsupported`: a missing browser feature), or null. index.html shows the matching notice.
 */
private fun unsupportedBrowserReason(): String? = unsupportedBrowserAttribute()?.toString()

private fun unsupportedBrowserAttribute(): JsString? = js("document.documentElement.getAttribute('data-hiki-unsupported')")

/**
 * Web loads resources asynchronously: without this, the first frames would render with Skiko's built-in
 * fallback font (single weight) and then jump to the theme's fonts. Preloaded fonts land in the resource cache, so
 * the theme's `Font(...)` calls resolve synchronously afterwards. The page shows its background until then.
 * Only the active font theme's files load here (ui-settings.md §2.1.1: Default is Google Sans Flex ≈ 245 KB plus
 * JetBrains Mono ≈ 540 KB; Classic Inter ≈ 500 KB instead); the others load when the font picker opens.
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
private fun WhenFontsLoaded(content: @Composable () -> Unit) {
    // The same setting the app reads (DevicePreferences migrates and stores it on first read).
    val startupFaces = remember { io.hiki.app.fonts.facesOf(DevicePreferences(BrowserLocalStorage()).fontTheme.value.selection) }
    val themeFonts = startupFaces.map { face -> preloadFont(face.resource, androidx.compose.ui.text.font.FontWeight(face.weight)) }
    // The symbol fallbacks (FontResources.symbolFallbacks, ≈ 150 KB): every font the resolver has loaded is a fallback for
    // glyphs the text's own font lacks, but the theme's fonts register only once text uses them, and none has ⚠. Each is
    // resolved as a family of its own before the first frame, so "⚠ Conflict copy" never draws an empty box.
    val fallbackFonts = FontResources.symbolFallbacks.map { face -> preloadFont(face.resource, androidx.compose.ui.text.font.FontWeight(face.weight)) }
    val preloadedFonts = themeFonts + fallbackFonts
    val fontFamilyResolver = LocalFontFamilyResolver.current
    var fallbacksRegistered by remember { mutableStateOf(false) }
    val fallbacksArrived = fallbackFonts.all { it.value != null }
    LaunchedEffect(fallbacksArrived) {
        if (!fallbacksArrived) return@LaunchedEffect
        for (fallback in fallbackFonts) {
            val font = fallback.value ?: continue
            // A fallback that can't be read only loses its symbols, never the start.
            try {
                fontFamilyResolver.preload(FontFamily(font))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                consoleError("Hiki: a symbol fallback font did not load: $failure")
            }
        }
        fallbacksRegistered = true
    }
    val loaded = themeFonts.all { it.value != null } && fallbacksRegistered
    if (loaded) {
        LaunchedEffect(Unit) { StartupMarks.mark("fonts-loaded") }
        content()
        // startup-diagnostics.js: the app started; its "couldn't start" notice stays hidden.
        LaunchedEffect(Unit) { markStarted() }
    } else {
        // A font that never arrives would leave the page blank for good: after a while startup-diagnostics.js says so.
        // Only visible time counts: a hidden tab gets no frames (one reloaded in the background onto a new build), so
        // nothing loads there until it is shown.
        LaunchedEffect(Unit) {
            var visibleMillis = 0L
            while (visibleMillis < FONT_TIMEOUT_MILLIS) {
                delay(FONT_CHECK_MILLIS)
                if (pageVisible()) visibleMillis += FONT_CHECK_MILLIS
            }
            val missing = preloadedFonts.count { it.value == null }
            if (missing > 0) reportStartProblem("$missing of ${preloadedFonts.size} fonts did not load within ${FONT_TIMEOUT_MILLIS / 1000} s")
        }
    }
}

/** How long the fonts may take before startup-diagnostics.js shows "Hiki couldn't start". */
private const val FONT_TIMEOUT_MILLIS = 30_000L

private const val FONT_CHECK_MILLIS = 1_000L

private fun pageVisible(): Boolean = js("document.visibilityState !== 'hidden'")

private fun markStarted(): Unit = js("document.documentElement.setAttribute('data-hiki-started', '')")

/** Hands [text] to startup-diagnostics.js, which shows it in "Hiki couldn't start" (at once). */
private fun reportStartProblem(text: String): Unit = js("window.hikiReportStartProblem && window.hikiReportStartProblem(text)")

/** How long closing a session for a workspace switch may wait for queued writes (as the desktop, docs/operations.md §5.3). */
private const val CLOSE_FLUSH_TIMEOUT_MILLIS = 2_000L

/**
 * A backstop for the whole start ([prepareWebStart]: the health check, the accounts, the database worker's file list):
 * each step fails by itself when something breaks (the worker within 30 s), this only ends a start that hangs.
 */
private const val START_TIMEOUT_MILLIS = 90_000L

/**
 * [prepareWebStart], or the [SessionState.Failed] (with **Try again**) to show when it fails or hangs: the app must
 * never stay blank. The cause goes to the console.
 */
private suspend fun prepareWebStartOrFailure(localStorage: BrowserLocalStorage, uiScope: CoroutineScope, slot: Int): StartOutcome = try {
    StartOutcome.Started(withTimeout(START_TIMEOUT_MILLIS) { prepareWebStart(localStorage, uiScope, slot) }, slot)
} catch (timeout: TimeoutCancellationException) {
    consoleError("Hiki: the start did not finish within ${START_TIMEOUT_MILLIS / 1000} s")
    StartOutcome.Failed(
        title = "Hiki couldn't start",
        message = "Starting took too long. Try again, or reload the page.",
    )
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (workerFailure: DatabaseWorkerException) {
    val failure = databaseWorkerFailure(workerFailure)
    StartOutcome.Failed(title = failure.title.orEmpty(), message = failure.message.orEmpty())
} catch (failure: Throwable) {
    consoleError("Hiki: the start failed: $failure")
    StartOutcome.Failed(
        title = "Hiki couldn't start",
        message = "Something went wrong while Hiki was starting (${failure.message ?: failure::class.simpleName}). " +
            "Try again, or reload the page.",
    )
}

private sealed interface StartOutcome {
    /** [start]'s accounts backend works on the databases of [slot]. */
    class Started(val start: WebStart, val slot: Int) : StartOutcome

    /** Shown with **Try again**, which starts again. */
    class Failed(title: String, message: String) : StartOutcome {
        val state = SessionState.Failed(title = title, message = message, canRetry = true)
    }
}

/**
 * The web root (docs/operations.md §5.4): up to [TabSlots.COUNT] tabs use Hiki at once, each in its own slot (a Web
 * Lock and its own OPFS databases, so each tab is another device and RTC merges their edits live). A tab when all slots
 * are held shows "Hiki is open in 4 tabs" with **Use here** (a slot freed meanwhile, else slot 1 is taken over); the
 * tab that hands slot 1 over shows "Opened in another tab". Flush hooks: page hidden → flush; leaving with queued
 * writes → the browser's prompt.
 *
 * Served by a hosted Hiki server, the web app has the account screens (ui-app-identity.md: the workspace icon and
 * switcher, the user row and account menu, the sign-in card, Sync stopped) over its home server's accounts backend
 * ([prepareWebStart]); switching workspaces closes one OPFS database and opens the other, as on the desktop.
 */
@Composable
private fun WebHikiApp() {
    val uiScope = rememberCoroutineScope()
    val localStorage = remember { BrowserLocalStorage() }
    var sessionState by remember { mutableStateOf<SessionState>(SessionState.Opening) }
    var start by remember { mutableStateOf<WebStart?>(null) }
    /** The database of the open (or opening) session. */
    var openDatabaseName by remember { mutableStateOf<String?>(null) }
    // The open database was closed for its deletion (Hide, a lost workspace, Sign out and remove): the next workspace
    // the backend opens must open here even though nothing is open any more.
    var releasedForDeletion by remember { mutableStateOf(false) }
    val shortcuts = remember { ShellShortcuts().apply { useBrowserNavigationHistory() } }
    val switchMotion = remember { io.hiki.app.shell.WorkspaceSwitchMotion() }
    // Settings → Appearance and Editing, per browser profile (localStorage).
    val preferences = remember { DevicePreferences(BrowserLocalStorage()) }
    val lockPlatform = remember { WebTabLockPlatform() }
    /** The slot [start] was prepared for (its accounts backend works on that slot's databases). */
    var startSlot by remember { mutableStateOf<Int?>(null) }
    val tabLock = remember {
        createWebTabLock(uiScope, lockPlatform) {
            // Another tab asked to take over: flush and close the database (which releases the OPFS handles)
            // before the lock is released.
            val session = (sessionState as? SessionState.Ready)?.session
            sessionState = SessionState.Opening
            openDatabaseName = null
            session?.close()
        }
    }
    suspend fun closeCurrent() {
        (sessionState as? SessionState.Ready)?.session?.let { session ->
            sessionState = SessionState.Opening
            withTimeoutOrNull(CLOSE_FLUSH_TIMEOUT_MILLIS) { session.close() }
        }
        openDatabaseName = null
    }
    suspend fun openWorkspace(opening: WorkspaceOpening, slot: Int) {
        openDatabaseName = opening.databaseName
        val backend = start?.backend
        // Security review S1 on the opened database (the web can't read another while one is open): another user's
        // file is closed unused, and the workspace opens again on a fresh database.
        val relocate: (suspend (WorkspaceOpening, String?) -> WorkspaceOpening?)? = backend?.let {
            { foreign, storedOwner ->
                backend.relocateForeignDatabase(foreign, storedOwner)?.let { fresh ->
                    // Before the backend names it: the switch watcher below must not open it a second time.
                    openDatabaseName = fresh
                    foreign.workspaceId?.let { workspaceId -> backend.openWorkspace(foreign.accountKey, workspaceId) }
                        ?: foreign.copy(databaseName = fresh)
                }
            }
        }
        // The start's prepared database (P7), only for the workspace and account `/me` confirmed; else closed unused.
        val preparedStore = start?.takePrepared(opening, localStorage)
        sessionState = openSessionState { openWebSession(opening, localStorage, uiScope, slot, relocate, preparedStore) }
    }
    val slotUsage = remember { TabSlotUsage(localStorage) }
    LaunchedEffect(Unit) {
        onPageHidden {
            val session = (sessionState as? SessionState.Ready)?.session
            if (session != null) uiScope.launch { session.flush() }
            (tabLock.state.value as? TabLockState.Owner)?.let { slotUsage.recordUse(it.slot) }
        }
        promptBeforeUnloadWhile { (sessionState as? SessionState.Ready)?.session?.hasUnflushedWrites == true }
        // A new build went live in another tab: service-worker-registration.js reloads this one when it is next hidden,
        // after asking here (flushed, nothing unwritten; never mid-handover or while a session opens or closes).
        exposePrepareReload { done ->
            uiScope.launch {
                val safe = when (val current = sessionState) {
                    is SessionState.Ready -> current.session.flush(CLOSE_FLUSH_TIMEOUT_MILLIS) && !current.session.hasUnflushedWrites
                    SessionState.Opening -> tabLock.state.value !is TabLockState.Owner && tabLock.state.value != TabLockState.Releasing
                    else -> true
                }
                answerPrepareReload(done, safe)
            }
        }
        // A28: a hidden tab withdraws the user's presence.
        onVisibilityChange { visible -> io.hiki.app.sync.AppVisibility.report(visible) }
        // Offline shows at once (the browser's events, a liveness check), not after a request fails or times out.
        uiScope.launch { watchNetwork { (sessionState as? SessionState.Ready)?.session?.sync } }
        // Undo/redo work whatever has focus (Compose web only sees keys that reach its canvas).
        val isApple = io.hiki.app.platform.isApplePlatform()
        interceptShortcutKeys { letter, isPrimaryModifierPressed, isShiftPressed, isAltPressed ->
            val shortcut = when {
                letter == "F3" -> if (isShiftPressed) io.hiki.app.shell.ShellShortcut.FindPrevious else io.hiki.app.shell.ShellShortcut.FindNext
                letter == "F7" -> io.hiki.app.shell.ShellShortcut.Spelling
                letter == "Ctrl+." -> io.hiki.app.shell.ShellShortcut.SpellingCorrections
                // ⌘H hides the app (macOS) or goes home (iPad): replace is ⌘⌥F there (docs/ui-find-replace.md §1).
                isApple && letter == "h" && !isAltPressed -> null
                isAltPressed && letter.length == 1 && letter[0] in "cwr" ->
                    io.hiki.app.shell.findOptionShortcutFor(letter[0], isAltPressed = true, isCtrlPressed = false, isMetaPressed = isPrimaryModifierPressed, isShiftPressed = false, isApple = isApple)
                else -> shellShortcutFor(letter.single(), isPrimaryModifierPressed, isShiftPressed, isAltPressed)
            }
            shortcut != null && shortcuts.dispatch(shortcut)
        }
        tabLock.start()
    }
    val lockState by tabLock.state.collectAsState()
    var openAttempt by remember { mutableStateOf(0) }
    // While this tab holds a slot: its last use is recorded (hourly, and when hidden) for the stale-slot cleanup.
    LaunchedEffect(lockState) {
        val owned = lockState as? TabLockState.Owner ?: return@LaunchedEffect
        while (true) {
            slotUsage.recordUse(owned.slot)
            delay(SLOT_USE_RECORD_INTERVAL_MILLIS)
        }
    }
    LaunchedEffect(lockState, openAttempt) {
        val owned = lockState as? TabLockState.Owner ?: return@LaunchedEffect
        val previousSlot = startSlot
        if (previousSlot != null && previousSlot != owned.slot) {
            // Handed slot 1 over, then "Use here" found another slot free: the accounts backend and its databases
            // belong to the old slot, so start afresh in the new one.
            reloadPage()
            return@LaunchedEffect
        }
        if (sessionState == SessionState.Opening) {
            val prepared = start ?: when (val outcome = prepareWebStartOrFailure(localStorage, uiScope, owned.slot)) {
                is StartOutcome.Started -> outcome.start.also { created ->
                    startSlot = outcome.slot
                    if (created.backend != null) {
                        // The sweep opens unused databases with a worker of its own, which can't while the prepared one
                        // (P7) holds the slot's storage: then that one closes first and the workspace opens as before.
                        if (created.holdsPrepared && sweepOpensDatabases(localStorage, owned.slot)) created.discardPrepared()
                        // Databases this slot kept after Hide or Sign out and remove in another tab, before any opens.
                        sweepUnusedDatabases(lockPlatform, localStorage, ownSlot = owned.slot)
                    }
                    // Slots 2–4 unused for 30 days go (only with nothing unsynced), then unused databases of the other
                    // free slots, in the background.
                    uiScope.launch {
                        cleanUpStaleSlots(lockPlatform, slotUsage, owned.slot)
                        if (created.backend != null) {
                            val others = TabSlots.all.filter { slot -> slot != owned.slot && (slot == TabSlots.PRIMARY || slotUsage.lastUse(slot) != null) }
                            sweepUnusedDatabases(lockPlatform, localStorage, ownSlot = null, otherSlots = others)
                        }
                    }
                    // Deleting a database (Sign out and remove, a lost workspace) closes its session first.
                    created.backend?.workspaceHost = WorkspaceHost { databaseName ->
                        if (databaseName == openDatabaseName) {
                            closeCurrent()
                            releasedForDeletion = true
                        }
                    }
                    start = created
                }
                is StartOutcome.Failed -> {
                    // Try again (retryOpening) runs this effect again, with the start still to do.
                    sessionState = outcome.state
                    return@LaunchedEffect
                }
            }
            openWorkspace(prepared.backend?.currentWorkspace?.value ?: prepared.initial, owned.slot)
        }
    }
    // Switching workspaces (the switcher, a lost workspace): close the open session, open the new one.
    LaunchedEffect(start, lockState) {
        val backend = start?.backend ?: return@LaunchedEffect
        val owned = lockState as? TabLockState.Owner ?: return@LaunchedEffect
        if (owned.slot != startSlot) return@LaunchedEffect
        backend.currentWorkspace.collect { opening ->
            if (opening != null && (openDatabaseName != null || releasedForDeletion) && opening.databaseName != openDatabaseName) {
                releasedForDeletion = false
                val timing = WebTiming("switch to ${opening.databaseName}")
                // The shell stays: the old workspace's rows and page leave, then the next one's rows enter (from its
                // cached sidebar while its database opens) and its page fades in once open.
                if (openDatabaseName != null) switchMotion.exit()
                timing.mark("exit played")
                closeCurrent()
                timing.mark("previous closed")
                uiScope.launch { switchMotion.enter() }
                openWorkspace(opening, owned.slot)
                timing.mark("shown")
            }
        }
    }
    // docs/update-flow.md §4.2: new builds (the toast) and "too old" (the dialog starts the update, visibly). Sync is
    // stopped and the outbox is in OPFS, so once everything typed is flushed the reload loses nothing.
    val appUpdater = remember {
        WebAppUpdater {
            val session = (sessionState as? SessionState.Ready)?.session
            if (session != null) {
                while (!(session.flush(CLOSE_FLUSH_TIMEOUT_MILLIS) && !session.hasUnflushedWrites)) delay(UPDATE_FLUSH_RETRY_MILLIS)
            }
        }
    }
    // A deploy restarts the server: the sync socket comes back and its hello names the new web build; check for it now.
    LaunchedEffect(Unit) {
        io.hiki.storage.SyncSocketHub.latestServerWebBuild.filterNotNull().distinctUntilChanged().collect { checkForNewBuild() }
    }
    val retryOpening: () -> Unit = {
        sessionState = SessionState.Opening
        openAttempt++
    }
    val useHere: () -> Unit = { uiScope.launch { tabLock.useHere() } }
    when (val currentLockState = lockState) {
        is TabLockState.Owner -> androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.update.LocalAppUpdater provides appUpdater) {
            HikiApp(
                sessionState,
                shortcuts,
                onRetry = retryOpening,
                onSignIn = ::openSignInPage,
                accounts = start?.accounts,
                preferences = preferences,
                // TEMPORARY (M8.5): `?debugShare` shows the share UI over the in-memory stub, until HttpShareBackend exists.
                sharingFor = if (debugShareRequested()) {
                    { session -> io.hiki.app.sharing.DebugStubSharing("Ontic Labs", { session.pageTree.tree.value }) }
                } else {
                    null
                },
                // TEMPORARY: `?debugInbox` shows the Inbox over its in-memory stub, until the real repository is wired.
                inbox = remember { if (debugInboxRequested()) io.hiki.app.inbox.InMemoryInboxRepository.sample() else null },
                switchMotion = switchMotion,
            )
        }
        TabLockState.AllSlotsTaken -> HikiTheme(fontTheme = preferences.fontTheme.value) {
            FullWindowMessage(
                title = "Hiki is open in ${TabSlots.COUNT} tabs",
                body = "Hiki can be used in up to ${TabSlots.COUNT} tabs at a time. Close one of them, " +
                    "or use Hiki here instead of in the tab where it was opened first.",
                actionLabel = "Use here",
                onAction = useHere,
            )
        }
        is TabLockState.TakenOver -> {
            currentLockState.closeFailure?.let { println("Hiki: closing the database for the other tab failed: $it") }
            HikiTheme(fontTheme = preferences.fontTheme.value) { OpenedInAnotherTab(useHere) }
        }
        // Moments while the lock changes hands: the empty surface, as while opening.
        TabLockState.Acquiring, TabLockState.Releasing -> HikiApp(SessionState.Opening, shortcuts, preferences = preferences)
    }
}

/** The tab that handed the database to another tab. */
@Composable
private fun OpenedInAnotherTab(onUseHere: () -> Unit) {
    FullWindowMessage(
        title = "Opened in another tab",
        body = "Hiki is now being used in another tab.",
        actionLabel = "Use here",
        onAction = onUseHere,
    )
}

/** How often a tab records that its slot is in use (besides at start and whenever it is hidden). */
private const val SLOT_USE_RECORD_INTERVAL_MILLIS = 60L * 60 * 1000

/** When each tab slot was last used ([TabSlots.lastUsedKey]), in the origin's shared localStorage. */
private class TabSlotUsage(private val storage: BrowserLocalStorage) {
    fun recordUse(slot: Int) = storage.write(TabSlots.lastUsedKey(slot), currentTimeMillis().toLong().toString())

    fun lastUse(slot: Int): Long? = storage.read(TabSlots.lastUsedKey(slot))?.toLongOrNull()

    fun forget(slot: Int) = storage.write(TabSlots.lastUsedKey(slot), null)
}

/**
 * Deletes the storage of slots 2–4 unused for 30 days ([StaleSlotCleanup]), never with unsynced edits in it and never
 * a slot another tab holds. Failures are only logged: the next start tries again.
 */
private suspend fun cleanUpStaleSlots(platform: WebTabLockPlatform, usage: TabSlotUsage, ownSlot: Int) {
    val cleanup = StaleSlotCleanup(
        platform = platform,
        lastUsedMillis = usage::lastUse,
        forgetLastUse = usage::forget,
        unsyncedIn = { slot ->
            try {
                WebDatabaseFiles(TabSlots.poolName(slot)).unsyncedCount()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                consoleError("Hiki: tab slot $slot is kept (its databases could not be read): $failure")
                null
            }
        },
        deleteSlot = { slot -> WebDatabaseFiles(TabSlots.poolName(slot)).removePool() },
    )
    val deleted = cleanup.run(ownSlot, currentTimeMillis().toLong())
    if (deleted.isNotEmpty()) println("Hiki: deleted the storage of tab slots unused for 30 days: $deleted")
}

/** How long the update waits between flush attempts while typing goes on. */
private const val UPDATE_FLUSH_RETRY_MILLIS = 1_000L

/**
 * Deletes the per-workspace databases the accounts registry no longer uses ([databasesInUse], read fresh: other tabs
 * change it) in [ownSlot] (held by this tab, nothing open in it yet) and in each of [otherSlots] that no tab holds
 * ([UnusedDatabaseSweep], docs/operations.md §5.4). Only with nothing unsynced in them, except the databases of a
 * removed account ([AccountRegistryState.removedDatabaseNames]: its owner chose "remove"; security review S1
 * follow-up). An empty registry sweeps too (only what has nothing unsynced, so a registry cleared while the
 * databases stayed loses nothing). Failures are only logged.
 */
/** Whether [sweepUnusedDatabases] would open a database of [slot] (an unused one it has to check for unsynced work). */
private suspend fun sweepOpensDatabases(localStorage: KeyValueStorage, slot: Int): Boolean {
    val state = AccountRegistry(localStorage).state.value
    val inUse = state.databasesInUse()
    val removed = state.removedDatabaseNames.toSet()
    return try {
        WebDatabaseFiles(TabSlots.poolName(slot)).fileNames().any { name ->
            ClientDatabaseNames.isWorkspaceDatabase(name) && name !in inUse && name !in removed
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        true
    }
}

private suspend fun sweepUnusedDatabases(platform: WebTabLockPlatform, localStorage: KeyValueStorage, ownSlot: Int?, otherSlots: List<Int> = emptyList()) {
    val state = AccountRegistry(localStorage).state.value
    val inUse = state.databasesInUse()
    val removed = state.removedDatabaseNames.toSet() - inUse
    val isUnused: (String) -> Boolean = { name -> ClientDatabaseNames.isWorkspaceDatabase(name) && name !in inUse }
    val isRemoved: (String) -> Boolean = { name -> name in removed }
    val sweep = UnusedDatabaseSweep(
        platform = platform,
        fileNames = { slot -> WebDatabaseFiles(TabSlots.poolName(slot)).fileNames() },
        unsyncedIn = { slot, fileName ->
            try {
                WebDatabaseFiles(TabSlots.poolName(slot)).unsyncedCount(fileName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                consoleError("Hiki: $fileName in tab slot $slot is kept (it could not be read): $failure")
                null
            }
        },
        delete = { slot, fileName -> WebDatabaseFiles(TabSlots.poolName(slot)).delete(fileName) },
    )
    val deleted = buildMap {
        if (ownSlot != null) sweep.sweepOwn(ownSlot, isUnused, isRemoved).takeIf { it.isNotEmpty() }?.let { put(ownSlot, it) }
        putAll(sweep.sweepOthers(otherSlots, isUnused, isRemoved))
    }
    if (deleted.isNotEmpty()) println("Hiki: deleted databases no account uses any more: $deleted")
}

private fun currentTimeMillis(): Double = js("Date.now()")

private fun reloadPage(): Unit = js("window.location.reload()")

/** TEMPORARY (M8.5): whether the address asks for the share UI's debug stub (`?debugShare`). */
private fun debugShareRequested(): Boolean = js("new URLSearchParams(window.location.search).has('debugShare')")

/** TEMPORARY: whether the address asks for the Inbox's debug stub (`?debugInbox`). */
private fun debugInboxRequested(): Boolean = js("new URLSearchParams(window.location.search).has('debugInbox')")

/** Debug only: the `?debugPropertyAccess=<state>` of the address, if any. */
private fun debugPropertyAccess(): String? = js("new URLSearchParams(window.location.search).get('debugPropertyAccess')")
