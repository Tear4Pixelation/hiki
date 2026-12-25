package io.hiki.app.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.search.PointerTracker
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuGroupScope
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.core.editing.SlashCommand
import io.hiki.core.markdown.BlockKind

/*
 * The slash menu and the `[[` page picker (docs/editor.md). Both are the shared HikiMenu visuals
 * ([HikiMenuContent]) drawn over the editor rather than in a Popup: a Popup that does not take focus behaves
 * differently per platform, and the editor's text field must keep focus (caret visible, typing filters). The
 * editor's key handler moves the highlight (↑/↓), Enter/Tab choose and Esc closes; the highlighted entry is shown
 * as the menu's selected item (as in the formatting bar's link picker).
 *
 * Proposed — for user review: widths 240 dp (slash) and 280 dp (picker, the menu's max width), at most 400 dp and
 * 480 dp high (then the menu scrolls), 4 dp below the caret's line, start-aligned with the `/` or `[[`.
 */

/** Width of the slash menu. */
internal val SlashMenuWidth = 240.dp

/** Width of the page picker (as the formatting bar's link picker). */
private val PagePickerWidth = HikiMenuDefaults.MaxWidth

internal val SlashMenuMaxHeight = 400.dp
private val PagePickerMaxHeight = 480.dp

/** Space between the caret's line and the menu. */
private val MenuGap = 4.dp

/** Distance kept from the editor's edges. */
private val MenuMargin = 8.dp

/** Test tag of the menu's container. */
const val INLINE_MENU_TAG = "inline-menu"

/** Test tag of the menu itself (its scrolling viewport when it scrolls). */
const val INLINE_MENU_LIST_TAG = "inline-menu-list"

/** The trigger's caret box in the editor's coordinates: where the menu opens. */
internal class InlineMenuAnchor(val left: Float, val top: Float, val bottom: Float)

/** Read during layout: the caret rectangle at the open menu's trigger in the active field, in [box] coordinates. */
internal fun inlineMenuAnchor(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    box: LayoutCoordinates?,
): InlineMenuAnchor? {
    val container = box?.takeIf { it.isAttached } ?: return null
    listState.layoutInfo
    val menu = editor.inlineMenu ?: return null
    val entry = geometry.find(menu.blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val offset = entry.layoutOffsetOf(menu.start, layout)
    val caretRect = layout.getCursorRect(offset)
    val origin = container.localPositionOf(text, Offset.Zero)
    return InlineMenuAnchor(origin.x + caretRect.left, origin.y + caretRect.top, origin.y + caretRect.bottom)
}

/**
 * The caret's line at [rawOffset] of [blockId] in [box] coordinates: where the `/embed` page search menu opens (the
 * block is no longer edited then; its text layout is the inactive block's). The block's row without a text layout.
 */
internal fun pickerCaretLine(geometry: EditorGeometry, blockId: io.hiki.core.model.BlockId, rawOffset: Int, box: LayoutCoordinates?): io.hiki.app.editor.select.PagePickerLine? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val entry = geometry.find(blockId) ?: return null
    val text = entry.text?.takeIf { it.isAttached }
    val layout = entry.layout
    if (text != null && layout != null) {
        val offset = entry.layoutOffsetOf(rawOffset.coerceIn(0, entry.rawText.length), layout).coerceIn(0, layout.layoutInput.text.length)
        val caretRect = layout.getCursorRect(offset)
        val origin = container.localPositionOf(text, Offset.Zero)
        return io.hiki.app.editor.select.PagePickerLine((origin.x + caretRect.left).toInt(), (origin.y + caretRect.top).toInt(), (origin.y + caretRect.bottom).toInt())
    }
    val row = entry.row?.takeIf { it.isAttached } ?: return null
    val bounds = container.localBoundingBoxOf(row, clipBounds = false)
    return io.hiki.app.editor.select.PagePickerLine(bounds.left.toInt(), bounds.top.toInt(), bounds.bottom.toInt())
}

/**
 * The open inline menu, placed below the trigger's line (above it when there is no room below, then on the side with
 * more room, scrolling). [bottomLimit]: the lowest y it may use in the editor's coordinates (the docked formatting
 * bar's top on touch), null for the editor's bottom edge.
 */
@Composable
internal fun InlineMenuOverlay(
    editor: PageEditorState,
    anchor: () -> InlineMenuAnchor?,
    bottomLimit: () -> Float?,
) {
    val menu = editor.inlineMenu ?: return
    val entries = editor.inlineMenuEntries
    val isSlash = menu.type == InlineMenuType.Slash
    val isTag = menu.type == InlineMenuType.Tag
    // A tag word with nothing to offer (`#4`, no tag starting with 4) shows no menu (proposed): "issue #4" is text.
    if (isTag && entries.isEmpty()) return
    val requesters = remember(entries.size) { List(entries.size) { BringIntoViewRequester() } }
    LaunchedEffect(menu.highlighted, entries) {
        requesters.getOrNull(menu.highlighted)?.bringIntoView()
    }

    fun choose(entry: InlineMenuEntry) {
        editor.chooseInlineMenuEntry(entry)
        editor.requestFieldFocus()
    }

    // Only a real pointer move highlights an entry, not entries scrolling under a resting pointer (as in search): ↑ on
    // the first entry wraps to the last, and the entries scrolling under the pointer used to take the highlight and
    // stop the scroll halfway, the menu's end cut off (roadmap bug "Scrolling Context Menus Corners").
    val pointer = remember { PointerTracker() }

    fun HikiMenuGroupScope.entryItem(index: Int, entry: InlineMenuEntry) {
        val itemModifier = Modifier
            .bringIntoViewRequester(requesters[index])
            .pointerInput(index) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if ((event.type == PointerEventType.Enter || event.type == PointerEventType.Move) && pointer.moved) {
                            editor.highlightInlineMenuEntry(index)
                        }
                    }
                }
            }
        when (entry) {
            is InlineMenuEntry.Command -> item(
                text = entry.command.label,
                leadingIcon = menuIcon(entry.command.icon),
                trailingText = entry.command.shortcut,
                selected = index == menu.highlighted,
                modifier = itemModifier,
                onClick = { choose(entry) },
            )
            is InlineMenuEntry.AppCommand -> item(
                text = entry.command.label,
                leadingIcon = menuIcon(entry.command.icon),
                trailingText = entry.command.shortcut,
                selected = index == menu.highlighted,
                modifier = itemModifier,
                onClick = { choose(entry) },
            )
            is InlineMenuEntry.Page -> item(
                text = entry.page.title,
                leadingIcon = menuIcon(EditorSymbols.Description),
                supportingText = entry.page.path.takeIf { it.isNotEmpty() }?.joinToString(" / "),
                selected = index == menu.highlighted,
                modifier = itemModifier,
                onClick = { choose(entry) },
            )
            is InlineMenuEntry.CreatePage -> item(
                text = "Create page “${entry.title}”",
                leadingIcon = menuIcon(EditorSymbols.NoteAdd),
                selected = index == menu.highlighted,
                modifier = itemModifier,
                onClick = { choose(entry) },
            )
            is InlineMenuEntry.Tag -> item(
                // The leading `tag` icon is the `#` (proposed); "Create “#name”" spells it out.
                text = entry.name,
                leadingIcon = menuIcon(PropertySymbols.Tag),
                selected = index == menu.highlighted,
                modifier = itemModifier,
                onClick = { choose(entry) },
            )
            is InlineMenuEntry.CreateTag -> item(
                text = "Create “#${entry.name}”",
                leadingIcon = menuIcon(PropertySymbols.Add),
                selected = index == menu.highlighted,
                modifier = itemModifier,
                onClick = { choose(entry) },
            )
        }
    }

    fun HikiMenuScope.emptyGroup(message: String) {
        group {
            custom { colors ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.itemIcon,
                    modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 14.dp),
                )
            }
        }
    }

    Box(
        Modifier
            .placeAtAnchor(anchor, bottomLimit)
            .testTag(INLINE_MENU_TAG)
            // Nothing in the menu can take focus: a press on an item must leave it in the text field (a blur would
            // close the menu before the click lands, and the caret must stay).
            .focusProperties { canFocus = false }
            // The menu takes the pointer over its whole area: clicks between items must not reach the blocks below.
            // Compose desktop clears focus on a mouse press outside the focused node, after the press is handled:
            // the field asks for it back then (PageEditor's focus target), within the editor's blur grace period.
            .pointerInput(editor) {
                awaitPointerEventScope {
                    while (true) {
                        if (awaitPointerEvent().type == PointerEventType.Press) editor.requestFieldFocus()
                    }
                }
            }
            // Before the entries (the Initial pass runs parent first): whether this event moved the pointer over the
            // menu. The menu stays put while its entries scroll, so a resting pointer keeps its position here.
            .pointerInput(pointer) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val position = event.changes.firstOrNull()?.position ?: continue
                        pointer.moved = (event.type == PointerEventType.Move || event.type == PointerEventType.Enter) &&
                            position != pointer.lastPosition
                        pointer.lastPosition = position
                    }
                }
            },
    ) {
        HikiMenuContent(
            modifier = Modifier.width(if (isSlash || isTag) SlashMenuWidth else PagePickerWidth).testTag(INLINE_MENU_LIST_TAG),
            arrowKeysMoveFocus = false,
            maxHeight = if (isSlash || isTag) SlashMenuMaxHeight else PagePickerMaxHeight,
        ) {
            if (entries.isEmpty()) {
                emptyGroup(
                    when (menu.type) {
                        InlineMenuType.Slash -> "No results"
                        InlineMenuType.PageLink -> "No pages"
                        InlineMenuType.Tag -> "No tags"
                    },
                )
                return@HikiMenuContent
            }
            if (isSlash) {
                // Consecutive commands of one group share a menu group (the filter keeps groups together).
                var index = 0
                while (index < entries.size) {
                    val group = entries[index].slashGroup
                    val first = index
                    while (index < entries.size && entries[index].slashGroup == group) index++
                    group(label = group?.label) {
                        for (entryIndex in first until index) entryItem(entryIndex, entries[entryIndex])
                    }
                }
            } else {
                // Pages or tags, then "Create …" in its own group.
                val existingCount = entries.count { it is InlineMenuEntry.Page || it is InlineMenuEntry.Tag }
                if (existingCount > 0) group { for (entryIndex in 0 until existingCount) entryItem(entryIndex, entries[entryIndex]) }
                if (existingCount < entries.size) group { for (entryIndex in existingCount until entries.size) entryItem(entryIndex, entries[entryIndex]) }
            }
        }
    }
}

/** A slash menu entry's group (core's commands and the app's share the groups). */
internal val InlineMenuEntry.slashGroup: io.hiki.core.editing.SlashCommandGroup?
    get() = when (this) {
        is InlineMenuEntry.Command -> command.group
        is InlineMenuEntry.AppCommand -> command.group
        else -> null
    }

/** An app command's icon. */
internal val AppSlashCommand.icon
    get() = when (this) {
        AppSlashCommand.Database -> io.hiki.app.icons.DatabaseSymbols.TableRows
        AppSlashCommand.LinkProperty -> io.hiki.app.icons.DatabaseSymbols.DatasetLinked
        AppSlashCommand.Image -> io.hiki.app.icons.ImageSymbols.Image
        AppSlashCommand.File -> io.hiki.app.icons.FileSymbols.AttachFile
        AppSlashCommand.Embed -> io.hiki.app.icons.EmbedSymbols.Stacks
        AppSlashCommand.Canvas -> io.hiki.app.icons.CanvasSymbols.DashboardCustomize
        AppSlashCommand.Reminder -> io.hiki.app.icons.ReminderSymbols.Alarm
        AppSlashCommand.Date -> io.hiki.app.icons.DatabaseSymbols.CalendarToday
        AppSlashCommand.Comment -> io.hiki.app.icons.EmbedSymbols.AddComment
        else -> callout?.icon ?: EditorSymbols.FormatQuote
    }

/** The slash command's icon: the block kind's (as in "Turn into"), a new page, or a link. */
internal val SlashCommand.icon
    get() = when (this) {
        SlashCommand.Page -> EditorSymbols.NoteAdd
        SlashCommand.LinkToPage -> EditorSymbols.Link
        else -> (blockKind ?: BlockKind.Paragraph).icon
    }

/** The Markdown that gives the same result when typed, shown as the item's trailing text. */
internal val SlashCommand.shortcut: String?
    get() = when (this) {
        SlashCommand.Text, SlashCommand.Page -> null
        SlashCommand.LinkToPage -> "[["
        SlashCommand.Checkbox -> "[]"
        else -> blockKind?.prefix?.trim()?.ifEmpty { null }
    }

/**
 * Places the menu start-aligned with the anchor, [MenuGap] below its line, or above it when it does not fit below;
 * when it fits on neither side it takes the side with more room and its height is limited to that room (it scrolls).
 */
private fun Modifier.placeAtAnchor(anchor: () -> InlineMenuAnchor?, bottomLimit: () -> Float?): Modifier =
    layout { measurable, constraints ->
        val margin = MenuMargin.roundToPx()
        val gap = MenuGap.roundToPx()
        val currentAnchor = anchor()
        val limit = (bottomLimit()?.toInt() ?: constraints.maxHeight).coerceAtMost(constraints.maxHeight) - margin
        val roomBelow = currentAnchor?.let { (limit - it.bottom.toInt() - gap).coerceAtLeast(0) } ?: 0
        val roomAbove = currentAnchor?.let { (it.top.toInt() - gap - margin).coerceAtLeast(0) } ?: 0
        val placeable = measurable.measure(
            Constraints(maxWidth = constraints.maxWidth, maxHeight = maxOf(roomBelow, roomAbove, 0)),
        )
        layout(constraints.maxWidth, constraints.maxHeight) {
            if (currentAnchor == null) return@layout
            val maxX = (constraints.maxWidth - placeable.width - margin).coerceAtLeast(margin)
            val x = currentAnchor.left.toInt().coerceIn(margin, maxX)
            val below = currentAnchor.bottom.toInt() + gap
            val above = currentAnchor.top.toInt() - gap - placeable.height
            val y = when {
                placeable.height <= roomBelow -> below
                placeable.height <= roomAbove -> above
                roomBelow >= roomAbove -> below
                else -> above
            }
            placeable.place(x, y)
        }
    }
