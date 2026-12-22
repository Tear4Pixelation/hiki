package io.hiki.app.identity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountPage
import io.hiki.app.shell.StorageFullRole
import io.hiki.app.shell.StorageFullViewer
import io.hiki.app.shell.storageUsageText
import io.hiki.app.shell.workspaceFullMenuText
import io.hiki.app.accounts.AccountSwitcher
import io.hiki.app.accounts.CurrentIdentity
import io.hiki.app.accounts.EMBEDDED_LABEL_ALONE
import io.hiki.app.accounts.EMBEDDED_LABEL_WITH_OTHERS
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.ServerKind
import io.hiki.app.accounts.ServerSummary
import io.hiki.app.accounts.SignedOutReason
import io.hiki.app.accounts.SwitcherSection
import io.hiki.app.accounts.WorkspaceEntry
import io.hiki.app.accounts.currentServerSwitcher
import io.hiki.app.accounts.embeddedServerLabel
import io.hiki.app.accounts.initialsOf
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.shell.formatAgo
import io.hiki.app.sidebar.CollapsedUserAvatar
import io.hiki.app.sidebar.PersonalTag
import io.hiki.app.sidebar.CollapsedWorkspaceIcon
import io.hiki.app.sidebar.FooterStatus
import io.hiki.app.sidebar.LocalOpenSyncDetails
import io.hiki.app.sidebar.SidebarIdentity
import io.hiki.app.sidebar.UserRowButton
import io.hiki.app.sidebar.WorkspaceHeaderButton
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** Where the identity controls lead outside the shell (Settings, Add server, the sign-in card); the app implements it. */
interface IdentityNavigation {
    /** Settings → Servers and accounts. */
    fun openSettings()

    /** Settings → the open workspace's General page ("Workspace settings"). */
    fun openWorkspaceSettings()

    /** The Add server flow (from the switcher or the account menu). */
    fun addServer()

    /** The sign-in card for [serverKey] (a server switched to that has no workspace on this device yet). */
    fun showSignInCard(serverKey: String)
}

/** The footer's status from the identity's (only when it needs a glance, §5). */
internal fun footerStatusOf(status: IdentityStatus?): FooterStatus = when (status) {
    is IdentityStatus.SignedOut, is IdentityStatus.NeedsAttention -> FooterStatus.SyncStopped
    is IdentityStatus.Offline -> FooterStatus.Offline
    is IdentityStatus.WorkspaceFull -> FooterStatus.WorkspaceFull
    else -> FooterStatus.None
}

/**
 * The sidebar's identity over the accounts backend (hiki/docs/ui-app-identity.md): the workspace button and the
 * switcher (the current account's workspaces; with several accounts the TEMPORARY grouped list), the user row and the account menu, the collapsed-rail
 * forms, the "Sync stopped" banner, and the Sign out, Sign in again and New workspace dialogs.
 */
class AccountShellIdentity(
    private val backend: AccountBackend,
    private val scope: CoroutineScope,
    private val navigation: IdentityNavigation,
    /** Changes waiting on this device (the banner's "3 changes are waiting."), read from the session's sync. */
    private val pendingChanges: () -> Int = { 0 },
    /** The open session's unsynced changes as Markdown (Export my changes before Hide, ui-groups.md §5.2). */
    private val exportChanges: suspend () -> String = { "" },
) : SidebarIdentity {
    private val currentSection: StateFlow<SwitcherSection?> = backend.currentServerSwitcher(scope)

    internal var switcherOpen by mutableStateOf(false)
    internal var accountMenuOpen by mutableStateOf(false)
    private var serversSubmenuOpen by mutableStateOf(false)

    /** The dialog shown over the shell, if any. */
    internal var dialog by mutableStateOf<IdentityDialog?>(null)

    /** "Sign in again" (the banner, the account menu, the sync details' Sign in): the browser waiting dialog. */
    fun signInAgain() {
        val identity = backend.currentIdentity.value ?: return
        val pending = pendingChanges()
        backend.beginSignInAgain(identity.accountKey)
        dialog = IdentityDialog.SignInAgain(identity.accountKey, identity.serverName, pending)
    }

    // -----------------------------------------------------------------------------------------------------------
    // Header and switcher.

    /** Opens the switcher; the open account's list is asked again in the background (new workspaces show up in it). */
    internal fun openSwitcher() {
        switcherOpen = true
        backend.refreshOpenAccountWorkspaces()
    }

    @Composable
    override fun WorkspaceButton(railContentWidth: Dp, modifier: Modifier) {
        val identity by backend.currentIdentity.collectAsState()
        val grouped by backend.accountSwitcher.collectAsState()
        val workspace = identity?.workspace
        val name = workspace?.name ?: "Hiki"
        val image = rememberWorkspaceImage(backend, identity?.accountKey, workspace?.id, workspace?.iconHash)
        Box(modifier) {
            WorkspaceHeaderButton(name = name, image = image, onClick = ::openSwitcher, expanded = switcherOpen)
            HikiMenu(
                expanded = switcherOpen,
                onDismissRequest = { switcherOpen = false },
                placement = HikiMenuPlacement.BelowWithGap,
                leadingSlotWidth = 24.dp,
                modifier = Modifier.width((railContentWidth + 16.dp).coerceAtMost(HikiMenuDefaults.MaxWidth)).testTag("workspace-switcher"),
            ) { switcherContent(identity, grouped) }
        }
    }

    @Composable
    override fun CollapsedWorkspaceButton(modifier: Modifier) {
        val identity by backend.currentIdentity.collectAsState()
        val grouped by backend.accountSwitcher.collectAsState()
        val workspace = identity?.workspace
        val name = workspace?.name ?: "Hiki"
        val image = rememberWorkspaceImage(backend, identity?.accountKey, workspace?.id, workspace?.iconHash)
        Box(modifier) {
            CollapsedWorkspaceIcon(name = name, image = image, onClick = ::openSwitcher, expanded = switcherOpen)
            HikiMenu(
                expanded = switcherOpen,
                onDismissRequest = { switcherOpen = false },
                placement = HikiMenuPlacement.EndTopAligned,
                leadingSlotWidth = 24.dp,
                modifier = Modifier.width(HikiMenuDefaults.MaxWidth).testTag("workspace-switcher"),
            ) { switcherContent(identity, grouped) }
        }
    }

    /**
     * The switcher's groups (ui-agents.md §5, M9.1: no organization level): with one account on this device, the
     * personal workspace first (unlabelled group, the **Personal** tag), then the shared workspaces under the server's
     * name with "Browse <server> workspaces", then Shared with me; with several, the **TEMPORARY grouped list**
     * ([temporaryGroupedWorkspaces]) until the redesigned switcher (ui-settings.md) is approved. Then the actions:
     * Workspace settings, New shared workspace…, the TEMPORARY "Add account to <server>…" items (desktop and Android)
     * and Add server… (not on the web).
     */
    private fun HikiMenuScope.switcherContent(identity: CurrentIdentity?, grouped: AccountSwitcher) {
        val section = currentSection.value
        val accountCount = grouped.servers.sumOf { it.accounts.size }
        if (accountCount > 1) {
            temporaryGroupedWorkspaces(grouped, identity)
        } else if (section != null) {
            if (section.personal.isNotEmpty()) {
                group { section.personal.forEach { workspace -> workspaceItem(workspace, identity, grouped = false, tagPersonal = section.hasAccounts) } }
            }
            val shared = section.shared
            if (shared != null && (shared.workspaces.isNotEmpty() || shared.browseCount > 0)) {
                group(label = section.sharedLabel) {
                    shared.workspaces.forEach { workspace -> workspaceItem(workspace, identity, grouped = false) }
                    browseItem(section)
                }
            }
            if (section.sharedWithMe.isNotEmpty() || section.hidden.isNotEmpty()) {
                group(label = if (section.sharedWithMe.isNotEmpty()) "Shared with me" else null) {
                    section.sharedWithMe.forEach { workspace -> workspaceItem(workspace, identity, grouped = false) }
                    hiddenWorkspacesItem(section)
                }
            }
        }
        group {
            // ui-settings-split.md §2.5: the open workspace's settings, hidden for a page guest (Shared with me), who has none.
            if (identity != null && openEntry(identity)?.isGuest != true) {
                item(
                    text = "Workspace settings",
                    trailingText = if (io.hiki.app.platform.primaryInputKind() == io.hiki.app.sidebar.InputKind.Touch) {
                        null
                    } else {
                        io.hiki.app.commands.commandShortcutLabel(",", io.hiki.app.platform.isApplePlatform(), shift = true)
                    },
                    onClick = {
                        switcherOpen = false
                        navigation.openWorkspaceSettings()
                    },
                    leadingIcon = { Icon(IdentitySymbols.Tune, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    modifier = Modifier.testTag("switcher-workspace-settings"),
                )
            }
            val currentAccount = grouped.activeAccount?.summary ?: section?.server
            // guest-accounts.md §6: a guest account creates no workspaces (the server refuses with 403 `guestAccount`).
            if (currentAccount != null && currentAccount.account != null && !currentAccount.account.isGuestAccount &&
                (currentAccount.kind == ServerKind.Hosted || currentAccount.kind == ServerKind.Web)
            ) {
                item(
                    text = "New shared workspace…",
                    onClick = {
                        switcherOpen = false
                        dialog = IdentityDialog.NewWorkspace(currentAccount.accountKey)
                    },
                    leadingIcon = { Icon(MaterialSymbols.Add, contentDescription = null, modifier = Modifier.size(20.dp)) },
                )
            }
            // TEMPORARY (multi-account, until the redesigned switcher): one "Add account" per server that has accounts.
            grouped.servers.filter { server -> server.canAddAccount && server.accounts.any { it.summary.account != null } }.forEach { server ->
                item(
                    text = "Add account to ${server.displayName}…",
                    onClick = {
                        switcherOpen = false
                        addAccount(server.serverKey, server.displayName)
                    },
                    leadingIcon = { Icon(IdentitySymbols.SwitchAccount, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    modifier = Modifier.testTag("switcher-add-account-${server.serverKey}"),
                )
            }
            if (grouped.canAddServer) {
                item(
                    text = "Add server…",
                    onClick = {
                        switcherOpen = false
                        navigation.addServer()
                    },
                    leadingIcon = { Icon(MaterialSymbols.Dns, contentDescription = null, modifier = Modifier.size(20.dp)) },
                )
            }
        }
    }

    /**
     * TEMPORARY (multi-account, 2026-11-17; the final switcher follows the user's approval of ui-settings.md): every
     * server and account on this device, one group per account labelled "<server> · @<user>" ("· signed out" when its
     * session ended), holding its personal workspace (tagged **Personal**) and then its shared workspaces with Browse
     * (M9.1: no organization level, the server is the organization), then its guest workspaces ("Shared with me ·
     * @<user>"). Choosing a workspace of another account switches to that account (its workspace opens and syncs; the
     * previous account's socket closes).
     */
    private fun HikiMenuScope.temporaryGroupedWorkspaces(grouped: AccountSwitcher, identity: CurrentIdentity?) {
        val embeddedLabel = if (grouped.servers.any { it.kind != ServerKind.Embedded }) EMBEDDED_LABEL_WITH_OTHERS else EMBEDDED_LABEL_ALONE
        for (server in grouped.servers) {
            for (account in server.accounts) {
                val summary = account.summary
                val serverLabel = if (server.kind == ServerKind.Embedded) embeddedLabel else server.displayName
                val who = summary.account?.let { " · @${it.username}" }.orEmpty()
                val signedOutNote = if (summary.signedOut != null) " · signed out" else ""
                val section = account.section
                group(label = "$serverLabel$who$signedOutNote") {
                    if (section.listedWorkspaces.isEmpty() && (section.shared?.browseCount ?: 0) == 0) {
                        item(text = "No workspaces on this device", onClick = {}, enabled = false)
                    }
                    section.personal.forEach { workspace -> workspaceItem(workspace, identity, grouped = true, tagPersonal = section.hasAccounts) }
                    section.sharedWorkspaces.forEach { workspace -> workspaceItem(workspace, identity, grouped = true) }
                    browseItem(section)
                }
                if (section.sharedWithMe.isNotEmpty() || section.hidden.isNotEmpty()) {
                    group(label = "Shared with me$who") {
                        section.sharedWithMe.forEach { workspace -> workspaceItem(workspace, identity, grouped = true) }
                        hiddenWorkspacesItem(section)
                    }
                }
            }
        }
    }

    /**
     * "Browse <server> workspaces" (ui-agents.md §5; `travel_explore`, hint with the count): only when Open shared
     * workspaces exist that the account hasn't joined, or hidden ones. It opens the Browse dialog.
     */
    private fun io.hiki.app.ui.menu.HikiMenuGroupScope.browseItem(section: SwitcherSection) {
        // ui-groups.md §5.3: shown whenever hidden or joinable workspaces exist; the hint counts both.
        val shared = section.shared ?: return
        if (shared.browseCount == 0 || !section.hasAccounts) return
        val accountKey = section.server.accountKey
        item(
            text = "Browse ${section.sharedLabel} workspaces",
            trailingText = shared.browseCount.toString(),
            onClick = {
                switcherOpen = false
                dialog = IdentityDialog.BrowseShared(accountKey)
            },
            leadingIcon = { Icon(IdentitySymbols.TravelExplore, contentDescription = null, modifier = Modifier.size(20.dp)) },
            modifier = Modifier.testTag("switcher-browse-$accountKey"),
        )
    }

    /**
     * "Hidden workspaces" (ui-groups.md §5.3 for workspaces outside an organization: someone's personal workspace, a
     * shared one): `visibility_off` with the count; it opens the same dialog with only "Hidden by you".
     */
    private fun io.hiki.app.ui.menu.HikiMenuGroupScope.hiddenWorkspacesItem(section: SwitcherSection) {
        if (section.hidden.isEmpty()) return
        item(
            text = "Hidden workspaces",
            trailingText = section.hidden.size.toString(),
            onClick = {
                switcherOpen = false
                dialog = IdentityDialog.HiddenWorkspaces(section.server.accountKey)
            },
            leadingIcon = { Icon(DatabaseSymbols.VisibilityOff, contentDescription = null, modifier = Modifier.size(20.dp)) },
            modifier = Modifier.testTag("switcher-hidden-${section.server.accountKey}"),
        )
    }

    private fun io.hiki.app.ui.menu.HikiMenuGroupScope.workspaceItem(workspace: WorkspaceEntry, identity: CurrentIdentity?, grouped: Boolean, tagPersonal: Boolean = false) {
        // The same workspace can be listed for two accounts (each with its own database): match the account too.
        val isCurrent = workspace.isOpen || (workspace.id == identity?.workspace?.id && workspace.accountKey == identity.accountKey)
        item(
            text = workspace.name,
            selected = isCurrent,
            // A guest's workspace of an organization names the organization (the user, 2026-11-17), under "Shared with me".
            trailingText = listOfNotNull(
                workspace.organizationName?.takeIf { workspace.isGuest },
                "View only".takeIf { workspace.role == "viewer" },
            ).joinToString(" · ").ifEmpty { null },
            onClick = {
                switcherOpen = false
                if (!isCurrent) scope.launch { backend.openWorkspace(workspace.accountKey, workspace.id) }
            },
            leadingIcon = {
                val image = rememberWorkspaceImage(backend, workspace.accountKey, workspace.id, workspace.iconHash)
                WorkspaceAvatar(workspace.initials, image, WorkspaceAvatarSize.Menu)
            },
            // ui-groups.md §5.1: New until it's opened, Got it is pressed or it's hidden. ui-agents.md §5: the account's
            // own personal workspace carries the Personal tag.
            trailingContent = when {
                workspace.isNew && !isCurrent -> ({ io.hiki.app.sidebar.NewPill() })
                tagPersonal && workspace.isMyPersonal -> ({ PersonalTag(selected = isCurrent) })
                else -> null
            },
            modifier = Modifier.testTag(if (grouped) "switcher-workspace-${workspace.accountKey}-${workspace.id}" else "switcher-workspace-${workspace.id}"),
        )
    }

    /** TEMPORARY "Add account to <server>…": the browser sign-in on that server, in the sign-in waiting dialog. */
    private fun addAccount(serverKey: String, serverName: String) {
        backend.beginAddAccount(serverKey)
        dialog = IdentityDialog.AddAccount(serverKey, serverName)
    }

    // -----------------------------------------------------------------------------------------------------------
    // Footer and account menu.

    @Composable
    override fun UserRow(modifier: Modifier) {
        val identity by backend.currentIdentity.collectAsState()
        val servers by backend.servers.collectAsState()
        val current = identity ?: return
        val server = servers.firstOrNull { it.accountKey == current.accountKey }
        val localOnly = server == null || server.kind == ServerKind.Embedded || server.kind == ServerKind.Local || current.user == null
        val openSyncDetails = LocalOpenSyncDetails.current
        val uriHandler = LocalUriHandler.current
        Box(modifier.fillMaxWidth()) {
            if (localOnly) {
                UserRowButton(
                    line1 = "This computer",
                    line2 = "Not syncing",
                    initials = "",
                    avatarIcon = IdentitySymbols.Computer,
                    status = FooterStatus.None,
                    onClick = { accountMenuOpen = true },
                    expanded = accountMenuOpen,
                    label = "This computer. Not syncing. Account menu",
                )
            } else {
                val user = current.user!!
                UserRowButton(
                    line1 = user.displayName.ifBlank { user.username },
                    line2 = current.organizationLabel,
                    initials = user.initials,
                    status = footerStatusOf(current.status),
                    onClick = { accountMenuOpen = true },
                    expanded = accountMenuOpen,
                    label = "${user.displayName.ifBlank { user.username }}, ${current.organizationName ?: "Personal"}. Account menu",
                )
            }
            HikiMenu(
                expanded = accountMenuOpen,
                onDismissRequest = { closeAccountMenu() },
                placement = HikiMenuPlacement.Above,
                leadingSlotWidth = 24.dp,
                modifier = Modifier.testTag("account-menu"),
            ) { accountMenuContent(current, server, servers, localOnly, openSyncDetails) { url -> uriHandler.openUri(url) } }
        }
    }

    @Composable
    override fun CollapsedUserButton(modifier: Modifier) {
        val identity by backend.currentIdentity.collectAsState()
        val servers by backend.servers.collectAsState()
        val current = identity ?: return
        val server = servers.firstOrNull { it.accountKey == current.accountKey }
        val localOnly = server == null || server.kind == ServerKind.Embedded || server.kind == ServerKind.Local || current.user == null
        val openSyncDetails = LocalOpenSyncDetails.current
        val uriHandler = LocalUriHandler.current
        Box(modifier) {
            CollapsedUserAvatar(
                initials = current.user?.initials ?: "",
                avatarIcon = if (localOnly) IdentitySymbols.Computer else null,
                status = if (localOnly) FooterStatus.None else footerStatusOf(current.status),
                onClick = { accountMenuOpen = true },
                expanded = accountMenuOpen,
                label = "Account menu",
            )
            HikiMenu(
                expanded = accountMenuOpen,
                onDismissRequest = { closeAccountMenu() },
                placement = HikiMenuPlacement.EndBottomAligned,
                leadingSlotWidth = 24.dp,
                modifier = Modifier.testTag("account-menu"),
            ) { accountMenuContent(current, server, servers, localOnly, openSyncDetails) { url -> uriHandler.openUri(url) } }
        }
    }

    private fun closeAccountMenu() {
        accountMenuOpen = false
        serversSubmenuOpen = false
    }

    /** The account menu (§5): status, Account & security and Settings, Switch account or server, Sign out. */
    private fun HikiMenuScope.accountMenuContent(
        current: CurrentIdentity,
        server: ServerSummary?,
        servers: List<ServerSummary>,
        localOnly: Boolean,
        openSyncDetails: (() -> Unit)?,
        openUrl: (String) -> Unit,
    ) {
        if (!localOnly) {
            val user = current.user
            group(label = "@${user?.username} on ${current.serverName}") { statusItems(current, openSyncDetails) }
            group {
                val accountUrl = backend.browserPageUrl(current.accountKey, AccountPage.Account)
                if (accountUrl != null) {
                    item(
                        text = "Account & security",
                        onClick = {
                            closeAccountMenu()
                            openUrl(accountUrl)
                        },
                        leadingIcon = { Icon(IdentitySymbols.ManageAccounts, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        trailingIcon = DatabaseSymbols.OpenInNew,
                    )
                }
                settingsItem()
            }
        } else {
            group { settingsItem() }
        }
        val capabilities = backend.capabilities
        // The web app (its home server only, one account) has nothing to switch to: no submenu there.
        if (servers.size > 1 || capabilities.canAddServers) {
            group {
                submenu(
                    // "Connect to a server…" only while this computer's pages are all there is; with any other server or
                    // account it switches, whichever one is active (the user, 2026-11-17).
                    text = if (localOnly && servers.none { it.accountKey != current.accountKey }) "Connect to a server…" else "Switch account or server",
                    expanded = serversSubmenuOpen,
                    onExpandedChange = { open -> serversSubmenuOpen = open },
                    leadingIcon = { Icon(IdentitySymbols.SwitchAccount, contentDescription = null, modifier = Modifier.size(20.dp)) },
                ) {
                    // One row per account (a server with two accounts here has two rows, "@jan" and "@maria").
                    group(label = "Servers") {
                        servers.forEach { candidate ->
                            val isCurrent = candidate.accountKey == current.accountKey
                            val isEmbedded = candidate.kind == ServerKind.Embedded
                            item(
                                text = if (isEmbedded) embeddedServerLabel(servers) else candidate.displayName,
                                selected = isCurrent,
                                trailingText = candidate.account?.let { "@${it.username}" },
                                onClick = {
                                    closeAccountMenu()
                                    if (!isCurrent) switchToServer(candidate)
                                },
                                leadingIcon = {
                                    if (isEmbedded) {
                                        Icon(IdentitySymbols.Computer, contentDescription = null, modifier = Modifier.size(20.dp))
                                    } else {
                                        SquareAvatar(initialsOf(candidate.displayName), null, 24.dp, 7.dp, WorkspaceAvatarSize.Menu.initials)
                                    }
                                },
                                modifier = Modifier.testTag("account-menu-server-${candidate.accountKey}"),
                            )
                        }
                    }
                    group {
                        // TEMPORARY (multi-account): "Add account" for the open account's server.
                        if (capabilities.canAddAccounts && server != null && server.kind == ServerKind.Hosted && server.account != null) {
                            item(
                                text = "Add account to ${server.displayName}…",
                                onClick = {
                                    closeAccountMenu()
                                    addAccount(server.serverKey, server.displayName)
                                },
                                leadingIcon = { Icon(IdentitySymbols.SwitchAccount, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            )
                        }
                        if (capabilities.canAddServers) {
                            item(
                                text = "Add server…",
                                onClick = {
                                    closeAccountMenu()
                                    navigation.addServer()
                                },
                                leadingIcon = { Icon(MaterialSymbols.Dns, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            )
                        }
                    }
                }
            }
        }
        if (!localOnly && server != null) {
            group {
                item(
                    text = "Sign out",
                    onClick = {
                        closeAccountMenu()
                        dialog = IdentityDialog.SignOut(server.accountKey, server.displayName, pendingChanges())
                    },
                    leadingIcon = { Icon(IdentitySymbols.Logout, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    modifier = Modifier.testTag("account-menu-sign-out"),
                )
            }
        }
    }

    private fun io.hiki.app.ui.menu.HikiMenuGroupScope.settingsItem() {
        item(
            text = "Settings",
            trailingText = "Ctrl+,",
            onClick = {
                closeAccountMenu()
                navigation.openSettings()
            },
            leadingIcon = { Icon(DatabaseSymbols.Settings, contentDescription = null, modifier = Modifier.size(20.dp)) },
        )
    }

    /** The status group: Synced / Syncing / Offline / Sync stopped (+ Sign in again). */
    private fun io.hiki.app.ui.menu.HikiMenuGroupScope.statusItems(current: CurrentIdentity, openSyncDetails: (() -> Unit)?) {
        val showDetails: () -> Unit = {
            closeAccountMenu()
            openSyncDetails?.invoke()
        }
        when (val status = current.status) {
            is IdentityStatus.UpToDate -> item(
                text = "Synced",
                trailingText = status.lastSyncedAt?.let { formatAgo(it.toEpochMilliseconds(), Clock.System.now().toEpochMilliseconds()) } ?: "just now",
                onClick = showDetails,
                leadingIcon = { Icon(IdentitySymbols.CloudDone, contentDescription = null, modifier = Modifier.size(20.dp)) },
            )
            is IdentityStatus.Syncing -> item(
                text = "Syncing",
                trailingText = if (status.pendingChanges > 0) changesWaiting(status.pendingChanges) else null,
                onClick = showDetails,
                leadingIcon = { Icon(DatabaseSymbols.Sync, contentDescription = null, modifier = Modifier.size(20.dp)) },
            )
            is IdentityStatus.Offline -> item(
                text = "Offline",
                trailingText = if (status.pendingChanges > 0) changesWaiting(status.pendingChanges) else null,
                onClick = showDetails,
                leadingIcon = { Icon(IdentitySymbols.CloudOff, contentDescription = null, modifier = Modifier.size(20.dp)) },
            )
            // ui-storage.md: "Workspace full · 4 changes waiting on this device", cloud_off in error; opens the details.
            is IdentityStatus.WorkspaceFull -> item(
                text = "Workspace full",
                trailingText = workspaceFullMenuText(status.pendingChanges),
                onClick = showDetails,
                leadingIcon = { Icon(IdentitySymbols.CloudOff, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
                modifier = Modifier.testTag("account-menu-workspace-full"),
            )
            is IdentityStatus.NeedsAttention -> item(
                text = "Sync stopped",
                onClick = showDetails,
                leadingIcon = { Icon(IdentitySymbols.SyncProblem, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
            )
            is IdentityStatus.SignedOut -> {
                item(
                    text = "Sync stopped",
                    trailingText = "Signed out",
                    onClick = showDetails,
                    leadingIcon = { Icon(IdentitySymbols.SyncProblem, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
                )
                if (status.state.canSignIn) {
                    item(
                        text = "Sign in again",
                        onClick = {
                            closeAccountMenu()
                            signInAgain()
                        },
                        leadingIcon = { Icon(IdentitySymbols.Login, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.testTag("account-menu-sign-in-again"),
                    )
                }
            }
            IdentityStatus.LocalOnly -> item(
                text = "Not syncing",
                onClick = showDetails,
                leadingIcon = { Icon(IdentitySymbols.CloudOff, contentDescription = null, modifier = Modifier.size(20.dp)) },
            )
        }
    }

    /**
     * "Choosing another server opens its last workspace" (§5), per account since multi-account: [server] is one account's
     * row; an account with no workspace here shows its sign-in card.
     */
    private fun switchToServer(server: ServerSummary) {
        scope.launch {
            val section = backend.switcher.value.firstOrNull { it.server.accountKey == server.accountKey }
            val target = section?.listedWorkspaces?.firstOrNull()
            if (target != null) {
                backend.openWorkspace(server.accountKey, target.id)
            } else if (server.kind == ServerKind.Hosted) {
                navigation.showSignInCard(server.accountKey)
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------
    // The banner (ui-login.md "Signed out or session revoked": Sync stopped only).

    @Composable
    override fun ColumnScope.ContentBanner(horizontalPadding: Dp) {
        val identity by backend.currentIdentity.collectAsState()
        NewWorkspaceNotice(identity, horizontalPadding)
        val status = identity?.status as? IdentityStatus.SignedOut ?: return
        // A deliberate Sign out shows the sign-in card instead (decided).
        if (status.state.reason == SignedOutReason.SignedOutHere) return
        val openSyncDetails = LocalOpenSyncDetails.current
        val pending = pendingChanges()
        val text = signedOutBannerText(status.state.reason.text(status.state.endedByDevice), pending)
        IdentityBanner(
            text = text,
            tone = BannerTone.Info,
            icon = IdentitySymbols.SyncProblem,
            modifier = Modifier.padding(horizontal = horizontalPadding).padding(bottom = 8.dp).testTag("signed-out-banner"),
            actions = {
                // The banner's actions are in its content colour (onSecondaryContainer), as in the approved mockup.
                val buttonColors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = androidx.compose.material3.LocalContentColor.current)
                if (openSyncDetails != null) TextButton(onClick = openSyncDetails, colors = buttonColors) { Text("Details") }
                if (status.state.canSignIn) TextButton(onClick = ::signInAgain, colors = buttonColors, modifier = Modifier.testTag("banner-sign-in")) { Text("Sign in") }
            },
        )
    }

    /** The admin panel for a server admin of the open account's server (docs/update-flow.md §4.4). */
    @Composable
    override fun serverAdminPanelUrl(): String? {
        val identity by backend.currentIdentity.collectAsState()
        val switcher by backend.switcher.collectAsState()
        val current = identity ?: return null
        val section = switcher.firstOrNull { it.server.accountKey == current.accountKey }
        return if (section?.server?.account?.isServerAdmin == true) backend.browserPageUrl(current.accountKey, AccountPage.Administration) else null
    }

    override suspend fun exportOrganization(): io.hiki.app.export.ExportOrganization? {
        val current = backend.currentIdentity.value ?: return null
        val server = backend.servers.value.firstOrNull { it.accountKey == current.accountKey } ?: return null
        if (server.kind == io.hiki.app.accounts.ServerKind.Embedded || server.kind == io.hiki.app.accounts.ServerKind.Local) return null
        val account = server.account ?: return null
        if (account.isGuestAccount) return null
        val section = backend.switcher.value.firstOrNull { it.server.accountKey == current.accountKey }
        if (section?.sharedWithMe?.any { it.id == current.workspace.id } == true) return null
        val info = runCatching { backend.serverInfo(current.accountKey) }.getOrNull()
        return io.hiki.app.export.ExportOrganization(info?.name ?: server.displayName, info?.iconPng)
    }

    /** Server admins (with the panel's storage page) make room; guests of the workspace only see details. */
    @Composable
    override fun storageFullViewer(): StorageFullViewer {
        val identity by backend.currentIdentity.collectAsState()
        val switcher by backend.switcher.collectAsState()
        val current = identity ?: return StorageFullViewer.Member
        val section = switcher.firstOrNull { it.server.accountKey == current.accountKey }
        val adminStorageUrl = if (section?.server?.account?.isServerAdmin == true) backend.browserPageUrl(current.accountKey, AccountPage.AdminStorage) else null
        if (adminStorageUrl != null) return StorageFullViewer(StorageFullRole.ServerAdmin, adminStorageUrl)
        val guest = section?.sharedWithMe?.any { it.id == current.workspace.id } == true
        return if (guest) StorageFullViewer(StorageFullRole.Guest) else StorageFullViewer.Member
    }

    /**
     * Asked only by those the server answers (workspace Admins, server admins): a member or guest would get 403/404 and
     * never the numbers, so the app doesn't ask for them. Fetched once each time the workspace becomes full.
     */
    @Composable
    override fun workspaceStorageText(workspaceFull: Boolean): String? {
        val identity by backend.currentIdentity.collectAsState()
        val switcher by backend.switcher.collectAsState()
        val current = identity
        val workspaceId = current?.workspace?.id
        val section = current?.let { switcher.firstOrNull { entry -> entry.server.accountKey == it.accountKey } }
        val serverAdmin = section?.server?.account?.isServerAdmin == true
        val workspaceAdmin = workspaceId != null && openEntry(current)?.takeIf { !it.isGuest }?.role == "admin"
        val asks = workspaceFull && workspaceId != null && (serverAdmin || workspaceAdmin)
        val storage by androidx.compose.runtime.produceState<String?>(null, asks, current?.accountKey, workspaceId) {
            value = null
            if (!asks || current == null || workspaceId == null) return@produceState
            val result = backend.workspaceStorage(current.accountKey, workspaceId)
            value = (result as? io.hiki.app.accounts.AccountCallResult.Done)?.value?.let(::storageUsageText)
        }
        return storage
    }

    // -----------------------------------------------------------------------------------------------------------
    // Consent (ui-groups.md §5): the New notice, Hide with Undo, Show, Shared with me.

    /** A snackbar to show in the shell that is open when it's due (Hide switches the workspace, and with it the shell). */
    private class QueuedSnackbar(val message: String, val actionLabel: String?, val onAction: () -> Unit = {})

    private var queuedSnackbar by mutableStateOf<QueuedSnackbar?>(null)

    /** The open workspace's entry in the switcher (any group, hidden ones too), or null. */
    private fun openEntry(identity: CurrentIdentity?): WorkspaceEntry? {
        val workspaceId = identity?.workspace?.id ?: return null
        val section = backend.switcher.value.firstOrNull { it.server.accountKey == identity.accountKey } ?: return null
        return (section.listedWorkspaces + section.shared?.hidden.orEmpty() + section.hidden)
            .firstOrNull { it.id == workspaceId }
    }

    /** The New banner (§5.1 A) under the top bar while the open workspace's notice waits for Hide or Got it. */
    @Composable
    private fun NewWorkspaceNotice(identity: CurrentIdentity?, horizontalPadding: Dp) {
        backend.switcher.collectAsState().value
        val entry = openEntry(identity)?.takeIf { (it.noticePending || it.isNew) && !it.hidden } ?: return
        NewWorkspaceBanner(
            text = newWorkspaceNoticeText(entry.name, entry.reachedVia, entry.isGuest),
            onHide = { hide(entry) },
            onGotIt = { scope.launch { backend.acknowledgeNewWorkspace(entry.accountKey, entry.id) } },
            modifier = Modifier.padding(horizontal = horizontalPadding).padding(bottom = 8.dp),
        )
    }

    /**
     * **Hide** (§5.2): the open workspace with unsynced changes asks first (Export my changes); otherwise hides at once
     * with the snackbar and Undo (Show, and open it again if it was open).
     */
    internal fun hide(entry: WorkspaceEntry) {
        val isOpen = entry.isOpen || entry.id == backend.currentIdentity.value?.workspace?.id && entry.accountKey == backend.currentIdentity.value?.accountKey
        val pending = if (isOpen) pendingChanges() else 0
        if (pending > 0) {
            dialog = IdentityDialog.HideWithChanges(entry, pending)
        } else {
            hideNow(entry, reopenOnUndo = isOpen)
        }
    }

    /**
     * Where a hidden [entry] comes back from: "Browse <server> workspaces" for a shared workspace (the server's name,
     * as the switcher labels it), else null ("Hidden workspaces").
     */
    private fun browseNameOf(entry: WorkspaceEntry): String? {
        if (entry.isGuest || entry.ownerKind != SwitcherSection.OWNER_KIND_ORG) return null
        return backend.switcher.value.firstOrNull { it.server.accountKey == entry.accountKey }?.sharedLabel ?: entry.organizationName
    }

    private fun hideNow(entry: WorkspaceEntry, reopenOnUndo: Boolean) {
        dialog = null
        scope.launch {
            when (val hidden = backend.hideWorkspace(entry.accountKey, entry.id)) {
                is io.hiki.app.accounts.AccountCallResult.Done -> queuedSnackbar = QueuedSnackbar(
                    hiddenWorkspaceText(entry.name, browseNameOf(entry)),
                    "Undo",
                ) { show(entry, reopen = reopenOnUndo, announce = false) }
                is io.hiki.app.accounts.AccountCallResult.Refused -> queuedSnackbar = QueuedSnackbar(
                    if (hidden.error == io.hiki.core.accounts.ConsentRefusals.OWN_WORKSPACE || hidden.reason == io.hiki.core.accounts.ConsentRefusals.OWN_WORKSPACE) {
                        "Your own workspace can't be hidden"
                    } else {
                        "Couldn't hide ${entry.name}. Try again"
                    },
                    null,
                )
                else -> queuedSnackbar = QueuedSnackbar("Couldn't hide ${entry.name}. Try again", null)
            }
        }
    }

    /** **Show** in Browse, and Hide's Undo: syncs again; [reopen] opens it (it was open when hidden). */
    private fun show(entry: WorkspaceEntry, reopen: Boolean, announce: Boolean = true) {
        scope.launch {
            when (backend.showWorkspace(entry.accountKey, entry.id)) {
                is io.hiki.app.accounts.AccountCallResult.Done -> {
                    if (reopen) backend.openWorkspace(entry.accountKey, entry.id)
                    if (announce) queuedSnackbar = QueuedSnackbar(shownWorkspaceText(entry.name), null)
                }
                else -> queuedSnackbar = QueuedSnackbar("Couldn't show ${entry.name}. Try again", null)
            }
        }
    }

    /** The account's kept links (Shared with me), refreshed when the open account changes or another device hid something. */
    private var keptLinks by mutableStateOf<List<io.hiki.core.accounts.KeptLinkSummary>>(emptyList())

    /**
     * The rail's **Shared with me** (§5.4): the account's shared workspaces (guest access) with the New pill or where
     * they come from, each with Open and Hide; the kept links of A25 (45) not already listed; "N hidden" with Show.
     */
    @Composable
    override fun SharedWithMe() {
        val identity by backend.currentIdentity.collectAsState()
        val sections by backend.switcher.collectAsState()
        val accountKey = identity?.accountKey ?: return
        val section = sections.firstOrNull { it.server.accountKey == accountKey } ?: return
        androidx.compose.runtime.LaunchedEffect(accountKey) {
            suspend fun load() {
                (backend.keptLinks(accountKey) as? io.hiki.app.accounts.AccountCallResult.Done)?.let { keptLinks = it.value }
            }
            load()
            backend.consentChanges.collect { changed -> if (changed == accountKey) load() }
        }
        val openId = identity?.workspace?.id
        val workspaceRows = section.sharedWithMe.map { entry ->
            io.hiki.app.sidebar.SharedRailEntry(
                key = entry.id,
                title = entry.name,
                icon = IdentitySymbols.FolderShared,
                hint = entry.organizationName,
                isNew = entry.isNew && entry.id != openId,
                selected = entry.id == openId,
                onOpen = { if (entry.id != openId) scope.launch { backend.openWorkspace(entry.accountKey, entry.id) } },
                menu = { close ->
                    group {
                        item(text = "Open", onClick = {
                            close()
                            if (entry.id != openId) scope.launch { backend.openWorkspace(entry.accountKey, entry.id) }
                        }, leadingIcon = { Icon(DatabaseSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(20.dp)) })
                        item(
                            text = "Hide",
                            supportingText = "Stops syncing it; your access stays",
                            onClick = {
                                close()
                                hide(entry)
                            },
                            leadingIcon = { Icon(DatabaseSymbols.VisibilityOff, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            modifier = Modifier.testTag("rail-shared-hide-${entry.id}"),
                        )
                    }
                },
            )
        }
        val listed = section.sharedWithMe.mapTo(HashSet()) { it.id }
        val linkRows = keptLinks.filter { it.workspaceId !in listed }.map { link ->
            io.hiki.app.sidebar.SharedRailEntry(
                key = "link-${link.linkId}",
                title = "Shared page",
                icon = io.hiki.app.icons.ShareSymbols.Link,
                hint = link.workspaceName,
                isNew = false,
                selected = false,
                onOpen = {
                    val known = sections.flatMap { it.listedWorkspaces }
                        .firstOrNull { it.id == link.workspaceId && it.accountKey == accountKey }
                    if (known != null) scope.launch { backend.openWorkspace(known.accountKey, known.id) }
                },
                menu = { close ->
                    group {
                        item(text = "Open", onClick = {
                            close()
                            val known = sections.flatMap { it.listedWorkspaces }
                                .firstOrNull { it.id == link.workspaceId && it.accountKey == accountKey }
                            if (known != null) scope.launch { backend.openWorkspace(known.accountKey, known.id) }
                        }, leadingIcon = { Icon(DatabaseSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(20.dp)) })
                        item(text = "Remove from Shared with me", onClick = {
                            close()
                            scope.launch {
                                if (backend.forgetKeptLink(accountKey, link.linkId) is io.hiki.app.accounts.AccountCallResult.Done) {
                                    keptLinks = keptLinks.filter { it.linkId != link.linkId }
                                }
                            }
                        }, leadingIcon = { Icon(io.hiki.app.icons.ShareSymbols.Close, contentDescription = null, modifier = Modifier.size(20.dp)) })
                    }
                },
            )
        }
        val hiddenShared = section.hidden.filter { it.isGuest }
        io.hiki.app.sidebar.SharedWithMeRail(
            entries = workspaceRows + linkRows,
            hiddenCount = hiddenShared.size,
            hiddenMenu = { close ->
                group(label = "Hidden by you") {
                    hiddenShared.forEach { entry ->
                        item(
                            text = entry.name,
                            supportingText = listOfNotNull(entry.organizationName, entry.reachedVia.firstOrNull()?.let { "via ${it.name}" }).joinToString(" · ").ifEmpty { null },
                            trailingText = "Show",
                            onClick = {
                                close()
                                show(entry, reopen = false)
                            },
                            leadingIcon = { Icon(IdentitySymbols.FolderShared, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            modifier = Modifier.testTag("rail-shared-show-${entry.id}"),
                        )
                    }
                }
            },
        )
    }

    /**
     * A workspace lost while another one is open (the coordinator's decision, 2026-11-17): its copy is already gone;
     * the page stays and a snackbar says so, with **Export my changes** when unsynced changes were copied out of it.
     */
    @Composable
    private fun LostInBackground(snackbars: io.hiki.app.ui.snackbar.HikiSnackbars?) {
        // Collected (not keyed on the notice): dismissing it must not cancel the snackbar being shown.
        androidx.compose.runtime.LaunchedEffect(snackbars) {
            if (snackbars == null) return@LaunchedEffect
            backend.lostWorkspaceNotice.collect { notice ->
                if (notice == null || notice.wasOpen) return@collect
                backend.dismissLostWorkspace()
                val exported = snackbars.show(lostInBackgroundText(notice.workspaceName), if (notice.unsavedChanges > 0) "Export my changes" else null)
                if (exported) dialog = IdentityDialog.ExportLost(notice)
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------
    // Dialogs.

    @Composable
    override fun Overlays() {
        val snackbars = LocalHikiSnackbars.current
        // Queued snackbars (Hide, Show) show in whichever shell is open when they are due. Collected, not keyed on the
        // value: clearing it must not cancel the snackbar being shown.
        androidx.compose.runtime.LaunchedEffect(snackbars) {
            if (snackbars == null) return@LaunchedEffect
            androidx.compose.runtime.snapshotFlow { queuedSnackbar }.collect { queued ->
                if (queued == null) return@collect
                queuedSnackbar = null
                if (snackbars.show(queued.message, queued.actionLabel)) queued.onAction()
            }
        }
        LostInBackground(snackbars)
        when (val shown = dialog) {
            null -> Unit
            is IdentityDialog.HideWithChanges -> HideWithChangesDialog(
                workspaceName = shown.entry.name,
                pendingChanges = shown.pendingChanges,
                onExport = {
                    scope.launch { dialog = IdentityDialog.ExportBeforeHide(shown.entry, shown.pendingChanges, exportChanges()) }
                },
                onHide = { hideNow(shown.entry, reopenOnUndo = true) },
                onDismiss = { dialog = null },
            )
            is IdentityDialog.ExportBeforeHide -> {
                val clipboard = androidx.compose.ui.platform.LocalClipboard.current
                val fileSaver = io.hiki.app.sharing.LocalTextFileSaver.current
                io.hiki.app.sharing.ExportChangesDialog(
                    pageTitle = shown.entry.name,
                    count = shown.pendingChanges,
                    markdown = shown.markdown,
                    reason = "you're hiding the workspace",
                    onDiscard = { hideNow(shown.entry, reopenOnUndo = true) },
                    onCopy = {
                        scope.launch {
                            io.hiki.app.platform.writeClipboardText(clipboard, shown.markdown)
                            dialog = IdentityDialog.HideWithChanges(shown.entry, shown.pendingChanges)
                        }
                    },
                    onSave = {
                        fileSaver?.invoke("${shown.entry.name} (not saved).md", shown.markdown)
                        dialog = IdentityDialog.HideWithChanges(shown.entry, shown.pendingChanges)
                    },
                    onDismiss = { dialog = IdentityDialog.HideWithChanges(shown.entry, shown.pendingChanges) },
                )
            }
            is IdentityDialog.ExportLost -> {
                val clipboard = androidx.compose.ui.platform.LocalClipboard.current
                val fileSaver = io.hiki.app.sharing.LocalTextFileSaver.current
                val notice = shown.notice
                io.hiki.app.sharing.ExportChangesDialog(
                    pageTitle = notice.workspaceName,
                    count = notice.unsavedChanges,
                    markdown = notice.changesMarkdown,
                    reason = "you no longer have access to the workspace",
                    onDiscard = { dialog = null },
                    onCopy = { scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, notice.changesMarkdown) } },
                    onSave = { fileSaver?.invoke("${notice.workspaceName} (not saved).md", notice.changesMarkdown) },
                    onDismiss = { dialog = null },
                )
            }
            is IdentityDialog.HiddenWorkspaces -> {
                val section = backend.switcher.collectAsState().value.firstOrNull { it.server.accountKey == shown.accountKey }
                WorkspacesBrowseDialog(
                    title = "Hidden workspaces",
                    organizationName = null,
                    hidden = section?.hidden.orEmpty(),
                    joinable = emptyList(),
                    closed = emptyList(),
                    onShow = { entry -> show(entry, reopen = false) },
                    onJoin = {},
                    onDismiss = { dialog = null },
                )
            }
            is IdentityDialog.SignOut -> SignOutDialog(
                serverName = shown.serverName,
                pendingChanges = shown.pendingChanges,
                onConfirm = { removeLocalData ->
                    dialog = null
                    scope.launch {
                        // Another signed-in account opens; only when none is left does the sign-in card show (ui-settings.md §7.4).
                        if (signOutAndMoveOn(backend, shown.accountKey, removeLocalData) != null) {
                            queuedSnackbar = QueuedSnackbar("Signed out of ${shown.serverName}", null)
                        }
                    }
                },
                onDismiss = { dialog = null },
            )
            is IdentityDialog.SignInAgain -> SignInAgainDialog(
                backend = backend,
                serverName = shown.serverName,
                host = backend.servers.collectAsState().value.firstOrNull { it.accountKey == shown.accountKey }?.host.orEmpty(),
                username = backend.servers.collectAsState().value.firstOrNull { it.accountKey == shown.accountKey }?.signedOut?.username,
                onTryAgain = { backend.beginSignInAgain(shown.accountKey) },
                onSignedIn = {
                    dialog = null
                    backend.resetSignIn()
                    scope.launch {
                        snackbars?.show(signedInAgainText(shown.serverName, shown.pendingChanges), actionLabel = null)
                    }
                },
                onDismiss = {
                    dialog = null
                    backend.resetSignIn()
                },
            )
            is IdentityDialog.NewWorkspace -> {
                // M9.1: always a shared workspace of the server's organization; its id is sent when known (tolerated).
                val organizationId = backend.switcher.collectAsState().value.firstOrNull { it.server.accountKey == shown.accountKey }?.shared?.organizationId
                NewWorkspaceDialog(
                    onCreate = { name, access ->
                        dialog = null
                        scope.launch {
                            createSharedWorkspace(backend, shown.accountKey, name, access, organizationId)?.let { failure -> snackbars?.show(failure, actionLabel = null) }
                        }
                    },
                    onDismiss = { dialog = null },
                )
            }
            is IdentityDialog.BrowseShared -> {
                val section = backend.switcher.collectAsState().value.firstOrNull { it.server.accountKey == shown.accountKey }
                val organization = section?.shared
                if (organization == null) {
                    androidx.compose.runtime.LaunchedEffect(shown) { dialog = null }
                } else {
                    WorkspacesBrowseDialog(
                        title = "${section.sharedLabel} workspaces",
                        organizationName = section.sharedLabel,
                        hidden = organization.hidden,
                        joinable = organization.joinable,
                        closed = organization.closed,
                        onShow = { entry -> show(entry, reopen = false) },
                        onJoin = { entry ->
                            dialog = null
                            scope.launch {
                                when (val joined = backend.joinWorkspace(shown.accountKey, entry.id)) {
                                    is io.hiki.app.accounts.AccountCallResult.Done -> {
                                        backend.openWorkspace(shown.accountKey, joined.value.id)
                                        snackbars?.show("Joined ${entry.name}", actionLabel = null)
                                    }
                                    is io.hiki.app.accounts.AccountCallResult.Refused ->
                                        snackbars?.show(if (joined.error == "needsInvitation") "Ask an admin of ${section.sharedLabel} to add you" else "${entry.name} isn't open to join any more", actionLabel = null)
                                    else -> snackbars?.show("Couldn't join ${entry.name}. Try again", actionLabel = null)
                                }
                            }
                        },
                        onDismiss = { dialog = null },
                    )
                }
            }
            // TEMPORARY (multi-account): the browser sign-in for another account on the server, then its first workspace.
            is IdentityDialog.AddAccount -> SignInAgainDialog(
                backend = backend,
                serverName = shown.serverName,
                host = backend.servers.collectAsState().value.firstOrNull { it.serverKey == shown.serverKey }?.host.orEmpty(),
                username = null,
                onTryAgain = { backend.beginAddAccount(shown.serverKey) },
                onSignedIn = {
                    val signedIn = backend.signInState.value as? io.hiki.app.accounts.AppSignInState.SignedIn
                    dialog = null
                    backend.resetSignIn()
                    scope.launch {
                        val account = signedIn?.server
                        val first = signedIn?.workspaces?.firstOrNull()
                        if (account != null && first != null) backend.openWorkspace(account.accountKey, first.id)
                        val who = account?.account?.username?.let { " as @$it" }.orEmpty()
                        snackbars?.show("Signed in to ${shown.serverName}$who.", actionLabel = null)
                    }
                },
                onDismiss = {
                    dialog = null
                    backend.resetSignIn()
                },
            )
        }
    }
}

/** The dialogs of the identity controls ([accountKey]: the account's key, `ServerSummary.accountKey`). */
internal sealed interface IdentityDialog {
    data class SignOut(val accountKey: String, val serverName: String, val pendingChanges: Int) : IdentityDialog

    data class SignInAgain(val accountKey: String, val serverName: String, val pendingChanges: Int) : IdentityDialog

    data class NewWorkspace(val accountKey: String) : IdentityDialog

    /** "Browse <server> workspaces" (M8.6, M9.1): the Open shared workspaces to join, the Closed and hidden ones. */
    data class BrowseShared(val accountKey: String) : IdentityDialog

    /** TEMPORARY "Add account to <server>…" ([serverKey]: the server's key). */
    data class AddAccount(val serverKey: String, val serverName: String) : IdentityDialog

    /** Hide asks first: [pendingChanges] of the open workspace haven't synced (ui-groups.md §5.2). */
    data class HideWithChanges(val entry: WorkspaceEntry, val pendingChanges: Int) : IdentityDialog

    /** Export my changes before Hide, with the changes read out of the open session. */
    data class ExportBeforeHide(val entry: WorkspaceEntry, val pendingChanges: Int, val markdown: String) : IdentityDialog

    /** "Hidden workspaces" (outside an organization): only "Hidden by you" with Show (§5.3). */
    data class HiddenWorkspaces(val accountKey: String) : IdentityDialog

    /** Export my changes of a workspace lost in the background (its copy is already deleted; [notice] holds them). */
    data class ExportLost(val notice: io.hiki.app.accounts.LostWorkspaceNotice) : IdentityDialog
}

/** The snackbar of a workspace lost while another is open: "You no longer have access to Research". */
fun lostInBackgroundText(workspaceName: String): String = "You no longer have access to $workspaceName"

/** "3 changes waiting" / "1 change waiting". */
internal fun changesWaiting(count: Int): String = if (count == 1) "1 change waiting" else "$count changes waiting"

/** The banner: the reason's sentence, then "3 changes are waiting." (nothing when none wait). */
internal fun signedOutBannerText(reason: String, pendingChanges: Int): String = when (pendingChanges) {
    0 -> reason
    1 -> "$reason 1 change is waiting."
    else -> "$reason $pendingChanges changes are waiting."
}

/** "Signed in to Hiki at home. 3 changes synced." */
internal fun signedInAgainText(serverName: String, pendingChanges: Int): String = when (pendingChanges) {
    0 -> "Signed in to $serverName."
    1 -> "Signed in to $serverName. 1 change synced."
    else -> "Signed in to $serverName. $pendingChanges changes synced."
}

/**
 * Creates a shared workspace named [name] with [access] on [accountKey]'s server and opens it ("New shared workspace…"
 * of the switcher, and Who has access's "Create a shared workspace"). [organizationId] is sent when known (M9.1: the
 * server's one organization; tolerated). Null when it worked, else what to say.
 */
internal suspend fun createSharedWorkspace(
    backend: io.hiki.app.accounts.AccountBackend,
    accountKey: String,
    name: String,
    access: NewWorkspaceAccess,
    organizationId: String? = backend.switcher.value.firstOrNull { it.server.accountKey == accountKey }?.shared?.organizationId,
): String? {
    val created = backend.createWorkspace(accountKey, name, organizationId, access.wire)
    return when {
        created is io.hiki.app.accounts.AccountCallResult.Done -> {
            backend.openWorkspace(accountKey, created.value.id)
            null
        }
        created is io.hiki.app.accounts.AccountCallResult.Refused && (created.reason == "cannotCreateWorkspaces" || created.error == "cannotCreateWorkspaces") ->
            "Only admins create workspaces on this server"
        else -> "Couldn't create the workspace. Try again"
    }
}
