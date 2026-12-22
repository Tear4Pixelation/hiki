package io.hiki.app.editor

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.select.SelectAction
import io.hiki.app.editor.select.blocksText
import io.hiki.app.icons.EmbedSymbols
import io.hiki.app.ui.menu.shortcutLabel
import io.hiki.core.model.BlockId

/*
 * Select mode in the page (docs/select-blocks.md §2): the wider gutter with ⋮ and a checkbox on every block, the
 * `secondary-container` tint behind selected blocks (consecutive ones merge into one shape), the keyboard's focus
 * ring, the click routing, and the toolbar's actions.
 */

/** The gutter while select mode is on: ⋮ then the checkbox (desktop 64 dp, touch 72 dp; 30 dp otherwise). */
internal val SelectGutter = 64.dp
internal val SelectGutterTouch = 72.dp

/** The checkbox's touch target (M3: 40 dp) around its 18 dp box. */
private val CheckboxTarget = 40.dp

/** How far the tint reaches beyond the text column on each side (the mockup's 8 dp). */
private val TintOutset = 8.dp

fun selectCheckboxTag(blockId: BlockId): String = "select-checkbox-${blockId.value}"

fun selectRowTag(blockId: BlockId): String = "select-row-${blockId.value}"

/**
 * The checkbox of a block in select mode: M3 checkbox (unselected: `outline` border; selected: `primary` fill with an
 * `on-primary` check; [locked]: inside a range, checked and disabled). [onClick] gets whether Shift was held.
 */
@Composable
internal fun SelectCheckbox(blockId: BlockId, checked: Boolean, locked: Boolean, onClick: (shift: Boolean) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .size(CheckboxTarget)
            .clip(CircleShape)
            .pointerInput(blockId) { awaitTap { shift, _ -> onClick(shift) } }
            .testTag(selectCheckboxTag(blockId)),
        contentAlignment = Alignment.Center,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = !locked,
            colors = CheckboxDefaults.colors(
                uncheckedColor = colors.outline,
                disabledCheckedColor = colors.primary.copy(alpha = 0.6f),
                disabledUncheckedColor = colors.outline.copy(alpha = 0.38f),
            ),
        )
    }
}

/**
 * Over a block's content in select mode: a click (tap) toggles the block instead of placing a caret; Shift+click
 * extends from the anchor; Ctrl/⌘+click toggles (as a plain click does).
 */
@Composable
internal fun SelectRowOverlay(blockId: BlockId, onClick: (shift: Boolean) -> Unit, modifier: Modifier) {
    Box(modifier.pointerInput(blockId) { awaitTap { shift, _ -> onClick(shift) } }.testTag(selectRowTag(blockId)))
}

/** Waits for a press and its release, consuming both; [onTap] gets Shift and Ctrl/⌘ as held at the release. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.awaitTap(onTap: (shift: Boolean, primary: Boolean) -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown()
        down.consume()
        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
        up.consume()
        val modifiers = currentEvent.keyboardModifiers
        onTap(modifiers.isShiftPressed, modifiers.isCtrlPressed || modifiers.isMetaPressed)
    }
}

/**
 * The tint behind a selected block (12 dp corners; 4 dp where it meets a selected neighbour, with a 2 dp gap), and the
 * focus ring (2 dp `secondary`). [textStart]: where the text column starts in the row.
 */
internal fun Modifier.selectTint(
    selected: Boolean,
    previousSelected: Boolean,
    nextSelected: Boolean,
    focused: Boolean,
    textStart: Dp,
    textEnd: Dp,
    tint: Color,
    ring: Color,
): Modifier = if (!selected && !focused) {
    this
} else {
    drawBehind {
        val left = (textStart - TintOutset).toPx()
        val right = size.width - textEnd.toPx() + TintOutset.toPx()
        val gap = 1.dp.toPx()
        val top = if (previousSelected && selected) gap else 0f
        val bottom = size.height - if (nextSelected && selected) gap else 0f
        val large = CornerRadius(12.dp.toPx())
        val small = CornerRadius(4.dp.toPx())
        val shape = RoundRect(
            left, top, right, bottom,
            topLeftCornerRadius = if (previousSelected && selected) small else large,
            topRightCornerRadius = if (previousSelected && selected) small else large,
            bottomRightCornerRadius = if (nextSelected && selected) small else large,
            bottomLeftCornerRadius = if (nextSelected && selected) small else large,
        )
        val path = Path().apply { addRoundRect(shape) }
        if (selected) drawPath(path, tint)
        if (focused) {
            val stroke = 2.dp.toPx()
            val inset = RoundRect(
                left + stroke / 2, top + stroke / 2, right - stroke / 2, bottom - stroke / 2,
                topLeftCornerRadius = shape.topLeftCornerRadius, topRightCornerRadius = shape.topRightCornerRadius,
                bottomRightCornerRadius = shape.bottomRightCornerRadius, bottomLeftCornerRadius = shape.bottomLeftCornerRadius,
            )
            drawPath(Path().apply { addRoundRect(inset) }, ring, style = Stroke(stroke))
        }
    }
}

/** What the select toolbar's actions do; built by [PageEditor] around the editor's commands. */
internal class SelectModeCommands(
    val comment: (() -> Unit)?,
    val clearFormatting: () -> Unit,
    val turnInto: (io.hiki.core.markdown.BlockKind) -> Unit,
    val copyMarkdown: () -> Unit,
    val embedElsewhere: (() -> Unit)?,
    val duplicate: () -> Unit,
    val moveTo: () -> Unit,
    val copyLinks: () -> Unit,
    val copyAsEmbed: (() -> Unit)?,
    val delete: () -> Unit,
    /** The page picker of Embed elsewhere…, anchored at its button (shown while the caller says so). */
    val embedElsewherePicker: (@androidx.compose.runtime.Composable () -> Unit)? = null,
    /** The page picker of Move to…, anchored at the ⋯ button it was chosen from. */
    val moveToPicker: (@androidx.compose.runtime.Composable () -> Unit)? = null,
)

/**
 * The floating toolbar's actions (select-blocks.md §2, §4): Comment, Clear formatting, Turn into ▾, Copy as Markdown,
 * Embed elsewhere…, ⋯ (Duplicate, Move to…, Copy block links, Copy as embed), then Delete. A reader without Edit sees
 * only Comment, Copy and Embed elsewhere (editing actions hidden, not disabled).
 */
internal fun selectToolbarActions(
    count: Int,
    contiguous: Boolean,
    canEdit: Boolean,
    currentKind: io.hiki.core.markdown.BlockKind?,
    docked: Boolean,
    commands: SelectModeCommands,
): Pair<List<SelectAction>, List<SelectAction>> {
    val nothing = if (count == 0) "Select blocks first" else null
    // Until block-range threads exist (select-blocks.md §4), Comment is for one block.
    val commentReason = nothing ?: if (count != 1) "Select one block to comment" else null
    val gapReason = nothing ?: if (!contiguous) "Select blocks next to each other to embed" else null
    val actions = buildList {
        commands.comment?.let { add(SelectAction("Comment", EmbedSymbols.AddComment, it, commentReason, labelled = true, docked = true, testTag = "select-comment")) }
        if (canEdit) {
            add(SelectAction("Clear formatting", EmbedSymbols.FormatClear, commands.clearFormatting, nothing, docked = true, shortLabel = "Clear", testTag = "select-clear-formatting"))
            add(
                SelectAction(
                    "Turn into", EmbedSymbols.SwapVert, disabledReason = nothing, docked = true, testTag = "select-turn-into",
                    menu = { close ->
                        group {
                            for (kind in turnIntoKinds) {
                                item(
                                    text = kind.label,
                                    onClick = {
                                        close()
                                        commands.turnInto(kind)
                                    },
                                    leadingIcon = io.hiki.app.ui.menu.contextMenuIcon(kind.icon),
                                    trailingText = kind.markdownHint,
                                    selected = kind == currentKind,
                                )
                            }
                        }
                    },
                ),
            )
        }
        if (!docked) add(SelectAction("Copy as Markdown", EmbedSymbols.ContentCopy, commands.copyMarkdown, nothing, testTag = "select-copy"))
        commands.embedElsewhere?.let { add(SelectAction("Embed elsewhere…", EmbedSymbols.Stacks, it, gapReason, labelled = true, docked = true, shortLabel = "Embed", testTag = "select-embed-elsewhere", popup = commands.embedElsewherePicker)) }
        if (canEdit || docked) {
            add(
                SelectAction(
                    "More", EmbedSymbols.MoreHoriz, docked = true, testTag = "select-more", popup = commands.moveToPicker,
                    menu = { close ->
                        val entries = buildList {
                            if (canEdit) add(MoreEntry("Duplicate", EmbedSymbols.ContentCopy, nothing, shortcutLabel("D"), commands.duplicate))
                            if (canEdit) add(MoreEntry("Move to…", EmbedSymbols.DriveFileMove, nothing, null, commands.moveTo))
                            add(MoreEntry("Copy block links", EmbedSymbols.Link, nothing, null, commands.copyLinks))
                            commands.copyAsEmbed?.let { add(MoreEntry("Copy as embed", EmbedSymbols.Stacks, gapReason, null, it)) }
                            if (docked) add(MoreEntry("Copy as Markdown", EmbedSymbols.ContentCopy, nothing, null, commands.copyMarkdown))
                        }
                        group {
                            for (entry in entries) {
                                item(
                                    text = entry.text,
                                    onClick = {
                                        close()
                                        entry.action()
                                    },
                                    leadingIcon = io.hiki.app.ui.menu.contextMenuIcon(entry.icon),
                                    trailingText = entry.trailing,
                                    enabled = entry.disabledReason == null,
                                )
                            }
                        }
                    },
                ),
            )
        }
    }
    val trailing = if (canEdit) listOf(SelectAction("Delete", EmbedSymbols.Delete, commands.delete, nothing, danger = true, testTag = "select-delete")) else emptyList()
    return actions to trailing
}

/** An item of the toolbar's overflow menu. */
private class MoreEntry(val text: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val disabledReason: String?, val trailing: String?, val action: () -> Unit)

/** "Deleted 3 blocks", "2 of 3 blocks changed" (§5: blocks someone else deleted meanwhile are skipped). */
internal fun selectResultText(verb: String, done: Int, asked: Int): String =
    if (done == asked) "$verb ${blocksText(done)}" else "$done of ${blocksText(asked)} ${verb.lowercase()}"
