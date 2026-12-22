package io.hiki.app.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.shell.rememberDefaultActionFocus
import androidx.compose.ui.focus.focusRequester

/** What the dialog's buttons do; null: the button isn't there. */
class UpdateDialogActions(
    /** Later / Close / OK / Done: closes it (Later: for the rest of the session). */
    val onDismiss: () -> Unit,
    /** Web: Update now and Try again. */
    val onUpdateNow: (() -> Unit)? = null,
    /** Opens a URL (Android's download, the desktop archive, the admin panel). */
    val onOpenUrl: (String) -> Unit = {},
    /** Desktop: copies the install command. */
    val onCopy: (String) -> Unit = {},
)

/**
 * "Update Hiki to keep syncing" and its states (docs/update-flow.md §4.4, mockups/update-flow.html): an M3 basic dialog
 * with a hero icon, the confirming action a FilledTonalButton, the others TextButtons. While updating it has no
 * buttons and can't be dismissed (the page restarts by itself).
 */
@Composable
fun UpdateDialog(state: UpdateDialogState, actions: UpdateDialogActions, dismissable: Boolean = true) {
    var stepsShown by remember { mutableStateOf(false) }
    val updating = state is UpdateDialogState.Updating
    val defaultActionFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = { if (!updating && dismissable) actions.onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !updating && dismissable, dismissOnClickOutside = !updating && dismissable),
        modifier = Modifier.testTag("update-dialog"),
        icon = {
            val (icon, tint) = when (state) {
                is UpdateDialogState.Failed -> MaterialSymbols.CloudOffSize24 to MaterialTheme.colorScheme.error
                is UpdateDialogState.ServerOutOfDate -> MaterialSymbols.Dns to MaterialTheme.colorScheme.secondary
                else -> FontSymbols.SystemUpdate to MaterialTheme.colorScheme.secondary
            }
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
        },
        title = { Text(UpdateTexts.title(state), textAlign = TextAlign.Center) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(UpdateTexts.body(state, stepsShown), modifier = Modifier.testTag("update-dialog-body"))
                when (state) {
                    is UpdateDialogState.OutOfDate -> {
                        val action = state.action
                        if (stepsShown && action is UpdateAction.DesktopSteps) {
                            DesktopSteps(state, action, actions)
                        } else {
                            VersionRows(
                                listOf(
                                    Triple(IdentitySymbols.Computer, "This device", UpdateTexts.releaseLine(state.app)),
                                    Triple(MaterialSymbols.Dns, state.server.host, UpdateTexts.releaseLine(state.server.release)),
                                ),
                            )
                        }
                    }
                    is UpdateDialogState.ServerOutOfDate -> VersionRows(
                        listOf(
                            Triple(IdentitySymbols.Computer, "This device", UpdateTexts.releaseLine(state.app)),
                            Triple(MaterialSymbols.Dns, state.server.host, UpdateTexts.releaseLine(state.server.release)),
                        ),
                    )
                    is UpdateDialogState.Updating -> UpdatingProgress(state)
                    is UpdateDialogState.Failed -> Unit
                }
                UpdateTexts.note(state)?.let { note ->
                    Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            val confirm: Pair<String, () -> Unit>? = when (state) {
                is UpdateDialogState.OutOfDate -> when (val action = state.action) {
                    UpdateAction.UpdateNow -> actions.onUpdateNow?.let { "Update now" to it }
                    is UpdateAction.DownloadAndroid -> "Download update" to { actions.onOpenUrl(action.url) }
                    is UpdateAction.DesktopSteps -> if (stepsShown) "Done" to actions.onDismiss else "How to update" to { stepsShown = true }
                    UpdateAction.AskServerAdmin -> "OK" to actions.onDismiss
                }
                is UpdateDialogState.Failed -> actions.onUpdateNow?.let { "Try again" to it }
                is UpdateDialogState.ServerOutOfDate ->
                    state.adminPanelUrl?.let { url -> "Open admin panel" to { actions.onOpenUrl(url) } } ?: ("OK" to actions.onDismiss)
                is UpdateDialogState.Updating -> null
            }
            confirm?.let { (label, onClick) ->
                FilledTonalButton(onClick = onClick, modifier = Modifier.focusRequester(defaultActionFocus).testTag("update-dialog-confirm")) {
                    val action = (state as? UpdateDialogState.OutOfDate)?.action
                    if (action is UpdateAction.DownloadAndroid) {
                        Icon(ShareSymbols.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(label)
                }
            }
        },
        dismissButton = {
            val dismissLabel = when (state) {
                is UpdateDialogState.Updating -> null
                is UpdateDialogState.ServerOutOfDate -> if (state.adminPanelUrl != null) "Close" else null
                is UpdateDialogState.OutOfDate -> if (state.action == UpdateAction.AskServerAdmin || !dismissable) null else "Later"
                is UpdateDialogState.Failed -> if (dismissable) "Later" else null
            }
            dismissLabel?.let { label ->
                TextButton(onClick = actions.onDismiss, modifier = Modifier.testTag("update-dialog-later")) { Text(label) }
            }
        },
    )
}

/** This device's and the server's release: a connected list (2 dp gaps, 16 dp outer and 4 dp inner corners). */
@Composable
private fun VersionRows(rows: List<Triple<ImageVector, String, String>>) {
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEachIndexed { index, (icon, headline, supporting) ->
            ConnectedRow(segmentShape(index, rows.size)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
                Column(Modifier.weight(1f)) {
                    Text(headline, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    Text(supporting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ConnectedRow(shape: Shape, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, shape)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

private fun segmentShape(index: Int, count: Int): Shape {
    val outer = 16.dp
    val inner = 4.dp
    return RoundedCornerShape(
        topStart = if (index == 0) outer else inner,
        topEnd = if (index == 0) outer else inner,
        bottomStart = if (index == count - 1) outer else inner,
        bottomEnd = if (index == count - 1) outer else inner,
    )
}

/** The desktop's "How to update": download the archive, run the install script from it, restart. */
@Composable
private fun DesktopSteps(state: UpdateDialogState.OutOfDate, action: UpdateAction.DesktopSteps, actions: UpdateDialogActions) {
    val version = state.server.release.version
    if (action.installKind != DesktopInstallKind.Script) {
        Text(
            "Install ${if (version != null) "Hiki $version" else "the new version of Hiki"} the way you installed this one, then open it again.",
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    val archive = UpdateTexts.desktopArchiveName(version)
    val command = UpdateTexts.desktopInstallCommand(version)
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        StepRow(1, 0) {
            Text(
                if (action.downloadUrl != null) "Download $archive" else "Get $archive from whoever runs ${state.server.host}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            action.downloadUrl?.let { url ->
                IconButton(onClick = { actions.onOpenUrl(url) }, modifier = Modifier.testTag("update-desktop-download")) {
                    Icon(ShareSymbols.Download, contentDescription = "Download")
                }
            }
        }
        StepRow(2, 1) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("In a terminal, in the download folder:", style = MaterialTheme.typography.bodyMedium)
                SelectionContainer {
                    Text(
                        command,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            IconButton(onClick = { actions.onCopy(command) }, modifier = Modifier.testTag("update-desktop-copy")) {
                Icon(ShareSymbols.ContentCopy, contentDescription = "Copy")
            }
        }
        StepRow(3, 2) {
            Text("Quit Hiki and open it again. Your pages are kept.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun StepRow(number: Int, index: Int, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, segmentShape(index, 3))
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            number.toString(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            textAlign = TextAlign.Center,
            modifier = Modifier.size(24.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(12.dp)).padding(top = 4.dp),
        )
        content()
    }
}

/** The download's wavy determinate bar (full while restarting: no animation) and "Downloading · 2.6 of 4.9 MB". */
@Composable
private fun UpdatingProgress(state: UpdateDialogState.Updating) {
    val fraction = when {
        state.restarting -> 1f
        state.totalBytes > 0 -> (state.loadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
        else -> 0f
    }
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LinearWavyProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().testTag("update-progress"))
        Row(Modifier.fillMaxWidth()) {
            Text(
                if (state.restarting) "Restarting" else "Downloading",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            UpdateTexts.progress(state.loadedBytes, state.totalBytes)?.takeIf { !state.restarting }?.let { amount ->
                Text(amount, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}
