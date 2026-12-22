package io.hiki.core.canvas

import io.hiki.core.model.BlockId
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A point on the plane, in dp at 100 %. */
data class PlanePoint(val x: Double, val y: Double)

/** Which sides an end leaves or enters by: a direction (unit normal) on the plane. */
private fun ConnectorSide.normal(): PlanePoint = when (this) {
    ConnectorSide.Top -> PlanePoint(0.0, -1.0)
    ConnectorSide.Right -> PlanePoint(1.0, 0.0)
    ConnectorSide.Bottom -> PlanePoint(0.0, 1.0)
    ConnectorSide.Left -> PlanePoint(-1.0, 0.0)
    ConnectorSide.Auto -> PlanePoint(0.0, 0.0)
}

private val ConnectorSide.horizontal: Boolean get() = this == ConnectorSide.Left || this == ConnectorSide.Right

/**
 * An arrow's drawn route (docs/canvas.md §6.3, C2's simple routing: its own two items only, decided 9): a polyline on
 * the plane from the start to the end (a curve comes sampled), the sides it leaves and enters by, and where its label
 * sits (the middle of the route by length).
 */
data class ConnectorRoutePath(
    val points: List<PlanePoint>,
    val startSide: ConnectorSide?,
    val endSide: ConnectorSide?,
    /** An elbow's draggable middle segment (two bends between facing sides), else null. */
    val bend: ElbowBend? = null,
    /** An end whose item was deleted: routed to its last place (§2.5), drawn dashed with "Reattach". */
    val startGone: Boolean = false,
    val endGone: Boolean = false,
) {
    val start: PlanePoint get() = points.first()
    val end: PlanePoint get() = points.last()

    val length: Double get() = points.zipWithNext().sumOf { (first, second) -> hypot(second.x - first.x, second.y - first.y) }

    /** The point halfway along the route: the label's place. */
    val middle: PlanePoint
        get() {
            var remaining = length / 2
            for ((first, second) in points.zipWithNext()) {
                val segment = hypot(second.x - first.x, second.y - first.y)
                if (segment >= remaining && segment > 0) {
                    val fraction = remaining / segment
                    return PlanePoint(first.x + (second.x - first.x) * fraction, first.y + (second.y - first.y) * fraction)
                }
                remaining -= segment
            }
            return points.last()
        }

    /** The shortest distance from ([x], [y]) to the route (hit testing). */
    fun distanceTo(x: Double, y: Double): Double = points.zipWithNext().minOfOrNull { (first, second) -> segmentDistance(x, y, first, second) }
        ?: hypot(x - start.x, y - start.y)

    /** The bounds of the route. */
    val bounds: PlaneRect
        get() {
            val left = points.minOf { it.x }
            val top = points.minOf { it.y }
            return PlaneRect(left, top, points.maxOf { it.x } - left, points.maxOf { it.y } - top)
        }
}

/**
 * An elbow's middle segment: [vertical] (it runs up/down and moves along x) or horizontal; it may sit anywhere between
 * [from] (the start's stub, `mid` 0) and [to] (the end's stub, `mid` 1); [center] is its middle, where the handle is.
 */
data class ElbowBend(val vertical: Boolean, val from: Double, val to: Double, val center: PlanePoint) {
    /** The `mid` that puts the segment at plane coordinate [coordinate] (x for a vertical segment, else y). */
    fun midAt(coordinate: Double): Double = if (to == from) 0.5 else ((coordinate - from) / (to - from)).coerceIn(-1.0, 2.0)
}

private fun segmentDistance(x: Double, y: Double, first: PlanePoint, second: PlanePoint): Double {
    val dx = second.x - first.x
    val dy = second.y - first.y
    val lengthSquared = dx * dx + dy * dy
    val fraction = if (lengthSquared == 0.0) 0.0 else (((x - first.x) * dx + (y - first.y) * dy) / lengthSquared).coerceIn(0.0, 1.0)
    return hypot(x - (first.x + fraction * dx), y - (first.y + fraction * dy))
}

/** One place on an item's side where an arrow can attach ([ConnectorEnd.OnItem] with this side and t). */
data class ConnectionPoint(val side: ConnectorSide, val t: Double, val point: PlanePoint) {
    fun endOn(item: BlockId): ConnectorEnd.OnItem = ConnectorEnd.OnItem(item, side, t)
}

/** Routing arrows (§6.3): pure, the same on every replica and in exports. */
object CanvasRouting {
    /** How far an elbow leaves its side before it turns (dp). */
    const val STUB: Double = 24.0

    /** Samples of a curved route. */
    private const val CURVE_SAMPLES: Int = 24

    /**
     * The route of [connector] over the items' [rects]. An end on an item without a rectangle goes to [lastKnown] (a
     * deleted item's last place, §2.5: the path says which end is gone); null when that is unknown too.
     */
    fun route(connector: CanvasConnector, rects: Map<BlockId, PlaneRect>, lastKnown: (BlockId) -> PlaneRect? = { null }): ConnectorRoutePath? {
        val fromItem = (connector.from as? ConnectorEnd.OnItem)?.item
        val toItem = (connector.to as? ConnectorEnd.OnItem)?.item
        val fromRect = fromItem?.let { rects[it] ?: lastKnown(it) ?: return null }
        val toRect = toItem?.let { rects[it] ?: lastKnown(it) ?: return null }
        val startGone = fromItem != null && fromItem !in rects
        val endGone = toItem != null && toItem !in rects
        val fromCentre = fromRect?.let { PlanePoint(it.centerX, it.centerY) } ?: (connector.from as ConnectorEnd.Free).let { PlanePoint(it.x, it.y) }
        val toCentre = toRect?.let { PlanePoint(it.centerX, it.centerY) } ?: (connector.to as ConnectorEnd.Free).let { PlanePoint(it.x, it.y) }
        val startSide = fromRect?.let { side((connector.from as ConnectorEnd.OnItem).side, it, toCentre) }
        val endSide = toRect?.let { side((connector.to as ConnectorEnd.OnItem).side, it, fromCentre) }
        val start = if (fromRect != null && startSide != null) pointOn(fromRect, startSide, (connector.from as ConnectorEnd.OnItem).t) else fromCentre
        val end = if (toRect != null && endSide != null) pointOn(toRect, endSide, (connector.to as ConnectorEnd.OnItem).t) else toCentre
        var bend: ElbowBend? = null
        val points = when (connector.route) {
            ConnectorRoute.Straight -> listOf(start, end)
            ConnectorRoute.Elbow -> elbow(start, startSide, end, endSide, connector.mid) { bend = it }
            ConnectorRoute.Curved -> curve(start, startSide, end, endSide)
        }
        return ConnectorRoutePath(points, startSide, endSide, bend, startGone, endGone)
    }

    /** [requested], or for Auto the side of [rect] facing [toward] (§6.3: re-picked on every render). */
    fun side(requested: ConnectorSide, rect: PlaneRect, toward: PlanePoint): ConnectorSide {
        if (requested != ConnectorSide.Auto) return requested
        val dx = toward.x - rect.centerX
        val dy = toward.y - rect.centerY
        // Compare against the rectangle's own shape, so a wide card is left by its side only when the other is beside it.
        val horizontalReach = abs(dx) - rect.width / 2
        val verticalReach = abs(dy) - rect.height / 2
        return if (horizontalReach >= verticalReach) {
            if (dx >= 0) ConnectorSide.Right else ConnectorSide.Left
        } else {
            if (dy >= 0) ConnectorSide.Bottom else ConnectorSide.Top
        }
    }

    /** About one connection point per this many dp of a side (review: "one per 80–120 dp"). */
    const val CONNECTION_SPACING: Double = 100.0

    /** At least this many points on a side, however short. */
    const val MIN_POINTS_PER_SIDE: Int = 3

    /** How many evenly spaced points a side of [length] dp has (corners apart). */
    fun pointsOnSide(length: Double): Int = maxOf(MIN_POINTS_PER_SIDE, kotlin.math.round(length / CONNECTION_SPACING).toInt())

    /**
     * An item's connection points (review round 1, #12 and the follow-up): evenly spaced along each side, more on longer
     * sides ([pointsOnSide]), plus the four corners (a corner is a side's end, t 0 or 1: top for the top corners, bottom
     * for the bottom ones). In order: corners, then top, right, bottom, left.
     */
    fun connectionPoints(rect: PlaneRect): List<ConnectionPoint> {
        val corners = listOf(
            ConnectionPoint(ConnectorSide.Top, 0.0, PlanePoint(rect.x, rect.y)),
            ConnectionPoint(ConnectorSide.Top, 1.0, PlanePoint(rect.right, rect.y)),
            ConnectionPoint(ConnectorSide.Bottom, 1.0, PlanePoint(rect.right, rect.bottom)),
            ConnectionPoint(ConnectorSide.Bottom, 0.0, PlanePoint(rect.x, rect.bottom)),
        )
        val sides = listOf(ConnectorSide.Top, ConnectorSide.Right, ConnectorSide.Bottom, ConnectorSide.Left).flatMap { side ->
            val count = pointsOnSide(if (side == ConnectorSide.Top || side == ConnectorSide.Bottom) rect.width else rect.height)
            (1..count).map { index ->
                val fraction = index.toDouble() / (count + 1)
                ConnectionPoint(side, fraction, pointOn(rect, side, fraction))
            }
        }
        return corners + sides
    }

    /** The connection point of [rect] closest to ([x], [y]): where an arrow dropped there attaches. */
    fun closestConnection(rect: PlaneRect, x: Double, y: Double): ConnectionPoint =
        connectionPoints(rect).minBy { hypot(it.point.x - x, it.point.y - y) }

    /** The point at [t] (0..1, left to right or top to bottom) along [side] of [rect]. */
    fun pointOn(rect: PlaneRect, side: ConnectorSide, t: Double): PlanePoint = when (side) {
        ConnectorSide.Top -> PlanePoint(rect.x + rect.width * t, rect.y)
        ConnectorSide.Bottom -> PlanePoint(rect.x + rect.width * t, rect.bottom)
        ConnectorSide.Left -> PlanePoint(rect.x, rect.y + rect.height * t)
        ConnectorSide.Right -> PlanePoint(rect.right, rect.y + rect.height * t)
        ConnectorSide.Auto -> PlanePoint(rect.centerX, rect.centerY)
    }

    /**
     * An orthogonal route with one or two bends: out of the start side by [STUB], across, into the end side. Two
     * horizontal sides meet in a vertical middle segment (two bends), two vertical ones in a horizontal one; mixed sides
     * take one corner. A free end goes the way the other end faces.
     */
    private fun elbow(
        start: PlanePoint,
        startSide: ConnectorSide?,
        end: PlanePoint,
        endSide: ConnectorSide?,
        mid: Double = 0.5,
        onBend: (ElbowBend) -> Unit = {},
    ): List<PlanePoint> {
        val fromSide = startSide ?: endSide?.let(::opposite) ?: if (abs(end.x - start.x) >= abs(end.y - start.y)) ConnectorSide.Right else ConnectorSide.Bottom
        val toSide = endSide ?: opposite(fromSide)
        val startNormal = fromSide.normal()
        val endNormal = toSide.normal()
        val leave = if (startSide != null) PlanePoint(start.x + startNormal.x * STUB, start.y + startNormal.y * STUB) else start
        val enter = if (endSide != null) PlanePoint(end.x + endNormal.x * STUB, end.y + endNormal.y * STUB) else end
        val middle = when {
            fromSide.horizontal && toSide.horizontal -> {
                val faces = facing(fromSide, start, end)
                val middleX = if (faces) leave.x + (enter.x - leave.x) * mid else if (fromSide == ConnectorSide.Right) max(leave.x, enter.x) else min(leave.x, enter.x)
                if (faces && leave.y != enter.y) onBend(ElbowBend(vertical = true, from = leave.x, to = enter.x, center = PlanePoint(middleX, (leave.y + enter.y) / 2)))
                listOf(PlanePoint(middleX, leave.y), PlanePoint(middleX, enter.y))
            }
            !fromSide.horizontal && !toSide.horizontal -> {
                val faces = facing(fromSide, start, end)
                val middleY = if (faces) leave.y + (enter.y - leave.y) * mid else if (fromSide == ConnectorSide.Bottom) max(leave.y, enter.y) else min(leave.y, enter.y)
                if (faces && leave.x != enter.x) onBend(ElbowBend(vertical = false, from = leave.y, to = enter.y, center = PlanePoint((leave.x + enter.x) / 2, middleY)))
                listOf(PlanePoint(leave.x, middleY), PlanePoint(enter.x, middleY))
            }
            // Mixed sides (a corner or top/bottom to a left/right side, user 2026-12-05): not one corner at an item's
            // edge but a middle segment halfway between the stubs. Leaving a top or bottom side the route turns
            // sideways first (the middle segment runs up or down); leaving a left or right side it turns up or down
            // first (the middle segment runs across), so it never doubles back along its own stub.
            !fromSide.horizontal -> {
                val middleX = leave.x + (enter.x - leave.x) * mid
                if (leave.y != enter.y) onBend(ElbowBend(vertical = true, from = leave.x, to = enter.x, center = PlanePoint(middleX, (leave.y + enter.y) / 2)))
                listOf(PlanePoint(middleX, leave.y), PlanePoint(middleX, enter.y))
            }
            else -> {
                val middleY = leave.y + (enter.y - leave.y) * mid
                if (leave.x != enter.x) onBend(ElbowBend(vertical = false, from = leave.y, to = enter.y, center = PlanePoint((leave.x + enter.x) / 2, middleY)))
                listOf(PlanePoint(leave.x, middleY), PlanePoint(enter.x, middleY))
            }
        }
        return simplify(listOf(start, leave) + middle + listOf(enter, end))
    }

    /** Whether the end lies ahead of the start side (else the route turns back around). */
    private fun facing(side: ConnectorSide, start: PlanePoint, end: PlanePoint): Boolean = when (side) {
        ConnectorSide.Right -> end.x >= start.x
        ConnectorSide.Left -> end.x <= start.x
        ConnectorSide.Bottom -> end.y >= start.y
        ConnectorSide.Top -> end.y <= start.y
        ConnectorSide.Auto -> true
    }

    private fun opposite(side: ConnectorSide): ConnectorSide = when (side) {
        ConnectorSide.Top -> ConnectorSide.Bottom
        ConnectorSide.Bottom -> ConnectorSide.Top
        ConnectorSide.Left -> ConnectorSide.Right
        ConnectorSide.Right -> ConnectorSide.Left
        ConnectorSide.Auto -> ConnectorSide.Auto
    }

    /** A cubic from start to end, its tangents normal to the sides (§6.3), sampled. */
    private fun curve(start: PlanePoint, startSide: ConnectorSide?, end: PlanePoint, endSide: ConnectorSide?): List<PlanePoint> {
        val distance = hypot(end.x - start.x, end.y - start.y)
        val reach = max(40.0, distance / 2.5)
        // A free end's tangent points at the other end.
        val toward = if (distance == 0.0) PlanePoint(1.0, 0.0) else PlanePoint((end.x - start.x) / distance, (end.y - start.y) / distance)
        val startNormal = startSide?.normal() ?: toward
        val endNormal = endSide?.normal() ?: PlanePoint(-toward.x, -toward.y)
        val firstControl = PlanePoint(start.x + startNormal.x * reach, start.y + startNormal.y * reach)
        val secondControl = PlanePoint(end.x + endNormal.x * reach, end.y + endNormal.y * reach)
        return (0..CURVE_SAMPLES).map { step ->
            val t = step.toDouble() / CURVE_SAMPLES
            val inverse = 1 - t
            val a = inverse * inverse * inverse
            val b = 3 * inverse * inverse * t
            val c = 3 * inverse * t * t
            val d = t * t * t
            PlanePoint(
                a * start.x + b * firstControl.x + c * secondControl.x + d * end.x,
                a * start.y + b * firstControl.y + c * secondControl.y + d * end.y,
            )
        }
    }

    /** Drops repeated points and middle points of straight runs. */
    private fun simplify(points: List<PlanePoint>): List<PlanePoint> {
        val distinct = ArrayList<PlanePoint>()
        for (point in points) if (distinct.lastOrNull()?.let { abs(it.x - point.x) < 0.01 && abs(it.y - point.y) < 0.01 } != true) distinct += point
        if (distinct.size < 3) return distinct.ifEmpty { points.take(1) }
        val result = arrayListOf(distinct.first())
        for (index in 1 until distinct.lastIndex) {
            val before = result.last()
            val point = distinct[index]
            val after = distinct[index + 1]
            val collinear = (abs(before.x - point.x) < 0.01 && abs(point.x - after.x) < 0.01) || (abs(before.y - point.y) < 0.01 && abs(point.y - after.y) < 0.01)
            if (!collinear) result += point
        }
        result += distinct.last()
        return result
    }
}

/** One arrow between items, for the Markdown fallback's "Connections" list and MCP (§7.1, §7.4). */
data class CanvasConnection(val connector: CanvasItem, val from: CanvasItem?, val to: CanvasItem?, val heads: ConnectorHeads, val label: String)

/** The arrows of [CanvasScene], in the reading order of their start items (then their end items), ties by id. */
fun CanvasScene.connections(): List<CanvasConnection> {
    val order = readingOrder().withIndex().associate { (index, item) -> item.id to index }
    return items.filter { it.type == CanvasItemType.Connector }.mapNotNull { connector ->
        val ends = connector.placement?.connector ?: return@mapNotNull null
        val from = (ends.from as? ConnectorEnd.OnItem)?.let { item(it.item) }
        val to = (ends.to as? ConnectorEnd.OnItem)?.let { item(it.item) }
        CanvasConnection(connector, from, to, ends.heads, connector.head.text.trim())
    }.sortedWith(
        compareBy<CanvasConnection>({ it.from?.let { item -> order[item.id] } ?: Int.MAX_VALUE }, { it.to?.let { item -> order[item.id] } ?: Int.MAX_VALUE }, { it.connector.id.value }),
    )
}

/** The arrows attached to any of [itemIds] (deleting an item deletes them with it, §2.4). */
fun CanvasScene.connectorsOf(itemIds: Collection<BlockId>): List<CanvasItem> {
    val ids = itemIds.toSet()
    return items.filter { item ->
        val ends = item.placement?.connector ?: return@filter false
        listOf(ends.from, ends.to).any { end -> end is ConnectorEnd.OnItem && end.item in ids }
    }
}
