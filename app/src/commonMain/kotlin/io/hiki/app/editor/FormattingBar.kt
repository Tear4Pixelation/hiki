package io.hiki.app.editor

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuFieldDecoration
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.TextFieldContextMenuArea
import io.hiki.app.ui.menu.shortcutLabel
import io.hiki.core.editing.InlineFormat
import io.hiki.core.markdown.BlockKind
import io.hiki.core.model.PageId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Ported from Protiki (commit a26d1c4) onto the M5 editor state; the "Turn into" menu lists the M5 block kinds.
 *
 * The formatting bar: two floating toolbars joined like a split button.
 * Approved mockup: mockups/formatting-bar.html. Decisions: hiki/docs/ui-formatting-bar.md.
 *
 * M3 Expressive floating toolbar spec (m3.material.io/components/toolbars/specs, read 2026-11-14): 8 dp leading and
 * trailing space, 4 dp between items, full outer corners. Deliberate deviation: 48 dp high instead of 64 dp (so 4 dp
 * above and below the 40 dp buttons).
 * Where the two toolbars meet: 2 dp gap, inner corners 8 dp (12 dp while the toolbar is hovered).
 * Buttons: 40 dp, no container; a format that is on gets the selected fill. Pressing a button springs it 12 dp wider
 * for at least [MIN_SPRING_MILLIS].
 *
 * Colours: the bar and its menus share one style and one container colour (user decision 2026-11-14), see
 * [HikiMenuDefaults.colors]: vibrant = tertiary container, selected tertiary; standard = surface container low,
 * selected tertiary container. The menus are [HikiMenu] (M3 vertical menu spec).
 */

private val ToolbarHeight = 48.dp
private val ButtonSize = 40.dp
internal val ToolbarVerticalPadding = (ToolbarHeight - ButtonSize) / 2
private val ToolbarHorizontalPadding = 8.dp
internal val ButtonSpacing = 4.dp
internal val ToolbarGap = 2.dp
private val InnerCorner = 8.dp
private val InnerCornerHovered = 12.dp
private val PressWidening = 12.dp
private const val MIN_SPRING_MILLIS = 120L

/** Below this width the less used actions move into the More menu. */
val FormattingBarCompactWidth = 600.dp

/**
 * A page the link pickers offer (the formatting bar's and `[[`). [ancestorIds] and [path] (titles) run from the
 * top-level page down to the parent; the `[[` picker shows the path to tell pages with the same title apart.
 */
data class LinkablePage(
    val id: PageId,
    val title: String,
    val ancestorIds: List<PageId> = emptyList(),
    val path: List<String> = emptyList(),
)

/** The pages matching [query], best first ([PageMatcher]); every page, in the given order, for a blank query. */
internal fun filterPages(pages: List<LinkablePage>, query: String): List<LinkablePage> = PageMatcher.rank(pages, query)

@Composable
fun FormattingBar(
    editor: PageEditorState,
    pages: List<LinkablePage>,
    compact: Boolean,
    /** Undo and redo of the More menu: the shell's history step (it shows the conflict dialog). */
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    modifier: Modifier = Modifier,
    /** Comments (docs/comments.md §2): the bar's Comment; null where the page has no comments. */
    comment: CommentBarAction? = null,
    /** Docked above the on-screen keyboard (touch): its two pages, + and Hide keyboard ([DockedFormattingBar]). */
    dock: FormattingBarDock? = null,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val editing = editor.activeBlockId != null
    val hasSelection = editor.hasSelection
    val canChangeBlocks = editing || editor.multiSelection != null
    // Inline formatting also applies in the table cell being edited (ui-tables.md "Markdown in cells").
    val canFormat = editor.canFormatText

    fun copySelection() {
        val markdown = editor.selectionMarkdown() ?: return
        scope.launch { writeClipboardText(clipboard, markdown) }
    }

    // Read only (no edit right): commenters get a small bar, Comment and Copy; viewers Copy alone.
    if (editor.readOnly || (comment != null && !comment.canEdit)) {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(ToolbarGap)) {
            if (comment != null) Toolbar(isLeading = true) { CommentBarButton(comment) }
            Toolbar(isLeading = comment == null) {
                BarIconButton(EditorSymbols.ContentCopy, "Copy", enabled = hasSelection, shortcut = "Ctrl+C", onClick = ::copySelection)
            }
        }
        return
    }

    if (dock != null) {
        DockedFormattingBar(editor, pages, dock, compact, comment, onCopy = ::copySelection, onUndo = onUndo, modifier = modifier)
        return
    }

    Row(modifier, horizontalArrangement = Arrangement.spacedBy(ToolbarGap)) {
        Toolbar(isLeading = true) {
            BlockKindButton(editor, compact, enabled = canChangeBlocks)
            FormatButton(editor, InlineFormat.Bold, EditorSymbols.FormatBold, "Bold", shortcutLabel("B"), canFormat)
            FormatButton(editor, InlineFormat.Italic, EditorSymbols.FormatItalic, "Italic", shortcutLabel("I"), canFormat)
            if (!compact) {
                FormatButton(editor, InlineFormat.Strikethrough, EditorSymbols.FormatStrikethrough, "Strikethrough", shortcutLabel("X", shift = true), canFormat)
            }
            FormatButton(editor, InlineFormat.Code, EditorSymbols.Code, "Inline code", shortcutLabel("E"), canFormat)
        }
        Toolbar(isLeading = false) {
            if (comment != null) CommentBarButton(comment)
            LinkButton(editor, pages, enabled = canFormat && (hasSelection || editor.isInsideLink()))
            if (!compact) {
                BarIconButton(EditorSymbols.SelectAll, "Select block", enabled = canChangeBlocks, onClick = editor::selectBlock)
                BarIconButton(EditorSymbols.ContentCopy, "Copy as Markdown", enabled = hasSelection, shortcut = "Ctrl+C", onClick = ::copySelection)
            } else {
                // Phones have no Tab key: Shift+Tab and Tab as buttons (list levels, out of / into quotes and callouts).
                BarIconButton(io.hiki.app.icons.CalloutSymbols.FormatIndentDecrease, "Outdent", enabled = canChangeBlocks, onClick = { editor.indent(outdent = true) })
                BarIconButton(io.hiki.app.icons.CalloutSymbols.FormatIndentIncrease, "Indent", enabled = canChangeBlocks, onClick = { editor.indent(outdent = false) })
            }
            MoreButton(editor, compact, onCopy = ::copySelection, onUndo = onUndo, onRedo = onRedo)
        }
    }
}

/**
 * The bar's Comment (docs/comments.md §2): a selection in one block starts a text thread; across blocks it is disabled
 * with "Select text in one block to comment". [canEdit] false: the commenter's small bar (Comment, Copy).
 */
class CommentBarAction(val canEdit: Boolean, val enabled: Boolean, val shortcut: String, val onClick: () -> Unit)

@Composable
internal fun CommentBarButton(action: CommentBarAction, iconOnly: Boolean = false) {
    if (iconOnly) {
        BarIconButton(
            io.hiki.app.icons.CommentSymbols.AddComment,
            if (action.enabled) "Comment" else "Select text in one block to comment",
            enabled = action.enabled,
            onClick = action.onClick,
            shortcut = action.shortcut.takeIf { action.enabled },
            modifier = Modifier.testTag("bar-comment"),
        )
        return
    }
    BarButton(
        tooltip = if (action.enabled) "Comment" else "Select text in one block to comment",
        onClick = action.onClick,
        enabled = action.enabled,
        shortcut = action.shortcut.takeIf { action.enabled },
        horizontalPadding = 10.dp,
        modifier = Modifier.testTag("bar-comment"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(io.hiki.app.icons.CommentSymbols.AddComment, contentDescription = null, modifier = Modifier.size(20.dp))
            Text("Comment", style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** One of the two floating toolbars. */
@Composable
internal fun Toolbar(isLeading: Boolean, content: @Composable RowScope.() -> Unit) {
    ToolbarSegment(
        corners = if (isLeading) SegmentCorners(topStart = true, bottomStart = true) else SegmentCorners(topEnd = true, bottomEnd = true),
        content = content,
    )
}

/** Which corners of a [ToolbarSegment] are outer (full, 24 dp); the others are inner (8 dp, 12 dp while hovered). */
internal data class SegmentCorners(
    val topStart: Boolean = false,
    val topEnd: Boolean = false,
    val bottomEnd: Boolean = false,
    val bottomStart: Boolean = false,
)

/**
 * One segment of a bar of joined floating toolbars (the formatting bar's two, the find bar's, docs/ui-find-replace.md
 * §2): 48 dp high, 8 dp leading and trailing padding, 4 dp between items, the menus' container colour, elevation
 * level 3; [corners] says which corners are outer. [modifier] sizes the segment (the find bar's fixed widths).
 */
@Composable
internal fun ToolbarSegment(
    corners: SegmentCorners,
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(ButtonSpacing),
    content: @Composable RowScope.() -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val hoverInteraction = remember { MutableInteractionSource() }
    val hovered by hoverInteraction.collectIsHoveredAsState()
    val inner by animateDpAsState(if (hovered) InnerCornerHovered else InnerCorner, motionScheme.fastSpatialSpec())
    val outer = ToolbarHeight / 2
    fun corner(isOuter: Boolean) = if (isOuter) outer else inner
    val shape = RoundedCornerShape(
        topStart = corner(corners.topStart),
        topEnd = corner(corners.topEnd),
        bottomEnd = corner(corners.bottomEnd),
        bottomStart = corner(corners.bottomStart),
    )
    val colors = HikiMenuDefaults.colors()
    Row(
        modifier = modifier
            .shadow(6.dp, shape) // elevation level 3
            .background(colors.groupContainer, shape)
            .hoverable(hoverInteraction)
            .height(ToolbarHeight)
            .padding(horizontal = ToolbarHorizontalPadding, vertical = ToolbarVerticalPadding),
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.itemText) {
            content()
        }
    }
}

/**
 * A toolbar button: no container, round state layer, round selected fill (the menus' selected colours) when [selected].
 * It never takes focus, so the text selection stays where it is.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BarButton(
    tooltip: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    shortcut: String? = null,
    horizontalPadding: Dp = 0.dp,
    /**
     * Takes keyboard focus (Tab) and shows it (10 % layer and a 2 dp inner ring, as the mockups' focus-visible): the find
     * bar's buttons (docs/ui-find-replace.md §1 Tab order). The formatting bar's never do, so the text selection stays.
     */
    focusable: Boolean = false,
    content: @Composable () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    val colors = HikiMenuDefaults.colors()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()

    // A quick tap releases before the spring is visible, so the wide state is held for a moment.
    var springing by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (pressed) {
            springing = true
        } else if (springing) {
            delay(MIN_SPRING_MILLIS)
            springing = false
        }
    }
    val widening by animateDpAsState(if (springing) PressWidening else 0.dp, motionScheme.fastSpatialSpec())
    val radius by animateDpAsState(if (springing) 14.dp else ButtonSize / 2, motionScheme.fastSpatialSpec())
    val fill by animateColorAsState(if (selected) colors.selectedContainer else Color.Transparent, motionScheme.fastEffectsSpec())
    val contentColor by animateColorAsState(
        if (selected) colors.selectedContent else colors.itemText,
        motionScheme.fastEffectsSpec(),
    )
    val stateLayer by animateFloatAsState(
        when {
            !enabled -> 0f
            pressed || (focusable && focused) -> 0.10f
            hovered -> 0.08f
            else -> 0f
        },
        motionScheme.fastEffectsSpec(),
    )
    val shape = RoundedCornerShape(radius)

    val tooltipState = rememberTooltipState()
    // A click, or the button turning disabled under the pointer (Replace all leaves no match), puts the tooltip away:
    // a disabled button gets no hover exit, and the tooltip stayed above the bar (find review: a faint box next to the
    // snackbar).
    LaunchedEffect(enabled) { if (!enabled) tooltipState.dismiss() }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(if (shortcut != null) "$tooltip   $shortcut" else tooltip) } },
        state = tooltipState,
    ) {
        Box(
            modifier = modifier
                .height(ButtonSize)
                .widthIn(min = ButtonSize)
                .clip(shape)
                .background(fill)
                .background(contentColor.copy(alpha = stateLayer))
                .then(if (focusable && focused) Modifier.border(2.dp, contentColor, shape) else Modifier)
                .focusProperties { canFocus = focusable && enabled }
                .hoverable(interaction, enabled)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = {
                        tooltipState.dismiss()
                        onClick()
                    },
                )
                // Widening in a layout modifier rather than padding: the spring overshoots below zero
                // on the way back (padding must not be negative), and only layout reads the animation.
                .layout { measurable, constraints ->
                    val extraWidth = (horizontalPadding * 2 + widening).roundToPx()
                    val placeable = measurable.measure(constraints.offset(horizontal = -extraWidth))
                    val width = (placeable.width + extraWidth).coerceIn(constraints.minWidth, constraints.maxWidth)
                    layout(width, placeable.height) {
                        placeable.place((width - placeable.width) / 2, 0)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(
                LocalContentColor provides if (enabled) contentColor else contentColor.copy(alpha = 0.38f),
            ) {
                content()
            }
        }
    }
}

@Composable
internal fun BarIconButton(
    icon: ImageVector,
    tooltip: String,
    enabled: Boolean,
    onClick: () -> Unit,
    selected: Boolean = false,
    shortcut: String? = null,
    focusable: Boolean = false,
    modifier: Modifier = Modifier,
) {
    BarButton(tooltip, onClick, modifier = modifier, enabled = enabled, selected = selected, shortcut = shortcut, focusable = focusable) {
        Box(Modifier.width(ButtonSize), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = tooltip)
        }
    }
}

@Composable
internal fun FormatButton(
    editor: PageEditorState,
    format: InlineFormat,
    icon: ImageVector,
    label: String,
    shortcut: String,
    enabled: Boolean,
) {
    BarIconButton(
        icon = icon,
        tooltip = label,
        shortcut = shortcut,
        enabled = enabled,
        selected = enabled && editor.isFormatApplied(format),
        onClick = { editor.toggleFormat(format) },
    )
}

/** A block kind's name in "Turn into" (the bar's menu and the context menu's submenu). */
internal val BlockKind.label: String
    get() = when (this) {
        BlockKind.Paragraph -> "Text"
        BlockKind.Heading1 -> "Heading 1"
        BlockKind.Heading2 -> "Heading 2"
        BlockKind.Heading3 -> "Heading 3"
        BlockKind.BulletItem -> "Bulleted list"
        BlockKind.NumberedItem -> "Numbered list"
        BlockKind.Checkbox -> "Checkbox"
        BlockKind.Quote -> "Quote"
        BlockKind.CodeBlock -> "Code block"
        BlockKind.MathBlock -> "Math block"
        BlockKind.Divider -> "Divider"
        BlockKind.Table -> "Table"
        BlockKind.Image -> "Image"
    }

internal val BlockKind.icon: ImageVector
    get() = when (this) {
        BlockKind.Paragraph -> EditorSymbols.Notes
        BlockKind.Heading1 -> EditorSymbols.FormatH1
        BlockKind.Heading2 -> EditorSymbols.FormatH2
        BlockKind.Heading3 -> EditorSymbols.FormatH3
        BlockKind.BulletItem -> EditorSymbols.FormatListBulleted
        BlockKind.NumberedItem -> EditorSymbols.FormatListNumbered
        BlockKind.Checkbox -> EditorSymbols.Checklist
        BlockKind.Quote -> EditorSymbols.FormatQuote
        BlockKind.CodeBlock -> EditorSymbols.CodeBlocks
        BlockKind.MathBlock -> EditorSymbols.Function
        BlockKind.Divider -> EditorSymbols.HorizontalRule
        BlockKind.Table -> io.hiki.app.icons.FontSymbols.Table
        // Images are never offered in "Turn into" (they are inserted: paste, drop, `/image`).
        BlockKind.Image -> io.hiki.app.icons.ImageSymbols.Image
    }

/** The kinds "Turn into" offers: every kind but a table, which is inserted (`/table`), never turned into. */
internal val turnIntoKinds: List<BlockKind> = BlockKind.entries.filterNot { it.isAtomic }

/** The Markdown that starts a block of this kind ("#", "-", …), shown as trailing text in "Turn into"; null for none. */
internal val BlockKind.markdownHint: String?
    get() = prefix.trim().ifEmpty { null }

/** "Text ▾": turn the selected block(s) into another kind. */
@Composable
internal fun BlockKindButton(
    editor: PageEditorState,
    compact: Boolean,
    enabled: Boolean,
    menuPlacement: HikiMenuPlacement = HikiMenuPlacement.Below,
) {
    var open by remember { mutableStateOf(false) }
    val current = editor.selectedBlockKind
    val chevronRotation by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    Box {
        BarButton(
            tooltip = "Turn into",
            onClick = { open = true },
            enabled = enabled,
            selected = open,
            horizontalPadding = if (compact) 8.dp else 12.dp,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (compact) {
                    Icon(EditorSymbols.Title, contentDescription = "Turn into")
                } else {
                    Text(
                        text = if (enabled) current?.label ?: "Mixed" else "Text",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.widthIn(min = 64.dp),
                    )
                }
                Icon(EditorSymbols.ArrowDropDown, contentDescription = null, modifier = Modifier.rotate(chevronRotation))
            }
        }
        HikiMenu(
            expanded = open,
            onDismissRequest = { open = false; editor.requestFieldFocus() },
            placement = menuPlacement,
            keepsEditorSelection = true,
        ) {
            group {
                for (kind in turnIntoKinds) {
                    item(
                        text = kind.label,
                        leadingIcon = menuIcon(kind.icon),
                        trailingText = kind.markdownHint,
                        selected = kind == current,
                        onClick = {
                            open = false
                            editor.setBlockKind(kind)
                            editor.requestFieldFocus()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MoreButton(editor: PageEditorState, compact: Boolean, onCopy: () -> Unit, onUndo: () -> Unit, onRedo: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val editing = editor.activeBlockId != null
    val hasSelection = editor.hasSelection
    // In the table cell being edited: its text's formatting, never the block's (ui-tables.md "Markdown in cells").
    val canFormat = editor.canFormatText
    val inCell = !editing && editor.multiSelection == null && editor.editingCell != null
    fun run(action: () -> Unit) {
        open = false
        action()
        editor.requestFieldFocus()
    }
    Box {
        BarIconButton(EditorSymbols.MoreVert, "More", enabled = true, selected = open, onClick = { open = true })
        HikiMenu(expanded = open, onDismissRequest = { open = false; editor.requestFieldFocus() }, keepsEditorSelection = true) {
            if (compact) {
                group {
                    item(
                        text = "Strikethrough",
                        leadingIcon = menuIcon(EditorSymbols.FormatStrikethrough),
                        enabled = canFormat,
                        onClick = { run { editor.toggleFormat(InlineFormat.Strikethrough) } },
                    )
                    item(
                        text = "Select block",
                        leadingIcon = menuIcon(EditorSymbols.SelectAll),
                        enabled = (editing || hasSelection) && !inCell,
                        onClick = { run(editor::selectBlock) },
                    )
                    item(
                        text = "Copy as Markdown",
                        leadingIcon = menuIcon(EditorSymbols.ContentCopy),
                        enabled = hasSelection,
                        onClick = { run(onCopy) },
                    )
                }
            }
            group {
                item(
                    text = "Cut",
                    leadingIcon = menuIcon(EditorSymbols.ContentCut),
                    trailingText = "Ctrl+X",
                    enabled = hasSelection,
                    onClick = { run { onCopy(); editor.deleteSelection() } },
                )
                item(
                    text = "Clear formatting",
                    leadingIcon = menuIcon(EditorSymbols.FormatClear),
                    enabled = canFormat && hasSelection,
                    onClick = { run(editor::clearFormatting) },
                )
                item(
                    text = "Delete",
                    leadingIcon = menuIcon(EditorSymbols.Delete),
                    enabled = hasSelection,
                    onClick = { run(editor::deleteSelection) },
                )
            }
            group {
                item(text = "Undo", leadingIcon = menuIcon(EditorSymbols.Undo), trailingText = "Ctrl+Z", onClick = { run(onUndo) })
                item(text = "Redo", leadingIcon = menuIcon(EditorSymbols.Redo), trailingText = "Ctrl+Shift+Z", onClick = { run(onRedo) })
            }
        }
    }
}

/** Link: pick a page to link the selection to (Protiki only has page links). */
@Composable
internal fun LinkButton(
    editor: PageEditorState,
    pages: List<LinkablePage>,
    enabled: Boolean,
    menuPlacement: HikiMenuPlacement = HikiMenuPlacement.Below,
) {
    var open by remember { mutableStateOf(false) }
    val insideLink = enabled && editor.isInsideLink()
    Box {
        BarIconButton(
            EditorSymbols.Link,
            "Link to page",
            enabled = enabled,
            selected = insideLink || open,
            onClick = { open = true },
        )
        LinkPickerMenu(editor, pages, expanded = open, onClose = { open = false }, menuPlacement = menuPlacement)
    }
}

/**
 * The page-link picker: a search field (prefilled with the selected text unless the selection is already a link),
 * up to six matching pages, and "Remove link" inside a link. Opened by the bar's Link button (below it) and by the
 * context menu's "Link…" (at [offset], where the context menu was). Closing it gives the editor's field focus back.
 */
@Composable
internal fun LinkPickerMenu(
    editor: PageEditorState,
    pages: List<LinkablePage>,
    expanded: Boolean,
    onClose: () -> Unit,
    offset: IntOffset? = null,
    menuPlacement: HikiMenuPlacement = HikiMenuPlacement.Below,
) {
    if (!expanded) return
    val insideLink = editor.isInsideLink()
    var query by remember { mutableStateOf(if (insideLink) "" else editor.selectionMarkdown()?.trim().orEmpty()) }
    var highlighted by remember { mutableStateOf(0) }
    val results = remember(pages, query) { filterPages(pages, query).take(6) }
    // A web address typed or pasted: "Web address" comes first (the approved links mockup).
    val url = remember(query) { if (insideLink) null else EditorLinks.urlOf(query) }
    val urlOffset = if (url != null) 1 else 0

    fun closeAnd(action: () -> Unit) {
        onClose()
        action()
        editor.requestFieldFocus()
    }

    fun pick(page: LinkablePage) = closeAnd { editor.linkSelection(page.id, page.title) }

    fun pickUrl(address: String) = closeAnd { editor.linkSelectionToUrl(address) }

    // The search field handles ↑/↓ (it moves the highlighted page), so the menu does not move focus with them.
    HikiMenu(
        expanded = true,
        onDismissRequest = { closeAnd {} },
        modifier = Modifier.width(HikiMenuDefaults.MaxWidth),
        arrowKeysMoveFocus = false,
        offset = offset,
        placement = menuPlacement,
        keepsEditorSelection = true,
    ) {
        // The search field is a segment of its own (a stadium), the results the next segment.
        field { colors ->
            LinkSearchField(
                query = query,
                onQueryChange = { newQuery ->
                    query = newQuery
                    highlighted = 0
                },
                colors = colors,
                onMoveHighlight = { step -> highlighted = (highlighted + step).coerceIn(0, (results.size + urlOffset - 1).coerceAtLeast(0)) },
                onConfirm = {
                    if (url != null && highlighted == 0) pickUrl(url) else results.getOrNull(highlighted - urlOffset)?.let(::pick)
                },
                placeholder = if (insideLink) "Search pages" else "Search pages or paste a link",
            )
        }
        group {
            if (url != null) {
                item(
                    text = "Web address",
                    supportingText = url,
                    leadingIcon = menuIcon(io.hiki.app.icons.ShareSymbols.Public),
                    selected = highlighted == 0,
                    onClick = { pickUrl(url) },
                )
            }
            results.forEachIndexed { index, page ->
                item(
                    text = page.title,
                    leadingIcon = menuIcon(EditorSymbols.Description),
                    supportingText = page.path.takeIf { it.isNotEmpty() }?.joinToString(" / "),
                    selected = index + urlOffset == highlighted,
                    onClick = { pick(page) },
                )
            }
            if (results.isEmpty() && url == null) {
                custom { colors ->
                    Text(
                        "No matching page",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.itemIcon,
                        modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 12.dp),
                    )
                }
            }
        }
        if (insideLink) {
            group {
                item(
                    text = "Remove link",
                    leadingIcon = menuIcon(EditorSymbols.LinkOff),
                    onClick = { closeAnd(editor::unlinkSelection) },
                )
            }
        }
    }
}

/**
 * A menu's search field, for a [io.hiki.app.ui.menu.HikiMenuScope.field] segment (the link picker, the page pickers,
 * Remind me's "when"): no container of its own (the segment is it), [colors] are the segment's field colours. Takes
 * focus when the menu opens; ↑/↓ move the menu's highlight, Enter confirms, Esc calls [onEscape].
 */
@Composable
internal fun LinkSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    colors: HikiMenuColors,
    onMoveHighlight: (Int) -> Unit,
    onConfirm: () -> Unit,
    placeholder: String = "Search pages",
    testTag: String? = null,
    /** Esc in the field (the page picker closes); null: the key goes on to the menu. */
    onEscape: (() -> Unit)? = null,
    /** The field's leading icon (`search`; Remind me's `event`). */
    leadingIcon: ImageVector = EditorSymbols.Search,
    /** Takes the focus when the menu opens (the bar's + doesn't while the on-screen keyboard is hidden). */
    takesFocus: Boolean = true,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (takesFocus) focusRequester.requestFocus() }
    val fieldState = rememberTextFieldState(query)
    LaunchedEffect(fieldState) { snapshotFlow { fieldState.text.toString() }.collect(onQueryChange) }
    TextFieldContextMenuArea(
        state = fieldState,
        focusRequester = focusRequester,
        afterEdit = { text, caret -> text.replace('\n', ' ') to caret },
    ) {
        BasicTextField(
            state = fieldState,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.itemText),
            cursorBrush = SolidColor(colors.itemText),
            decorator = { innerTextField ->
                HikiMenuFieldDecoration(
                    colors = colors,
                    isEmpty = fieldState.text.isEmpty(),
                    placeholder = placeholder,
                    leadingIcon = leadingIcon,
                    innerTextField = innerTextField,
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> { onMoveHighlight(1); true }
                        Key.DirectionUp -> { onMoveHighlight(-1); true }
                        Key.Enter, Key.NumPadEnter -> { onConfirm(); true }
                        Key.Escape -> onEscape?.let { it(); true } ?: false
                        else -> false
                    }
                },
        )
    }
}

/** A menu item's leading icon at the menu's icon size. */
internal fun menuIcon(icon: ImageVector): @Composable () -> Unit = {
    Icon(icon, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize))
}
