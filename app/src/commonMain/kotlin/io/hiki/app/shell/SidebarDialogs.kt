package io.hiki.app.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.ui.menu.TextFieldContextMenuArea

/** Rename dialog (F2 / "Rename"). The title is pre-selected; Enter confirms. */
@Composable
internal fun RenamePageDialog(initialTitle: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    val textFieldState = rememberTextFieldState(initialTitle, TextRange(0, initialTitle.length))
    val focusRequester = remember { FocusRequester() }
    // Hardware Enter and the IME action can both arrive for one key press; confirm only once.
    var isConfirmed by remember { mutableStateOf(false) }
    val confirm = {
        if (!isConfirmed) {
            isConfirmed = true
            onConfirm(textFieldState.text.toString())
        }
    }
    LaunchedEffect(Unit) {
        // The dialog's window is attached in the frame after composition; focus it only then.
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename page") },
        text = {
            TextFieldContextMenuArea(
                state = textFieldState,
                focusRequester = focusRequester,
                afterEdit = { text, caret -> text.replace('\n', ' ') to caret },
            ) {
                OutlinedTextField(
                    state = textFieldState,
                    label = { Text("Title") },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    onKeyboardAction = { confirm() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
                            if (isEnter && event.type == KeyEventType.KeyDown) {
                                confirm()
                                true
                            } else {
                                false
                            }
                        },
                )
            }
        },
        confirmButton = {
            FilledTonalButton(onClick = confirm) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
