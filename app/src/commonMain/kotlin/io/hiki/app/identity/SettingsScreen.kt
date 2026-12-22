package io.hiki.app.identity

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountCallResult
import io.hiki.app.accounts.AccountDetails
import io.hiki.app.accounts.AccountPage
import io.hiki.app.accounts.DeviceSummary
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.ServerKind
import io.hiki.app.accounts.ServerSummary
import io.hiki.app.accounts.SignedOutReason
import io.hiki.app.accounts.embeddedServerLabel
import io.hiki.app.accounts.initialsOf
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.settings.SettingIds
import io.hiki.app.settings.settingAnchor
import io.hiki.app.shell.formatAgo
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import io.hiki.app.ui.snackbar.HostStateSnackbars
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.launch
import kotlin.time.Clock

// Settings (ui-admin.md "Frame", ui-login.md §4 "Settings → Servers and accounts", ui-app-identity.md §3): a sidebar of
// grouped areas (the open workspace's General first) and a content pane; list first on narrow windows.

/** A settings area. */
sealed interface SettingsPage {
    data object WorkspaceGeneral : SettingsPage

    data object ServersAndAccounts : SettingsPage

    /** One account's server page ([ServerSummary.accountKey]; a server key names the server's first account). */
    data class Server(val accountKey: String) : SettingsPage

    data object About : SettingsPage
}

/** What Settings asks the app for (Add server, Sign in, Close). */
class SettingsActions(
    val onClose: () -> Unit,
    val onAddServer: () -> Unit,
    /** "Sign in" for a signed-out server (its browser sign-in; the card or the dialog). */
    val onSignIn: (serverKey: String) -> Unit,
)

// ---------------------------------------------------------------------------------------------------------------
// Servers and accounts.

/** The sync state text of a server row ("Synced just now", "Signed out · 3 changes waiting"). */
internal fun serverStateText(server: ServerSummary, currentStatus: IdentityStatus?, isCurrent: Boolean, pendingChanges: Int, nowEpochMillis: Long): String? = when {
    server.signedOut != null -> "Signed out" + if (isCurrent && pendingChanges > 0) " · ${changesWaiting(pendingChanges)}" else ""
    !isCurrent -> null
    else -> when (currentStatus) {
        is IdentityStatus.UpToDate -> "Synced " + (currentStatus.lastSyncedAt?.let { formatAgo(it.toEpochMilliseconds(), nowEpochMillis) } ?: "just now")
        is IdentityStatus.Syncing -> "Syncing"
        is IdentityStatus.Offline -> "Offline" + if (currentStatus.pendingChanges > 0) " · ${changesWaiting(currentStatus.pendingChanges)}" else ""
        is IdentityStatus.NeedsAttention -> "Sync stopped"
        is IdentityStatus.WorkspaceFull -> "Workspace full" + if (currentStatus.pendingChanges > 0) " · ${changesWaiting(currentStatus.pendingChanges)}" else ""
        is IdentityStatus.SignedOut -> "Signed out"
        IdentityStatus.LocalOnly, null -> null
    }
}

@Composable
internal fun ServersPage(backend: AccountBackend, onPageChange: (SettingsPage?) -> Unit, actions: SettingsActions, compact: Boolean) {
    val servers by backend.servers.collectAsState()
    val identity by backend.currentIdentity.collectAsState()
    val now = remember { Clock.System.now().toEpochMilliseconds() }
    PageTitle(
        title = "Servers and accounts",
        subtitle = "Where this device syncs. Each server has its own account.",
        compact = compact,
        action = {
            FilledTonalButton(onClick = actions.onAddServer, modifier = Modifier.testTag("settings-add-server")) {
                Icon(MaterialSymbols.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add server")
            }
        },
    )
    Spacer(Modifier.height(24.dp))
    val shown = servers.sortedBy { if (it.kind == ServerKind.Embedded) 1 else 0 }
    SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVERS_LIST)) {
        shown.forEachIndexed { index, server ->
            val isCurrent = server.accountKey == identity?.accountKey
            if (server.kind == ServerKind.Embedded) {
                ConnectedRow(
                    index = index, count = shown.size,
                    headline = embeddedServerLabel(servers),
                    supporting = "Pages saved on this computer, not synced",
                    leading = { RowIconCircle(IdentitySymbols.Computer) },
                    trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { onPageChange(SettingsPage.Server(server.accountKey)) },
                    modifier = Modifier.testTag("server-row-${server.accountKey}"),
                )
            } else {
                val parts = listOfNotNull(
                    server.host,
                    server.account?.let { "@${it.username}" },
                    serverStateText(server, identity?.status, isCurrent, 0, now),
                )
                ConnectedRow(
                    index = index, count = shown.size,
                    headline = server.displayName,
                    supporting = parts.joinToString(" · "),
                    leading = { ServerAvatar(initialsOf(server.displayName), ServerAvatarSize.Row) },
                    trailing = {
                        when {
                            server.signedOut != null -> Tag("Signed out", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                            server.account?.isServerAdmin == true -> Tag("Admin", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                        Spacer(Modifier.width(8.dp))
                        Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp))
                    },
                    onClick = { onPageChange(SettingsPage.Server(server.accountKey)) },
                    modifier = Modifier.testTag("server-row-${server.accountKey}"),
                )
            }
        }
    }
}

/** A tag (24 dp, 8 dp corners, 12 sp medium) in a tonal colour (ui-admin.md "Connected list"). */
@Composable
internal fun Tag(text: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.height(24.dp).clip(RoundedCornerShape(8.dp)).background(container).padding(horizontal = 8.dp),
    ) {
        Text(text, style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium).withThemeFontFamily(), color = content)
    }
}

/** The settings dialogs of a server. */
private sealed interface ServerDialog {
    data object SignOut : ServerDialog

    data object Remove : ServerDialog

    data class SignOutDevice(val device: DeviceSummary) : ServerDialog

    data object SignOutOthers : ServerDialog
}

/** One server (ui-login.md §4 "A server"): Account, Account & security, Your devices, Administration, On this device. */
@Composable
internal fun ServerPage(
    backend: AccountBackend,
    /** The account's key ([ServerSummary.accountKey]; a server key names the server's first account). */
    accountKey: String,
    onPageChange: (SettingsPage?) -> Unit,
    actions: SettingsActions,
    pendingChanges: () -> Int,
    compact: Boolean,
    /** False in Settings → Server, which draws its own title and the server's identity above. */
    showHeader: Boolean = true,
    /** False on Settings → Account, whose head is the account (ui-settings-split.md §2.2). */
    showAccountRow: Boolean = true,
    /** Settings → Account's Privacy and Server sections, after Your devices and before Administration. */
    afterDevices: (@Composable () -> Unit)? = null,
) {
    val servers by backend.servers.collectAsState()
    val identity by backend.currentIdentity.collectAsState()
    // With several accounts on one server each has its own page: every account call names this account, never the
    // server's first one.
    val server = servers.firstOrNull { it.accountKey == accountKey } ?: servers.firstOrNull { it.serverKey == accountKey }
    if (server == null) {
        LaunchedEffect(Unit) { onPageChange(SettingsPage.ServersAndAccounts) }
        return
    }
    val key = server.accountKey
    val scope = rememberCoroutineScope()
    val snackbars = LocalHikiSnackbars.current
    val uriHandler = LocalUriHandler.current
    val isCurrent = identity?.accountKey == key
    val pending = if (isCurrent) pendingChanges() else 0
    var dialog by remember { mutableStateOf<ServerDialog?>(null) }
    var account by remember(key) { mutableStateOf<AccountDetails?>(null) }
    var devices by remember(key) { mutableStateOf<List<DeviceSummary>?>(null) }
    var refreshKey by remember { mutableStateOf(0) }
    val signedOut = server.signedOut
    LaunchedEffect(key, signedOut, refreshKey) {
        if (server.kind != ServerKind.Hosted || signedOut != null) return@LaunchedEffect
        (backend.account(key) as? AccountCallResult.Done)?.let { account = it.value }
        (backend.devices(key) as? AccountCallResult.Done)?.let { devices = it.value }
    }
    val breadcrumb: @Composable () -> Unit = {
        TextButton(onClick = { onPageChange(SettingsPage.ServersAndAccounts) }, modifier = Modifier.padding(start = 4.dp)) {
            Text("Servers and accounts")
            Spacer(Modifier.width(4.dp))
            Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }

    if (server.kind == ServerKind.Embedded || server.kind == ServerKind.Local) {
        if (showHeader) {
            PageTitle(
                title = if (server.kind == ServerKind.Embedded) embeddedServerLabel(servers) else server.displayName,
                subtitle = if (server.kind == ServerKind.Embedded) "Built-in server at ${server.origin.substringAfter("://")}" else "${server.host} · local mode, no accounts",
                compact = compact,
                breadcrumb = breadcrumb,
            )
            Spacer(Modifier.height(24.dp))
        }
        SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVER_DEVICE_ACTIONS)) {
            ConnectedRow(
                index = 0, count = 2,
                headline = "Connect to a server",
                supporting = "Sync and share. These pages stay here.",
                leading = { RowIconCircle(MaterialSymbols.Dns) },
                trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = actions.onAddServer,
            )
            ConnectedRow(
                index = 1, count = 2,
                headline = "Move these pages to a server",
                supporting = "Copy this workspace into your personal workspace on a server.",
                leading = { RowIconCircle(MaterialSymbols.DriveFileMove) },
                trailing = { Tag("Later", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer) },
            )
        }
        return
    }

    val accountSummary = account?.account ?: server.account
    val state = serverStateText(server, identity?.status, isCurrent, pending, Clock.System.now().toEpochMilliseconds())
    if (showHeader) {
        PageTitle(title = server.displayName, subtitle = listOfNotNull(server.host, state).joinToString(" · "), compact = compact, breadcrumb = breadcrumb)
        Spacer(Modifier.height(24.dp))
    }
    if (signedOut != null) {
        IdentityBanner(
            text = signedOut.reason.text(signedOut.endedByDevice) + " You can keep editing" + if (pending > 0) "; ${changesWaiting(pending).replace("waiting", "wait here")}." else ".",
            tone = BannerTone.Error,
            icon = IdentitySymbols.SyncProblem,
            actions = { if (signedOut.canSignIn) TextButton(onClick = { actions.onSignIn(key) }) { Text("Sign in") } },
            modifier = Modifier.testTag("server-signed-out-banner"),
        )
        Spacer(Modifier.height(24.dp))
    }
    if (accountSummary != null && showAccountRow) {
        GroupHeader("Account")
        SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVER_ACCOUNT)) {
            ConnectedRow(
                index = 0, count = 1,
                headline = accountSummary.displayName.ifBlank { accountSummary.username },
                supporting = "@${accountSummary.username}" + if (signedOut != null) " · signed out" else "",
                leading = { UserAvatar(initialsOf(accountSummary.displayName.ifBlank { accountSummary.username })) },
                trailing = when {
                    accountSummary.isServerAdmin && signedOut == null -> {
                        { Tag("Server admin", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer) }
                    }
                    // guest-accounts.md Q1: "Guest", the same tag as everywhere a guest is shown.
                    accountSummary.isGuestAccount -> {
                        { Tag("Guest", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer) }
                    }
                    else -> null
                },
            )
        }
        Spacer(Modifier.height(24.dp))
    }
    if (signedOut == null) {
        io.hiki.app.settings.SectionHeader("Account & security", io.hiki.app.settings.SectionNote.Browser)
        val details = account
        val now = Clock.System.now().toEpochMilliseconds()
        val currentYear = civilDate(now).first
        // guest-accounts.md ★Q9: a guest account may delete itself (in the browser: Confirm it's you first).
        val guestAccount = accountSummary?.isGuestAccount == true
        val rows = if (guestAccount) 4 else 3
        SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVER_SECURITY)) {
            BrowserRow(0, rows, "Password", details?.passwordChangedAt?.let { "Changed ${dayAndMonth(it, currentYear)}" } ?: "Change your password", IdentitySymbols.Password) {
                backend.browserPageUrl(key, AccountPage.Password)?.let(uriHandler::openUri)
            }
            BrowserRow(
                1, rows, "Two-step verification",
                if (details?.twoFactor == true) "Authenticator app" else "Off",
                IdentitySymbols.PhonelinkLock,
                tag = details?.let { if (it.twoFactor) "On" else "Off" },
            ) { backend.browserPageUrl(key, AccountPage.TwoStep)?.let(uriHandler::openUri) }
            BrowserRow(2, rows, "Recovery codes", details?.let { "${it.recoveryCodesLeft} of 10 left" } ?: "Recovery codes", IdentitySymbols.Key) {
                backend.browserPageUrl(key, AccountPage.RecoveryCodes)?.let(uriHandler::openUri)
            }
            if (guestAccount) {
                BrowserRow(3, rows, "Delete account", "Your comments stay under your name, marked deleted", io.hiki.app.icons.FontSymbols.Delete) {
                    backend.browserPageUrl(key, AccountPage.DeleteAccount)?.let(uriHandler::openUri)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        val shownDevices = devices
        if (shownDevices != null && shownDevices.isNotEmpty()) {
            GroupHeader("Your devices")
            val now2 = Clock.System.now().toEpochMilliseconds()
            SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVER_DEVICES)) {
                shownDevices.forEachIndexed { index, device ->
                    ConnectedRow(
                        index = index, count = shownDevices.size,
                        headline = device.name,
                        supporting = device.kind + " · " + if (device.isThisDevice) "active now" else formatAgo(device.lastSeenAt, now2),
                        leading = {
                            RowIconCircle(
                                when (device.kind) {
                                    "Browser" -> IdentitySymbols.Public
                                    else -> IdentitySymbols.Computer
                                },
                            )
                        },
                        trailing = {
                            if (device.isThisDevice) {
                                Tag("This device", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                            } else {
                                TextButton(onClick = { dialog = ServerDialog.SignOutDevice(device) }) { Text("Sign out") }
                            }
                        },
                        modifier = Modifier.testTag("device-${device.sessionId}"),
                    )
                }
            }
            if (shownDevices.any { !it.isThisDevice }) {
                TextButton(onClick = { dialog = ServerDialog.SignOutOthers }, modifier = Modifier.padding(start = 4.dp, top = 8.dp)) { Text("Sign out of all other devices") }
            }
            Spacer(Modifier.height(24.dp))
        }
        afterDevices?.invoke()
        // Administration (ui-settings.md "This server"): one link to the server's admin area (M9.1: one server is one
        // organization, whose admin scope merged into it). Server admins get the server's panel; an Owner or Admin of
        // the organization who isn't a server admin gets the organization's admin page the server names. Deviation
        // from ui-settings.md (a chevron to in-app screens): it opens in the browser.
        val serverAdminUrl = backend.browserPageUrl(key, AccountPage.Administration)
        val switcherSections by backend.switcher.collectAsState()
        val organizationAdminUrl = if (serverAdminUrl != null) {
            null
        } else {
            switcherSections.firstOrNull { it.server.accountKey == key }?.shared
                ?.takeIf { it.administers }?.organizationId
                ?.let { organizationId -> backend.organizationAdminUrl(key, organizationId) }
        }
        if (serverAdminUrl != null || organizationAdminUrl != null) {
            GroupHeader("Administration")
            SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVER_ADMIN)) {
                if (serverAdminUrl != null) {
                    BrowserRow(0, 1, "Server administration", "Users, invites, backups and logs", IdentitySymbols.AdminPanelSettings) { uriHandler.openUri(serverAdminUrl) }
                } else if (organizationAdminUrl != null) {
                    BrowserRow(0, 1, "Administration", "Members, groups, workspaces and settings", IdentitySymbols.AdminPanelSettings) { uriHandler.openUri(organizationAdminUrl) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    // Signed out: no devices or administration, but the account's Privacy and Server still show.
    if (signedOut != null) afterDevices?.invoke()
    GroupHeader("On this device")
    SegmentedGroup(Modifier.settingAnchor(SettingIds.SERVER_DEVICE_ACTIONS)) {
        if (signedOut == null) {
            ConnectedRow(
                index = 0, count = 2,
                headline = "Sign out",
                supporting = "Your pages stay; changes sync after you sign in again",
                leading = { RowIconCircle(IdentitySymbols.Logout) },
                trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = { dialog = ServerDialog.SignOut },
                modifier = Modifier.testTag("settings-sign-out"),
            )
        } else {
            ConnectedRow(
                index = 0, count = 2,
                headline = "Sign in",
                supporting = "Your pages and waiting changes stay",
                leading = { RowIconCircle(IdentitySymbols.Login) },
                trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = if (signedOut.canSignIn) ({ actions.onSignIn(key) }) else null,
            )
        }
        ConnectedRow(
            index = 1, count = 2,
            headline = "Remove from this device",
            supporting = "Pages on the server stay",
            leading = { RowIconCircle(MaterialSymbols.Delete) },
            trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
            onClick = { dialog = ServerDialog.Remove },
            modifier = Modifier.testTag("settings-remove-server"),
        )
    }

    when (val shown = dialog) {
        null -> Unit
        ServerDialog.SignOut -> SignOutDialog(
            serverName = server.displayName,
            pendingChanges = pending,
            onConfirm = { remove ->
                dialog = null
                scope.launch {
                    // Another signed-in account opens; only when none is left does the sign-in card show (ui-settings.md §7.4).
                    if (signOutAndMoveOn(backend, key, remove) != null) snackbars?.show("Signed out of ${server.displayName}", actionLabel = null)
                }
            },
            onDismiss = { dialog = null },
        )
        ServerDialog.Remove -> RemoveServerDialog(
            serverName = server.displayName,
            workspaceCount = server.workspaceCount,
            pendingChanges = pending,
            onConfirm = {
                dialog = null
                scope.launch {
                    backend.removeServer(server.serverKey)
                    onPageChange(SettingsPage.ServersAndAccounts)
                }
            },
            onDismiss = { dialog = null },
        )
        is ServerDialog.SignOutDevice -> ConfirmDialog(
            title = "Sign out ${shown.device.name}?",
            text = "It needs to sign in again to sync. Changes waiting on it stay there until then.",
            confirm = "Sign out",
            onConfirm = {
                dialog = null
                scope.launch {
                    when (backend.signOutDevice(key, shown.device.sessionId)) {
                        is AccountCallResult.Done -> snackbars?.show("${shown.device.name} was signed out", actionLabel = null)
                        else -> snackbars?.show("That device was already signed out", actionLabel = null)
                    }
                    refreshKey++
                }
            },
            onDismiss = { dialog = null },
        )
        ServerDialog.SignOutOthers -> ConfirmDialog(
            title = "Sign out of all other devices?",
            text = "Every other device and browser signed in to ${server.displayName} as you needs to sign in again.",
            confirm = "Sign out others",
            onConfirm = {
                dialog = null
                scope.launch {
                    val result = backend.signOutOtherDevices(key)
                    if (result is AccountCallResult.Done) snackbars?.show(if (result.value == 1) "1 device was signed out" else "${result.value} devices were signed out", actionLabel = null)
                    refreshKey++
                }
            },
            onDismiss = { dialog = null },
        )
    }
}

/** A row that opens a page in the browser (trailing `open_in_new`). */
@Composable
private fun BrowserRow(index: Int, count: Int, headline: String, supporting: String, icon: ImageVector, tag: String? = null, onClick: () -> Unit) {
    ConnectedRow(
        index = index, count = count,
        headline = headline,
        supporting = supporting,
        leading = { RowIconCircle(icon) },
        trailing = {
            if (tag != null) {
                if (tag == "On") Tag(tag, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer) else Tag(tag, MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
            }
            Icon(DatabaseSymbols.OpenInNew, contentDescription = "Opens in your browser", modifier = Modifier.size(20.dp))
        },
        onClick = onClick,
    )
}

/** "Remove <name> from this device?" (destructive: errorContainer). */
@Composable
internal fun RemoveServerDialog(serverName: String, workspaceCount: Int, pendingChanges: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("remove-server-dialog"),
        title = { Text("Remove $serverName from this device?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    "This deletes $serverName's " + (if (workspaceCount == 1) "workspace" else "$workspaceCount workspaces") +
                        " from this device. They stay on the server, and you can add the server again.",
                )
                if (pendingChanges > 0) {
                    IdentityBanner(
                        if (pendingChanges == 1) "1 change hasn't synced and will be lost." else "$pendingChanges changes haven't synced and will be lost.",
                        BannerTone.Error,
                        icon = PropertySymbols.Warning,
                    )
                }
            }
        },
        confirmButton = {
            FilledTonalButton(
                onClick = onConfirm,
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer),
            ) { Text("Remove") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { FilledTonalButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun AboutPage(compact: Boolean) {
    PageTitle(title = "About Hiki", subtitle = "Your notes, on your devices and your server.", compact = compact)
}

/** True for a deliberate sign-out (the sign-in card), false for a session that ended elsewhere (the banner). */
internal fun isDeliberateSignOut(reason: SignedOutReason): Boolean = reason == SignedOutReason.SignedOutHere
