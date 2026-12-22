package io.hiki.app.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.sidebar.ChangedAspect
import io.hiki.app.sidebar.HistoryConflict
import io.hiki.app.sidebar.HistoryDirection
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.RemoteChange
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sidebar.TrashEntry

// Dialogs for deleting, undo conflicts and the trash (docs/ui-sidebar.md, "Delete dialog", "Undo-conflict
// dialog", "Trash"). All are stock M3 `AlertDialog`s: modal, focus stays inside, Escape and a click on
// the scrim cancel. The default action's button gets focus when the dialog opens, so Enter (or Space)
// triggers it; Tab moves between the buttons.

/** Requests focus for the dialog's default button once the dialog window exists. */
@Composable
internal fun rememberDefaultActionFocus(): FocusRequester {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // The dialog's window is attached in the frame after composition; focus it only then.
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    return focusRequester
}

/**
 * Shown when "Move to trash" targets a page with subpages (docs/operations.md §6.6). Button hierarchy:
 * the confirming action is a filled tonal button (the user's decision for all dialogs, a deliberate
 * deviation from M3's text-button dialog actions); "Move to trash with subpages" confirms (end position,
 * default for Enter) because it is what the user asked for; "Flatten" is the alternative next to it and
 * "Cancel" dismisses, both text buttons. No error colours: both actions are reversible (Undo, Trash).
 */
@Composable
internal fun DeletePageDialog(
    pageTitle: String,
    subpageCount: Int,
    onMoveToTrashWithSubpages: () -> Unit,
    onFlatten: () -> Unit,
    onDismiss: () -> Unit,
) {
    val defaultActionFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(MaterialSymbols.DeleteSize24, contentDescription = null) },
        title = {
            Text(
                "Delete “$pageTitle”?",
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Text(deleteDialogBody(subpageCount))
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onFlatten) { Text("Flatten") }
                FilledTonalButton(
                    onClick = onMoveToTrashWithSubpages,
                    modifier = Modifier.focusRequester(defaultActionFocus),
                ) {
                    Text("Move to trash with subpages")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

internal fun deleteDialogBody(subpageCount: Int): String {
    val subpages = if (subpageCount == 1) "1 subpage" else "$subpageCount subpages"
    val them = if (subpageCount == 1) "it" else "them"
    return "This page has $subpages. Move $them to the trash too, or flatten: only this page goes to " +
        "the trash and its subpages move up to its place."
}

/**
 * "Changed on another device" (docs/operations.md §4): an undo or redo whose preconditions failed.
 * "Undo anyway" is the confirming action and the default (the user explicitly asked to undo; the result
 * can itself be reverted with redo); "Cancel" keeps the history unchanged.
 */
@Composable
internal fun HistoryConflictDialog(
    conflict: HistoryConflict,
    onApplyAnyway: () -> Unit,
    onDismiss: () -> Unit,
) {
    val defaultActionFocus = rememberDefaultActionFocus()
    val verb = if (conflict.direction == HistoryDirection.Undo) "Undo" else "Redo"
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(MaterialSymbols.SyncProblemSize24, contentDescription = null) },
        title = { Text("Changed on another device", textAlign = TextAlign.Center) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                conflict.changes.forEach { change -> Text(describeRemoteChange(change, conflict.direction)) }
                Text(historyConflictConsequence(conflict.direction))
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = onApplyAnyway, modifier = Modifier.focusRequester(defaultActionFocus)) {
                Text("$verb anyway")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** E.g. "“Design” was renamed to “Design v2” on another device after your change." */
internal fun describeRemoteChange(change: RemoteChange, direction: HistoryDirection): String {
    val page = "“${change.titleAtLocalChange}”"
    val after = if (direction == HistoryDirection.Undo) "after your change" else "after you undid your change"
    // Undo anyway leaves such a change out (docs/operations.md, "Implementation notes", Undo).
    if (change.aspect == ChangedAspect.NoLongerApplicable) {
        return "$page was changed on another device $after and can't be put back where it was."
    }
    val what = when (change.aspect) {
        ChangedAspect.Title -> "was renamed to “${change.newTitle.orEmpty()}”"
        ChangedAspect.Position -> "was moved"
        ChangedAspect.Trashed -> "was moved to the trash"
        ChangedAspect.Restored -> "was restored from the trash"
        ChangedAspect.ContentEdited -> "was edited"
        ChangedAspect.NoLongerApplicable -> error("handled above")
    }
    return "$page $what on another device $after."
}

internal fun historyConflictConsequence(direction: HistoryDirection): String = when (direction) {
    HistoryDirection.Undo -> "Undo anyway applies your undo regardless. You can redo it afterwards."
    HistoryDirection.Redo -> "Redo anyway applies your redo regardless. You can undo it afterwards."
}

/**
 * What "Delete forever" and "Empty trash" ask before they purge (docs/ui-sidebar.md "Trash", docs/accounts.md "Trash
 * purging"): destructive wording, nothing can be undone.
 */
internal sealed interface TrashPurgeConfirmation {
    val title: String
    val text: String
    val confirmLabel: String

    /** "Delete forever" on one trash entry. */
    data class One(val entry: TrashEntry) : TrashPurgeConfirmation {
        override val title: String get() = "Delete “${entry.node.title}” forever?"
        override val text: String
            get() {
                val subpages = entry.subpageCount
                val what = when (subpages) {
                    0 -> "This page"
                    1 -> "This page and its subpage"
                    else -> "This page and its $subpages subpages"
                }
                return "$what will be deleted permanently. You can't undo this."
            }
        override val confirmLabel: String get() = "Delete forever"
    }

    /** "Empty trash": every entry, with its subpages. */
    data class All(val entries: List<TrashEntry>) : TrashPurgeConfirmation {
        /** Every page that goes: the entries and their subpages. */
        val pageCount: Int get() = entries.size + entries.sumOf { it.subpageCount }
        override val title: String get() = "Empty trash?"
        override val text: String
            get() {
                val what = if (pageCount == 1) "The page in the trash" else "All $pageCount pages in the trash"
                return "$what will be deleted permanently. You can't undo this."
            }
        override val confirmLabel: String get() = "Empty trash"
    }
}

/**
 * The trash (docs/operations.md §6.6): the tops of deleted subtrees, newest first, each with Restore and Delete forever;
 * Empty trash below the list. Both purges ask first ([TrashPurgeConfirmation]); the server keeps what the user may not
 * purge (Full access on the page and its subpages), and it comes back here.
 */
@Composable
internal fun TrashDialog(
    trash: List<TrashEntry>,
    tree: List<SidebarNode>,
    nowEpochMillis: Long,
    onRestore: (pageId: PageId, toTopLevel: Boolean) -> Unit,
    onDeleteForever: (pageId: PageId) -> Unit,
    onEmptyTrash: () -> Unit,
    onDismiss: () -> Unit,
    access: io.hiki.app.sidebar.PageChangeAccess = io.hiki.app.sidebar.PageChangeAccess.Unrestricted,
) {
    val defaultActionFocus = rememberDefaultActionFocus()
    val entries = remember(trash) { trash.sortedByDescending { it.deletedAtEpochMillis } }
    var confirmation by remember { mutableStateOf<TrashPurgeConfirmation?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trash") },
        text = {
            if (entries.isEmpty()) {
                TrashEmptyState()
            } else {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    items(entries, key = { it.node.id.value }) { entry ->
                        TrashEntryRow(entry, tree, trash, nowEpochMillis, access, onRestore) {
                            confirmation = TrashPurgeConfirmation.One(entry)
                        }
                    }
                }
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = onDismiss, modifier = Modifier.focusRequester(defaultActionFocus)) { Text("Done") }
        },
        dismissButton = {
            if (entries.isNotEmpty()) {
                TextButton(onClick = { confirmation = TrashPurgeConfirmation.All(entries) }) { Text("Empty trash") }
            }
        },
    )
    confirmation?.let { asked ->
        TrashPurgeConfirmationDialog(
            confirmation = asked,
            onConfirm = {
                confirmation = null
                when (asked) {
                    is TrashPurgeConfirmation.One -> onDeleteForever(asked.entry.node.id)
                    is TrashPurgeConfirmation.All -> onEmptyTrash()
                }
            },
            onDismiss = { confirmation = null },
        )
    }
}

/** The confirmation before a purge: the confirming action is a FilledTonalButton, Cancel a TextButton (and the default). */
@Composable
private fun TrashPurgeConfirmationDialog(
    confirmation: TrashPurgeConfirmation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Cancel gets focus: Enter must not delete anything forever.
    val cancelFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(confirmation.title) },
        text = { Text(confirmation.text) },
        confirmButton = { FilledTonalButton(onClick = onConfirm) { Text(confirmation.confirmLabel) } },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.focusRequester(cancelFocus)) { Text("Cancel") }
        },
    )
}

@Composable
private fun TrashEmptyState() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
    ) {
        Icon(
            MaterialSymbols.DeleteSize24,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(32.dp),
        )
        Spacer(Modifier.size(12.dp))
        Text("Trash is empty", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.size(4.dp))
        Text(
            "Pages you delete appear here, so you can restore them.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun TrashEntryRow(
    entry: TrashEntry,
    tree: List<SidebarNode>,
    trash: List<TrashEntry>,
    nowEpochMillis: Long,
    access: io.hiki.app.sidebar.PageChangeAccess,
    onRestore: (pageId: PageId, toTopLevel: Boolean) -> Unit,
    onDeleteForever: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val parentId = entry.originalPosition.parentId
    val parentInTree = parentId?.let { PageTreeEdits.find(tree, it) }
    val parentInTrash = if (parentId != null && parentInTree == null) {
        PageTreeEdits.find(trash.map { it.node }, parentId)
    } else {
        null
    }
    val restoresToTopLevel = parentId != null && parentInTree == null
    val supportingText = trashEntrySupportingText(
        subpageCount = entry.subpageCount,
        deletedAgo = formatDeletedAgo(entry.deletedAtEpochMillis, nowEpochMillis),
        originalParentTitle = parentInTree?.title,
        trashedParentTitle = parentInTrash?.title,
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 8.dp),
    ) {
        Icon(
            PageIcons.forKey(entry.node.iconKey, filled = false),
            contentDescription = null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.node.title,
                style = MaterialTheme.typography.bodyLarge,
                color = colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                supportingText,
                style = MaterialTheme.typography.bodyMedium,
                color = colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        // Only what the server would accept (`page.restore`: Edit on the page, CreateTopLevel for the top level).
        if (access.canRestore(entry.node.id, restoresToTopLevel)) {
            TextButton(
                onClick = { onRestore(entry.node.id, restoresToTopLevel) },
                modifier = Modifier.semantics { contentDescription = "Restore “${entry.node.title}”" },
            ) {
                Text(if (restoresToTopLevel) "Restore to top level" else "Restore")
            }
        }
        TextButton(
            onClick = onDeleteForever,
            modifier = Modifier.semantics { contentDescription = "Delete “${entry.node.title}” forever" },
        ) {
            Text("Delete forever")
        }
    }
}

/** E.g. "In “Hiki” · 3 subpages · Deleted 5 min ago". */
internal fun trashEntrySupportingText(
    subpageCount: Int,
    deletedAgo: String,
    originalParentTitle: String?,
    trashedParentTitle: String?,
): String {
    val parts = buildList {
        when {
            trashedParentTitle != null -> add("“$trashedParentTitle” is in the trash too")
            originalParentTitle != null -> add("In “$originalParentTitle”")
        }
        if (subpageCount > 0) add(if (subpageCount == 1) "1 subpage" else "$subpageCount subpages")
        add(deletedAgo)
    }
    return parts.joinToString(" · ")
}

/**
 * "Deleted just now", "Deleted 5 min ago", "Deleted 3 h ago", "Deleted yesterday", "Deleted 4 days ago"; from a week
 * on "Deleted on 3 Nov 2026" (the date in the chosen format, [io.hiki.app.settings.HikiDateTime]).
 */
internal fun formatDeletedAgo(deletedAtEpochMillis: Long, nowEpochMillis: Long): String {
    val dates = io.hiki.app.settings.HikiDateTime
    val ago = dates.ago(deletedAtEpochMillis, nowEpochMillis)
    return if (dates.isWrittenAsDate(deletedAtEpochMillis, nowEpochMillis)) "Deleted on $ago" else "Deleted $ago"
}
