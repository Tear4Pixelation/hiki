package io.hiki.app.editor

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.ui.PopoverKeyGuard

/** Test tag of the editor's popover focus sink. */
const val POPOVER_FOCUS_SINK_TAG = "popover-focus-sink"

/**
 * While a popover [claims][PopoverKeyGuard] the editor's keys, the editor's own focus moves off its text field onto
 * this sink (scheduler review round 1 follow-up: "Backspace can still delete newlines").
 *
 * Filtering key events was not enough: on the web the block field keeps its browser text input (the hidden DOM input
 * the browser edits), so a Backspace the browser applies there — a `beforeinput` deletion, not a Compose key event —
 * still edited the page and merged lines; on every platform the field also stayed the window's focused text field.
 * With the focus here, the block field's text input session ends: nothing typed can reach the page. The sink is no text
 * field and its keys pass the editor's guard (dropped). When the popover goes and the focus is still here, the block
 * field (or the selection's field) takes it back; a click elsewhere that took the focus keeps it.
 */
@Composable
internal fun PopoverFocusSink(editor: PageEditorState, guard: PopoverKeyGuard?, linkPickerOpen: Boolean = false) {
    if (guard == null) return
    val sink = remember { FocusRequester() }
    var sinkFocused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .size(1.dp)
            .focusRequester(sink)
            .onFocusChanged { sinkFocused = it.isFocused }
            .focusable()
            .testTag(POPOVER_FOCUS_SINK_TAG),
    )
    // The link picker (Ctrl/Cmd+K: editor.isLinkPickerOpen; the context menu's Link…: [linkPickerOpen]) links the block
    // field's selection: the field keeps its focus and selection while it is open (its keys are still dropped by the
    // guard), exactly as before. So do the formatting bar's own menus: the bar and its menus are gone without a selection.
    val claimed = guard.isClaimed && !guard.keepsSelection && !editor.isLinkPickerOpen && !linkPickerOpen
    LaunchedEffect(claimed) {
        if (claimed) {
            // Only the editor's own text field gives its focus up: never a picker's search field or any other field.
            if (editor.isBlockFieldFocused) runCatching { sink.requestFocus() }
        } else if (sinkFocused) {
            editor.requestFieldFocus()
        }
    }
}
