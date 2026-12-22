package io.hiki.app.identity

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.FontSymbols
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareNote
import io.hiki.app.sharing.ShareTag
import io.hiki.app.sharing.TagTone
import io.hiki.app.theme.appTitle
import kotlinx.coroutines.launch

/** Whether a guest account has never had anything shared, or had it all unshared (guest-accounts.md §4). */
internal enum class GuestLandingState { NothingYet, NothingAnyMore }

/** What the "No access yet" page shows about the account. */
internal data class GuestLandingModel(
    val displayName: String,
    val username: String,
    /** The server's name ("You're a guest on Ontic"). */
    val serverName: String,
    val host: String,
    /** Who invited the account ("Invited you"), or null when the server doesn't say. */
    val invitedBy: String?,
    val state: GuestLandingState = GuestLandingState.NothingYet,
)

/** Under this width the page is the phone layout: the pane alone, the sidebar as a modal drawer. */
private val PHONE_WIDTH = 600.dp

/**
 * **"No access yet"** (guest-accounts.md §4, ★Q4 A, approved as mocked 2026-11-30): what a guest account with no
 * workspace sees in the app instead of a page. The sidebar has the account (name, Guest tag, host), Inbox, an empty
 * "Shared with me" and Settings; no New page, Templates, workspace switcher entries or workspace creation. The pane
 * says nothing is shared yet (or [GuestLandingState.NothingAnyMore] once every share was removed), offers the username
 * to copy (people add guests by exact username) and names who invited them. Phone: the pane alone, the sidebar as the
 * drawer. When a share arrives the caller opens its workspace instead ([AccountsRoot]).
 */
@Composable
internal fun GuestLanding(
    model: GuestLandingModel,
    onOpenSettings: () -> Unit,
    onOpenInbox: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** The Inbox while it is open, in the pane instead of the empty state ([phone]: the whole screen). */
    inbox: (@Composable (phone: Boolean) -> Unit)? = null,
) {
    val snackbars = remember { SnackbarHostState() }
    BoxWithConstraints(modifier.fillMaxSize().testTag(GuestLandingTags.ROOT)) {
        val phone = maxWidth < PHONE_WIDTH
        if (phone && inbox != null) {
            inbox(true)
        } else if (phone) {
            val drawer = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()
            ModalNavigationDrawer(
                drawerState = drawer,
                drawerContent = {
                    ModalDrawerSheet {
                        GuestSidebar(model, onOpenSettings = { scope.launch { drawer.close() }; onOpenSettings() }, onOpenInbox = onOpenInbox?.let { open -> { scope.launch { drawer.close() }; open() } })
                    }
                },
            ) {
                Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp)) {
                            IconButton(onClick = { scope.launch { drawer.open() } }, modifier = Modifier.testTag(GuestLandingTags.MENU)) {
                                Icon(FontSymbols.Menu, contentDescription = "Menu")
                            }
                        }
                        GuestEmptyState(model, snackbars, phone = true, modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxSize().clip(RoundedCornerShape(0.dp))) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.width(280.dp).fillMaxHeight()) {
                    GuestSidebar(model, onOpenSettings, onOpenInbox)
                }
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.weight(1f).fillMaxHeight()) {
                    io.hiki.app.shell.GuestContentPane {
                        if (inbox != null) inbox(false) else GuestEmptyState(model, snackbars, phone = false, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
        SnackbarHost(snackbars, modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp))
    }
}

/** The guest's sidebar: the account, Inbox, an empty Shared with me, Settings at the bottom. */
@Composable
private fun GuestSidebar(model: GuestLandingModel, onOpenSettings: () -> Unit, onOpenInbox: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxHeight().padding(12.dp).testTag(GuestLandingTags.SIDEBAR)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp)) {
            PersonAvatar(model.displayName, size = 40.dp)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(model.displayName, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    ShareTag("Guest", TagTone.Tertiary)
                }
                Text(model.host, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        Spacer(Modifier.height(8.dp))
        if (onOpenInbox != null) {
            NavigationDrawerItem(
                label = { Text("Inbox", style = MaterialTheme.typography.labelLarge) },
                icon = { Icon(FontSymbols.Inbox, contentDescription = null) },
                selected = false,
                onClick = onOpenInbox,
                colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = colors.surfaceContainer),
                modifier = Modifier.testTag(GuestLandingTags.INBOX),
            )
        }
        Text(
            "Shared with me", style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        )
        Text("Nothing yet", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 16.dp).testTag(GuestLandingTags.SHARED_EMPTY))
        Spacer(Modifier.weight(1f))
        NavigationDrawerItem(
            label = { Text("Settings", style = MaterialTheme.typography.labelLarge) },
            icon = { Icon(FontSymbols.Settings, contentDescription = null) },
            selected = false,
            onClick = onOpenSettings,
            colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = colors.surfaceContainer),
            modifier = Modifier.testTag(GuestLandingTags.SETTINGS),
        )
    }
}

/** The pane: the icon tile, the title, the lede, then the username to copy and who invited them. */
@Composable
private fun GuestEmptyState(model: GuestLandingModel, snackbars: SnackbarHostState, phone: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val removed = model.state == GuestLandingState.NothingAnyMore
    Box(modifier.verticalScroll(rememberScrollState()), contentAlignment = if (phone) Alignment.TopStart else Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp).padding(horizontal = if (phone) 8.dp else 24.dp, vertical = if (phone) 8.dp else 40.dp)) {
            Surface(color = colors.secondaryContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.padding(start = 16.dp, bottom = 24.dp).size(64.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(if (removed) FontSymbols.FolderOff else FontSymbols.HourglassEmpty, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(24.dp))
                }
            }
            Text(
                if (removed) "Nothing is shared with you any more" else "Nothing shared with you yet",
                style = MaterialTheme.typography.appTitle, color = colors.onSurface,
                modifier = Modifier.padding(horizontal = 16.dp).testTag(GuestLandingTags.TITLE),
            )
            Text(
                if (removed) "The pages shared with you were unshared. If you still need them, ask the person who shared them."
                else "You’re a guest on ${model.serverName}. When someone shares a page or a workspace with you, it appears here and in your inbox.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            )
            ConnectedList {
                val count = if (model.invitedBy != null) 2 else 1
                ShareListRow(
                    index = 0, count = count,
                    headline = "@${model.username}",
                    supporting = AnnotatedString("Your username"),
                    trailing = {
                        FilledTonalButton(
                            onClick = {
                                scope.launch {
                                    val copied = runCatching { writeClipboardText(clipboard, "@${model.username}") }.isSuccess
                                    snackbars.showSnackbar(if (copied) "Username copied" else "Couldn’t copy. Select it instead.")
                                }
                            },
                            modifier = Modifier.testTag(GuestLandingTags.COPY),
                        ) {
                            Icon(FontSymbols.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Copy")
                        }
                    },
                    modifier = Modifier.testTag(GuestLandingTags.USERNAME),
                )
                if (model.invitedBy != null) {
                    ShareListRow(
                        index = 1, count = count,
                        headline = model.invitedBy,
                        supporting = AnnotatedString("Invited you"),
                        leading = { PersonAvatar(model.invitedBy) },
                        modifier = Modifier.testTag(GuestLandingTags.INVITER),
                    )
                }
            }
            ShareNote(AnnotatedString("People add guests by exact username. Tell it to whoever wants to share with you."), FontSymbols.Info)
        }
    }
}

/** How often "No access yet" asks for the guest's workspaces (no workspace open: no socket to nudge it). */
internal const val GUEST_REFRESH_MILLIS: Long = 30_000

/**
 * "No access yet" for [account] with its Inbox ([AccountBackend.inbox]): an item opens its workspace (the page itself
 * opens once the workspace has synced), a new sign-in opens Settings ([onOpenSessions]).
 */
@Composable
internal fun GuestLandingHost(
    backend: io.hiki.app.accounts.AccountBackend,
    account: io.hiki.app.accounts.ServerSummary,
    state: GuestLandingState,
    onOpenSettings: () -> Unit,
    onOpenSessions: () -> Unit,
) {
    val user = account.account ?: return
    val scope = rememberCoroutineScope()
    val repository = remember(backend, account.accountKey) { backend.inbox(account.accountKey) }
    val controller = remember(repository) {
        repository?.let {
            io.hiki.app.inbox.InboxController(
                it, scope,
                object : io.hiki.app.inbox.InboxNavigator {
                    override fun openPage(workspaceId: String, pageId: String, target: io.hiki.core.notifications.NotificationTarget?) {
                        scope.launch { backend.openWorkspace(account.accountKey, workspaceId) }
                    }

                    override fun openSessions() = onOpenSessions()

                    override fun joinWorkspace(workspaceId: String) {
                        scope.launch { backend.openWorkspace(account.accountKey, workspaceId) }
                    }
                },
            )
        }
    }
    GuestLanding(
        model = GuestLandingModel(
            displayName = user.displayName, username = user.username, serverName = account.displayName, host = account.host,
            invitedBy = user.invitedBy, state = state,
        ),
        onOpenSettings = onOpenSettings,
        onOpenInbox = controller?.let { inbox -> { inbox.open() } },
        inbox = controller?.takeIf { it.isOpen }?.let { inbox ->
            { phone: Boolean ->
                io.hiki.app.inbox.InboxContent(inbox, if (phone) io.hiki.app.inbox.InboxPresentation.Phone else io.hiki.app.inbox.InboxPresentation.Expanded)
            }
        },
    )
}

/** Test tags of the "No access yet" page. */
internal object GuestLandingTags {
    const val ROOT = "guest-landing"
    const val SIDEBAR = "guest-landing-sidebar"
    const val MENU = "guest-landing-menu"
    const val INBOX = "guest-landing-inbox"
    const val SETTINGS = "guest-landing-settings"
    const val SHARED_EMPTY = "guest-landing-shared-empty"
    const val TITLE = "guest-landing-title"
    const val USERNAME = "guest-landing-username"
    const val COPY = "guest-landing-copy"
    const val INVITER = "guest-landing-inviter"
}
