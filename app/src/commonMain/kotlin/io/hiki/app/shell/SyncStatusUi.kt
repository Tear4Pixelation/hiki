package io.hiki.app.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.sync.SyncDetails
import io.hiki.app.sync.SyncIndicator
import io.hiki.app.sync.UnsavedOperation

// Sync status UI (docs/ui-sync.md): the indicator in the content area's top bar, its details dialog, the
// workspace-change confirmation and the list of changes the server refused. Dialog buttons follow the app-wide
// rule (docs/ui-sidebar.md, "Dialog buttons"): confirming action FilledTonalButton, others TextButton.

internal fun syncIcon(indicator: SyncIndicator): ImageVector = when (indicator) {
    SyncIndicator.Synced -> MaterialSymbols.CloudDoneSize24
    SyncIndicator.Syncing -> MaterialSymbols.SyncSize24
    SyncIndicator.Offline, SyncIndicator.LocalOnly, SyncIndicator.StorageFull -> MaterialSymbols.CloudOffSize24
    SyncIndicator.Problem -> MaterialSymbols.SyncProblemSize24
}

/** States that use the `error` colour: Sync stopped and Workspace full (they won't fix themselves). */
internal fun syncIconIsError(indicator: SyncIndicator): Boolean = indicator == SyncIndicator.Problem || indicator == SyncIndicator.StorageFull

/** The indicator's tooltip and accessibility label. */
internal fun syncTooltip(indicator: SyncIndicator, workspaceName: String = "This workspace"): String = when (indicator) {
    SyncIndicator.Synced -> "Synced"
    SyncIndicator.Syncing -> "Syncing…"
    SyncIndicator.Offline -> "Offline: changes are kept on this device"
    SyncIndicator.Problem -> "Sync stopped"
    SyncIndicator.LocalOnly -> "Not syncing: saved on this device only"
    SyncIndicator.StorageFull -> storageFullTooltip(workspaceName)
}

/** The details dialog's title. */
internal fun syncTitle(indicator: SyncIndicator): String = when (indicator) {
    SyncIndicator.Synced -> "Synced"
    SyncIndicator.Syncing -> "Syncing"
    SyncIndicator.Offline -> "Offline"
    SyncIndicator.Problem -> "Sync stopped"
    SyncIndicator.LocalOnly -> "Not syncing"
    SyncIndicator.StorageFull -> "Workspace full"
}

/**
 * "just now", "5 min ago", "3 h ago", "yesterday", "4 days ago"; from a week on the date in the chosen format
 * ([io.hiki.app.settings.HikiDateTime.ago]).
 */
internal fun formatAgo(epochMillis: Long, nowEpochMillis: Long): String = io.hiki.app.settings.HikiDateTime.ago(epochMillis, nowEpochMillis)

/** "1 change couldn't be saved" / "3 changes couldn't be saved". */
internal fun unsavedChangesMessage(changeCount: Int): String =
    if (changeCount == 1) "1 change couldn't be saved" else "$changeCount changes couldn't be saved"

/**
 * The sync indicator: a standard M3 icon button (24 dp symbol) with a plain tooltip; a click opens the details.
 * "Sync stopped" uses the `error` colour (it needs the user); every other state uses the default icon colour.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SyncStatusButton(indicator: SyncIndicator, onClick: () -> Unit, workspaceName: String = "This workspace") {
    val tooltip = syncTooltip(indicator, workspaceName)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(tooltip) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, modifier = Modifier.testTag(SYNC_STATUS_BUTTON_TAG)) {
            Icon(
                syncIcon(indicator),
                contentDescription = tooltip,
                tint = if (syncIconIsError(indicator)) MaterialTheme.colorScheme.error else LocalContentColor.current,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** What the details dialog can do besides closing. Null entries are not offered. */
internal class SyncDetailsActions(
    val onTryAgain: (() -> Unit)?,
    val onSignIn: (() -> Unit)?,
    val onReviewWorkspaceChange: (() -> Unit)?,
    val onShowUnsavedChanges: (() -> Unit)?,
    /** This app is too old for the server: opens "Update Hiki to keep syncing" again (docs/update-flow.md §4.4). */
    val onUpdate: (() -> Unit)? = null,
)

/**
 * The indicator's details: what sync is doing, the server, when it last synced, changes waiting and refused ones,
 * and the problem if any. **Done** closes it; at most one fixing action (Sign in, Review, Try again) and "Show
 * unsaved" sit next to it as text buttons.
 */
@Composable
internal fun SyncDetailsDialog(
    details: SyncDetails,
    nowEpochMillis: Long,
    actions: SyncDetailsActions,
    onDismiss: () -> Unit,
    /** The full workspace's notice ([SyncIndicator.StorageFull]): its sentence and the role's actions. */
    storageFull: StorageFullNotice? = null,
) {
    val full = storageFull?.takeIf { details.indicator == SyncIndicator.StorageFull }
    val defaultActionFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                syncIcon(details.indicator),
                contentDescription = null,
                tint = if (syncIconIsError(details.indicator)) MaterialTheme.colorScheme.error else LocalContentColor.current,
            )
        },
        title = { Text(syncTitle(details.indicator), textAlign = TextAlign.Center) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                details.problem?.let { Text(it) }
                full?.let { Text(storageFullDetailsText(it.workspaceName, details.pendingChanges, it.viewer.role)) }
                if (details.indicator == SyncIndicator.LocalOnly) {
                    Text("This device is not connected to a sync server. Your pages are saved on this device only.")
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        details.serverUrl?.let { DetailRow("Server", it) }
                        DetailRow(
                            "Last synced",
                            details.lastSyncedAt?.let { formatAgo(it.toEpochMilliseconds(), nowEpochMillis) } ?: "Not yet",
                        )
                        DetailRow("Waiting to sync", if (details.pendingChanges == 0) "Nothing" else changesText(details.pendingChanges))
                        if (details.unsavedChanges > 0) DetailRow("Couldn't be saved", changesText(details.unsavedChanges))
                        // Workspace full: usage against the quota, only for those the server gives it to (Admins).
                        full?.storageUsage?.let { DetailRow("Storage", it, Modifier.testTag("storage-full-details-usage")) }
                    }
                }
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = onDismiss, modifier = Modifier.focusRequester(defaultActionFocus)) { Text("Done") }
        },
        dismissButton = {
            Row {
                // Workspace full: the role's actions (not Details: this is it), as text buttons before Done.
                full?.actions?.filter { it != StorageFullAction.Details }?.forEach { action ->
                    TextButton(onClick = { full.onAction(action) }, modifier = Modifier.testTag("storage-full-details-${action.name}")) { Text(action.label) }
                }
                actions.onShowUnsavedChanges?.takeIf { details.unsavedChanges > 0 }?.let { show ->
                    TextButton(onClick = show) { Text("Show unsaved") }
                }
                val fix: Pair<String, () -> Unit>? = when {
                    details.updateNeed == io.hiki.app.update.UpdateNeed.AppTooOld && actions.onUpdate != null -> "Update" to actions.onUpdate
                    details.canSignIn && actions.onSignIn != null -> "Sign in" to actions.onSignIn
                    actions.onReviewWorkspaceChange != null -> "Review" to actions.onReviewWorkspaceChange
                    details.indicator == SyncIndicator.Offline || details.indicator == SyncIndicator.Problem ->
                        actions.onTryAgain?.let { "Try again" to it }
                    else -> null
                }
                fix?.let { (label, action) -> TextButton(onClick = action) { Text(label) } }
            }
        },
    )
}

private fun changesText(count: Int): String = if (count == 1) "1 change" else "$count changes"

@Composable
private fun DetailRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(128.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
    }
}

/**
 * The server holds another workspace than this device (it was reset, or this is another server): replacing this
 * device's pages needs the user's consent (docs/operations.md §7). Until then sync stays stopped.
 */
@Composable
internal fun WorkspaceChangeDialog(serverUrl: String, onUseServerWorkspace: () -> Unit, onNotNow: () -> Unit) {
    val defaultActionFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = onNotNow,
        icon = { Icon(MaterialSymbols.SyncProblemSize24, contentDescription = null) },
        title = { Text("Use the server's workspace?", textAlign = TextAlign.Center) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(workspaceChangeExplanation(serverUrl))
                Text(WORKSPACE_CHANGE_CONSEQUENCE)
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = onUseServerWorkspace, modifier = Modifier.focusRequester(defaultActionFocus)) {
                Text("Use server's workspace")
            }
        },
        dismissButton = { TextButton(onClick = onNotNow) { Text("Not now") } },
    )
}

internal fun workspaceChangeExplanation(serverUrl: String): String =
    "The server at $serverUrl holds a different workspace than this device. This happens when the server was " +
        "reset or this device now connects to another server. Until you decide, sync is stopped and nothing changes here."

internal const val WORKSPACE_CHANGE_CONSEQUENCE =
    "Using the server's workspace replaces the pages on this device with the server's. Changes not synced yet are " +
        "sent to the server first; any that no longer fit are kept as changes that couldn't be saved."

/** The changes the server refused (newest first), with why; their content is kept on this device. */
@Composable
internal fun UnsavedChangesDialog(operations: List<UnsavedOperation>, nowEpochMillis: Long, onDismiss: () -> Unit) {
    val defaultActionFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(MaterialSymbols.SyncProblemSize24, contentDescription = null) },
        title = { Text(unsavedChangesMessage(operations.sumOf { it.changes.size }).replaceFirstChar { it.uppercase() }, textAlign = TextAlign.Center) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("The server refused these changes, so they are not in your pages. Their content is kept on this device.")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    itemsIndexed(operations) { _, operation ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            operation.changes.forEach { change ->
                                Text(change, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                            }
                            Text(
                                "Couldn't be saved because ${operation.reason} · " +
                                    formatAgo(operation.rejectedAt.toEpochMilliseconds(), nowEpochMillis),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = onDismiss, modifier = Modifier.focusRequester(defaultActionFocus)) { Text("Done") }
        },
    )
}

/** Test tag of [SyncStatusButton]. */
internal const val SYNC_STATUS_BUTTON_TAG = "sync-status-button"
