package io.hiki.app.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountCallResult
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.MemberRole
import io.hiki.app.accounts.ServerInfo
import io.hiki.app.accounts.ServerKind
import io.hiki.app.accounts.ServerMode
import io.hiki.app.accounts.WorkspaceMember
import io.hiki.app.accounts.WorkspaceMembers
import io.hiki.app.accounts.initialsOf
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.identity.ConnectedRow
import io.hiki.app.identity.GroupError
import io.hiki.app.identity.GroupHeader
import io.hiki.app.identity.GroupNote
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.PageTitle
import io.hiki.app.identity.SegmentedGroup
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.identity.ServerAvatar
import io.hiki.app.identity.ServerAvatarSize
import io.hiki.app.identity.ServerPage
import io.hiki.app.identity.SettingsActions
import io.hiki.app.identity.SettingsPage
import io.hiki.app.identity.Tag
import io.hiki.app.identity.UserAvatar
import io.hiki.app.identity.civilDate
import io.hiki.app.identity.dayAndMonth
import io.hiki.app.identity.decodeImage
import io.hiki.app.identity.serverStateText
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** The identity pages' navigation ([SettingsPage]) as Settings destinations. */
internal fun SettingsPage?.toDestination(): SettingsDestination = when (this) {
    SettingsPage.WorkspaceGeneral -> SettingsDestination.WorkspaceGeneral
    is SettingsPage.Server -> SettingsDestination.ServerDetail(accountKey)
    SettingsPage.About -> SettingsDestination.About
    SettingsPage.ServersAndAccounts, null -> SettingsDestination.ServersAndAccounts
}

// ---------------------------------------------------------------------------------------------------------------
// This server (ui-settings.md §2.2): the account the current workspace belongs to; the same page as Servers and
// accounts → that server, only the breadcrumb differs.

/** The mode tag of the identity row: Hosted, or Local (also the in-process server). */
internal fun modeTag(mode: ServerMode?, kind: ServerKind): String = when (mode) {
    ServerMode.Hosted -> "Hosted"
    ServerMode.Local, ServerMode.Embedded -> "Local"
    null -> if (kind == ServerKind.Embedded || kind == ServerKind.Local) "Local" else "Hosted"
}

/**
 * Settings → **Account** (ui-settings-split.md §2.2), also Servers and accounts → an account ([breadcrumb]). With an
 * account: the head is the account (64 dp avatar, name, "@jan · Ontic cloud", tags), then Account & security, Your
 * devices, Privacy (the open account's "Show others when I'm on a page", [editor]), Server, Administration, On this
 * device. Without one (local mode, a server without accounts): the server's name as the title, Server, then the
 * server page as before.
 */
@Composable
internal fun ServerSettingsPage(
    backend: AccountBackend,
    /** The account's key ([io.hiki.app.accounts.ServerSummary.accountKey]; a server key names its first account). */
    accountKey: String,
    actions: SettingsActions,
    pendingChanges: () -> Int,
    compact: Boolean,
    breadcrumb: Boolean,
    onNavigate: (SettingsDestination) -> Unit,
    /** The open account's editing preferences (Privacy); null leaves Privacy out. */
    editor: EditorPreferences? = null,
) {
    val servers by backend.servers.collectAsState()
    val identity by backend.currentIdentity.collectAsState()
    val switcher by backend.switcher.collectAsState()
    val server = servers.firstOrNull { it.accountKey == accountKey } ?: servers.firstOrNull { it.serverKey == accountKey }
    if (server == null) {
        LaunchedEffect(Unit) { onNavigate(SettingsDestination.ServersAndAccounts) }
        return
    }
    val key = server.accountKey
    var info by remember(key) { mutableStateOf<ServerInfo?>(null) }
    var loaded by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key) {
        info = backend.serverInfo(key)
        loaded = true
    }
    val image = remember(info?.iconPng) { info?.iconPng?.let(::decodeImage) }
    val embedded = server.kind == ServerKind.Embedded
    val name = if (embedded) io.hiki.app.accounts.embeddedServerLabel(servers) else info?.name ?: server.displayName
    val version = info?.version
    val host = if (embedded) "Built-in server · ${server.origin.substringAfter("://")}" else server.host
    val breadcrumbButton: (@Composable () -> Unit)? = if (breadcrumb) {
        {
            TextButton(onClick = { onNavigate(SettingsDestination.ServersAndAccounts) }, modifier = Modifier.padding(start = 4.dp).testTag("settings-breadcrumb")) {
                Text("Servers and accounts")
                Spacer(Modifier.width(4.dp))
                Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    } else {
        null
    }
    val account = server.account?.takeIf { server.kind == ServerKind.Hosted || server.kind == ServerKind.Web }
    val isCurrent = identity?.accountKey == key
    if (account != null) {
        val displayName = account.displayName.ifBlank { account.username }
        val organization = switcher.firstOrNull { it.server.accountKey == key }?.shared
        val tags = buildList {
            if (account.isServerAdmin && server.signedOut == null) add("Server admin")
            when (organization?.myRole) {
                "owner" -> add("Owner of ${organization.organizationName}")
                "admin" -> add("Admin of ${organization.organizationName}")
            }
        }
        AccountHead(displayName, "@${account.username} · ${server.displayName}" + if (server.signedOut != null) " · signed out" else "", tags, compact, breadcrumbButton)
    } else {
        PageTitle(title = name, subtitle = listOfNotNull(host, version?.let { "Hiki $it" }).joinToString(" · "), compact = compact, breadcrumb = breadcrumbButton)
    }
    Spacer(Modifier.height(24.dp))
    val serverSection: @Composable () -> Unit = {
        ServerSection(server, name, image, info, loaded, version, isCurrent, identity?.status, pendingChanges)
        Spacer(Modifier.height(24.dp))
    }
    if (account == null) serverSection()
    ServerPage(
        backend = backend,
        accountKey = key,
        onPageChange = { page -> onNavigate(page.toDestination()) },
        actions = actions,
        pendingChanges = pendingChanges,
        compact = compact,
        showHeader = false,
        showAccountRow = account == null,
        afterDevices = if (account != null) {
            {
                if (editor != null && isCurrent) {
                    PrivacySection(editor)
                    Spacer(Modifier.height(24.dp))
                }
                serverSection()
            }
        } else {
            null
        },
    )
}

/** The account page's head (§2.2): the 64 dp avatar, the name as the page title, "@jan · Ontic cloud", the tags. */
@Composable
private fun AccountHead(displayName: String, line: String, tags: List<String>, compact: Boolean, breadcrumb: (@Composable () -> Unit)?) {
    Column(Modifier.fillMaxWidth().testTag("settings-account-head")) {
        breadcrumb?.invoke()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            UserAvatar(
                initialsOf(displayName),
                size = 64.dp,
                initialsStyle = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(start = 16.dp).testTag("settings-account-avatar"),
            )
            Column(Modifier.weight(1f)) {
                PageTitle(title = displayName, subtitle = line, compact = compact)
            }
        }
        if (tags.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 96.dp).testTag("settings-account-tags")) {
                tags.forEach { tag -> Tag(tag, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer) }
            }
        }
    }
}

/** Account → **Privacy** (ui-settings-split.md #17, moved from Editing): follows the account. */
@Composable
private fun PrivacySection(editor: EditorPreferences) {
    val settings by editor.settings.collectAsState()
    SectionHeader("Privacy", SectionNote.Account)
    io.hiki.app.identity.SegmentedGroup {
        SwitchRow(
            SettingIds.SHOW_PRESENCE, 0, 1, "Show others when I'm on a page", settings.showPresence, editor::setShowPresence,
            testTag = "settings-show-presence", supporting = "People who can see the page see your initials. You still see theirs.",
        )
    }
}

/** Section **Server**: the identity row (48 dp avatar from `/health` `icon`, else initials; name; host; the mode tag), Version, Sync. */
@Composable
private fun ServerSection(
    server: io.hiki.app.accounts.ServerSummary,
    name: String,
    image: androidx.compose.ui.graphics.ImageBitmap?,
    info: ServerInfo?,
    loaded: Boolean,
    version: String?,
    isCurrent: Boolean,
    identityStatus: IdentityStatus?,
    pendingChanges: () -> Int,
) {
    GroupHeader("Server")
    val syncText = when {
        server.kind == ServerKind.Embedded -> "Pages stay on this computer"
        else -> serverStateText(server, identityStatus, isCurrent, if (isCurrent) pendingChanges() else 0, Clock.System.now().toEpochMilliseconds())
    }
    val rowCount = if (syncText != null) 3 else 2
    SegmentedGroup(Modifier.testTag("server-section")) {
        Box(Modifier.settingAnchor(SettingIds.SERVER_IDENTITY, io.hiki.app.identity.segmentShape(0, rowCount))) {
            ConnectedRow(
                index = 0, count = rowCount,
                headline = name,
                supporting = server.host,
                leading = { ServerAvatar(initialsOf(name), ServerAvatarSize.Identity, image, Modifier.testTag(if (image != null) "server-image" else "server-initials")) },
                trailing = { Tag(modeTag(info?.mode, server.kind), MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer) },
                modifier = Modifier.testTag("server-identity"),
            )
        }
        Box(Modifier.settingAnchor(SettingIds.SERVER_VERSION, io.hiki.app.identity.segmentShape(1, rowCount))) {
            ConnectedRow(
                index = 1, count = rowCount,
                headline = "Version",
                supporting = when {
                    version != null -> "Hiki $version"
                    !loaded -> "Checking…"
                    info?.reachable == false -> "Can't reach the server right now"
                    else -> "Unknown"
                },
                modifier = Modifier.testTag("server-version"),
            )
        }
        if (syncText != null) {
            Box(Modifier.settingAnchor(SettingIds.SERVER_SYNC, io.hiki.app.identity.segmentShape(2, rowCount))) {
                ConnectedRow(
                    index = 2, count = rowCount,
                    headline = "Sync",
                    supporting = syncText,
                    trailing = {
                        val status = if (isCurrent) identityStatus else null
                        val icon = when {
                            server.signedOut != null || status is IdentityStatus.NeedsAttention || status is IdentityStatus.SignedOut -> IdentitySymbols.SyncProblem
                            status is IdentityStatus.Offline || status is IdentityStatus.WorkspaceFull -> IdentitySymbols.CloudOff
                            else -> IdentitySymbols.CloudDone
                        }
                        val errorTone = icon == IdentitySymbols.SyncProblem || status is IdentityStatus.WorkspaceFull
                        Icon(icon, contentDescription = null, tint = if (errorTone) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    },
                    modifier = Modifier.testTag("server-sync"),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Workspace → Members (ui-settings.md §2.6; M8.4b members API).

private sealed interface MembersDialog {
    data object Add : MembersDialog

    data class Remove(val member: WorkspaceMember) : MembersDialog
}

/** The text for a refused or failed members call. */
internal fun membersFailureText(result: AccountCallResult<*>, serverName: String, username: String? = null): String = when (result) {
    is AccountCallResult.Refused -> when (result.error) {
        "notFound" -> if (username != null) "No account @${username.trim().removePrefix("@")} on $serverName" else "That member is no longer here"
        "notPossible" -> "The owner's role can't change"
        "readOnly" -> when (result.reason) {
            // Organization workspaces (2026-11-17): outsiders join as guests, or as new members of the organization.
            "guestsNotAllowed" -> "This organization doesn't allow guests. Add them to the organization first"
            "needsOrgAdmin" -> "Only the organization's owners and admins can add people to it"
            else -> "Only workspace admins can change members"
        }
        "invalidRole" -> "That role isn't available yet"
        else -> "That didn't work. Try again"
    }
    is AccountCallResult.SignedOut -> "You're signed out of $serverName"
    else -> "Can't reach $serverName right now. Try again"
}

private fun article(role: MemberRole): String = if (role == MemberRole.Admin || role == MemberRole.Editor) "an" else "a"

/** "@mira.k · Editor since 3 October" (the role only for non-admins; "since" when the server knows). */
internal fun memberSupporting(member: WorkspaceMember, showRole: Boolean, nowEpochMillis: Long): String {
    val role = MemberRole.ofWire(member.role)?.label ?: member.role.replaceFirstChar { it.uppercase() }
    val since = member.addedAt?.let { " since " + dayAndMonth(it, civilDate(nowEpochMillis).first) }.orEmpty()
    return "@${member.username}" + when {
        member.isOwner -> ""
        member.viaOrganization != null -> " · Admin via ${member.viaOrganization}"
        showRole || since.isNotEmpty() -> " · $role$since"
        else -> ""
    } + if (member.isOrganizationGuest) " · Guest" else ""
}

@Composable
internal fun MembersPage(
    backend: AccountBackend,
    /** The open workspace's account ([io.hiki.app.accounts.CurrentIdentity.accountKey]). */
    accountKey: String,
    workspaceId: String,
    workspaceName: String,
    serverName: String,
    myUsername: String?,
    compact: Boolean,
) {
    val scope = rememberCoroutineScope()
    val snackbars = LocalHikiSnackbars.current
    var members by remember(workspaceId) { mutableStateOf<WorkspaceMembers?>(null) }
    var loadError by remember(workspaceId) { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<MembersDialog?>(null) }
    LaunchedEffect(accountKey, workspaceId) {
        when (val result = backend.members(accountKey, workspaceId)) {
            is AccountCallResult.Done -> members = result.value
            else -> loadError = membersFailureText(result, serverName)
        }
    }

    suspend fun changeRole(member: WorkspaceMember, role: MemberRole, offerUndo: Boolean) {
        when (val result = backend.changeMemberRole(accountKey, workspaceId, member.userId, role)) {
            is AccountCallResult.Done -> {
                members = result.value
                if (offerUndo) {
                    val previous = MemberRole.ofWire(member.role)
                    val name = member.name.ifBlank { member.username }
                    val undone = snackbars?.show("$name is now ${article(role)} ${role.label}", actionLabel = if (previous != null) "Undo" else null) == true
                    if (undone && previous != null) changeRole(member.copy(role = role.wire), previous, offerUndo = false)
                }
            }
            else -> snackbars?.show(membersFailureText(result, serverName), actionLabel = null)
        }
    }

    val shown = members
    val now = remember { Clock.System.now().toEpochMilliseconds() }
    val counts = shown?.let { list ->
        val memberText = if (list.members.size == 1) "1 member" else "${list.members.size} members"
        val guestText = when (list.guests.size) {
            0 -> ""
            1 -> ", 1 guest"
            else -> ", ${list.guests.size} guests"
        }
        " · $memberText$guestText"
    }.orEmpty()
    PageTitle(
        title = "Members",
        subtitle = workspaceName + counts,
        compact = compact,
        action = if (shown?.canAdminister == true) {
            {
                FilledTonalButton(onClick = { dialog = MembersDialog.Add }, modifier = Modifier.testTag("members-add").settingAnchor(SettingIds.MEMBERS_ADD)) {
                    Icon(MaterialSymbols.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Add people")
                }
            }
        } else {
            null
        },
    )
    Spacer(Modifier.height(24.dp))
    when {
        loadError != null -> GroupError(loadError!!)
        shown == null -> Text(
            "Loading members…",
            style = IdentityText.supporting(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp).testTag("members-loading"),
        )
        else -> {
            GroupHeader("Members")
            SegmentedGroup(Modifier.settingAnchor(SettingIds.MEMBERS_LIST)) {
                // The owner first, then "Admins via <organization>" (A30, M8.6), then the stored members by name.
                val sorted = shown.members.sortedWith(
                    compareByDescending<WorkspaceMember> { it.isOwner }.thenByDescending { it.viaOrganization != null }.thenBy { it.name.lowercase() },
                )
                sorted.forEachIndexed { index, member ->
                    val displayName = member.name.ifBlank { member.username }
                    val isMe = member.username == myUsername
                    ConnectedRow(
                        index = index, count = sorted.size,
                        headline = displayName,
                        supporting = memberSupporting(member, showRole = !shown.canAdminister, nowEpochMillis = now),
                        leading = { UserAvatar(initialsOf(displayName)) },
                        trailing = {
                            if (isMe) {
                                Tag("You", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                                Spacer(Modifier.width(8.dp))
                            }
                            when {
                                member.isOwner -> OwnerRole()
                                member.viaOrganization != null -> OrganizationAdminRole(member.viaOrganization)
                                shown.canAdminister -> RoleButton(
                                    member = member,
                                    workspaceName = workspaceName,
                                    onRole = { role -> scope.launch { changeRole(member, role, offerUndo = true) } },
                                    onRemove = { dialog = MembersDialog.Remove(member) },
                                )
                                else -> Text(MemberRole.ofWire(member.role)?.label ?: member.role, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        },
                        modifier = Modifier.testTag("member-${member.username}"),
                    )
                }
            }
            if (shown.members.size == 1 && shown.guests.isEmpty()) {
                GroupNote("Only you. Add people to share the whole workspace; share single pages from their Share button.", Modifier.testTag("members-only-you"))
            }
            if (shown.canAdminister && shown.guests.isNotEmpty()) {
                Spacer(Modifier.height(24.dp))
                GroupHeader("Guests")
                SegmentedGroup(Modifier.testTag("members-guests")) {
                    shown.guests.forEachIndexed { index, guest ->
                        val displayName = guest.name.ifBlank { guest.username }
                        ConnectedRow(
                            index = index, count = shown.guests.size,
                            headline = displayName,
                            supporting = (if (guest.pagesVisible == 1) "1 page" else "${guest.pagesVisible} pages") +
                                if (guest.pagesEditable > 0) ", ${guest.pagesEditable} editable" else "",
                            leading = { UserAvatar(initialsOf(displayName)) },
                        )
                    }
                }
            }
        }
    }

    when (val open = dialog) {
        null -> Unit
        MembersDialog.Add -> AddPeopleDialog(
            organizationName = shown?.organizationName,
            onAdd = { username, role, showError ->
                scope.launch {
                    when (val result = backend.addMember(accountKey, workspaceId, username, role)) {
                        is AccountCallResult.Done -> {
                            members = result.value
                            dialog = null
                            val handle = username.trim().removePrefix("@")
                            val added = result.value.members.firstOrNull { it.username == handle }
                            snackbars?.show(
                                when {
                                    added?.isOrganizationGuest == true -> "@$handle was added as a guest (${role.label})"
                                    else -> "@$handle was added as ${article(role)} ${role.label}"
                                },
                                actionLabel = null,
                            )
                        }
                        else -> showError(membersFailureText(result, serverName, username))
                    }
                }
            },
            onDismiss = { dialog = null },
        )
        is MembersDialog.Remove -> {
            val colors = MaterialTheme.colorScheme
            val name = open.member.name.ifBlank { open.member.username }
            AlertDialog(
                onDismissRequest = { dialog = null },
                modifier = Modifier.testTag("remove-member-dialog"),
                title = { Text("Remove $name from $workspaceName?") },
                text = { Text("$name loses access to its pages, except pages shared with them directly. You can add them again.") },
                confirmButton = {
                    FilledTonalButton(
                        onClick = {
                            dialog = null
                            scope.launch {
                                when (val result = backend.removeMember(accountKey, workspaceId, open.member.userId)) {
                                    is AccountCallResult.Done -> {
                                        members = result.value
                                        snackbars?.show("$name was removed", actionLabel = null)
                                    }
                                    else -> snackbars?.show(membersFailureText(result, serverName), actionLabel = null)
                                }
                            }
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer),
                        modifier = Modifier.testTag("confirm-remove-member"),
                    ) { Text("Remove") }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
            )
        }
    }
}

/** The owner's role: a disabled role button with a tooltip (their role is implicit and can't change). */
@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private fun OwnerRole() {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text("The owner is always an admin") } },
        state = rememberTooltipState(),
    ) {
        TextButton(onClick = {}, enabled = false, modifier = Modifier.testTag("member-owner-role")) { Text("Owner") }
    }
}

/**
 * "Admin via <organization>" (ui-settings.md §2.6, M8.6): an organization Owner or Admin is an implicit Admin of every
 * organization workspace; the role shows as a disabled button with the reason as a tooltip (changed in the
 * organization's administration, not here).
 */
@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private fun OrganizationAdminRole(organizationName: String) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text("Owners and admins of $organizationName are always admins") } },
        state = rememberTooltipState(),
    ) {
        TextButton(onClick = {}, enabled = false, modifier = Modifier.testTag("member-org-admin-role")) { Text("Admin via $organizationName") }
    }
}

/** The role button (role + `arrow_drop_down`): a vibrant menu with each role and its description, then Remove. */
@Composable
private fun RoleButton(member: WorkspaceMember, workspaceName: String, onRole: (MemberRole) -> Unit, onRemove: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = MemberRole.ofWire(member.role)
    Box {
        TextButton(onClick = { open = true }, modifier = Modifier.testTag("member-role-${member.username}")) {
            Text(current?.label ?: member.role)
            Icon(PropertySymbols.ArrowDropDown, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        HikiMenu(expanded = open, onDismissRequest = { open = false }) {
            group {
                for (role in MemberRole.entries) {
                    item(
                        text = role.label,
                        supportingText = role.description,
                        selected = role == current,
                        onClick = {
                            open = false
                            if (role != current) onRole(role)
                        },
                        modifier = Modifier.testTag("role-${role.wire}"),
                    )
                }
            }
            group {
                item(
                    text = "Remove from $workspaceName",
                    danger = true,
                    leadingIcon = { Icon(MaterialSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        open = false
                        onRemove()
                    },
                    modifier = Modifier.testTag("remove-member"),
                )
            }
        }
    }
}

/** "Add people": an exact username (no directory search, A26) and a role; errors inside the segment. */
@Composable
private fun AddPeopleDialog(
    /** The owning organization of an organization workspace; null for a personal one. */
    organizationName: String? = null,
    onAdd: (username: String, role: MemberRole, showError: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var username by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(MemberRole.Editor) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun submit() {
        if (username.isBlank() || busy) return
        busy = true
        onAdd(username, role) { message ->
            busy = false
            error = message
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("add-people-dialog"),
        title = { Text("Add people") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SegmentedTextField(
                    value = username,
                    onValueChange = {
                        username = it
                        error = null
                    },
                    label = "Username",
                    index = 0, count = 1,
                    placeholder = "@username",
                    error = error,
                    onSubmit = ::submit,
                    modifier = Modifier.testTag("add-people-username"),
                )
                ChoiceRow(SettingIds.MEMBERS_ADD, 0, 1, "Role", MemberRole.entries, role, { it.label }, { role = it }, testTag = "add-people-role")
                if (organizationName != null) {
                    // The user's decision of 2026-11-17: someone outside the organization joins this workspace as its
                    // guest. One server is one organization (accounts.md 14), so "Also add to <organization> as a member"
                    // is gone (2026-12-01): Owners and Admins use the organization's People page (Make member for a guest
                    // account, Add people for anyone else).
                    Text(
                        "People outside $organizationName join this workspace as guests: they see its name, not its other workspaces or people. " +
                            "Owners and Admins can make them members on $organizationName’s People page.",
                        style = IdentityText.supporting(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("add-people-guest-note"),
                    )
                }
            }
        },

        confirmButton = { FilledTonalButton(onClick = ::submit, enabled = username.isNotBlank() && !busy, modifier = Modifier.testTag("confirm-add-people")) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
