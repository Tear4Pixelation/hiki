package io.hiki.app.files

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.FileSymbols
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileRules

/** "File is too big": over 20 MB nothing is uploaded; another file can be chosen at once where a picker started it. */
@Composable
internal fun FileTooBigDialog(dialog: FileDialog.TooBig, onDismiss: () -> Unit) {
    ClaimEditorKeys()
    val chooseAnother = dialog.onChooseAnother
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(FileSymbols.UploadFile, contentDescription = null) },
        title = { Text("File is too big", textAlign = TextAlign.Center) },
        text = {
            Text(
                buildAnnotatedString {
                    appendName(dialog.name)
                    append(" is ${FileRules.sizeText(dialog.byteSize)}. Files can be up to ${FileRules.sizeText(FileRules.MAX_UPLOAD_BYTES)}.")
                },
            )
        },
        confirmButton = {
            FilledTonalButton(onClick = {
                onDismiss()
                chooseAnother?.invoke()
            }) { Text(if (chooseAnother != null) "Choose another file" else "OK") }
        },
        dismissButton = if (chooseAnother == null) null else ({ TextButton(onClick = onDismiss) { Text("Cancel") } }),
        modifier = Modifier.testTag(FileTestTags.TOO_BIG),
    )
}

/** "Rename file": the name without its ending, which stays; it changes on every page. */
@Composable
internal fun RenameFileDialog(controller: FilesController, dialog: FileDialog.Rename) {
    ClaimEditorKeys()
    val close = { controller.dialog = null }
    val stem = FileNames.stemOf(dialog.name)
    val ending = dialog.name.removePrefix(stem)
    val field = rememberTextFieldState(stem)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        field.edit { selectAll() }
    }
    val typed = field.text.toString()
    val newName = FileNames.clean(typed)?.let { FileNames.clean(if (it.endsWith(ending, ignoreCase = true) && ending.isNotEmpty()) it else it + ending) }
    val rename = {
        if (newName != null) {
            close()
            if (newName != dialog.name) controller.rename(dialog.fileId, newName)
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Rename file") },
        text = {
            TextField(
                state = field,
                // The dialog's own text style is smaller than a field's.
                textStyle = MaterialTheme.typography.bodyLarge,
                label = { Text("Name") },
                suffix = if (ending.isEmpty()) null else ({ Text(ending) }),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { rename() },
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).testTag(FileTestTags.RENAME_FIELD),
            )
        },
        confirmButton = { FilledTonalButton(onClick = rename, enabled = newName != null) { Text("Rename") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        modifier = Modifier.testTag(FileTestTags.RENAME),
    )
}

/** "Delete file?": says on which pages the chip stays behind, that saved versions lose it too, and that it is for good. */
@Composable
internal fun DeleteFileDialog(controller: FilesController, dialog: FileDialog.Delete) {
    ConfirmDeleteFileDialog(
        text = controller.deleteText(dialog.name, controller.entryOf(dialog.fileId)),
        onDelete = { controller.delete(dialog.fileId) },
        onDismiss = { controller.dialog = null },
    )
}

@Composable
internal fun ConfirmDeleteFileDialog(text: AnnotatedString, onDelete: () -> Unit, onDismiss: () -> Unit) {
    ClaimEditorKeys()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(FileSymbols.Delete, contentDescription = null) },
        title = { Text("Delete file?", textAlign = TextAlign.Center) },
        text = { Text(text) },
        confirmButton = {
            FilledTonalButton(onClick = {
                onDismiss()
                onDelete()
            }) { Text("Delete file") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        modifier = Modifier.testTag(FileTestTags.DELETE),
    )
}

/** The delete dialog's text for an Inbox item: the file is on no page. */
internal fun unusedDeleteText(name: String): AnnotatedString = buildAnnotatedString {
    appendName(name)
    append(" isn’t on any page. You can’t undo this.")
}

/** The delete dialog's text for [entry]; null: the list isn't there, so only what always holds is said. */
internal fun FilesController.deleteText(name: String, entry: FileEntry?): AnnotatedString = buildAnnotatedString {
    appendName(name)
    val pages = entry?.let(::pageTitlesOf).orEmpty()
    when {
        entry == null -> append(" will be deleted for everyone.")
        pages.isEmpty() && entry.onOtherPages -> append(" is on pages you can’t open or in the trash. Its chip stays there, marked as deleted.")
        pages.isEmpty() -> append(" isn’t on any page.")
        else -> {
            if (pages.size == 1) {
                append(" is on the page ")
                appendName(pages[0].second)
            } else {
                append(" is on ${pages.size} pages")
            }
            if (entry.onOtherPages) append(" and on others you can’t open or in the trash")
            append(if (pages.size == 1 && !entry.onOtherPages) ". Its chip stays there, marked as deleted." else ". Its chips stay there, marked as deleted.")
        }
    }
    if (entry != null && (entry.inSavedVersion || entry.pageIds.isNotEmpty() || entry.onOtherPages)) append(" It’s also gone from saved versions.")
    append(" You can’t undo this.")
}

private fun AnnotatedString.Builder.appendName(name: String) {
    withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(name) }
}
