package io.hiki.app.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.ui.menu.ContextMenuGroups
import io.hiki.app.ui.menu.ContextMenuItem
import io.hiki.app.ui.menu.contextMenuIcon
import io.hiki.core.embeds.EmbedBracket
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

const val EMBEDDED_IN_BRACKET_TAG = "embedded-in-bracket"

/** The bracket's stroke and its ticks at the stretch's first and last block. */
private val BracketStroke = 2.dp
private val BracketTick = 6.dp
private val BracketInset = 4.dp

/**
 * The bracket's hover band (embeds review round 1): 24 dp wide, centred on the line and its ticks (from 10 dp before
 * the gutter's start). Hovering it draws nothing but the line's hover colour (review round 2) and the tooltip. Since
 * 2026-12-04 the bracket is a quiet marker: the band takes no clicks and shares every pointer event with what lies
 * under it, so the page margin's resize handle and the block handle stay as easy to hit as without a bracket.
 */
internal val BracketTargetWidth = 24.dp
private val BracketTargetStart = (-10).dp

/**
 * Which "Embedded in" bracket the pointer is over (any of its rows), so the whole stretch shows the hover colour, not
 * only the row under the pointer.
 */
@Stable
internal class EmbeddedInState {
    private val hoveredRows = mutableStateMapOf<BlockId, Int>()

    fun isActive(bracket: EmbedBracket): Boolean = (hoveredRows[bracket.firstBlockId] ?: 0) > 0

    fun hovering(bracket: EmbedBracket, entered: Boolean) {
        val count = (hoveredRows[bracket.firstBlockId] ?: 0) + if (entered) 1 else -1
        if (count <= 0) hoveredRows.remove(bracket.firstBlockId) else hoveredRows[bracket.firstBlockId] = count
    }
}

/**
 * The source page's "Embedded in" bracket (docs/embeds.md §3.3, decided: a bracket in the margin): a thin line at the
 * gutter's start beside an embedded stretch, with ticks at its [first] and [last] block, in [color] (low emphasis:
 * `secondaryContainer`, the open page's and the Share button's role; hovering changes only this colour, review
 * round 2). Editing there needs no confirmation; the bracket is the warning.
 */
internal fun Modifier.embeddedInBracket(first: Boolean, last: Boolean, color: Color): Modifier = drawBehind {
    val stroke = BracketStroke.toPx()
    val x = stroke / 2
    val top = if (first) BracketInset.toPx() else 0f
    val bottom = size.height - if (last) BracketInset.toPx() else 0f
    drawLine(color, Offset(x, top), Offset(x, bottom), stroke, StrokeCap.Round)
    if (first) drawLine(color, Offset(x, top), Offset(x + BracketTick.toPx(), top), stroke, StrokeCap.Round)
    if (last) drawLine(color, Offset(x, bottom), Offset(x + BracketTick.toPx(), bottom), stroke, StrokeCap.Round)
}

/** The count of [pageCount] pages: "1 page", "2 pages". */
private fun pagesCount(pageCount: Int): String = if (pageCount == 1) "1 page" else "$pageCount pages"

/** The block menus' item text: "Embedded in 2 pages" (docs/embeds.md §13, decided 2026-12-04). */
internal fun embeddedInMenuText(pageCount: Int): String = "Embedded in ${pagesCount(pageCount)}"

/** "Embedded in" in bold (embeds review round 1: for distinction; the emphasized label style is only Medium), then [rest]. */
@Composable
private fun embeddedInText(rest: String) = buildAnnotatedString {
    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("Embedded in") }
    append(rest)
}

/**
 * The block menus' "Embedded in N pages ›" (docs/embeds.md §13, decided 2026-12-04: instead of clicking the bracket):
 * a submenu of the embedding pages [hosts] (only pages the viewer can see, so N counts only those), each opening its
 * page with [onOpenPage]. Null when no page the viewer can see embeds the block.
 */
internal fun embeddedInMenuItem(hosts: List<Pair<PageId, String>>, onOpenPage: (PageId) -> Unit): ContextMenuItem? {
    val pages = hosts.distinctBy { it.first }
    if (pages.isEmpty()) return null
    return ContextMenuItem(
        text = embeddedInMenuText(pages.size),
        enabled = true,
        onClick = {},
        // The embed's own icon (the slash menu's "Embed", Embed elsewhere…).
        leadingIcon = contextMenuIcon(io.hiki.app.icons.EmbedSymbols.Stacks),
        submenu = pages.map { (pageId, title) ->
            ContextMenuItem(
                text = title.ifBlank { "Untitled" },
                enabled = true,
                onClick = { onOpenPage(pageId) },
                leadingIcon = contextMenuIcon(EditorSymbols.Description),
            )
        },
    )
}

/**
 * [groups] with [item] as a group of its own: before a closing group of danger items (Delete block), else at the end.
 * Unchanged when [item] is null.
 */
internal fun withEmbeddedInGroup(groups: ContextMenuGroups, item: ContextMenuItem?): ContextMenuGroups {
    if (item == null) return groups
    val closesWithDanger = groups.lastOrNull()?.let { group -> group.isNotEmpty() && group.all { it.danger } } == true
    return if (closesWithDanger) groups.dropLast(1) + listOf(listOf(item), groups.last()) else groups + listOf(listOf(item))
}

/**
 * Pointer hover that never takes an event from anything else: it consumes nothing and shares every event with its
 * siblings underneath (hit testing otherwise stops at the topmost sibling that was hit), so clicks reach what lies below.
 *
 * It covers the whole row (plus the band left of it) and counts as hovered only while the pointer is in the first
 * [bandWidthPx] of it: a node as narrow as the band got no Exit when the pointer moved onto the block beside it, so the
 * line kept its hover colour (the user, 2026-12-04). Over the row the node keeps getting Moves and decides by position.
 */
private class PassThroughHoverNode(var bandWidthPx: Float, var onHoverChange: (Boolean) -> Unit) : Modifier.Node(), PointerInputModifierNode {
    private var hovered = false

    private fun update(nowHovered: Boolean) {
        if (hovered == nowHovered) return
        hovered = nowHovered
        onHoverChange(nowHovered)
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Main) return
        when (pointerEvent.type) {
            PointerEventType.Enter, PointerEventType.Move -> update(pointerEvent.changes.any { change -> change.isOverBand(bounds) })
            PointerEventType.Exit -> update(false)
        }
    }

    private fun androidx.compose.ui.input.pointer.PointerInputChange.isOverBand(bounds: IntSize): Boolean =
        position.x >= 0f && position.y >= 0f && position.x < bandWidthPx && position.y < bounds.height

    override fun onCancelPointerInput() = update(false)

    override fun sharePointerInputWithSiblings(): Boolean = true

    override fun onDetach() = update(false)
}

private data class PassThroughHoverElement(val bandWidthPx: Float, val onHoverChange: (Boolean) -> Unit) : ModifierNodeElement<PassThroughHoverNode>() {
    override fun create() = PassThroughHoverNode(bandWidthPx, onHoverChange)

    override fun update(node: PassThroughHoverNode) {
        node.bandWidthPx = bandWidthPx
        node.onHoverChange = onHoverChange
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "passThroughHover"
    }
}

private fun Modifier.passThroughHover(bandWidthPx: Float, onHoverChange: (Boolean) -> Unit): Modifier =
    this then PassThroughHoverElement(bandWidthPx, onHoverChange)

/**
 * The bracket's hover band beside one row of [bracket] (docs/embeds.md §3.3): hovering it gives the whole stretch the
 * active colour and shows a tooltip "**Embedded in** 2 pages" ([hosts]: only pages the viewer can see). A quiet marker
 * since 2026-12-04: no click, no menu, no hand cursor; the block menus list the pages ([embeddedInMenuItem]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BoxScope.EmbeddedInTarget(
    bracket: EmbedBracket,
    hosts: List<Pair<PageId, String>>,
    state: EmbeddedInState,
) {
    if (hosts.isEmpty()) return
    val pageCount = hosts.distinctBy { it.first }.size
    var hovered by remember { mutableStateOf(false) }
    DisposableEffect(hovered, bracket) {
        // Captured: `hovered` is state, so reading it in onDispose would see the new value (false) and never undo the
        // entry; that left the line in its hover colour after the pointer had gone (the user, 2026-12-04).
        val enteredHere = hovered
        if (enteredHere) state.hovering(bracket, entered = true)
        onDispose { if (enteredHere) state.hovering(bracket, entered = false) }
    }
    val tooltipState = rememberTooltipState(isPersistent = true)
    LaunchedEffect(hovered) {
        if (hovered) tooltipState.show() else tooltipState.dismiss()
    }
    // The hover node is this row-level node itself (not a child of it): sharing with siblings is decided at the row. It
    // spans the row plus the band left of it, so it keeps getting Moves after the pointer leaves the band.
    val bandWidthPx = with(LocalDensity.current) { BracketTargetWidth.toPx() }
    Box(
        Modifier
            .matchParentSize()
            .layout { measurable, constraints ->
                val extra = (-BracketTargetStart).roundToPx()
                val width = constraints.maxWidth + extra
                val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
            }
            .passThroughHover(bandWidthPx) { nowHovered -> hovered = nowHovered },
    ) {
        Box(
            Modifier
                .width(BracketTargetWidth)
                .fillMaxHeight()
                .semantics { contentDescription = "Embedded in ${pagesCount(pageCount)}" }
                .testTag(EMBEDDED_IN_BRACKET_TAG),
        ) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            // The app's surface roles rather than the plain tooltip's inverse colours (review round 2: it looked out of place).
            tooltip = {
                PlainTooltip(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) { Text(embeddedInText(" ${pagesCount(pageCount)}"), style = MaterialTheme.typography.labelMedium) }
            },
            state = tooltipState,
            // Shown from the band's own hover above: the tooltip's own gestures would take the band's clicks.
            enableUserInput = false,
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize())
        }
        }
    }
}

