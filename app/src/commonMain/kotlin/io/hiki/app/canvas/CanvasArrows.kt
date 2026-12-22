package io.hiki.app.canvas

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.CanvasSymbols
import io.hiki.core.canvas.CanvasConnector
import io.hiki.core.canvas.CanvasItem
import io.hiki.core.canvas.CanvasItemType
import io.hiki.core.canvas.CanvasRouting
import io.hiki.core.canvas.ConnectorEnd
import io.hiki.core.canvas.ConnectorHeads
import io.hiki.core.canvas.ConnectorRoute
import io.hiki.core.canvas.ConnectorRoutePath
import io.hiki.core.canvas.ConnectorSide
import io.hiki.core.canvas.PlanePoint
import io.hiki.core.canvas.PlaneRect
import io.hiki.core.model.BlockId
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * Arrows on the plane (docs/canvas.md §6.3, C2): drawn from their routes (simple routing over their own two items), the
 * label on a `surface` pill at the route's middle, arrowheads, dashes; the side handles that draw a new arrow from a
 * selected item, the end handles that reattach a selected arrow, and the arrow's own toolbar.
 */

/** How far a drawn arrow keeps off its items' sides (dp, as the mockup's `gap`). */
private const val END_GAP = 6.0

/** The arrow layer: every arrow (and the arrow being drawn) in plane px under the plane's layer scale. */
internal fun DrawScope.drawConnectors(state: CanvasState, input: CanvasDrawInput) {
    val unit = density
    val scheme = input.surfaces.scheme
    val overview = input.lod == CanvasLod.Overview
    for (connector in state.connectors) {
        val path = state.connectorPath(connector.id) ?: continue
        val ends = connector.placement?.connector ?: continue
        val selected = connector.id in state.selection
        val gone = path.startGone || path.endGone
        val color = if (selected) scheme.primary else scheme.onSurfaceVariant
        val width = if (overview) 1.5f / state.camera.zoom else if (selected) 3f else 2f
        // An end on a deleted item (§2.5): dashed, to the item's last place, outlined there dashed too.
        drawRoute(path, if (gone) color.copy(alpha = 0.7f) else color, width * unit, ends.dash || gone, ends.heads, unit)
        if (gone) {
            for ((isGone, end) in listOf(path.startGone to ends.from, path.endGone to ends.to)) {
                val lost = (end as? ConnectorEnd.OnItem)?.item?.takeIf { isGone }?.let(state.scene::lastKnownRect) ?: continue
                drawRoundRect(
                    scheme.outline, Offset((lost.x * unit).toFloat(), (lost.y * unit).toFloat()), Size((lost.width * unit).toFloat(), (lost.height * unit).toFloat()),
                    CornerRadius(CanvasMetrics.CARD_CORNER * unit), style = Stroke(1.5f * unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * unit, 6f * unit))),
                )
            }
        }
        if (input.lod == CanvasLod.Full && connector.id !in input.composed) drawConnectorLabel(state, connector, input)
    }
    state.arrowDraft?.let { draft -> draftPath(state, draft)?.let { drawRoute(it, scheme.primary, 2f * unit, dash = true, heads = ConnectorHeads.End, unit = unit) } }
}

/** The route of the arrow being drawn: from its start to the item under the pointer, or to the pointer. */
internal fun draftPath(state: CanvasState, draft: CanvasArrowDraft): ConnectorRoutePath? {
    val to = state.dragEnd(draft.target, draft.x, draft.y).let { if (it is ConnectorEnd.Free) ConnectorEnd.Free(draft.x, draft.y) else it }
    val rects = buildMap {
        for (end in listOf(draft.from, to)) (end as? ConnectorEnd.OnItem)?.item?.let { id -> state.rects[id]?.let { put(id, it) } }
    }
    return CanvasRouting.route(CanvasConnector(draft.from, to, ConnectorRoute.Elbow), rects)
}

private fun DrawScope.drawRoute(path: ConnectorRoutePath, color: Color, strokeWidth: Float, dash: Boolean, heads: ConnectorHeads, unit: Float) {
    val points = trimmed(path, END_GAP).map { Offset((it.x * unit).toFloat(), (it.y * unit).toFloat()) }
    if (points.size < 2) return
    val line = Path().apply {
        moveTo(points.first().x, points.first().y)
        for (point in points.drop(1)) lineTo(point.x, point.y)
    }
    val effect = if (dash) PathEffect.dashPathEffect(floatArrayOf(6f * unit, 6f * unit)) else null
    drawPath(line, color, style = Stroke(strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = effect))
    val headLength = 10f * unit
    if (heads != ConnectorHeads.None) drawHead(points[points.size - 2], points.last(), headLength, color)
    if (heads == ConnectorHeads.Both) drawHead(points[1], points.first(), headLength, color)
}

/** [path]'s points with its ends pulled in by [gap] dp along their segments (the arrow keeps off the sides). */
private fun trimmed(path: ConnectorRoutePath, gap: Double): List<PlanePoint> {
    val points = path.points.toMutableList()
    if (points.size < 2) return points
    fun pulled(from: PlanePoint, toward: PlanePoint): PlanePoint {
        val length = hypot(toward.x - from.x, toward.y - from.y)
        if (length <= gap * 2) return from
        return PlanePoint(from.x + (toward.x - from.x) / length * gap, from.y + (toward.y - from.y) / length * gap)
    }
    if (path.startSide != null) points[0] = pulled(points[0], points[1])
    if (path.endSide != null) points[points.lastIndex] = pulled(points.last(), points[points.lastIndex - 1])
    return points
}

/** A filled arrowhead at [tip] pointing away from [from]. */
private fun DrawScope.drawHead(from: Offset, tip: Offset, length: Float, color: Color) {
    val angle = atan2((tip.y - from.y).toDouble(), (tip.x - from.x).toDouble())
    val spread = 0.45
    val left = Offset((tip.x - length * cos(angle - spread)).toFloat(), (tip.y - length * sin(angle - spread)).toFloat())
    val right = Offset((tip.x - length * cos(angle + spread)).toFloat(), (tip.y - length * sin(angle + spread)).toFloat())
    drawPath(Path().apply { moveTo(tip.x, tip.y); lineTo(left.x, left.y); lineTo(right.x, right.y); close() }, color)
}

/** The label pill (mockup `.clabel`): `surface`, a 1 dp `outlineVariant` border, 12 dp corners, Label Large-ish text. */
private fun DrawScope.drawConnectorLabel(state: CanvasState, connector: CanvasItem, input: CanvasDrawInput) {
    val label = connector.head.text.trim().lineSequence().firstOrNull()?.trim().orEmpty()
    if (label.isEmpty()) return
    val rect = state.connectorLabelRect(connector.id) ?: return
    val unit = density
    val scheme = input.surfaces.scheme
    val style = TextStyle(fontSize = 13.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = scheme.onSurfaceVariant)
    val layout = input.measurer.measure(
        AnnotatedString(label), style, TextOverflow.Ellipsis, maxLines = 1,
        constraints = Constraints(maxWidth = ((CanvasState.CONNECTOR_LABEL_MAX_WIDTH - 20) * unit).roundToInt()), density = this,
    )
    val width = layout.size.width + 20f * unit
    val height = layout.size.height + 4f * unit
    val left = (rect.centerX * unit).toFloat() - width / 2
    val top = (rect.centerY * unit).toFloat() - height / 2
    drawRoundRect(scheme.surface, Offset(left, top), Size(width, height), CornerRadius(12f * unit))
    drawRoundRect(scheme.outlineVariant, Offset(left, top), Size(width, height), CornerRadius(12f * unit), style = Stroke(1f * unit))
    drawText(layout, topLeft = Offset(left + 10f * unit, top + 2f * unit))
}

/**
 * The selection chrome of arrows (screen space): a selected arrow's two end handles (drag to reattach, §6.3), and a
 * selected item's four side handles (drag to draw an arrow from it, §6.2, §6.5 "round side handles for arrows").
 */
@Composable
internal fun ArrowHandles(state: CanvasState, phone: Boolean, leftCovered: Boolean) {
    if (state.readOnly || state.movePreview != null || state.resizePreview != null) return
    val selected = state.selection.singleOrNull()?.let(state::item) ?: return
    if (selected.type == CanvasItemType.Connector) {
        val path = state.connectorPath(selected.id) ?: return
        EndHandle(state, selected.id, start = true, at = path.start, phone = phone)
        EndHandle(state, selected.id, start = false, at = path.end, phone = phone)
        path.bend?.let { bend -> BendHandle(state, selected.id, bend, phone) }
        return
    }
    // Frames too (review round 1, #10); not while typing in the card.
    if (state.editingItemId != null) return
    val rect = state.rects[selected.id] ?: return
    // The item toolbar sits left of the item: its handle would be under it.
    val sides = listOf(ConnectorSide.Top, ConnectorSide.Right, ConnectorSide.Bottom) + if (leftCovered) emptyList() else listOf(ConnectorSide.Left)
    for (side in sides) SideHandle(state, selected, rect, side, phone)
}

/** A round handle 12 dp outside the middle of [side]; dragging it draws an arrow from the item. */
@Composable
private fun SideHandle(state: CanvasState, item: CanvasItem, rect: PlaneRect, side: ConnectorSide, phone: Boolean) {
    val camera = state.camera
    val density = LocalDensity.current
    val target = if (phone) 32.dp else 20.dp
    val targetPx = with(density) { target.toPx() }
    val outside = with(density) { 22.dp.toPx() }
    val anchor = CanvasRouting.pointOn(rect, side, 0.5)
    val x = camera.screenX(anchor.x) + when (side) {
        ConnectorSide.Left -> -outside
        ConnectorSide.Right -> outside
        else -> 0f
    } - targetPx / 2
    val y = camera.screenY(anchor.y) + when (side) {
        ConnectorSide.Top -> -outside
        ConnectorSide.Bottom -> outside
        else -> 0f
    } - targetPx / 2
    val scheme = MaterialTheme.colorScheme
    val currentOrigin by rememberUpdatedState(Offset(x, y))
    Box(
        Modifier
            .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .size(target)
            .testTag("canvas-arrow-handle-${side.name.lowercase()}")
            .pointerInput(item.id, side) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val origin = currentOrigin
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val screen = origin + change.position
                        val planeX = camera.planeX(screen.x)
                        val planeY = camera.planeY(screen.y)
                        change.consume()
                        if (!change.pressed) {
                            val draft = state.arrowDraft
                            state.arrowDraft = null
                            if (draft != null && (draft.target != null || hypot(planeX - anchor.x, planeY - anchor.y) > 24)) {
                                state.createArrow(draft.from, state.dragEnd(draft.target, planeX, planeY))
                            }
                            break
                        }
                        val over = state.arrowTargetAt(planeX, planeY, item.id)
                        state.arrowDraft = CanvasArrowDraft(ConnectorEnd.OnItem(item.id, side, 0.5), planeX, planeY, over)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Mockup `.sidehandle`: a 14 dp `primary` dot with a 2 dp ring in the plane's lightest surface.
        Box(Modifier.size(14.dp).clip(CircleShape).background(scheme.surfaceContainerLowest).padding(2.dp).clip(CircleShape).background(scheme.primary))
    }
}

/** An arrow end's handle: drag it onto an item (or empty plane) to reattach that end. */
@Composable
private fun EndHandle(state: CanvasState, connectorId: BlockId, start: Boolean, at: PlanePoint, phone: Boolean) {
    val camera = state.camera
    val density = LocalDensity.current
    val target = if (phone) 32.dp else 20.dp
    val targetPx = with(density) { target.toPx() }
    // The handle stays where the drag started (a handle following its own drag would skew the pointer's position).
    var pinned by remember(connectorId, start) { mutableStateOf<PlanePoint?>(null) }
    val shownAt = pinned ?: at
    val x = camera.screenX(shownAt.x) - targetPx / 2
    val y = camera.screenY(shownAt.y) - targetPx / 2
    val scheme = MaterialTheme.colorScheme
    val currentAt by rememberUpdatedState(at)
    Box(
        Modifier
            .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .size(target)
            .testTag("canvas-arrow-end-${if (start) "start" else "end"}")
            .pointerInput(connectorId, start) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startAt = currentAt
                    pinned = startAt
                    val origin = Offset(camera.screenX(startAt.x) - targetPx / 2, camera.screenY(startAt.y) - targetPx / 2)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val screen = origin + change.position
                        val planeX = camera.planeX(screen.x)
                        val planeY = camera.planeY(screen.y)
                        change.consume()
                        if (!change.pressed) {
                            state.endDrag?.let(state::reattach)
                            state.endDrag = null
                            break
                        }
                        if ((change.position - down.position).getDistance() < viewConfiguration.touchSlop && state.endDrag == null) continue
                        val ends = state.item(connectorId)?.placement?.connector
                        val otherItem = ((if (start) ends?.to else ends?.from) as? ConnectorEnd.OnItem)?.item
                        state.endDrag = CanvasEndDrag(connectorId, start, planeX, planeY, state.arrowTargetAt(planeX, planeY, otherItem))
                    }
                    pinned = null
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(scheme.primary).drawBehind { drawCircle(scheme.surface, radius = 2.dp.toPx()) })
    }
}

/**
 * An elbow's middle-segment handle (§6.3 "elbow: drag the middle segment"): a small pill across the segment's middle,
 * dragged along the axis the segment can move on; the drop writes `connectorMid` (one undo step).
 */
@Composable
private fun BendHandle(state: CanvasState, connectorId: BlockId, bend: io.hiki.core.canvas.ElbowBend, phone: Boolean) {
    val camera = state.camera
    val density = LocalDensity.current
    val long = if (phone) 32.dp else 24.dp
    val short = if (phone) 20.dp else 12.dp
    val width = if (bend.vertical) short else long
    val height = if (bend.vertical) long else short
    // Pinned while dragging, as the end handles.
    var pinned by remember(connectorId) { mutableStateOf<PlanePoint?>(null) }
    val shown = pinned ?: bend.center
    val x = camera.screenX(shown.x) - with(density) { width.toPx() } / 2
    val y = camera.screenY(shown.y) - with(density) { height.toPx() } / 2
    val currentBend by rememberUpdatedState(bend)
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .size(width + 12.dp, height + 12.dp)
            .padding(6.dp)
            .testTag("canvas-arrow-bend")
            .pointerInput(connectorId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startBend = currentBend
                    pinned = startBend.center
                    val startCoordinate = if (startBend.vertical) startBend.center.x else startBend.center.y
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        val moved = change.position - down.position
                        val coordinate = startCoordinate + (if (startBend.vertical) moved.x else moved.y) / camera.scale
                        val mid = startBend.midAt(coordinate)
                        if (!change.pressed) {
                            state.bendDrag = null
                            if (moved.getDistance() > viewConfiguration.touchSlop) state.setMid(connectorId, mid)
                            break
                        }
                        state.bendDrag = connectorId to mid
                    }
                    pinned = null
                }
            }
            .clip(RoundedCornerShape(6.dp))
            .background(scheme.primary)
            .padding(2.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(scheme.surface),
    )
}

/**
 * "Reattach" chips at the ends of arrows whose item was deleted (§2.5): a click selects the arrow, whose end handle then
 * drags onto another item (or restoring the item heals it).
 */
@Composable
internal fun ReattachChips(state: CanvasState) {
    if (state.readOnly) return
    val camera = state.camera
    // One chip per deleted item, in the middle of its last place (the dashed outline): it selects the first arrow to it.
    val arrowsByLostItem = LinkedHashMap<BlockId, MutableList<BlockId>>()
    for (connector in state.connectors) {
        val path = state.connectorPath(connector.id) ?: continue
        val ends = connector.placement?.connector ?: continue
        for ((gone, end) in listOf(path.startGone to ends.from, path.endGone to ends.to)) {
            val lost = (end as? ConnectorEnd.OnItem)?.item?.takeIf { gone } ?: continue
            arrowsByLostItem.getOrPut(lost) { ArrayList() } += connector.id
        }
    }
    for ((lost, arrows) in arrowsByLostItem) {
        val rect = state.scene.lastKnownRect(lost) ?: continue
        CenteredAtScreen(camera.screenX(rect.centerX), camera.screenY(rect.centerY) - with(LocalDensity.current) { 14.dp.toPx() }) {
            androidx.compose.material3.AssistChip(
                onClick = { state.selection = setOf(arrows.first()) },
                label = { androidx.compose.material3.Text(if (arrows.size == 1) "Reattach" else "Reattach ${arrows.size} arrows") },
                modifier = Modifier.height(28.dp).testTag("canvas-reattach-${arrows.first().value}"),
            )
        }
    }
}

/**
 * The arrow's toolbar above a selected arrow (§6.4: "arrow route/heads" in the selection toolbar): route (straight,
 * elbow, curved), heads (none, end, both), dashed, Label, Comment, Delete.
 */
@Composable
internal fun CanvasArrowToolbar(
    route: ConnectorRoute,
    heads: ConnectorHeads,
    dash: Boolean,
    canComment: Boolean,
    onRoute: (ConnectorRoute) -> Unit,
    onHeads: (ConnectorHeads) -> Unit,
    onDash: (Boolean) -> Unit,
    onLabel: () -> Unit,
    onComment: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    /** Phones: 34 dp buttons and no Label (a double tap on the arrow types it), so it fits a 360 dp screen. */
    compact: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val size = if (compact) 34.dp else 40.dp
    Surface(modifier = modifier.testTag("canvas-arrow-toolbar"), shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant, shadowElevation = 2.dp) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 2.dp)) {
            ToggleIcon(CanvasSymbols.RouteStraight, "Straight", route == ConnectorRoute.Straight, "canvas-route-straight", size) { onRoute(ConnectorRoute.Straight) }
            ToggleIcon(CanvasSymbols.RouteElbow, "Elbow", route == ConnectorRoute.Elbow, "canvas-route-elbow", size) { onRoute(ConnectorRoute.Elbow) }
            ToggleIcon(CanvasSymbols.RouteCurved, "Curved", route == ConnectorRoute.Curved, "canvas-route-curved", size) { onRoute(ConnectorRoute.Curved) }
            ToolbarDivider()
            ToggleIcon(CanvasSymbols.HeadsNone, "No arrowheads", heads == ConnectorHeads.None, "canvas-heads-none", size) { onHeads(ConnectorHeads.None) }
            ToggleIcon(CanvasSymbols.HeadsEnd, "Arrowhead at the end", heads == ConnectorHeads.End, "canvas-heads-end", size) { onHeads(ConnectorHeads.End) }
            ToggleIcon(CanvasSymbols.HeadsBoth, "Arrowheads at both ends", heads == ConnectorHeads.Both, "canvas-heads-both", size) { onHeads(ConnectorHeads.Both) }
            ToggleIcon(CanvasSymbols.Dash, "Dashed", dash, "canvas-dash", size) { onDash(!dash) }
            ToolbarDivider()
            if (!compact) ToggleIcon(CanvasSymbols.Label, "Label (double-click the arrow)", false, "canvas-arrow-label", size, onClick = onLabel)
            if (canComment) ToggleIcon(CanvasSymbols.AddComment, "Comment", false, "canvas-arrow-comment", size, onClick = onComment)
            ToggleIcon(CanvasSymbols.Delete, "Delete", false, "canvas-arrow-delete", size, onClick = onDelete)
        }
    }
}

/** [content] centred on screen x [centerX] at [y] (px), kept 8 dp inside the canvas's width (phones). */
@Composable
internal fun CenteredAtScreen(centerX: Float, y: Float, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content = content, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            val margin = 8.dp.roundToPx()
            for (placeable in placeables) {
                val x = (centerX - placeable.width / 2f).roundToInt().coerceIn(margin, (constraints.maxWidth - placeable.width - margin).coerceAtLeast(margin))
                placeable.place(x, y.roundToInt())
            }
        }
    }
}

/**
 * Connection points around the pointer (review round 1, #13 and its follow-up): while the Arrow tool hovers the plane,
 * while an arrow is drawn or an end dragged, every card or frame within [CONNECTION_PROXIMITY_DP] (screen dp) outside
 * its edge shows its points, fading in with the pointer's distance, all neutral (`onSurfaceVariant`), solid, no ring.
 * Only the one point the arrow will take (the snap point on the item under the pointer) is `primary` with a ring
 * (user 2026-12-05).
 */
@Composable
internal fun ConnectionPointsOverlay(state: CanvasState) {
    val draft = state.arrowDraft
    val drag = state.endDrag
    val hover = state.arrowHover?.takeIf { state.tool == CanvasTool.Arrow && draft == null }
    val (focusId, pointer) = when {
        draft != null -> draft.target to PlanePoint(draft.x, draft.y)
        drag != null -> drag.target to PlanePoint(drag.x, drag.y)
        hover != null -> state.arrowTargetAt(hover.x, hover.y, null) to hover
        else -> return
    }
    val camera = state.camera
    val density = LocalDensity.current
    val radius = with(density) { CONNECTION_PROXIMITY_DP.dp.toPx() } / camera.scale.coerceAtLeast(0.01f)
    val near = nearbyItems(state, pointer, radius.toDouble()).filter { it != focusId }
    val scheme = MaterialTheme.colorScheme
    val pointerOnScreen = Offset(camera.screenX(pointer.x), camera.screenY(pointer.y))
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize().testTag("canvas-connection-points")) {
        val reach = 160.dp.toPx()
        // Nearby items: neutral dots, by distance.
        for (itemId in near) {
            val rect = state.rects[itemId] ?: continue
            for (connection in CanvasRouting.connectionPoints(rect)) {
                val center = Offset(camera.screenX(connection.point.x), camera.screenY(connection.point.y))
                drawCircle(scheme.onSurfaceVariant.copy(alpha = connectionPointAlpha((center - pointerOnScreen).getDistance(), reach)), 3.dp.toPx(), center)
            }
        }
        // The item in focus: primary dots, the snap point ringed.
        val focusRect = focusId?.let { state.rects[it] } ?: return@Canvas
        val snapped = CanvasRouting.closestConnection(focusRect, pointer.x, pointer.y)
        for (connection in CanvasRouting.connectionPoints(focusRect)) {
            val center = Offset(camera.screenX(connection.point.x), camera.screenY(connection.point.y))
            if (connection == snapped) {
                drawCircle(scheme.surface, 7.dp.toPx(), center)
                drawCircle(scheme.primary, 7.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                drawCircle(scheme.primary, 3.dp.toPx(), center)
            } else {
                drawCircle(scheme.onSurfaceVariant.copy(alpha = connectionPointAlpha((center - pointerOnScreen).getDistance(), reach)), 3.dp.toPx(), center)
            }
        }
    }
}

/** How far outside an item's edge (screen dp) its connection points show as the pointer approaches. */
internal const val CONNECTION_PROXIMITY_DP = 64f

/** Cards and frames whose rectangle is within [radius] plane dp of [pointer] (inside counts as 0). */
internal fun nearbyItems(state: CanvasState, pointer: PlanePoint, radius: Double): List<io.hiki.core.model.BlockId> {
    val area = PlaneRect(pointer.x - radius, pointer.y - radius, radius * 2, radius * 2)
    return state.index.query(area).filter { itemId ->
        val item = state.item(itemId) ?: return@filter false
        if (item.type == CanvasItemType.Connector) return@filter false
        val rect = state.rects[itemId] ?: return@filter false
        distanceToRect(rect, pointer) <= radius
    }
}

/** The distance from [point] to [rect] (0 inside). */
internal fun distanceToRect(rect: PlaneRect, point: PlanePoint): Double {
    val dx = maxOf(rect.x - point.x, 0.0, point.x - rect.right)
    val dy = maxOf(rect.y - point.y, 0.0, point.y - rect.bottom)
    return hypot(dx, dy)
}

/** A connection point's opacity at [distance] px from the pointer: 1 at the pointer, fading to 0.15 at [reach] and beyond. */
internal fun connectionPointAlpha(distance: Float, reach: Float): Float = (1f - distance / reach).coerceIn(0.15f, 1f)

@Composable
internal fun ToolbarDivider() {
    Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.outlineVariant))
}
