package io.hiki.app.editor

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CalloutSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.platform.isExternalKeyboardConnected
import io.hiki.app.platform.holdKeyboardForTap
import io.hiki.app.platform.onScreenKeyboardBottomInset
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.shortcutLabel
import io.hiki.core.editing.InlineFormat

/*
 * The formatting bar docked above the on-screen keyboard (docs/ui-formatting-bar.md "Docked on touch"; approved mockup
 * mockups/phone-bars.html, V1, 2026-12-23). Phones: two pages in the first segment (› and ‹) and, beside it, + and Hide
 * keyboard, always in the same places. Tablets: everything in one bar.
 */

/** From this width everything fits in one docked bar; below it the first segment has two pages. */
val DockedBarSinglePageWidth = 680.dp

/** The first segment's inner width on phones: Turn into 56, four buttons of 40, four gaps of 4. */
private val DockedPageWidth = 232.dp

/** Turn into and Indent: an icon and ▾. Indent keeps this width without its ▾, so nothing moves when a block is indented. */
private val MenuButtonWidth = 56.dp

const val DOCKED_NEXT_TAG = "bar-next"
const val DOCKED_BACK_TAG = "bar-back"
const val DOCKED_INDENT_TAG = "bar-indent"
const val DOCKED_INSERT_TAG = "bar-insert"
const val DOCKED_KEYBOARD_TAG = "bar-keyboard"

/** What a docked bar remembers: which page shows, whether + is open. [offersInsert] false: no + (a canvas's cards). */
@Stable
class FormattingBarDock(val offersInsert: Boolean = true) {
    internal var showsSecondPage by mutableStateOf(false)

    var isInsertOpen by mutableStateOf(false)
        private set

    /** Where the entry goes: the caret when + was tapped (the menu's own field takes the focus after that). */
    internal var insertOffset = 0
        private set

    /** Whether the menu's field takes the focus: only if the keyboard was up, else opening the menu would raise it. */
    internal var insertTakesFocus = false
        private set

    /** The + button in the window: the menu opens above it. */
    internal var insertButton by mutableStateOf<Rect?>(null)

    internal fun openInsert(editor: PageEditorState, keyboardShown: Boolean) {
        editor.closeInlineMenu()
        insertOffset = editor.blockField.selection.max
        insertTakesFocus = keyboardShown
        // Web: the menu's field is composed in the next frame, too late for iOS to count it as part of this tap.
        if (keyboardShown) holdKeyboardForTap()
        isInsertOpen = true
    }

    fun closeInsert() {
        isInsertOpen = false
    }
}

/** Whether an on-screen keyboard covers part of the window. */
@Composable
internal fun isOnScreenKeyboardShown(): Boolean =
    onScreenKeyboardBottomInset() > 0.dp || WindowInsets.ime.getBottom(LocalDensity.current) > 0

/** How much of [box]'s bottom the on-screen keyboard covers: the window's inset less what lies below [box]. */
@Composable
internal fun onScreenKeyboardInsetIn(box: LayoutCoordinates?): Dp {
    val windowInset = onScreenKeyboardBottomInset()
    val attached = box?.takeIf { it.isAttached }
    if (windowInset == 0.dp || attached == null) return windowInset
    val belowBox = attached.findRootCoordinates().size.height - attached.localToRoot(Offset(0f, attached.size.height.toFloat())).y
    return (windowInset - with(LocalDensity.current) { belowBox.coerceAtLeast(0f).toDp() }).coerceAtLeast(0.dp)
}

/** The docked bar's two segments ([FormattingBar] with a dock). */
@Composable
internal fun DockedFormattingBar(
    editor: PageEditorState,
    pages: List<LinkablePage>,
    dock: FormattingBarDock,
    compact: Boolean,
    comment: CommentBarAction?,
    onCopy: () -> Unit,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val canChangeBlocks = editor.activeBlockId != null || editor.multiSelection != null
    val canFormat = editor.canFormatText
    val canLink = canFormat && (editor.hasSelection || editor.isInsideLink())
    val menuPlacement = HikiMenuPlacement.AboveDockedBar

    @Composable
    fun FirstButtons() {
        BlockKindButton(editor, compact, enabled = canChangeBlocks, menuPlacement = menuPlacement)
        FormatButton(editor, InlineFormat.Bold, EditorSymbols.FormatBold, "Bold", shortcutLabel("B"), canFormat)
        FormatButton(editor, InlineFormat.Italic, EditorSymbols.FormatItalic, "Italic", shortcutLabel("I"), canFormat)
        if (!compact) {
            FormatButton(editor, InlineFormat.Strikethrough, EditorSymbols.FormatStrikethrough, "Strikethrough", shortcutLabel("X", shift = true), canFormat)
            FormatButton(editor, InlineFormat.Code, EditorSymbols.Code, "Inline code", shortcutLabel("E"), canFormat)
        }
        LinkButton(editor, pages, enabled = canLink, menuPlacement = menuPlacement)
    }

    Row(modifier, horizontalArrangement = Arrangement.spacedBy(ToolbarGap)) {
        Toolbar(isLeading = true) {
            if (compact) {
                PagedButtons(
                    showsSecond = dock.showsSecondPage,
                    first = {
                        FirstButtons()
                        BarIconButton(ShareSymbols.ChevronRight, "More tools", enabled = true, onClick = { dock.showsSecondPage = true }, modifier = Modifier.testTag(DOCKED_NEXT_TAG))
                    },
                    second = {
                        BarIconButton(io.hiki.app.icons.PropertySymbols.ChevronLeft, "Back", enabled = true, onClick = { dock.showsSecondPage = false }, modifier = Modifier.testTag(DOCKED_BACK_TAG))
                        IndentButton(editor, enabled = canChangeBlocks)
                        BarIconButton(EditorSymbols.Undo, "Undo", enabled = true, onClick = onUndo)
                        if (comment != null) {
                            CommentBarButton(comment, iconOnly = true)
                        } else {
                            FormatButton(editor, InlineFormat.Code, EditorSymbols.Code, "Inline code", shortcutLabel("E"), canFormat)
                        }
                        DockedMoreButton(editor, compact = true, onCopy = onCopy)
                    },
                )
            } else {
                FirstButtons()
                IndentButton(editor, enabled = canChangeBlocks)
                if (comment != null) CommentBarButton(comment, iconOnly = true)
                DockedMoreButton(editor, compact = false, onCopy = onCopy)
            }
        }
        Toolbar(isLeading = false) {
            if (dock.offersInsert) InsertButton(editor, dock)
            if (!isExternalKeyboardConnected()) KeyboardButton(editor)
        }
    }
}

/** Two pages of buttons in one place and at one width, sliding sideways between them. */
@Composable
private fun PagedButtons(showsSecond: Boolean, first: @Composable RowScope.() -> Unit, second: @Composable RowScope.() -> Unit) {
    val slide = MaterialTheme.motionScheme.fastSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val reducedMotion = LocalReducedMotion.current
    AnimatedContent(
        targetState = showsSecond,
        transitionSpec = {
            if (reducedMotion) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                val direction = if (targetState) 1 else -1
                slideInHorizontally(slide) { width -> width * direction } togetherWith slideOutHorizontally(slide) { width -> -width * direction } using
                    SizeTransform(clip = true) { _, _ -> snap() }
            }
        },
    ) { secondShown ->
        Row(
            // At least: a pressed button's spring still widens the bar, as everywhere.
            Modifier.widthIn(min = DockedPageWidth),
            horizontalArrangement = Arrangement.spacedBy(ButtonSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (secondShown) second() else first()
        }
    }
}

/**
 * Indent. While the block isn't indented there is nothing to undo, so a tap indents; once it is, the button gets a ▾ and
 * opens Outdent and Indent, which stay open for several levels in a row.
 */
@Composable
private fun IndentButton(editor: PageEditorState, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    val indented = editor.isIndented
    val offersBoth = open || indented
    Box {
        BarButton(
            tooltip = if (offersBoth) "Indent or outdent" else "Indent",
            onClick = { if (offersBoth) open = true else editor.indent(outdent = false) },
            enabled = enabled,
            selected = open,
            modifier = Modifier.testTag(DOCKED_INDENT_TAG),
        ) {
            Row(Modifier.width(MenuButtonWidth), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(CalloutSymbols.FormatIndentIncrease, contentDescription = if (offersBoth) "Indent or outdent" else "Indent")
                if (offersBoth) Icon(EditorSymbols.ArrowDropDown, contentDescription = null)
            }
        }
        HikiMenu(
            expanded = open,
            onDismissRequest = { open = false; editor.requestFieldFocus() },
            placement = HikiMenuPlacement.AboveDockedBar,
            keepsEditorSelection = true,
        ) {
            group {
                item(text = "Outdent", leadingIcon = menuIcon(CalloutSymbols.FormatIndentDecrease), enabled = indented, onClick = { editor.indent(outdent = true) })
                item(text = "Indent", leadingIcon = menuIcon(CalloutSymbols.FormatIndentIncrease), onClick = { editor.indent(outdent = false) })
            }
        }
    }
}

/** ⋮ of the docked bar: what the bar has no room for. Undo is on the bar, Redo in the top bar. */
@Composable
private fun DockedMoreButton(editor: PageEditorState, compact: Boolean, onCopy: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val editing = editor.activeBlockId != null
    val hasSelection = editor.hasSelection
    val canFormat = editor.canFormatText
    val inCell = !editing && editor.multiSelection == null && editor.editingCell != null
    fun run(action: () -> Unit) {
        open = false
        action()
        editor.requestFieldFocus()
    }
    Box {
        BarIconButton(EditorSymbols.MoreVert, "More", enabled = true, selected = open, onClick = { open = true })
        HikiMenu(
            expanded = open,
            onDismissRequest = { open = false; editor.requestFieldFocus() },
            placement = HikiMenuPlacement.AboveDockedBar,
            keepsEditorSelection = true,
        ) {
            group {
                if (compact) {
                    for ((format, label, icon) in listOf(
                        Triple(InlineFormat.Code, "Inline code", EditorSymbols.Code),
                        Triple(InlineFormat.Strikethrough, "Strikethrough", EditorSymbols.FormatStrikethrough),
                    )) {
                        item(
                            text = label,
                            leadingIcon = menuIcon(icon),
                            enabled = canFormat,
                            selected = canFormat && editor.isFormatApplied(format),
                            onClick = { run { editor.toggleFormat(format) } },
                        )
                    }
                }
                item(text = "Clear formatting", leadingIcon = menuIcon(EditorSymbols.FormatClear), enabled = canFormat && hasSelection, onClick = { run(editor::clearFormatting) })
            }
            group {
                item(text = "Select block", leadingIcon = menuIcon(EditorSymbols.SelectAll), enabled = (editing || hasSelection) && !inCell, onClick = { run(editor::selectBlock) })
                item(text = "Copy as Markdown", leadingIcon = menuIcon(EditorSymbols.ContentCopy), enabled = hasSelection, onClick = { run(onCopy) })
                item(text = "Cut", leadingIcon = menuIcon(EditorSymbols.ContentCut), enabled = hasSelection, onClick = { run { onCopy(); editor.deleteSelection() } })
                item(text = "Delete", leadingIcon = menuIcon(EditorSymbols.Delete), enabled = hasSelection, onClick = { run(editor::deleteSelection) })
            }
        }
    }
}

/** +: what `/` offers, without typing it (a phone's `/` is two keyboards away). The menu is [InsertMenuOverlay]. */
@Composable
private fun InsertButton(editor: PageEditorState, dock: FormattingBarDock) {
    val keyboardShown = isOnScreenKeyboardShown()
    BarIconButton(
        ShareSymbols.Add,
        "Insert",
        enabled = editor.canInsert,
        selected = dock.isInsertOpen,
        onClick = { dock.openInsert(editor, keyboardShown) },
        modifier = Modifier.testTag(DOCKED_INSERT_TAG).onGloballyPositioned { dock.insertButton = it.boundsInWindow() },
    )
}

/** Hides the keyboard, the caret staying where it is; brings it back while it is hidden. */
@Composable
private fun KeyboardButton(editor: PageEditorState) {
    val controller = LocalSoftwareKeyboardController.current
    val shown = isOnScreenKeyboardShown()
    BarIconButton(
        if (shown) EditorSymbols.KeyboardHide else EditorSymbols.Keyboard,
        if (shown) "Hide keyboard" else "Show keyboard",
        enabled = shown || editor.canFormatText || editor.multiSelection != null,
        onClick = {
            if (shown) {
                controller?.hide()
            } else {
                editor.requestFieldFocus()
                controller?.show()
            }
        },
        modifier = Modifier.testTag(DOCKED_KEYBOARD_TAG),
    )
}
