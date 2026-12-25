package io.hiki.app.identity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AppSignInState
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.ServerKind
import io.hiki.app.accounts.ServerSummary
import io.hiki.app.accounts.SignedOutReason
import io.hiki.app.accounts.SwitcherSection
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.LocalSettingsHost
import io.hiki.app.settings.SettingsController
import io.hiki.app.settings.SettingsDestination
import io.hiki.app.settings.SettingsDialog
import io.hiki.app.settings.SettingsHost
import io.hiki.app.sidebar.SidebarIdentity
import io.hiki.app.spelling.SpellingSync
import io.hiki.app.spelling.spellingRemote
import io.hiki.app.sync.SyncDetails
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "First run is done" (ui-login.md "First run"): kept in the app's settings store. A device that already holds pages
 * (an upgrade, a configured `sync.properties`) never sees first run: the platform calls [complete] at start.
 */
class FirstRunFlag(private val storage: KeyValueStorage) {
    private val mutablePending = MutableStateFlow(storage.read(KEY) == null)

    /** True until the user chose where the pages live. */
    val pending: StateFlow<Boolean> = mutablePending.asStateFlow()

    fun complete() {
        storage.write(KEY, "done")
        mutablePending.value = false
    }

    companion object {
        const val KEY = "app.firstRun"
    }
}

/** The app's accounts as the UI uses them: the backend, the platform's picker, and the first-run flag. */
class AppAccounts(
    val backend: AccountBackend,
    val platform: IdentityPlatform,
    val firstRun: FirstRunFlag,
)

/** The first workspace of [section] to open (personal, then the shared workspaces, then Shared with me). */
internal fun firstWorkspaceOf(section: SwitcherSection?): String? =
    section?.listedWorkspaces?.firstOrNull()?.id

/** An account that is signed in now (a hosted or web account with a session): one to switch to after a sign-out. */
internal fun isSignedIn(server: ServerSummary): Boolean =
    (server.kind == ServerKind.Hosted || server.kind == ServerKind.Web) && server.account != null && server.signedOut == null

/**
 * **Sign out** of [accountKey] (ui-settings.md §7.4): when it is the open account and another account on this device is
 * signed in, that account's last workspace opens first, so the app lands there instead of on the sign-in card; the
 * sign-out itself (the server's logout, the session dropped, the local copy removed if asked) always follows, also if
 * opening failed. Returns the account the app moved to, or null (the sign-in card shows).
 */
internal suspend fun signOutAndMoveOn(backend: AccountBackend, accountKey: String, removeLocalData: Boolean): ServerSummary? {
    val leavingOpenAccount = backend.currentWorkspace.value?.accountKey == accountKey
    var movedTo: ServerSummary? = null
    try {
        if (leavingOpenAccount) {
            for (candidate in backend.servers.value.filter { it.accountKey != accountKey && isSignedIn(it) }) {
                if (backend.openAccount(candidate.accountKey) != null) {
                    movedTo = candidate
                    break
                }
            }
        }
    } finally {
        withContext(NonCancellable) { backend.signOut(accountKey, removeLocalData) }
    }
    return movedTo
}

/**
 * [AccountsRoot]'s `pendingChanges` for the open session's sync [details] (null: no session): reads Compose state, so
 * the "Sync stopped" banner (and every other reader in a composition) recomposes when the count changes, e.g. right
 * after an offline edit; and the reader stays the same while the session changes ([AccountsRoot] keeps the first one).
 * Reading the flow's `value` directly would do neither: the banner kept the count it had when it last recomposed.
 */
@Composable
fun rememberPendingChanges(details: StateFlow<SyncDetails>?): () -> Int {
    val count = produceState(initialValue = details?.value?.pendingChanges ?: 0, details) {
        if (details == null) value = 0 else details.collect { value = it.pendingChanges }
    }
    return remember(count) { { count.value } }
}

/**
 * The account screens around the workspace (ui-login.md §4, ui-app-identity.md §4): first run → Add server → sign in
 * → the workspace; a deliberate Sign out → the sign-in card; the Settings dialog over the workspace or the card. [workspace] draws the shell (or
 * the opening and failure states) with the [SidebarIdentity] it gets; [pendingChanges] reads the open session's
 * unsynced changes ([rememberPendingChanges]; it is read in compositions and must read Compose state to update them).
 */
@Composable
fun AccountsRoot(
    accounts: AppAccounts,
    pendingChanges: () -> Int,
    /** The open session's unsynced changes as Markdown (Export my changes before Hide); read when asked. */
    exportChanges: suspend () -> String = { "" },
    workspace: @Composable (identity: SidebarIdentity, signInAgain: () -> Unit) -> Unit,
) {
    val backend = accounts.backend
    val scope = rememberCoroutineScope()
    val firstRunPending by accounts.firstRun.pending.collectAsState()
    val servers by backend.servers.collectAsState()
    val current by backend.currentWorkspace.collectAsState()
    val identityState by backend.currentIdentity.collectAsState()
    val signIn by backend.signInState.collectAsState()

    var addServerOrigin by remember { mutableStateOf<AddServerOrigin?>(null) }
    // Settings is a dialog over whatever shows (ui-settings.md); the app root owns it (LocalSettingsHost).
    val settingsHost = LocalSettingsHost.current ?: remember { SettingsHost(SettingsController(), DevicePreferences(InMemoryKeyValueStorage()), sidebar = null, shortcuts = null) }
    val settings = settingsHost.controller
    // Editing settings are per account (ui-settings.md §8.1; TEMPORARY local, except the spell checker's).
    val editorAccount = identityState?.user?.let { user -> "${identityState?.serverKey}:${user.username}" }
    val spellChecking = io.hiki.app.spelling.LocalSpellChecking.current
    LaunchedEffect(editorAccount) { settingsHost.preferences.editor.useAccount(editorAccount) }
    // The words, rules and languages of the spell checker are the account's on its server (ui-settings.md §8.2a).
    if (spellChecking != null) {
        val spellingSync = remember(backend, settingsHost.preferences) { SpellingSync(settingsHost.preferences.editor.spelling, backend.spellingRemote(), scope) }
        // Again on a status change (back online, signed in again), like the font theme.
        LaunchedEffect(spellingSync, editorAccount, identityState?.accountKey, identityState?.status) {
            spellingSync.useAccount(editorAccount, identityState?.accountKey)
        }
    }
    /** The server whose sign-in card shows; kept through "You're signed in" until Done. */
    var cardServerKey by remember { mutableStateOf<String?>(null) }
    var cardStarted by remember { mutableStateOf(false) }
    /**
     * The card was asked for (a row of "Select account or server", the account menu, Settings): it shows even when the
     * device has something else to open. False when the open account's sign-out brought it up: the chooser shows then.
     */
    var cardChosen by remember { mutableStateOf(false) }

    val navigation = remember {
        object : IdentityNavigation {
            override fun openSettings() {
                settings.open()
            }

            override fun openWorkspaceSettings() {
                settings.open(io.hiki.app.settings.SettingsScope.Workspace)
            }

            override fun addServer() {
                addServerOrigin = AddServerOrigin.Settings
            }

            override fun showSignInCard(serverKey: String) {
                cardStarted = false
                backend.resetSignIn()
                cardServerKey = serverKey
                cardChosen = true
            }
        }
    }
    val identity = remember(backend) { AccountShellIdentity(backend, scope, navigation, pendingChanges, exportChanges) }

    // A deliberate Sign out (decided: the card), or an account without a session and nothing open: a hosted server's
    // (desktop, Android) or the web app's home server's (its cookie). Matched by account: one server may have several.
    val hasSignIn = { server: ServerSummary -> server.kind == ServerKind.Hosted || server.kind == ServerKind.Web }
    val signedOutHere: ServerSummary? = run {
        val currentAccount = servers.firstOrNull { it.accountKey == current?.accountKey }
        when {
            currentAccount != null -> currentAccount.takeIf { hasSignIn(it) && (it.signedOut?.reason == SignedOutReason.SignedOutHere || it.account == null) }
            current == null -> servers.firstOrNull { hasSignIn(it) && (it.signedOut?.reason == SignedOutReason.SignedOutHere || it.account == null) }
            else -> null
        }
    }
    LaunchedEffect(signedOutHere?.accountKey) {
        if (signedOutHere != null && cardServerKey == null) {
            cardStarted = false
            cardServerKey = signedOutHere.accountKey
            cardChosen = false
        }
    }

    // Signed in (the card or Add server): open the account's workspace at once, so the first sync runs behind "You're
    // signed in" and the progress shows it.
    LaunchedEffect(signIn) {
        val signedIn = signIn as? AppSignInState.SignedIn ?: return@LaunchedEffect
        val accountKey = signedIn.server.accountKey
        if (current?.accountKey == accountKey && current?.workspaceId != null) return@LaunchedEffect
        val section = backend.switcher.value.firstOrNull { it.server.accountKey == accountKey }
        val workspaceId = firstWorkspaceOf(section) ?: signedIn.workspaces.firstOrNull()?.id ?: return@LaunchedEffect
        backend.openWorkspace(accountKey, workspaceId)
    }

    fun finishSignIn() {
        backend.resetSignIn()
        cardServerKey = null
        cardStarted = false
        cardChosen = false
        addServerOrigin = null
        settings.close()
        accounts.firstRun.complete()
    }

    val flow = remember(addServerOrigin) { AddServerFlow(backend, scope) }

    // Add server names a server already on this device (the user, 2026-11-18: signed out of one server, its card's
    // "Change" refused the other one and nothing else led out): switch to it instead of refusing. A signed-in account
    // there opens its last workspace; a signed-out one shows its sign-in card. "You're already connected" stays only
    // for the open account itself (from Settings: nothing to switch to).
    val alreadyConnected = flow.problem as? ServerCheck.AlreadyConnected
    LaunchedEffect(alreadyConnected) {
        val known = alreadyConnected ?: return@LaunchedEffect
        val accountsThere = backend.servers.value.filter { it.serverKey == known.serverKey }
        val signedInThere = accountsThere.filter(::isSignedIn)
        val openAccountKey = backend.currentWorkspace.value?.accountKey
        when {
            cardServerKey == null && signedInThere.any { it.accountKey == openAccountKey } -> Unit
            signedInThere.isNotEmpty() -> if (signedInThere.any { backend.openAccount(it.accountKey) != null }) finishSignIn()
            accountsThere.isNotEmpty() -> {
                addServerOrigin = null
                navigation.showSignInCard(accountsThere.first().accountKey)
            }
        }
    }
    // "Select account or server" (the user, 2026-11-18: a signed-out test server that no longer exists reopened on every
    // start and its card led nowhere else): when the open account is signed out and the device has another signed-in
    // account or its own workspaces, the chooser shows instead of the card. Nothing switches silently (also at start).
    val switcherSections by backend.switcher.collectAsState()
    val thisDevice = switcherSections.firstOrNull { (it.server.kind == ServerKind.Embedded || it.server.kind == ServerKind.Local) && firstWorkspaceOf(it) != null }
    var removingAccount by remember { mutableStateOf<ServerSummary?>(null) }

    /** A chooser row: a signed-in account (or this device) opens its last workspace; a signed-out one shows its card. */
    fun openFromChooser(target: ServerSummary) {
        scope.launch {
            val signedOut = hasSignIn(target) && !isSignedIn(target)
            val opened = target.accountKey != backend.currentWorkspace.value?.accountKey && backend.openAccount(target.accountKey) != null
            when {
                signedOut -> navigation.showSignInCard(target.accountKey)
                opened -> finishSignIn()
            }
        }
    }

    /**
     * A signed-out row's remove (Settings' confirmation): the account goes as in Settings (its databases deleted, then
     * forgotten: [AccountBackend.removeServer], or [AccountBackend.removeAccount] while the server has other accounts
     * here). When it was the open one, another signed-in account (else this device's workspaces) opens first.
     */
    fun removeFromDevice(removed: ServerSummary) {
        scope.launch {
            val wasOpen = backend.currentWorkspace.value?.accountKey == removed.accountKey
            val serverKeepsAccounts = backend.servers.value.count { it.serverKey == removed.serverKey } > 1
            try {
                if (wasOpen) {
                    val candidates = backend.servers.value.filter { it.accountKey != removed.accountKey && isSignedIn(it) }.map { it.accountKey } +
                        listOfNotNull(thisDevice?.server?.accountKey)
                    for (candidate in candidates) {
                        if (backend.openAccount(candidate) != null) break
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (serverKeepsAccounts) backend.removeAccount(removed.accountKey) else backend.removeServer(removed.serverKey)
                }
                if (wasOpen || removed.accountKey == cardServerKey) finishSignIn()
            }
        }
    }

    // guest-accounts.md §4: a signed-in guest account with no workspace shows "No access yet" instead of a page. The
    // open account's, else (nothing open) the first signed-in guest account's.
    val guestAccount: ServerSummary? = (current?.accountKey?.let { key -> servers.firstOrNull { it.accountKey == key } }
        ?: servers.firstOrNull { isSignedIn(it) && it.account?.isGuestAccount == true })
        ?.takeIf { it.account?.isGuestAccount == true && isSignedIn(it) }
    val guestSection = guestAccount?.let { guest -> switcherSections.firstOrNull { it.server.accountKey == guest.accountKey } }
    val guestWorkspaces = guestSection?.listedWorkspaces.orEmpty()
    val guestLanding: ServerSummary? = guestAccount?.takeIf { guestWorkspaces.isEmpty() && it.workspaceCount == 0 }
    /** Guest accounts seen with something shared in this run: once it is all unshared, "Nothing is shared with you any more". */
    val guestsWithShares = remember { androidx.compose.runtime.mutableStateListOf<String>() }
    LaunchedEffect(guestAccount?.accountKey, guestWorkspaces.size) {
        val guest = guestAccount ?: return@LaunchedEffect
        if (guestWorkspaces.isNotEmpty() && guest.accountKey !in guestsWithShares) guestsWithShares += guest.accountKey
        // A share arrived (the socket's workspace list nudge, or the refresh below): open it at once.
        if (guestWorkspaces.isNotEmpty() && guestWorkspaces.none { it.id == current?.workspaceId }) backend.openWorkspace(guest.accountKey, guestWorkspaces.first().id)
    }
    LaunchedEffect(guestLanding?.accountKey) {
        val key = guestLanding?.accountKey ?: return@LaunchedEffect
        // Nothing open means no socket for this account: ask for its workspaces now and then (cheap, one GET).
        while (true) {
            backend.workspaces(key, refresh = true)
            kotlinx.coroutines.delay(GUEST_REFRESH_MILLIS)
        }
    }

    /** The chooser has something besides [cardServer]: another signed-in account, or this device's workspaces (not on the web). */
    fun chooserHasMore(cardServer: ServerSummary): Boolean =
        cardServer.kind != ServerKind.Web && (thisDevice != null || servers.any { it.accountKey != cardServer.accountKey && isSignedIn(it) })

    Box(Modifier.fillMaxSize()) {
        // The card's account ([cardServerKey] holds an account key; a server key names the server's first account).
        val cardServer = servers.firstOrNull { it.accountKey == cardServerKey } ?: servers.firstOrNull { it.serverKey == cardServerKey }
        when {
            addServerOrigin != null -> AddServerScreen(
                flow = flow,
                backend = backend,
                origin = addServerOrigin!!,
                identityStatus = identityState?.status,
                onDone = { finishSignIn() },
                onCancel = {
                    backend.resetSignIn()
                    addServerOrigin = null
                },
                onOpenSettings = {
                    addServerOrigin = null
                    navigation.openSettings()
                },
            )
            firstRunPending -> FirstRunScreen(
                deviceWord = accounts.platform.deviceWord,
                onLocalOnly = {
                    accounts.firstRun.complete()
                    scope.launch {
                        val local = backend.switcher.value.firstOrNull { it.server.kind == ServerKind.Embedded || it.server.kind == ServerKind.Local }
                        val workspaceId = firstWorkspaceOf(local)
                        if (local != null && workspaceId != null && current?.accountKey != local.server.accountKey) backend.openWorkspace(local.server.accountKey, workspaceId)
                    }
                },
                onConnect = { addServerOrigin = AddServerOrigin.FirstRun },
            )
            cardServer != null && !cardChosen && chooserHasMore(cardServer) -> AccountChooserScreen(
                accounts = servers.filter(hasSignIn),
                deviceWord = thisDevice?.let { accounts.platform.deviceWord },
                onOpen = ::openFromChooser,
                onRemove = { removingAccount = it },
                onOpenThisDevice = { thisDevice?.let { openFromChooser(it.server) } },
                onAddServer = if (backend.capabilities.canAddServers) ({ addServerOrigin = AddServerOrigin.SignInCard }) else null,
            )
            cardServer != null -> SignInCardScreen(
                reason = if (cardServer.signedOut?.reason == SignedOutReason.SignedOutHere) SignInCardReason.SignedOut else SignInCardReason.NotSignedInYet,
                serverName = cardServer.displayName,
                host = cardServer.host,
                username = cardServer.signedOut?.username ?: cardServer.account?.username,
                state = signIn,
                started = cardStarted,
                identityStatus = identityState?.takeIf { it.accountKey == cardServer.accountKey }?.status,
                onSignIn = {
                    cardStarted = true
                    backend.beginSignInAgain(cardServer.accountKey)
                },
                onCancel = {
                    cardStarted = false
                    backend.resetSignIn()
                },
                onChange = {
                    backend.resetSignIn()
                    addServerOrigin = AddServerOrigin.SignInCard
                },
                onDone = { finishSignIn() },
                webSignIn = cardServer.kind == ServerKind.Web,
                onBack = if (chooserHasMore(cardServer)) ({
                    backend.resetSignIn()
                    cardStarted = false
                    cardChosen = false
                }) else null,
            )
            guestLanding != null -> GuestLandingHost(
                backend = backend,
                account = guestLanding,
                state = if (guestLanding.accountKey in guestsWithShares) GuestLandingState.NothingAnyMore else GuestLandingState.NothingYet,
                onOpenSettings = navigation::openSettings,
                onOpenSessions = { settings.open(SettingsDestination.Server) },
            )
            else -> {
                // Names of the workspace's people for the image blocks' "Lena is uploading this image".
                val memberNames = io.hiki.app.images.rememberMemberNames(backend, current?.accountKey, current?.workspaceId)
                androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.images.LocalMemberNames provides memberNames) {
                    workspace(identity, identity::signInAgain)
                }
                // Setup: the first open of an account that hasn't chosen a font theme (ui-settings.md §2.1.1).
                val fontThemes = io.hiki.app.fonts.LocalFontThemeDialogs.current
                val openAccount = current?.takeIf { it.workspaceId != null }?.accountKey
                if (fontThemes != null) {
                    io.hiki.app.fonts.FontThemeSetupTrigger(
                        dialogs = fontThemes,
                        workspaceKey = openAccount,
                        firstName = identityState?.takeIf { it.accountKey == openAccount }?.user?.displayName?.substringBefore(' ')?.takeIf { it.isNotBlank() },
                    )
                }
            }
        }
        // Over the workspace or the sign-in card; Add server and first run are full-window flows of their own.
        if (addServerOrigin == null && !firstRunPending) {
            SettingsDialog(
                host = settingsHost,
                backend = backend,
                platform = accounts.platform,
                actions = SettingsActions(
                    onClose = settings::close,
                    onAddServer = { addServerOrigin = AddServerOrigin.Settings },
                    onSignIn = { serverKey ->
                        settings.close()
                        navigation.showSignInCard(serverKey)
                    },
                ),
                pendingChanges = pendingChanges,
            )
        }
        // The chooser's remove: the same confirmation as Settings → the server → Remove from this device.
        removingAccount?.let { removing ->
            RemoveServerDialog(
                serverName = removing.displayName,
                workspaceCount = removing.workspaceCount,
                pendingChanges = if (current?.accountKey == removing.accountKey) pendingChanges() else 0,
                onConfirm = {
                    removingAccount = null
                    removeFromDevice(removing)
                },
                onDismiss = { removingAccount = null },
            )
        }
    }
}
