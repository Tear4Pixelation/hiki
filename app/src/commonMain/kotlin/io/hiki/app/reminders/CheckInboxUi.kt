package io.hiki.app.reminders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.files.ConfirmDeleteFileDialog
import io.hiki.app.files.ShowInFiles
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.inbox.InboxItem
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckNames
import io.hiki.core.files.FileRules

private val CheckButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)

/**
 * A check's actions under its Inbox row (docs/scheduler.md §4.3, mockup "Link check"): Revoke (text, `error`) · Keep
 * for an unused link; Expire in 30 days (tonal) · Keep for a link without expiry; Extend 30 days · Let it happen for a
 * link expiring soon or a guest about to be removed; ⋯ → Don't ask again (Q12). A snackbar confirms. A file on no page
 * (docs/files.md §5): Delete, which asks first · Keep · Show in Files.
 */
@Composable
fun CheckRowActions(item: InboxItem, snackbars: HikiSnackbars?, modifier: Modifier = Modifier) {
    val reminders = LocalReminders.current ?: return
    val facts = item.check ?: return
    var menuOpen by remember { mutableStateOf(false) }
    fun act(action: String, done: String) = reminders.checkAction(facts.check, facts.subjectId, action) { accepted ->
        snackbars?.post(if (accepted) done else "That didn’t work. Try again from ${if (facts.check == CheckNames.FILES_UNUSED) "Files" else "Share"}.", null)
    }
    val colors = MaterialTheme.colorScheme
    val buttonModifier = Modifier.height(32.dp)
    if (facts.check == CheckNames.FILES_UNUSED) {
        UnusedFileActions(facts.subjectName ?: "This file", facts.subjectId, ::act, modifier)
        return
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when (facts.check) {
            CheckNames.LINKS_UNUSED, CheckNames.AGENT_KEYS ->
                TextButton(onClick = { act(CheckActions.REVOKE, if (facts.check == CheckNames.AGENT_KEYS) "Key revoked" else "Link revoked") }, contentPadding = CheckButtonPadding, modifier = buttonModifier.testTag("check-revoke")) {
                    Text("Revoke", style = MaterialTheme.typography.labelLarge, color = colors.error)
                }
            CheckNames.LINKS_NO_EXPIRY ->
                FilledTonalButton(onClick = { act(CheckActions.SET_EXPIRY, "The link expires in 30 days") }, contentPadding = CheckButtonPadding, modifier = buttonModifier) {
                    Icon(PropertySymbols.Event, null, Modifier.size(20.dp))
                    Text("Expire in 30 days", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge)
                }
            CheckNames.LINKS_EXPIRING, CheckNames.GUESTS_REMOVAL ->
                FilledTonalButton(onClick = { act(CheckActions.EXTEND, "Extended by 30 days") }, contentPadding = CheckButtonPadding, modifier = buttonModifier) {
                    Text("Extend 30 days", style = MaterialTheme.typography.labelLarge)
                }
        }
        val letItHappen = facts.check == CheckNames.LINKS_EXPIRING || facts.check == CheckNames.GUESTS_REMOVAL
        TextButton(
            onClick = {
                if (letItHappen) act(CheckActions.LET_EXPIRE, "Okay") else act(CheckActions.KEEP, "Kept. You’ll be asked again in ${facts.thresholdDays ?: 90} days.")
            },
            contentPadding = CheckButtonPadding,
            modifier = buttonModifier.testTag("check-keep"),
        ) { Text(if (letItHappen) "Let it happen" else "Keep", style = MaterialTheme.typography.labelLarge) }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(32.dp)) {
                Icon(EditorSymbols.MoreVert, "More", Modifier.size(20.dp))
            }
            HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = HikiMenuPlacement.BelowWithGap) {
                group {
                    item(text = "Don’t ask again", onClick = {
                        menuOpen = false
                        act(CheckActions.NEVER_ASK, "You won’t be asked about this again")
                    })
                }
            }
        }
    }
}

@Composable
private fun UnusedFileActions(name: String, subjectId: String, act: (action: String, done: String) -> Unit, modifier: Modifier) {
    val inbox = io.hiki.app.inbox.LocalInbox.current
    var isDeleting by remember { mutableStateOf(false) }
    val buttonModifier = Modifier.height(32.dp)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { isDeleting = true }, contentPadding = CheckButtonPadding, modifier = buttonModifier.testTag("check-delete-file")) {
            Text("Delete", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
        }
        TextButton(
            onClick = { act(CheckActions.KEEP, "$name is kept. No reminder for ${FileRules.KEEP_DAYS} days.") },
            contentPadding = CheckButtonPadding,
            modifier = buttonModifier.testTag("check-keep"),
        ) { Text("Keep", style = MaterialTheme.typography.labelLarge) }
        if (inbox != null) {
            TextButton(
                onClick = {
                    val workspaceId = subjectId.substringBefore('/')
                    ShowInFiles.request = ShowInFiles.Request(workspaceId, name)
                    inbox.showWorkspace(workspaceId)
                },
                contentPadding = CheckButtonPadding,
                modifier = buttonModifier.testTag("check-show-file"),
            ) { Text("Show in Files", style = MaterialTheme.typography.labelLarge) }
        }
    }
    if (isDeleting) {
        ConfirmDeleteFileDialog(
            io.hiki.app.files.unusedDeleteText(name),
            onDelete = { act(CheckActions.DELETE, "File deleted") },
            onDismiss = { isDeleting = false },
        )
    }
}
