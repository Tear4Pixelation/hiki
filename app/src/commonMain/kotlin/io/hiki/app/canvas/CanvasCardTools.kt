package io.hiki.app.canvas

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CommentBarAction
import io.hiki.app.editor.EditorGeometry
import io.hiki.app.editor.FormattingBar
import io.hiki.app.editor.FormattingBarDock
import io.hiki.app.editor.InlineMenuAnchor
import io.hiki.app.editor.InlineMenuOverlay
import io.hiki.app.editor.LinkPickerMenu
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.onScreenKeyboardInsetIn
import kotlin.math.roundToInt

/** Test tag of the formatting bar over an edited canvas card. */
const val CANVAS_FORMATTING_BAR_TAG = "canvas-formatting-bar"

/**
 * The editor's tools over the edited card (docs/canvas.md §4.2, C1 gap; the way embeds get the host editor's tools):
 * the formatting bar above the selected text (desktop) or docked at the bottom while a card is edited (phone, as the
 * editor's touch bar), the slash / `[[` / `@` menus at the caret, and Ctrl/⌘+K's link picker. Their positions come from
 * the edited card's [geometry] (its fields' text layouts, inside the plane's scaled layer) mapped into [box], the
 * canvas's own coordinates; they follow panning and zooming.
 */
@Composable
internal fun BoxScope.CanvasCardTools(
    editor: PageEditorState,
    geometry: EditorGeometry,
    camera: CanvasCamera,
    box: () -> LayoutCoordinates?,
    pages: List<LinkablePage>,
    phone: Boolean,
    comment: CommentBarAction?,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
) {
    // The `[[` menu offers the workspace's pages, as in a page (PageEditor sets the same).
    SideEffect { editor.linkCandidates = pages }
    if (phone) {
        val dock = remember(editor) { FormattingBarDock(offersInsert = false) }
        FormattingBar(
            editor = editor,
            pages = pages,
            compact = true,
            dock = dock,
            onUndo = onUndo,
            onRedo = onRedo,
            comment = comment,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = onScreenKeyboardInsetIn(box()))
                .padding(horizontal = 8.dp, vertical = 12.dp)
                .testTag(CANVAS_FORMATTING_BAR_TAG),
        )
    } else if (editor.hasSelection && editor.activeBlockId != null) {
        Box(
            Modifier.fillMaxSize().layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    // Read during placement: follows the camera and the selection.
                    camera.zoom
                    camera.panX
                    camera.panY
                    val selection = selectionRect(editor, geometry, box()) ?: return@layout
                    val margin = 16.dp.roundToPx()
                    val gap = 8.dp.roundToPx()
                    val x = (selection.center.x - placeable.width / 2f).roundToInt().coerceIn(margin, (constraints.maxWidth - placeable.width - margin).coerceAtLeast(margin))
                    val above = selection.top.roundToInt() - placeable.height - gap
                    placeable.place(x, if (above >= gap) above else selection.bottom.roundToInt() + gap)
                }
            },
        ) {
            FormattingBar(
                editor = editor,
                pages = pages,
                compact = false,
                onUndo = onUndo,
                onRedo = onRedo,
                comment = comment,
                modifier = Modifier.testTag(CANVAS_FORMATTING_BAR_TAG),
            )
        }
    }
    // The slash menu, `[[` and `@`: below the caret's line in the card (above it when there is no room).
    InlineMenuOverlay(
        editor = editor,
        anchor = {
            camera.zoom
            camera.panX
            camera.panY
            caretAnchor(editor, geometry, box(), editor.inlineMenu?.start)?.let { InlineMenuAnchor(it.left, it.top, it.bottom) }
        },
        bottomLimit = { null },
    )
    // Ctrl/⌘+K with text selected (and the bar's Link): the picker under the selection.
    if (editor.isLinkPickerOpen) {
        val selection = selectionRect(editor, geometry, box())
        LinkPickerMenu(
            editor = editor,
            pages = pages,
            expanded = true,
            onClose = editor::closeLinkPicker,
            offset = IntOffset((selection?.left ?: 0f).roundToInt(), ((selection?.bottom ?: 0f) + with(LocalDensity.current) { 6.dp.toPx() }).roundToInt()),
        )
    }
}

/** The selected text's bounds in the active field, in [box] coordinates (through the plane's scale). */
private fun selectionRect(editor: PageEditorState, geometry: EditorGeometry, box: LayoutCoordinates?): Rect? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val activeId = editor.activeBlockId ?: return null
    val selection = editor.blockField.selection
    if (selection.collapsed) return null
    val entry = geometry.find(activeId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val length = layout.layoutInput.text.length
    val end = entry.layoutOffsetOf(selection.max, layout).coerceIn(0, length)
    val start = entry.layoutOffsetOf(selection.min, layout).coerceIn(0, end)
    val bounds = layout.getPathForRange(start, end).getBounds()
    val topLeft = container.localPositionOf(text, Offset(bounds.left, bounds.top))
    val bottomRight = container.localPositionOf(text, Offset(bounds.right, bounds.bottom))
    return Rect(topLeft, bottomRight)
}

/** The caret's box at raw [offset] (the menu's trigger) of the active field, in [box] coordinates. */
private fun caretAnchor(editor: PageEditorState, geometry: EditorGeometry, box: LayoutCoordinates?, offset: Int?): Rect? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val menu = editor.inlineMenu ?: return null
    val entry = geometry.find(menu.blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val caret = layout.getCursorRect(entry.layoutOffsetOf(offset ?: menu.start, layout).coerceIn(0, layout.layoutInput.text.length))
    val topLeft = container.localPositionOf(text, Offset(caret.left, caret.top))
    val bottomRight = container.localPositionOf(text, Offset(caret.right, caret.bottom))
    return Rect(topLeft, bottomRight)
}
