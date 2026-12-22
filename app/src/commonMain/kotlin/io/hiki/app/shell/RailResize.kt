package io.hiki.app.shell

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDragHandle
import androidx.compose.material3.VerticalDragHandleDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.sidebar.ScrollbarHitRegions
import io.hiki.app.sidebar.SidebarMetrics
import kotlin.math.abs

/** Width of the box the drag handle is centred in (M3 `DragHandleTokens.ContainerWidth`). */
private val DragHandleContainerWidth = 24.dp

/**
 * The pill's size while pressed or dragged. The M3 default (12 × 52 dp) looked too heavy on the rail's
 * edge (user feedback 2026-11-13), so it only grows to 6 dp wide; the height still grows to 52 dp.
 */
private val PillActiveSize = DpSize(6.dp, 52.dp)

/**
 * Half the size of the area around the pill that always resizes, even over a scrollbar. It stays at the M3
 * default pressed size (12 × 52 dp) so the hit target doesn't shrink with the thinner active pill.
 */
private val PillHitHalfWidth = 6.dp
private val PillHitHalfHeight = 26.dp

/**
 * Where the pill's centre lies relative to the rail's trailing edge: in the middle of the gap between the sidebar's
 * content and the content pane (the rail's 12 dp end padding; ui-sidebar.md "Content pane"), not on the pane's edge.
 */
internal val DragHandleCenterFromRailEdge: Dp = -SidebarMetrics.RailPaddingHorizontal / 2

/** Holds the zone's layout coordinates for the pointer handler (not state: nothing recomposes on it). */
private class CoordinatesHolder {
    var coordinates: LayoutCoordinates? = null
}

/**
 * The rail resize zone, applied to a container that starts at the rail's leading edge and spans the whole
 * shell. It watches the pointer in the initial pass (so it sees moves over any child without taking them)
 * and:
 *
 * - reports whether the pointer is near the rail's trailing edge (within [SidebarMetrics.ResizeZoneInsideRail]
 *   inside, [SidebarMetrics.ResizeZoneOutsideRail] outside) — the drag handle is shown then — and whether a
 *   press there would resize. A press resizes everywhere in the zone except over a visible scrollbar
 *   ([ScrollbarHitRegions]), which keeps working; on the pill itself the resize always wins;
 * - turns a primary-button press on a resize target into a drag: the rail follows the pointer, and the
 *   handle gets [DragInteraction]s (M3 pressed/dragged appearance) from the press on.
 *
 * Touch pointers are ignored (touch layouts have no resize handle).
 *
 * @param onResizeStart called on press; returns the rail width (dp) the drag starts from.
 * @param onResize the new, unclamped rail width (dp) for the pointer's position.
 */
@Composable
internal fun rememberRailResizeZoneModifier(
    railWidth: () -> Dp,
    scrollbarHitRegions: ScrollbarHitRegions,
    interactionSource: MutableInteractionSource,
    onPointerZoneChanged: (isNearEdge: Boolean, isOnResizeTarget: Boolean) -> Unit,
    onResizeStart: () -> Float,
    onResize: (widthDp: Float) -> Unit,
    onResizeEnd: () -> Unit,
): Modifier {
    val currentRailWidth by rememberUpdatedState(railWidth)
    val currentOnPointerZoneChanged by rememberUpdatedState(onPointerZoneChanged)
    val currentOnResizeStart by rememberUpdatedState(onResizeStart)
    val currentOnResize by rememberUpdatedState(onResize)
    val currentOnResizeEnd by rememberUpdatedState(onResizeEnd)
    val coordinatesHolder = remember { CoordinatesHolder() }
    return remember(scrollbarHitRegions, interactionSource) {
        Modifier
            .onGloballyPositioned { coordinatesHolder.coordinates = it }
            .pointerInput(Unit) {
                var reportedNearEdge = false
                var reportedOnResizeTarget = false
                fun report(isNearEdge: Boolean, isOnResizeTarget: Boolean) {
                    if (isNearEdge == reportedNearEdge && isOnResizeTarget == reportedOnResizeTarget) return
                    reportedNearEdge = isNearEdge
                    reportedOnResizeTarget = isOnResizeTarget
                    currentOnPointerZoneChanged(isNearEdge, isOnResizeTarget)
                }
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull() ?: continue
                        if (change.type == PointerType.Touch || event.type == PointerEventType.Exit) {
                            report(isNearEdge = false, isOnResizeTarget = false)
                            continue
                        }
                        val position = change.position
                        val distanceFromEdge = position.x - currentRailWidth().toPx()
                        val isNearEdge = distanceFromEdge >= -SidebarMetrics.ResizeZoneInsideRail.toPx() &&
                            distanceFromEdge <= SidebarMetrics.ResizeZoneOutsideRail.toPx()
                        val isOnPill = abs(distanceFromEdge - DragHandleCenterFromRailEdge.toPx()) <= PillHitHalfWidth.toPx() &&
                            abs(position.y - size.height / 2f) <= PillHitHalfHeight.toPx()
                        val isOverScrollbar = coordinatesHolder.coordinates
                            ?.let { scrollbarHitRegions.contains(it.localToWindow(position)) } == true
                        val isOnResizeTarget = isNearEdge && (isOnPill || !isOverScrollbar)
                        report(isNearEdge, isOnResizeTarget)

                        val startsResize = event.type == PointerEventType.Press && isOnResizeTarget &&
                            event.buttons.isPrimaryPressed && !change.isConsumed
                        if (!startsResize) continue
                        change.consume()
                        val startX = position.x
                        val startWidthDp = currentOnResizeStart()
                        val dragStart = DragInteraction.Start()
                        interactionSource.tryEmit(dragStart)
                        try {
                            while (true) {
                                val dragEvent = awaitPointerEvent(PointerEventPass.Initial)
                                val dragChange = dragEvent.changes.firstOrNull { it.id == change.id } ?: break
                                dragChange.consume()
                                if (!dragChange.pressed) break
                                currentOnResize(startWidthDp + (dragChange.position.x - startX).toDp().value)
                            }
                        } finally {
                            interactionSource.tryEmit(DragInteraction.Stop(dragStart))
                            currentOnResizeEnd()
                        }
                    }
                }
            }
    }
}

/**
 * The rail's resize affordance: the stock M3 Expressive [VerticalDragHandle] (4 × 48 dp `outline` pill;
 * [PillActiveSize] `onSurface` with medium corners while pressed or dragged), centred vertically, in the gap between
 * the sidebar and the content pane ([DragHandleCenterFromRailEdge]). Fades in and out ([isShown]) with `fastEffectsSpec()`. Input is handled by
 * [rememberRailResizeZoneModifier]; [interactionSource] carries its drag interactions to the handle.
 */
@Composable
internal fun RailDragHandle(
    railWidth: Dp,
    isShown: Boolean,
    currentWidthDp: Float,
    interactionSource: MutableInteractionSource,
) {
    val handleAlpha by animateFloatAsState(
        targetValue = if (isShown) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .offset { IntOffset((railWidth + DragHandleCenterFromRailEdge - DragHandleContainerWidth / 2).roundToPx(), 0) }
            .width(DragHandleContainerWidth)
            .fillMaxHeight()
            .graphicsLayer { alpha = handleAlpha }
            .semantics { contentDescription = "Resize sidebar (${currentWidthDp.toInt()} dp)" },
    ) {
        // The handle's 48 dp minimum touch target would cover rail content; the resize zone is the target.
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            VerticalDragHandle(
                sizes = VerticalDragHandleDefaults.sizes(pressedSize = PillActiveSize, draggedSize = PillActiveSize),
                interactionSource = interactionSource,
            )
        }
    }
}
