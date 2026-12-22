package io.hiki.app.editor

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.core.model.BlockId

/*
 * The block handle (docs/editor.md "Block handle", user decision 2026-11-18): PC only (mouse), left of each block's
 * first line, shown while the block is hovered. Three dots; while dragged they merge into one line. Dragging moves the
 * block to another slot (a drop line shows where), a click opens the block's menu (the context menu; a database's
 * own menu). Touch has no handle: a long press opens the same menu.
 */

const val BLOCK_HANDLE_TAG = "block-handle"

/** The gutter left of each block that holds its handle (proposed). */
internal val HandleGutter = 30.dp
internal val HandleSize = 24.dp
private val DotSize = 4.dp
private val DotSpacing = 6.dp
private val LineLength = 20.dp

/** The handle's drag: the lifted block, the pointer (in the list's coordinates) and the drop slot. */
@Stable
internal class BlockDragState {
    var blockId by mutableStateOf<BlockId?>(null)
    var pointerY by mutableFloatStateOf(0f)

    /** Drop before `blocks[slot]` (`blocks.size`: after the last block); null: no slot yet. */
    var slot by mutableStateOf<Int?>(null)

    /** A press on a handle is under way: the list's drag-select leaves the gesture alone. */
    var pressed = false
}

/**
 * Lays the content out [gutter] (plus [end]) wider, starting [gutter] before its own slot and ending [end] after it, so
 * the handle beside a block (and the hover 💬 after it) is inside the block's layout (hover and hit testing) while the
 * block's text stays where it was.
 */
internal fun Modifier.extendStart(gutter: Dp, end: Dp = 0.dp): Modifier = layout { measurable, constraints ->
    val extra = gutter.roundToPx() + end.roundToPx()
    val placeable = measurable.measure(
        if (constraints.hasBoundedWidth) constraints.copy(minWidth = constraints.minWidth + extra, maxWidth = constraints.maxWidth + extra) else constraints,
    )
    layout((placeable.width - extra).coerceAtLeast(0), placeable.height) { placeable.place(-gutter.roundToPx(), 0) }
}

/**
 * A block's handle. [onClick] and [onDragTo] get the handle's coordinates; [onDragEnd]'s argument is whether the drag
 * ended with a release (else it was cancelled).
 */
@Composable
internal fun BlockHandle(
    visible: Boolean,
    dragging: Boolean,
    drag: BlockDragState,
    /** A click; the flag is whether Shift was held (Shift+click enters select mode, docs/select-blocks.md §1). */
    onClick: (LayoutCoordinates, Boolean) -> Unit,
    onDragStart: () -> Unit,
    onDragTo: (Offset, LayoutCoordinates) -> Unit,
    onDragEnd: (released: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Select mode on touch: the handle shows there too and a tap opens the block's menu (no drag). */
    acceptsTouch: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val morph by animateFloatAsState(if (dragging) 1f else 0f, motion.fastSpatialSpec())
    val shown by animateFloatAsState(if (visible || dragging) 1f else 0f, motion.fastEffectsSpec())
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val highlight by animateFloatAsState(if (hovered || dragging) 1f else 0f, motion.fastEffectsSpec())
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Canvas(
        modifier
            .size(HandleSize)
            .testTag(BLOCK_HANDLE_TAG)
            .onGloballyPositioned { coordinates = it }
            .alpha(shown)
            .hoverable(hover)
            .pointerHoverIcon(PointerIcon.Hand)
            .pointerInput(drag) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (down.type == PointerType.Touch && !acceptsTouch) return@awaitEachGesture
                    val touch = down.type == PointerType.Touch
                    down.consume()
                    drag.pressed = true
                    var moving = false
                    var released = false
                    var shift = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) {
                                released = true
                                shift = event.keyboardModifiers.isShiftPressed
                                break
                            }
                            if (!moving && (touch || (change.position - down.position).getDistance() < viewConfiguration.touchSlop)) continue
                            if (!moving) {
                                moving = true
                                onDragStart()
                            }
                            coordinates?.takeIf { it.isAttached }?.let { onDragTo(change.position, it) }
                        }
                    } finally {
                        drag.pressed = false
                        if (moving) onDragEnd(released)
                    }
                    if (released && !moving) coordinates?.takeIf { it.isAttached }?.let { handle -> onClick(handle, shift) }
                }
            },
    ) {
        // Three dots, 6 dp apart, that stretch into one 20 dp line while the block is dragged. Hover lights them up in
        // `primary` (no state layer; the 24 dp hit area stays).
        val dot = DotSize.toPx()
        val color = lerp(colors.onSurfaceVariant, colors.primary, highlight)
        val lineTop = (size.height - LineLength.toPx()) / 2
        for (i in 0..2) {
            val restTop = size.height / 2 + (i - 1) * DotSpacing.toPx() - dot / 2
            val top = restTop + (lineTop - restTop) * morph
            val height = dot + (LineLength.toPx() - dot) * morph
            drawRoundRect(color, topLeft = Offset(size.width / 2 - dot / 2, top), size = Size(dot, height), cornerRadius = CornerRadius(dot / 2))
        }
    }
}

/** Test tag of a heading's fold chevron. */
internal const val HEADING_CHEVRON_TAG = "hiki-heading-chevron"

/**
 * Where a heading's fold chevron sits, from the row's start (the gutter's start), given the page's [sideMargin] left of
 * the text: on PC left of ⋮, centred 31 dp before the text, or closer when the margin is narrower (its glyph stays
 * inside); on touch, which has no ⋮, centred in the margin (at most 15 dp out, ⋮'s place), so phones' 16 dp fit it.
 */
internal fun headingChevronStart(touch: Boolean, sideMargin: Dp): Dp {
    val centreBeforeText = if (touch) minOf(15.dp, sideMargin / 2) else minOf(31.dp, sideMargin - 8.dp).coerceAtLeast(sideMargin / 2)
    return HandleGutter - centreBeforeText - HandleSize / 2
}

/**
 * A heading's fold chevron (docs/editor.md §16), drawn like ⋮: no state layer, `onSurfaceVariant`, `primary` on hover,
 * in the same 24 dp. It points right while the section is collapsed and down while it is open (rotation on
 * fastSpatial). Shown while [visible]; otherwise transparent and not clickable.
 */
@Composable
internal fun HeadingFoldChevron(collapsed: Boolean, visible: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    // It sits left of the row, outside its hover: hovering the chevron itself keeps it shown.
    val showing = visible || hovered
    val shown by animateFloatAsState(if (showing) 1f else 0f, motion.fastEffectsSpec())
    val angle by animateFloatAsState(if (collapsed) -90f else 0f, motion.fastSpatialSpec())
    val highlight by animateFloatAsState(if (hovered) 1f else 0f, motion.fastEffectsSpec())
    androidx.compose.foundation.layout.Box(
        modifier
            .size(HandleSize)
            .alpha(shown)
            .hoverable(hover)
            .then(
                if (showing) {
                    Modifier
                        .testTag(HEADING_CHEVRON_TAG)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .clickable(interactionSource = hover, indication = null, onClick = onToggle)
                        .semantics { contentDescription = if (collapsed) "Expand section" else "Collapse section" }
                } else {
                    Modifier
                },
            ),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            io.hiki.app.icons.CalloutSymbols.ExpandMore,
            contentDescription = null,
            tint = lerp(colors.onSurfaceVariant, colors.primary, highlight),
            modifier = Modifier.size(20.dp).rotate(angle),
        )
    }
}
