package io.hiki.app.identity

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AppSignInState
import io.hiki.app.accounts.SignInFailure
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.PropertySymbols

// The identity dialogs. Buttons follow the app-wide rule (ui-sidebar.md "Dialog buttons"): the confirming action is a
// FilledTonalButton, others TextButton; destructive confirmations use errorContainer.

/**
 * "Sign out of Hiki at home?" (ui-login.md "On this device", ui-app-identity.md §5): the pages stay unless "Also remove
 * <name>'s pages from this device" is ticked, which shows the errorContainer banner and turns the confirm button into
 * "Sign out and remove" in errorContainer.
 */
@Composable
internal fun SignOutDialog(serverName: String, pendingChanges: Int, onConfirm: (removeLocalData: Boolean) -> Unit, onDismiss: () -> Unit) {
    var remove by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("sign-out-dialog"),
        title = { Text("Sign out of $serverName?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    "Your pages stay on this device and you can keep editing." + when (pendingChanges) {
                        0 -> ""
                        1 -> " 1 change hasn't synced yet; it syncs after you sign in again."
                        else -> " $pendingChanges changes haven't synced yet; they sync after you sign in again."
                    },
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset(x = (-12).dp)
                        .clickable(role = Role.Checkbox) { remove = !remove }
                        .testTag("also-remove"),
                ) {
                    Checkbox(checked = remove, onCheckedChange = { remove = it })
                    Text("Also remove $serverName's pages from this device", style = MaterialTheme.typography.bodyMedium)
                }
                if (remove) {
                    IdentityBanner(
                        text = when (pendingChanges) {
                            0 -> "Its pages will be deleted from this device. They stay on the server."
                            1 -> "The change that hasn't synced will be lost."
                            else -> "The $pendingChanges changes that haven't synced will be lost."
                        },
                        tone = BannerTone.Error,
                        icon = PropertySymbols.Warning,
                    )
                }
            }
        },
        confirmButton = {
            FilledTonalButton(
                onClick = { onConfirm(remove) },
                colors = if (remove) ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer) else ButtonDefaults.filledTonalButtonColors(),
                modifier = Modifier.testTag("confirm-sign-out"),
            ) { Text(if (remove) "Sign out and remove" else "Sign out") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * "Sign in again" (ui-login.md "Sign in again"): the browser waiting dialog with the server identity; "That's a
 * different account"; cancelled and timed out with Try again. [onSignedIn] closes it (the caller shows the snackbar).
 */
@Composable
internal fun SignInAgainDialog(
    backend: AccountBackend,
    serverName: String,
    host: String,
    username: String?,
    onTryAgain: () -> Unit,
    onSignedIn: () -> Unit,
    onDismiss: () -> Unit,
) {
    val state by backend.signInState.collectAsState()
    LaunchedEffect(state) { if (state is AppSignInState.SignedIn) onSignedIn() }
    val failure = (state as? AppSignInState.Failed)?.reason
    val waiting = state as? AppSignInState.WaitingForBrowser
    val (title, line) = when {
        failure is SignInFailure.DifferentAccount -> "That's a different account" to AnnotatedString(
            "The pages on this device belong to @${failure.expectedUsername} on $serverName. Sign in as @${failure.expectedUsername} to keep syncing them.",
        )
        failure != null -> failureTexts(failure, username).let { it.title to it.line }
        else -> "Waiting for your browser…" to waitingLine(waiting, loginHint = username)
    }
    AlertDialog(
        onDismissRequest = {},
        modifier = Modifier.testTag("sign-in-again-dialog"),
        title = {
            Column {
                ServerIdentity(if (failure == null) "Signing in to" else "Signed out of", serverName, host)
                Spacer(Modifier.height(24.dp))
                Text(title)
            }
        },
        text = {
            Column {
                Text(line)
                when {
                    failure == null -> WaitingIndicator()
                    failure is SignInFailure.BrowserUnavailable -> Text(failure.url, modifier = Modifier.padding(top = 16.dp))
                    else -> failureTexts(failure, username).icon?.let { StatusIcon(it) }
                }
            }
        },
        confirmButton = {
            when {
                failure is SignInFailure.DifferentAccount -> FilledTonalButton(onClick = onTryAgain) { Text("Sign in as @${failure.expectedUsername}") }
                failure != null -> FilledTonalButton(onClick = onTryAgain, modifier = Modifier.testTag("try-again")) { Text("Try again") }
                else -> TextButton(onClick = { waiting?.reopenBrowser() }, enabled = waiting != null) {
                    Icon(DatabaseSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open browser again")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    waiting?.cancel()
                    onDismiss()
                },
                modifier = Modifier.testTag("cancel-sign-in"),
            ) { Text("Cancel") }
        },
    )
}

/**
 * Who sees a shared workspace (A9 `orgAccess`), as "New shared workspace…" offers it (the same three as the admin
 * panel): [wire] is `open`, `closed` or `private`.
 */
internal enum class NewWorkspaceAccess(val wire: String, val label: String, val supporting: String) {
    Open("open", "Open", "Listed to all members, who can join"),
    Closed("closed", "Closed", "Listed; join by invitation"),
    Private("private", "Private", "Listed only to its members"),
}

/**
 * "New shared workspace…" (§2, M9.1): its name and who sees it (Open, **Closed** (the default, as on the server) or
 * Private; the user's decision of 2026-11-17). No owner choice: one server is one organization and every new
 * workspace is one of its shared workspaces (accounts.md "Decided" 14–15; each user has exactly one personal
 * workspace). The access rows stay **TEMPORARY-for-review** (no mockup: radio rows under the name). [onCreate] gets
 * the name and the access.
 */
@Composable
internal fun NewWorkspaceDialog(
    onCreate: (name: String, access: NewWorkspaceAccess) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var access by remember { mutableStateOf(NewWorkspaceAccess.Closed) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val submit = { if (name.isNotBlank()) onCreate(name.trim(), access) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("new-workspace-dialog"),
        title = { Text("New shared workspace") },
        text = {
            Column {
                SegmentedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = "Name",
                    index = 0, count = 1,
                    onSubmit = submit,
                    fieldModifier = Modifier.focusRequester(focus).testTag("new-workspace-name"),
                )
                Spacer(Modifier.height(16.dp))
                Text("Who sees it", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
                NewWorkspaceAccess.entries.forEach { option ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.RadioButton) { access = option }
                            .padding(vertical = 4.dp)
                            .testTag("new-workspace-access-${option.wire}"),
                    ) {
                        androidx.compose.material3.RadioButton(selected = access == option, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(option.label, style = MaterialTheme.typography.bodyLarge)
                            Text(option.supporting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { FilledTonalButton(onClick = submit, enabled = name.isNotBlank(), modifier = Modifier.testTag("new-workspace-create")) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * "Browse <organization> workspaces" (ui-app-identity.md §2, M8.6; **TEMPORARY-for-review**: no mockup exists): the
 * organization's Open workspaces the account hasn't joined, each with a Join button (it joins with the workspace's join
 * role and opens it), then its Closed ones with "Ask an admin to add you". Private workspaces never appear.
 */
@Composable
internal fun BrowseWorkspacesDialog(
    organization: io.hiki.app.accounts.OrganizationWorkspaces,
    onJoin: (io.hiki.app.accounts.DirectoryEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${organization.organizationName} workspaces") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Open workspaces of ${organization.organizationName} you can join.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                organization.joinable.forEach { entry ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("browse-${entry.id}")) {
                        WorkspaceAvatar(entry.initials, null, WorkspaceAvatarSize.Menu)
                        Spacer(Modifier.width(12.dp))
                        Text(entry.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        FilledTonalButton(onClick = { onJoin(entry) }, modifier = Modifier.testTag("browse-join-${entry.id}")) { Text("Join") }
                    }
                }
                organization.closed.forEach { entry ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("browse-${entry.id}")) {
                        WorkspaceAvatar(entry.initials, null, WorkspaceAvatarSize.Menu)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                            Text("Closed · ask an admin to add you", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
