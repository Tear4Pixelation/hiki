package io.hiki.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import io.hiki.app.platform.platformSafeArea
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.fonts.preferencesRemote
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.settings.LocalSettingsHost
import io.hiki.app.settings.SettingsController
import io.hiki.app.settings.SettingsDialog
import io.hiki.app.settings.SettingsHost
import io.hiki.app.settings.ThemeMode
import io.hiki.app.settings.MotionPreference
import io.hiki.app.platform.prefersReducedMotion
import io.hiki.app.properties.LocalReducedMotion
import androidx.compose.ui.Modifier
import io.hiki.app.data.HikiSession
import io.hiki.app.identity.AccountsRoot
import io.hiki.app.identity.AppAccounts
import io.hiki.app.identity.rememberPendingChanges
import io.hiki.app.sidebar.SidebarIdentity
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.FullWindowMessage
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.ui.TrackInputModality
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.menu.LocalHikiColorStyle
import io.hiki.storage.NewerSchemaException
import io.hiki.storage.StorageUnavailableException
import io.hiki.storage.StoreIntegrityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The local workspace as the UI sees it while the platform opens it. */
sealed interface SessionState {
    data object Opening : SessionState

    data class Ready(val session: HikiSession) : SessionState

    /**
     * The database could not be opened; [title] and [message] say why, for the user. [canRetry]: the cause may go
     * away by itself (storage held by another tab), so the screen offers "Try again".
     */
    data class Failed(val message: String, val title: String = "Can't open Hiki", val canRetry: Boolean = false) : SessionState
}

/**
 * An opening failure whose [message] is already written for the user; [title] and [canRetry] as in [SessionState.Failed]
 * (null: its default title).
 */
class UserFacingOpenException(
    message: String,
    val title: String? = null,
    val canRetry: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Runs [open] and turns its failures into [SessionState.Failed] with a message for the user. */
suspend fun openSessionState(open: suspend () -> HikiSession): SessionState = try {
    SessionState.Ready(open())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (userFacing: UserFacingOpenException) {
    val failed = SessionState.Failed(userFacing.message.orEmpty(), canRetry = userFacing.canRetry)
    userFacing.title?.let { failed.copy(title = it) } ?: failed
} catch (newer: NewerSchemaException) {
    SessionState.Failed("This data was written by a newer version of Hiki. Update Hiki to open it.")
} catch (unavailable: StorageUnavailableException) {
    println("Hiki: the local storage is unavailable: $unavailable")
    SessionState.Failed(
        title = "Hiki's storage is in use",
        message = "Another Hiki tab or window is still using this browser's storage for Hiki, or the browser " +
            "refused access. Close other Hiki tabs, then try again.",
        canRetry = true,
    )
} catch (corrupt: StoreIntegrityException) {
    SessionState.Failed("Hiki's local database is damaged and could not be opened.")
} catch (failure: Throwable) {
    println("Hiki: opening the local database failed: $failure")
    SessionState.Failed("Hiki could not open its local database (${failure.message ?: failure::class.simpleName}).")
}

/** The workspace name shown without an accounts backend (previews, the web app until it has one). */
private const val LOCAL_WORKSPACE_NAME = "Workspace"

/**
 * Root of the UI on all platforms: the account screens (first run, Add server, the sign-in card, Settings) when
 * [accounts] is given, and the app shell once the workspace is open. [shortcuts] is fed by the platform's window-level
 * key hook (desktop window, web document). [onRetry] opens the workspace again after a [SessionState.Failed] with
 * `canRetry`.
 */
@Composable
fun HikiApp(
    state: SessionState,
    shortcuts: ShellShortcuts,
    onRetry: (() -> Unit)? = null,
    /** Web: opens the server's sign-in page when the browser session has ended. */
    onSignIn: (() -> Unit)? = null,
    /** The accounts (desktop and Android); null: no account screens, the workspace's name only. */
    accounts: AppAccounts? = null,
    /**
     * This device's preferences (Settings → Appearance and Editing), from the platform's settings store; null: in
     * memory (previews and tests).
     */
    preferences: DevicePreferences? = null,
    /**
     * Sharing for an open workspace (hiki/docs/ui-share.md); null or answering null: no Share button. With [accounts],
     * null means the real share API of the open workspace (`HostedShellSharing`; hosted servers only); a non-null value
     * replaces it (the TEMPORARY debug stub, `DebugStubSharing`).
     */
    sharingFor: ((io.hiki.app.data.HikiSession) -> io.hiki.app.sharing.ShellSharing?)? = null,
    /**
     * The rail's identity parts without accounts: the scoped link view's (M8.5, ui-share.md §4: plain header, "Guest
     * (link)" footer, not-connected banner, name prompt, revocation pane); null: the workspace's name only.
     */
    sidebarIdentity: io.hiki.app.sidebar.SidebarIdentity? = null,
    /**
     * The Inbox (hiki/docs/ui-inbox.md). Null: with [accounts], the open workspace's account's own inbox
     * (`AccountBackend.inbox`); without, no Inbox row. A non-null value replaces it: the TEMPORARY debug stub
     * (`HIKI_DEBUG_INBOX_STUB`, `?debugInbox`).
     */
    inbox: io.hiki.app.inbox.InboxRepository? = null,
    /**
     * The window's workspace-switch motion: the platform plays its exit before closing the open workspace and its
     * entry while the next one opens; null: none (a single workspace, previews).
     */
    switchMotion: io.hiki.app.shell.WorkspaceSwitchMotion? = null,
    /** The spelling engine; by default the platform's, and none without [preferences] (previews and tests). */
    spellEngine: () -> io.hiki.app.spelling.SpellEngine? = { if (preferences == null) null else io.hiki.app.spelling.createSpellEngine() },
) {
    // Previews and tests (no platform store) keep today's look: the Classic font theme.
    val devicePreferences = preferences ?: remember { DevicePreferences(InMemoryKeyValueStorage(mapOf(io.hiki.app.settings.PreferenceKeys.FONT_THEME to io.hiki.app.fonts.FontRegistry.CLASSIC))) }
    val themeMode by devicePreferences.theme.collectAsState()
    val dynamicColor by devicePreferences.dynamicColor.collectAsState()
    val motionPreference by devicePreferences.motion.collectAsState()
    // Settings → Appearance → Animations: Reduced and Full override the platform's reduce-motion setting.
    val reducedMotion = when (motionPreference) {
        MotionPreference.System -> prefersReducedMotion()
        MotionPreference.Reduced -> true
        MotionPreference.Full -> false
    }
    val darkTheme = when (themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    // Settings → Appearance → Interface scale: the whole app's density (dp and sp), Text size multiplies on top.
    val interfaceScale by devicePreferences.interfaceScale.collectAsState()
    // Settings → Appearance → Fonts (ui-settings.md §2.1.1), live. With accounts the theme follows the open workspace's
    // signed-in account (cached per device, synced through /api/v1/me/preferences); local use stays per device.
    val fontThemeScope = rememberCoroutineScope()
    val fontThemes = remember(devicePreferences, accounts) {
        if (accounts != null) {
            io.hiki.app.fonts.AccountFontThemeBackend(devicePreferences, accounts.backend.preferencesRemote(), fontThemeScope)
        } else {
            io.hiki.app.fonts.DeviceFontThemeBackend(devicePreferences)
        }
    }
    if (accounts != null && fontThemes is io.hiki.app.fonts.AccountFontThemeBackend) {
        val identity by accounts.backend.currentIdentity.collectAsState()
        // A signed-in (or remembered) account's workspace: its theme; a server without accounts: this device's.
        val themeAccount = identity?.takeIf { it.user != null }?.accountKey
        // Again on a status change (back online, signed in again): a queued change goes out, others' changes come in.
        androidx.compose.runtime.LaunchedEffect(themeAccount, identity?.status) { fontThemes.useAccount(themeAccount) }
    }
    val fontTheme by fontThemes.current.collectAsState()
    // Spelling (docs/ui-spelling.md): one for the app, whatever workspace is open.
    val spellingScope = rememberCoroutineScope()
    val spellChecking = remember(devicePreferences) { spellEngine()?.let { engine -> devicePreferences.spellChecking(engine, spellingScope) } }
    HikiTheme(darkTheme = darkTheme, dynamicColor = dynamicColor, interfaceScale = interfaceScale, fontTheme = fontTheme) {
        val controller = remember { SettingsController() }
        // The font theme's dialogs (ui-settings.md §2.1.1), over everything, Settings included.
        val fontThemeDialogs = remember(fontThemes) { io.hiki.app.fonts.FontThemeDialogs(fontThemes) }
        val sidebarSettings = (state as? SessionState.Ready)?.session?.settings
        val settingsHost = remember(controller, devicePreferences, sidebarSettings, shortcuts) { SettingsHost(controller, devicePreferences, sidebarSettings, shortcuts) }
        // Ctrl+, (Cmd+,) opens Settings from anywhere: the window-level hook (desktop, web) and, for hardware keyboards
        // on Android, the key handler below.
        DisposableEffect(shortcuts, controller) {
            val open: () -> Boolean = {
                controller.open(io.hiki.app.settings.SettingsScope.Personal)
                true
            }
            // Ctrl+Shift+, (ui-settings-split.md §2.5): Workspace settings; nothing for page guests.
            val openWorkspace: () -> Boolean = {
                if (controller.workspaceSettingsAvailable) controller.open(io.hiki.app.settings.SettingsScope.Workspace)
                controller.workspaceSettingsAvailable
            }
            shortcuts.registerSettings(open)
            shortcuts.registerWorkspaceSettings(openWorkspace)
            onDispose {
                shortcuts.unregisterSettings(open)
                shortcuts.unregisterWorkspaceSettings(openWorkspace)
            }
        }
        // Ctrl+= / Ctrl+− / Ctrl+0: the interface scale, whatever is open (only the desktop window sends these keys).
        DisposableEffect(shortcuts, devicePreferences) {
            val scale: (ShellShortcut) -> Boolean = { shortcut ->
                when (shortcut) {
                    ShellShortcut.InterfaceScaleUp -> devicePreferences.increaseInterfaceScale()
                    ShellShortcut.InterfaceScaleDown -> devicePreferences.decreaseInterfaceScale()
                    else -> devicePreferences.resetInterfaceScale()
                }
                true
            }
            shortcuts.registerInterfaceScale(scale)
            onDispose { shortcuts.unregisterInterfaceScale(scale) }
        }
        val rootModifier = Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Comma && (event.isCtrlPressed || event.isMetaPressed) && !controller.isOpen) {
                if (!event.isShiftPressed) {
                    controller.open()
                    true
                } else if (controller.workspaceSettingsAvailable) {
                    controller.open(io.hiki.app.settings.SettingsScope.Workspace)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
        CompositionLocalProvider(
            LocalDevicePreferences provides devicePreferences,
            LocalSettingsHost provides settingsHost,
            LocalReducedMotion provides reducedMotion,
            io.hiki.app.fonts.LocalFontThemeBackend provides fontThemes,
            io.hiki.app.fonts.LocalFontThemeDialogs provides fontThemeDialogs,
            io.hiki.app.shell.LocalWorkspaceSwitchMotion provides switchMotion,
            io.hiki.app.spelling.LocalSpellChecking provides spellChecking,
        ) {
            switchMotion?.Bind(reducedMotion)
            // Focus rings show for keyboard focus only (focus-visible), app-wide.
            TrackInputModality {
                Box(rootModifier.platformSafeArea()) {
                    if (accounts == null) {
                        // Without accounts there is one workspace: the inbox opens its pages through the shell.
                        val inboxController = rememberInboxController(inbox, state, currentWorkspaceId = null, currentWorkspaceName = null, userName = null) {
                            object : io.hiki.app.inbox.InboxNavigator {
                                override fun openPage(workspaceId: String, pageId: String, target: io.hiki.core.notifications.NotificationTarget?) = Unit
                                override fun openSessions() = controller.open()
                                override fun joinWorkspace(workspaceId: String) = Unit
                            }
                        }
                        CompositionLocalProvider(io.hiki.app.inbox.LocalInbox provides inboxController) {
                            WorkspaceContent(state, shortcuts, onRetry, onSignIn, identity = sidebarIdentity, sharingFor = sharingFor)
                        }
                        SettingsDialog(settingsHost, backend = null, platform = null, actions = null)
                    } else {
                        val pendingChanges = rememberPendingChanges((state as? SessionState.Ready)?.session?.sync?.details)
                        // M8.5: the real share API of the open workspace (hosted servers), unless a debug stub was asked for.
                        val current by accounts.backend.currentIdentity.collectAsState()
                        val clipboard = androidx.compose.ui.platform.LocalClipboard.current
                        val copyScope = rememberCoroutineScope()
                        // Keyed on the account and workspace only: the identity also carries the sync status, which changes
                        // all the time, and a new ShellSharing would rebuild an open dialog's state.
                        val sharingKey = current?.let { Triple(it.accountKey, it.workspace.id, it.workspace.name) }
                        val serverName = current?.serverName.orEmpty()
                        // Publishing (docs/publish.md §4.2): formulas MathML can't express are rendered by the app.
                        val mathRenderer = io.hiki.app.export.rememberExportMathRenderer()
                        val hostedSharing: ((io.hiki.app.data.HikiSession) -> io.hiki.app.sharing.ShellSharing?) = remember(sharingKey, clipboard, mathRenderer) {
                            val cache = HashMap<io.hiki.app.data.HikiSession, io.hiki.app.sharing.ShellSharing>()
                            val build: (io.hiki.app.data.HikiSession) -> io.hiki.app.sharing.ShellSharing? = build@{ session: io.hiki.app.data.HikiSession ->
                                val hosted = accounts.backend as? io.hiki.app.accounts.HikiAccountBackend
                                val key = sharingKey
                                val workspaceId = key?.second
                                if (hosted == null || key == null || workspaceId == null) return@build null
                                cache.getOrPut(session) {
                                    io.hiki.app.sharing.HostedShellSharing(
                                        hosted, key.first, workspaceId, key.third, serverName, session.sync,
                                        copy = { text -> copyScope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) } },
                                        publishGatherer = session.publishGatherer(mathRenderer, key.third),
                                    )
                                }
                            }
                            build
                        }
                        // A lost workspace (ui-share.md §5): its copy is already deleted; the pane says so.
                        val lostWorkspace by accounts.backend.lostWorkspaceNotice.collectAsState()
                        // Only the open workspace's loss takes the pane; one lost in the background is a snackbar (the
                        // identity's overlays show it; the coordinator's decision of 2026-11-17).
                        val lostNotice: (@Composable () -> Unit)? = remember(lostWorkspace, accounts.backend) {
                            lostWorkspace?.takeIf { it.wasOpen }?.let { notice ->
                                { io.hiki.app.sharing.LostWorkspaceNoticePane(notice, onDismiss = accounts.backend::dismissLostWorkspace) }
                            }
                        }
                        // Export my changes before Hide (ui-groups.md §5.2): the open session's unsynced changes.
                        val openSession = androidx.compose.runtime.rememberUpdatedState((state as? SessionState.Ready)?.session)
                        val exportChanges: suspend () -> String = remember { { openSession.value?.sync?.localChanges?.markdown().orEmpty() } }
                        // Moving and copying to other workspaces (move-api.md): the open hosted workspace's API; none for
                        // local-only workspaces. Settings (the Agents allowed switch) and the shell both read it.
                        val pendingOpen = io.hiki.app.move.rememberPendingPageOpen()
                        val moveBackend = io.hiki.app.move.rememberHostedMoveBackend(accounts.backend, current?.accountKey, current?.workspace?.id, openSession, pendingOpen)
                        io.hiki.app.move.OpenPendingPage(pendingOpen, current?.workspace?.id, openSession.value)
                        // The Inbox (ui-inbox.md): above the shell, so it stays open across a workspace switch. A page in
                        // another workspace opens that workspace and then the page (as the move snackbar's Open does).
                        val currentIdentity = androidx.compose.runtime.rememberUpdatedState(current)
                        val inboxScope = rememberCoroutineScope()
                        // The open workspace's account's inbox (null while signed out or for local workspaces).
                        val inboxAccountKey = current?.accountKey
                        val inboxSignedOut = current?.status is io.hiki.app.accounts.IdentityStatus.SignedOut
                        val accountInbox = remember(accounts.backend, inboxAccountKey, inboxSignedOut) {
                            inboxAccountKey?.takeIf { !inboxSignedOut }?.let(accounts.backend::inbox)
                        }
                        // docs/scheduler.md §2: the account's reminders (tag and state); none for local workspaces.
                        val remindersScope = rememberCoroutineScope()
                        val accountReminders = remember(accounts.backend, inboxAccountKey, inboxSignedOut) {
                            inboxAccountKey?.takeIf { !inboxSignedOut }?.let(accounts.backend::reminders)
                                ?.let { remote -> io.hiki.app.reminders.RemindersController(remote, remindersScope).also { it.start() } }
                        }
                        // Done, Not done and Snooze archive or restore the reminder's Inbox item on the server: the Inbox
                        // fetches it at once instead of waiting for its socket (one state for chip, Inbox and list).
                        androidx.compose.runtime.SideEffect {
                            accountReminders?.currentWorkspaceId = current?.workspace?.id
                            accountReminders?.onChanged = { accountInbox?.let { inboxRepository -> remindersScope.launch { runCatching { inboxRepository.refresh() } } } }
                        }
                        val inboxController = rememberInboxController(inbox ?: accountInbox, state, current?.workspace?.id, current?.workspace?.name, current?.user?.displayName) {
                            object : io.hiki.app.inbox.InboxNavigator {
                                override fun openPage(workspaceId: String, pageId: String, target: io.hiki.core.notifications.NotificationTarget?) {
                                    val identityNow = currentIdentity.value ?: return
                                    pendingOpen.value = io.hiki.app.move.PendingPageOpen(workspaceId, pageId)
                                    if (workspaceId != identityNow.workspace.id) inboxScope.launch { accounts.backend.openWorkspace(identityNow.accountKey, workspaceId) }
                                }

                                // TEMPORARY: Settings has no Sessions page yet; the account's page lists its devices.
                                override fun openSessions() {
                                    val accountKey = currentIdentity.value?.accountKey
                                    controller.open(accountKey?.let { io.hiki.app.settings.SettingsDestination.ServerDetail(it) })
                                }

                                override fun openWorkspace(workspaceId: String) {
                                    val accountKey = currentIdentity.value?.accountKey ?: return
                                    inboxScope.launch { accounts.backend.openWorkspace(accountKey, workspaceId) }
                                }

                                override fun joinWorkspace(workspaceId: String) {
                                    val accountKey = currentIdentity.value?.accountKey ?: return
                                    inboxScope.launch {
                                        if (accounts.backend.joinWorkspace(accountKey, workspaceId) is io.hiki.app.accounts.AccountCallResult.Done) {
                                            accounts.backend.openWorkspace(accountKey, workspaceId)
                                        }
                                    }
                                }
                            }
                        }
                        CompositionLocalProvider(
                            io.hiki.app.move.LocalMoveBackend provides moveBackend,
                            io.hiki.app.inbox.LocalInbox provides inboxController,
                            io.hiki.app.reminders.LocalReminders provides accountReminders,
                        ) {
                            AccountsRoot(accounts, pendingChanges, exportChanges) { identity, signInAgain ->
                                WorkspaceContent(
                                    state, shortcuts, onRetry, onSignIn = signInAgain, identity = identity, sharingFor = sharingFor ?: hostedSharing,
                                    paneNotice = lostNotice, onPaneNoticeLeft = accounts.backend::dismissLostWorkspace,
                                    workspaceKey = current?.let { "${it.accountKey}/${it.workspace.id}" },
                                )
                            }
                        }
                    }
                    io.hiki.app.fonts.FontThemeDialogHost(fontThemeDialogs)
                }
            }
        }
    }
}

/** The open workspace's shell, or the opening and failure states. */
/**
 * The account's [io.hiki.app.inbox.InboxController] over [repository] (null: none, no Inbox row), told which workspace
 * and user are open. TEMPORARY: with the in-memory debug stub, its sample pages are bound to the open workspace's
 * pages so opening an item opens a real page.
 */
@Composable
private fun rememberInboxController(
    repository: io.hiki.app.inbox.InboxRepository?,
    state: SessionState,
    currentWorkspaceId: String?,
    currentWorkspaceName: String?,
    userName: String?,
    navigator: () -> io.hiki.app.inbox.InboxNavigator,
): io.hiki.app.inbox.InboxController? {
    if (repository == null) return null
    val scope = rememberCoroutineScope()
    val controller = remember(repository) { io.hiki.app.inbox.InboxController(repository, scope, navigator()) }
    val session = (state as? SessionState.Ready)?.session
    val tree = session?.pageTree?.tree?.collectAsState()?.value
    androidx.compose.runtime.SideEffect {
        controller.currentWorkspaceId = currentWorkspaceId ?: (repository as? io.hiki.app.inbox.InMemoryInboxRepository)?.let { io.hiki.app.inbox.InMemoryInboxRepository.ONTIC }
        controller.currentWorkspaceName = currentWorkspaceName ?: if (repository is io.hiki.app.inbox.InMemoryInboxRepository) "Ontic Labs" else null
        controller.currentUserName = userName ?: if (repository is io.hiki.app.inbox.InMemoryInboxRepository) "Jan" else null
    }
    if (repository is io.hiki.app.inbox.InMemoryInboxRepository && tree != null) {
        androidx.compose.runtime.LaunchedEffect(repository, tree, currentWorkspaceId) {
            val pages = ArrayList<Pair<String, String>>()
            fun walk(nodes: List<io.hiki.app.sidebar.SidebarNode>) {
                nodes.forEach { node ->
                    pages += node.id.value to node.title
                    walk(node.children)
                }
            }
            walk(tree)
            repository.bindSamplePages(currentWorkspaceId, currentWorkspaceName, pages)
        }
    }
    return controller
}

@Composable
private fun WorkspaceContent(
    state: SessionState,
    shortcuts: ShellShortcuts,
    onRetry: (() -> Unit)?,
    onSignIn: (() -> Unit)?,
    identity: SidebarIdentity?,
    sharingFor: ((io.hiki.app.data.HikiSession) -> io.hiki.app.sharing.ShellSharing?)? = null,
    paneNotice: (@Composable () -> Unit)? = null,
    onPaneNoticeLeft: () -> Unit = {},
    /** The open (or opening) workspace, for its cached sidebar while it opens after a switch; null: none kept. */
    workspaceKey: String? = null,
) {
    // No workspace open behind the notice (none left, or the next one still opening): the notice fills the window.
    if (paneNotice != null && state !is SessionState.Ready) {
        Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) { paneNotice() }
        return
    }
    val switchMotion = io.hiki.app.shell.LocalWorkspaceSwitchMotion.current
    val sidebarCache = remember { io.hiki.app.shell.WorkspaceSidebarCache() }
    // The rail's settings of the last open workspace (this device's, shared by all workspaces): a switch keeps the shell.
    val lastSettings = remember { arrayOfNulls<io.hiki.app.sidebar.SidebarLocalSettings>(1) }
    (state as? SessionState.Ready)?.session?.settings?.let { lastSettings[0] = it }
    when (state) {
        // Switching workspaces: the shell stays with the next workspace's cached sidebar (or placeholder rows) while its
        // database opens (from local data, never after the server). At start the store opens on the plain surface.
        SessionState.Opening -> lastSettings[0]?.let { settings ->
            io.hiki.app.shell.OpeningShell(settings, identity, workspaceKey?.let(sidebarCache::read))
            // Not open yet: the Types row, Share and sync keep what the last shell showed (WorkspaceSwitchMotion.memory).
        } ?: Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {}
        is SessionState.Failed -> FullWindowMessage(
            title = state.title,
            body = state.message,
            actionLabel = if (state.canRetry && onRetry != null) "Try again" else null,
            onAction = onRetry,
        )
        is SessionState.Ready -> {
            // The workspace this session opened (the identity moves on to the next one as soon as a switch starts).
            val openedKey = remember(state.session) { workspaceKey }
            androidx.compose.runtime.LaunchedEffect(state.session) {
                switchMotion?.revealContent()
                if (openedKey != null) {
                    val pageTree = state.session.pageTree
                    kotlinx.coroutines.flow.combine(pageTree.tree, pageTree.pinnedPageIds, pageTree.trash, state.session.controller.currentPageId) { tree, pinned, trash, current ->
                        io.hiki.app.shell.WorkspaceSidebarCache.Entry(tree, pinned, trash, current)
                    }.collect { entry -> sidebarCache.write(openedKey, entry.tree, entry.pinnedPageIds, entry.trash, entry.currentPageId) }
                }
            }
            // The formatting bar and every menu share one colour style (docs/ui-formatting-bar.md, "Colours"); Menu colours
            // and Inline comments are this device's (ui-settings-split.md #3, #18).
            val devicePreferences = LocalDevicePreferences.current
            val colorStyle = devicePreferences?.colorStyle?.collectAsState()?.value ?: io.hiki.app.ui.menu.HikiColorStyle.Vibrant
            // One share API for the shell and the comments (the @ menu's people, Share and mention).
            val sharing = remember(state.session, sharingFor) { sharingFor?.invoke(state.session) }
            // Iterations (docs/ui-iterations.md, iterations-api.md) over the workspace's local store.
            val iterationsBackend = io.hiki.app.iterations.rememberIterationsBackend(state.session, sharing)
            CompositionLocalProvider(
                io.hiki.app.iterations.LocalIterationsBackend provides iterationsBackend,
                LocalHikiColorStyle provides colorStyle,
                // The comments of the open workspace over its local store (docs/comments.md).
                io.hiki.app.comments.LocalCommentsRepository provides io.hiki.app.comments.rememberCommentsRepository(state.session, sharing),
                io.hiki.app.comments.LocalInlineComments provides devicePreferences,
            ) {
                AppShell(
                    store = state.session.pageTree,
                    settings = state.session.settings,
                    actions = state.session.controller,
                    workspaceName = LOCAL_WORKSPACE_NAME,
                    shortcuts = shortcuts,
                    startupWarning = state.session.warning,
                    sync = state.session.sync,
                    onSignIn = onSignIn,
                    editing = state.session.editing,
                    search = state.session.search,
                    searchSettings = state.session.searchSettings,
                    types = state.session.types,
                    identity = identity,
                    sharing = sharing,
                    paneNotice = paneNotice,
                    onPaneNoticeLeft = onPaneNoticeLeft,
                    pageExporter = io.hiki.app.export.rememberPageExporter(state.session),
                )
            }
        }
    }
}
