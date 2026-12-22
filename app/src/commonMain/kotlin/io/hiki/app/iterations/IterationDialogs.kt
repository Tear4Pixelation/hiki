package io.hiki.app.iterations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.DialogLede
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.ShareEntryHost
import io.hiki.app.sharing.ShareSmallDialogFrame
import io.hiki.app.sharing.ShareZoneEntryScope
import io.hiki.app.sharing.shareRowEntry
import io.hiki.app.sharing.shareZoneEntry
import io.hiki.app.ui.menu.TextFieldContextMenuArea
import io.hiki.core.iterations.IterationLimits

object IterationDialogTags {
    const val SAVE = "iterations-save-dialog"
    const val SAVE_FIELD = "iterations-save-field"
    const val SAVE_CONFIRM = "iterations-save-confirm"
    const val REVIEW = "iterations-save-review"
    const val RESTORE = "iterations-restore-dialog"
    const val RESTORE_CONFIRM = "iterations-restore-confirm"
    const val RESTORE_ROWS = "iterations-restore-rows"
    const val EDIT = "iterations-edit-dialog"
    const val EDIT_FIELD = "iterations-edit-field"
    const val EDIT_CONFIRM = "iterations-edit-confirm"
    const val DELETE = "iterations-delete-dialog"
    const val DELETE_CONFIRM = "iterations-delete-confirm"
    const val OFFLINE = "iterations-offline-dialog"
    const val CANCEL = "iterations-dialog-cancel"
}

/** The open dialog of [controller], if any (docs/ui-iterations.md §2, §3, §6). */
@Composable
fun IterationDialogs(controller: IterationsController) {
    when (val dialog = controller.dialog) {
        IterationDialog.Save -> SaveIterationDialog(controller)
        is IterationDialog.Restore -> RestoreIterationDialog(controller, dialog)
        is IterationDialog.EditMessage -> EditMessageDialog(controller, dialog)
        is IterationDialog.Delete -> DeleteIterationDialog(controller, dialog)
        IterationDialog.NotAvailableOffline -> NotAvailableOfflineDialog(controller)
        null -> Unit
    }
}

/**
 * A dialog of the feature: the share dialogs' small frame (M3 basic dialog, ShareEntry.kt's opening), Esc and the scrim
 * dismiss; on phones docked above the on-screen keyboard (its centring box ends at the keyboard's top).
 */
@Composable
private fun IterationDialogFrame(
    title: String,
    onDismiss: () -> Unit,
    testTag: String,
    icon: ImageVector? = null,
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
    body: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val keyboard = io.hiki.app.platform.onScreenKeyboardBottomInset()
        // Phones: docked to the bottom, right on the keyboard (user, 2026-12-11); wider windows: centred.
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = keyboard)) {
            val docked = maxWidth < IterationsMetrics.PhoneWidth
            ShareEntryHost(loaded = true) {
                ShareSmallDialogFrame(
                    title = title,
                    onDismiss = onDismiss,
                    icon = icon,
                    testTag = testTag,
                    docked = docked,
                    modifier = Modifier
                        .shareZoneEntry(0)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                                onDismiss()
                                true
                            } else {
                                false
                            }
                        },
                    actions = actions,
                    body = body,
                )
            }
        }
    }
}

/** A dialog's note row (`cloud_off`, offline). */
@Composable
private fun NoteRow(icon: ImageVector, text: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHighest).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

/**
 * The message field (one line, at most 500 characters, Enter confirms when [canConfirm]); focused once the dialog's
 * window is there, so the keyboard comes up on touch.
 */
@Composable
private fun MessageField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    supporting: String?,
    canConfirm: Boolean,
    onConfirm: () -> Unit,
    testTag: String,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    TextFieldContextMenuArea(state = state, focusRequester = focusRequester, afterEdit = { text, caret -> text.replace('\n', ' ') to caret }) {
        OutlinedTextField(
            state = state,
            label = { Text("Message") },
            placeholder = { Text("What changed?") },
            lineLimits = TextFieldLineLimits.SingleLine,
            inputTransformation = InputTransformation.maxLength(IterationLimits.MAX_MESSAGE_LENGTH),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { if (canConfirm) onConfirm() },
            supportingText = {
                Row(Modifier.fillMaxWidth()) {
                    Text(supporting.orEmpty(), modifier = Modifier.weight(1f))
                    Text("${state.text.length} / ${IterationLimits.MAX_MESSAGE_LENGTH}")
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onPreviewKeyEvent { event ->
                    val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
                    if (isEnter && event.type == KeyEventType.KeyDown) {
                        if (canConfirm) onConfirm()
                        true
                    } else {
                        false
                    }
                }
                .testTag(testTag),
        )
    }
}

/**
 * Save iteration (§2): the required message, what changed since the last iteration with Review changes, the offline
 * note; Cancel · Save (Save anyway without changes), Save disabled until a message is typed.
 */
@Composable
private fun SaveIterationDialog(controller: IterationsController) {
    val state = rememberTextFieldState()
    val canSave = controller.canSave(state.text.toString())
    var confirmed by remember { mutableStateOf(false) }
    val save = {
        if (!confirmed && controller.canSave(state.text.toString())) {
            confirmed = true
            controller.save(state.text.toString())
        }
    }
    val now = controller.nowState
    val noChanges = now is NowState.Changes && now.diff.isEmpty
    val dismiss = { controller.dialog = null }
    IterationDialogFrame(
        title = "Save iteration",
        onDismiss = dismiss,
        testTag = IterationDialogTags.SAVE,
        actions = {
            DialogTextButton("Cancel", dismiss, modifier = Modifier.testTag(IterationDialogTags.CANCEL))
            ConfirmButton(if (noChanges) "Save anyway" else "Save", onClick = save, enabled = canSave, modifier = Modifier.testTag(IterationDialogTags.SAVE_CONFIRM))
        },
    ) {
        ShareZoneEntryScope(0) {
            Column(Modifier.shareRowEntry().padding(horizontal = 16.dp)) {
                MessageField(state, supporting = "Required", canConfirm = canSave, onConfirm = save, testTag = IterationDialogTags.SAVE_FIELD)
            }
        }
        ShareZoneEntryScope(1) {
            Column(Modifier.shareZoneEntry(1).padding(horizontal = 16.dp, vertical = 4.dp)) {
                ChangeBox(controller, now)
                if (!controller.online) NoteRow(IterationSymbols.CloudOff, "You’re offline. The iteration saves when you’re online, and will include changes others make until then.")
            }
        }
    }
}

/** The Save dialog's "Since “…”: 2 changed · 1 added" with Review changes, and the scope line. */
@Composable
private fun ChangeBox(controller: IterationsController, now: NowState) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerHighest).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val (line, review) = when (now) {
                NowState.Loading -> "Comparing with the last iteration…" to false
                NowState.NoIterations -> "The first iteration of this page" to false
                is NowState.Unavailable -> "Changes since “${IterationTexts.title(now.since)}” aren’t known offline" to false
                is NowState.Changes -> if (now.diff.isEmpty) {
                    "No changes since “${IterationTexts.title(now.since)}”" to false
                } else {
                    "Since “${IterationTexts.title(now.since)}”: ${IterationTexts.summary(now.diff.summary)}" to true
                }
            }
            Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            if (review) {
                TextButton(onClick = controller::reviewChanges, modifier = Modifier.testTag(IterationDialogTags.REVIEW)) {
                    Text("Review changes", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Text("This page only. Database rows are kept as their values.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

/**
 * Restore this iteration? (§6): where the page goes back to, that the current state is saved first and Undo works, the
 * rows checkbox when rows changed; Cancel · Restore (FilledTonal).
 */
@Composable
private fun RestoreIterationDialog(controller: IterationsController, dialog: IterationDialog.Restore) {
    val entry = controller.entry(dialog.iterationId)
    var withRows by remember(dialog) { mutableStateOf(false) }
    val dismiss = { controller.dialog = null }
    if (entry == null) {
        LaunchedEffect(Unit) { controller.dialog = null }
        return
    }
    val rows = controller.restoreRowCount ?: 0
    IterationDialogFrame(
        title = "Restore this iteration?",
        onDismiss = dismiss,
        testTag = IterationDialogTags.RESTORE,
        icon = IterationSymbols.Restore,
        actions = {
            DialogTextButton("Cancel", dismiss, modifier = Modifier.testTag(IterationDialogTags.CANCEL))
            ConfirmButton("Restore", onClick = { controller.restore(dialog.iterationId, withRows) }, modifier = Modifier.testTag(IterationDialogTags.RESTORE_CONFIRM))
        },
    ) {
        ShareZoneEntryScope(0) {
            DialogLede(
                "The page goes back to **${IterationTexts.title(entry)}** (${IterationTexts.dayAndTime(entry.createdAt, controller.nowMillis())}). The current state is saved first as an iteration, and Undo works.",
                modifier = Modifier.shareRowEntry(),
            )
            Spacer(Modifier.height(12.dp))
            DialogLede("Comments stay. People editing now keep what they type.", modifier = Modifier.shareRowEntry())
        }
        ShareZoneEntryScope(1) {
            Column(Modifier.shareZoneEntry(1).padding(horizontal = 16.dp)) {
                if (rows > 0) {
                    Row(
                        Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(role = Role.Checkbox) { withRows = !withRows }
                            .padding(end = 16.dp, top = 4.dp, bottom = 8.dp)
                            .testTag(IterationDialogTags.RESTORE_ROWS),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Checkbox(checked = withRows, onCheckedChange = null, modifier = Modifier.padding(12.dp).size(24.dp))
                        Column(Modifier.padding(top = 12.dp)) {
                            Text("Also restore values of $rows changed ${if (rows == 1) "row" else "rows"}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                "Rows are pages: the change shows wherever they appear. Computed values follow.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (!controller.online) NoteRow(IterationSymbols.CloudOff, "You’re offline. The restore applies here now and syncs when you’re online.")
            }
        }
    }
}

/** Edit message: the field with the current message selected; Cancel · Save. */
@Composable
private fun EditMessageDialog(controller: IterationsController, dialog: IterationDialog.EditMessage) {
    val entry = controller.entry(dialog.iterationId)
    val initial = entry?.message.orEmpty()
    val state = rememberTextFieldState(initial, TextRange(0, initial.length))
    val canSave = controller.canSave(state.text.toString())
    val dismiss = { controller.dialog = null }
    val save = { if (canSave) controller.editMessage(dialog.iterationId, state.text.toString()) }
    IterationDialogFrame(
        title = "Edit message",
        onDismiss = dismiss,
        testTag = IterationDialogTags.EDIT,
        actions = {
            DialogTextButton("Cancel", dismiss, modifier = Modifier.testTag(IterationDialogTags.CANCEL))
            ConfirmButton("Save", onClick = save, enabled = canSave, modifier = Modifier.testTag(IterationDialogTags.EDIT_CONFIRM))
        },
    ) {
        ShareZoneEntryScope(0) {
            Column(Modifier.shareRowEntry().padding(horizontal = 16.dp)) {
                MessageField(state, supporting = "Required", canConfirm = canSave, onConfirm = save, testTag = IterationDialogTags.EDIT_FIELD)
            }
        }
    }
}

/** Delete this iteration? (the seam has no undo for deletes, so it asks first); Cancel · Delete (error tonal). */
@Composable
private fun DeleteIterationDialog(controller: IterationsController, dialog: IterationDialog.Delete) {
    val entry = controller.entry(dialog.iterationId)
    val dismiss = { controller.dialog = null }
    IterationDialogFrame(
        title = "Delete this iteration?",
        onDismiss = dismiss,
        testTag = IterationDialogTags.DELETE,
        icon = IterationSymbols.Delete,
        actions = {
            DialogTextButton("Cancel", dismiss, modifier = Modifier.testTag(IterationDialogTags.CANCEL))
            ConfirmButton("Delete", onClick = { controller.delete(dialog.iterationId) }, destructive = true, modifier = Modifier.testTag(IterationDialogTags.DELETE_CONFIRM))
        },
    ) {
        ShareZoneEntryScope(0) {
            DialogLede(
                "**${entry?.let(IterationTexts::title).orEmpty()}** goes from the list for everyone. The page itself doesn’t change.",
                modifier = Modifier.shareRowEntry(),
            )
        }
    }
}

@Composable
private fun NotAvailableOfflineDialog(controller: IterationsController) {
    val dismiss = { controller.dialog = null }
    IterationDialogFrame(
        title = "Not available offline",
        onDismiss = dismiss,
        testTag = IterationDialogTags.OFFLINE,
        icon = IterationSymbols.CloudOff,
        actions = { ConfirmButton("OK", onClick = dismiss) },
    ) {
        ShareZoneEntryScope(0) {
            DialogLede(
                "Connect to view this iteration. Iterations you opened before, and the newest three of each page, stay on this device.",
                modifier = Modifier.shareRowEntry(),
            )
        }
    }
}
