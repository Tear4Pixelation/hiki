package io.hiki.app.databases

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.SmallIconButton
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.launch

/** Test tags. */
const val SAVE_VIEW_DIALOG_TAG = "database-save-view"
const val MANAGE_SAVED_TAG = "database-manage-saved"

/**
 * "Save as reusable view" (ui-databases.md "Saved views"): a name field (selected); Save is tonal; Enter saves; an
 * empty name is refused. Snackbar "Saved “…”. Other pages can insert it from +" with Undo.
 */
@Composable
internal fun SaveViewDialog(state: DatabaseBlockState) {
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(state.activeView.name, androidx.compose.ui.text.TextRange(0, state.activeView.name.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun save() {
        val trimmed = name.text.trim()
        if (trimmed.isEmpty()) return
        val submitted = state.saveActiveAsReusable(trimmed)
        state.saveDialogOpen = false
        submitted?.let { offerUndo(state, it, "Saved “$trimmed”. Other pages can insert it from +", snackbars, scope) }
    }
    AlertDialog(
        onDismissRequest = { state.saveDialogOpen = false },
        modifier = Modifier.testTag(SAVE_VIEW_DIALOG_TAG),
        title = { Text("Save as reusable view") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    buildAnnotatedString {
                        append("Other pages can insert it from ")
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append("+") }
                        append(" next to their tabs. It stays one shared definition: changing its properties, conditions or sort on any page changes it everywhere. Conditions on ")
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append("this page") }
                        append(" follow the page each block is on.")
                    },
                )
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("$SAVE_VIEW_DIALOG_TAG-name")
                        .focusRequester(focus)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                                save()
                                true
                            } else {
                                false
                            }
                        },
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { state.saveDialogOpen = false }) { Text("Cancel") }
                FilledTonalButton(onClick = ::save, enabled = name.text.isNotBlank()) { Text("Save") }
            }
        },
    )
}


/** Test tags of the saved-view placeholder (D11.4) and its buttons. */
const val SAVED_PLACEHOLDER_TAG = "database-saved-placeholder"

/**
 * What a saved slot shows when its saved view isn't live (databases.md D11.4, D11.6), in place of the table:
 * - `Deleted`: "Saved view “Class tests” was deleted", **Restore** (`planRestoreSavedView`) and **Remove from this
 *   page** (`planRemoveSlot`);
 * - `Unreadable`: made with a newer Hiki, "Update Hiki", and Remove;
 * - `Missing` (proposed 69): "This saved view isn’t available", Remove only.
 *
 * **Proposed** look: the unreadable block's (an icon, a Title Small line, a Body Medium line in `onSurfaceVariant`),
 * inside the block, with a tonal Restore and a text Remove.
 */
@Composable
internal fun SavedViewPlaceholder(state: DatabaseBlockState, saved: io.hiki.core.databases.SavedViewState) {
    val colors = MaterialTheme.colorScheme
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val savedViewId = state.activeSavedId ?: return
    val slotId = state.activeSlotId
    val name = state.activeView.name
    val (title, body) = when (saved) {
        is io.hiki.core.databases.SavedViewState.Deleted -> "Saved view “$name” was deleted" to "It was deleted everywhere. Restore it, or remove it from this page."
        is io.hiki.core.databases.SavedViewState.Unreadable -> "Saved view “$name” was made with a newer version of Hiki" to "Update Hiki to see and change it."
        else -> "This saved view isn’t available" to "It may come from another workspace, or it hasn’t synced to this device yet."
    }
    Row(
        Modifier
            .testTag(SAVED_PLACEHOLDER_TAG)
            .fillMaxWidth()
            .padding(top = 8.dp)
            .background(colors.surfaceContainerLow, RoundedCornerShape(16.dp))
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (saved is io.hiki.core.databases.SavedViewState.Unreadable) DatabaseSymbols.Info else DatabaseSymbols.DatasetLinked,
            null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        TextButton(onClick = {
            state.removeSlot(slotId)?.let { offerUndo(state, it, "Removed “$name” from this page", snackbars, scope) }
        }) { Text("Remove from this page") }
        if (saved is io.hiki.core.databases.SavedViewState.Deleted) {
            FilledTonalButton(onClick = {
                state.restoreSavedView(savedViewId, name)?.let { offerUndo(state, it, "Restored “$name”", snackbars, scope) }
            }) { Text("Restore") }
        }
    }
}

/**
 * "Manage saved views…" (ui-databases.md "Managing saved views", decided 2026-11-15) on the store's saved views
 * (`loadSavedViews(includeDeleted = true)`, D11.6): every saved view with its icon and "Used on N pages"; open a page
 * using it, rename (`planRenameSavedView`), **Delete everywhere** (a confirmation naming the pages from
 * `savedViewUsage`; `planDeleteSavedView`), and **Restore** on a deleted one. Each is one undo step on this page.
 * **Proposed:** deleted ones stay listed (greyed, with Restore); one written by a newer Hiki can't be renamed.
 */
@Composable
internal fun ManageSavedViewsDialog(state: DatabaseBlockState) {
    val colors = MaterialTheme.colorScheme
    val saved = state.savedSummaries
    var renaming by remember { mutableStateOf<io.hiki.core.databases.SavedViewId?>(null) }
    var deleting by remember { mutableStateOf<io.hiki.core.databases.SavedViewSummary?>(null) }
    var openMenu by remember { mutableStateOf<io.hiki.core.databases.SavedViewId?>(null) }
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { state.manageSavedOpen = false },
        modifier = Modifier.testTag(MANAGE_SAVED_TAG).widthIn(min = 420.dp, max = 560.dp),
        title = { Text("Saved views") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (saved.isEmpty()) Text("No saved views yet. Save one from a view’s menu: Save as reusable view…", color = colors.onSurfaceVariant)
                saved.forEachIndexed { index, view ->
                    val top = if (index == 0) 12.dp else 4.dp
                    val bottom = if (index == saved.lastIndex) 12.dp else 4.dp
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .background(colors.surfaceContainerHighest, RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom))
                            .padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val icon = when {
                            !view.readable -> DatabaseSymbols.Info
                            view.kind == io.hiki.core.databases.ViewKind.Board -> DatabaseSymbols.ViewKanban
                            else -> DatabaseSymbols.DatasetLinked
                        }
                        Icon(icon, null, tint = if (view.deleted) colors.outline else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Column(Modifier.weight(1f)) {
                            if (renaming == view.id) {
                                CellTextEditor(view.name, onCommit = { text ->
                                    state.renameSavedView(view.id, text)
                                    null
                                }, onClose = { renaming = null })
                            } else {
                                Text(view.name, style = MaterialTheme.typography.bodyLarge, color = if (view.deleted) colors.outline else colors.onSurface)
                                Text(
                                    when {
                                        view.deleted -> "Deleted: blocks show a placeholder"
                                        !view.readable -> "Made with a newer Hiki · used on ${pagesLabel(view.pageCount)}"
                                        else -> "Used on ${pagesLabel(view.pageCount)}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                        if (view.deleted) {
                            TextButton(onClick = {
                                state.restoreSavedView(view.id, view.name)?.let { offerUndo(state, it, "Restored “${view.name}”", snackbars, scope) }
                            }) { Text("Restore") }
                        } else {
                            Box {
                                SmallIconButton(DatabaseSymbols.OpenInNew, "Open a page using it", { openMenu = view.id }, size = 40.dp, iconSize = 20.dp, tint = colors.onSurfaceVariant)
                                AnchoredMenu(expanded = openMenu == view.id, onDismiss = { openMenu = null }, alignEnd = true) {
                                    group(label = "“${view.name}” is on") {
                                        if (view.pages.isEmpty()) item("No pages", onClick = {}, enabled = false)
                                        for (page in view.pages) usedOnItem(state, page, onOpen = { openMenu = null; state.manageSavedOpen = false })
                                    }
                                }
                            }
                            if (view.readable) SmallIconButton(DatabaseSymbols.Edit, "Rename", { renaming = view.id }, size = 40.dp, iconSize = 20.dp, tint = colors.onSurfaceVariant)
                            SmallIconButton(DatabaseSymbols.Delete, "Delete everywhere", { deleting = view }, size = 40.dp, iconSize = 20.dp, tint = colors.error, hoverColor = colors.error)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { state.manageSavedOpen = false }) { Text("Close") } },
    )
    val pending = deleting
    if (pending != null) {
        // The pages as they are now (D11.3's scan for this one saved view), not as the list was read.
        var pages by remember(pending.id) { mutableStateOf(pending.pages) }
        LaunchedEffect(pending.id) { pages = state.backend.savedViewUsage(pending.id).distinctBy { it.pageId } }
        AlertDialog(
            onDismissRequest = { deleting = null },
            modifier = Modifier.testTag("$MANAGE_SAVED_TAG-confirm"),
            title = { Text("Delete “${pending.name}” everywhere?") },
            text = {
                Text(
                    if (pages.isEmpty()) {
                        "No page uses it."
                    } else {
                        "It is used on ${pagesLabel(pages.size)}: ${pages.joinToString(", ") { it.pageTitle.ifEmpty { "Untitled" } }}. Their blocks keep a placeholder with Restore and Remove."
                    },
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { deleting = null }) { Text("Cancel") }
                    TextButton(onClick = {
                        deleting = null
                        state.deleteSavedView(pending.id, pending.name)?.let { offerUndo(state, it, "Deleted “${pending.name}” everywhere", snackbars, scope) }
                    }) { Text("Delete everywhere", color = colors.error) }
                }
            },
        )
    }
}
