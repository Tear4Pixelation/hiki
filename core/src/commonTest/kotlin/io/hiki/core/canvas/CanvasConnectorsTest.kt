package io.hiki.core.canvas

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/canvas.md §6.3, C2: arrow routes, arrows in planners (delete, duplicate), groups, align/distribute, the fallback. */
class CanvasConnectorsTest {
    private val page = PageId(uuid(1))
    private var nextPosition = 0
    private fun id(number: Int) = BlockId(uuid(number.toLong()))

    private fun block(number: Int, text: String, placement: CanvasPlacement?) =
        Block(id(number), page, FractionalIndex("a" + (nextPosition++).toString(36)), text, canvas = placement?.let(CanvasJson::encode))

    private fun card(x: Double, y: Double, w: Double = 200.0, h: Double = 100.0, frame: Int? = null) =
        CanvasPlacement.Item(ItemKind.Text, CanvasAt(frame?.let(::id), x, y), CanvasSize(w, h), FractionalIndex("a0"))

    private fun arrow(from: ConnectorEnd, to: ConnectorEnd, route: ConnectorRoute = ConnectorRoute.Elbow, heads: ConnectorHeads = ConnectorHeads.End) =
        CanvasPlacement.Item(ItemKind.Connector, CanvasAt(null, 0.0, 0.0), null, FractionalIndex("a1"), connector = CanvasConnector(from, to, route, heads))

    private val rects = mapOf(
        id(10) to PlaneRect(0.0, 0.0, 200.0, 100.0),
        id(11) to PlaneRect(400.0, 200.0, 200.0, 100.0),
    )

    @Test
    fun autoSidesFaceEachOtherAndAnElbowBendsTwice() {
        val path = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11))), rects)!!
        assertEquals(ConnectorSide.Right, path.startSide)
        assertEquals(ConnectorSide.Left, path.endSide)
        assertEquals(PlanePoint(200.0, 50.0), path.start)
        assertEquals(PlanePoint(400.0, 250.0), path.end)
        // Out, across in the middle, in: every segment is horizontal or vertical.
        assertEquals(listOf(PlanePoint(200.0, 50.0), PlanePoint(300.0, 50.0), PlanePoint(300.0, 250.0), PlanePoint(400.0, 250.0)), path.points)
        assertEquals(PlanePoint(300.0, 150.0), path.middle)
        assertTrue(path.distanceTo(300.0, 120.0) < 0.001)
    }

    @Test
    fun theElbowsMiddleSegmentMovesWithMidAndADeletedEndKeepsItsLastPlace() {
        val bent = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)), mid = 0.25), rects)!!
        val bend = bent.bend!!
        assertTrue(bend.vertical)
        assertEquals(262.0, bent.points[1].x)
        assertEquals(0.25, bend.midAt(262.0))
        assertEquals(PlanePoint(262.0, 150.0), bend.center)
        // The end item deleted: its row's last place is used and the path says the end is gone (§2.5).
        val blocks = listOf(
            block(10, "A", card(0.0, 0.0)),
            block(11, "B", card(400.0, 200.0)).copy(deleted = true),
            block(12, "", arrow(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)))),
        )
        val scene = CanvasScene(blocks)
        assertNull(scene.item(id(11)))
        assertEquals(PlaneRect(400.0, 200.0, 200.0, 100.0), scene.lastKnownRect(id(11)))
        val gone = CanvasRouting.route(scene.item(id(12))!!.placement!!.connector!!, scene.layout(), scene::lastKnownRect)!!
        assertTrue(gone.endGone && !gone.startGone)
        assertEquals(PlanePoint(400.0, 250.0), gone.end)
        // mid round-trips as its own field and validates.
        val stored = withCanvasField(CanvasJson.encode(arrow(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)))), CanvasField.ConnectorMid, kotlinx.serialization.json.JsonPrimitive(0.8))
        assertEquals(0.8, (CanvasJson.parse(stored) as CanvasPlacement.Item).connector!!.mid)
        kotlin.test.assertFailsWith<InvalidCanvasValue> { validateCanvasValue(CanvasField.ConnectorMid, kotlinx.serialization.json.JsonPrimitive(5.0)) }
    }

    @Test
    fun anArrowSnapsToTheClosestConnectionPointWhoseCountFollowsTheSize() {
        val rect = PlaneRect(0.0, 0.0, 200.0, 100.0)
        // Short sides: three each (the minimum), plus the four corners.
        assertEquals(3 * 4 + 4, CanvasRouting.connectionPoints(rect).size)
        // Long sides: about one per 100 dp (600 dp → 6 top and bottom, 300 dp → 3 left and right).
        val wide = CanvasRouting.connectionPoints(PlaneRect(0.0, 0.0, 600.0, 300.0))
        assertEquals(6, wide.count { it.side == ConnectorSide.Top && it.t > 0.0 && it.t < 1.0 })
        assertEquals(3, wide.count { it.side == ConnectorSide.Left })
        assertEquals(6 * 2 + 3 * 2 + 4, wide.size)
        assertEquals(6, CanvasRouting.pointsOnSide(640.0))
        // A corner is a point too.
        assertEquals(ConnectionPoint(ConnectorSide.Bottom, 1.0, PlanePoint(200.0, 100.0)), CanvasRouting.closestConnection(rect, 210.0, 110.0))
        val nearTopLeft = CanvasRouting.closestConnection(rect, 40.0, -10.0)
        assertEquals(ConnectionPoint(ConnectorSide.Top, 0.25, PlanePoint(50.0, 0.0)), nearTopLeft)
        assertEquals(ConnectorEnd.OnItem(id(10), ConnectorSide.Right, 0.75), CanvasRouting.closestConnection(rect, 230.0, 80.0).endOn(id(10)))
        // A fixed side and t route from that very point.
        val path = CanvasRouting.route(CanvasConnector(nearTopLeft.endOn(id(10)), ConnectorEnd.OnItem(id(11))), rects)!!
        assertEquals(PlanePoint(50.0, 0.0), path.start)
    }

    @Test
    fun anElbowBetweenMixedSidesBendsHalfwayAlongTheGap() {
        // Top-right corner of the first card to the left middle of a lower card beside it (the user's case).
        val corner = ConnectorEnd.OnItem(id(10), ConnectorSide.Top, 1.0)
        val leftMiddle = ConnectorEnd.OnItem(id(11), ConnectorSide.Left, 0.5)
        val path = CanvasRouting.route(CanvasConnector(corner, leftMiddle), rects)!!
        // Up the stub, across to the middle of the gap (x 200..376 → 288), down there, then into the left side.
        assertEquals(
            listOf(PlanePoint(200.0, 0.0), PlanePoint(200.0, -24.0), PlanePoint(288.0, -24.0), PlanePoint(288.0, 250.0), PlanePoint(400.0, 250.0)),
            path.points,
        )
        assertTrue(path.bend!!.vertical)
        // The bend handle still overrides it.
        val moved = CanvasRouting.route(CanvasConnector(corner, leftMiddle, mid = 0.25), rects)!!
        assertEquals(244.0, moved.points[2].x)
        // A right side to a top side: down the middle of the vertical gap instead.
        val sideToTop = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10), ConnectorSide.Right, 0.5), ConnectorEnd.OnItem(id(11), ConnectorSide.Top, 0.5)), rects)!!
        assertEquals(listOf(PlanePoint(200.0, 50.0), PlanePoint(224.0, 50.0), PlanePoint(224.0, 113.0), PlanePoint(500.0, 113.0), PlanePoint(500.0, 200.0)), sideToTop.points)
        // Side to side, facing: the vertical segment halfway between the stubs (as before).
        val sides = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10), ConnectorSide.Right, 0.5), ConnectorEnd.OnItem(id(11), ConnectorSide.Left, 0.5)), rects)!!
        assertEquals(300.0, sides.points[1].x)
        // Overlapping items still route (no exception, ends on their sides).
        val overlapping = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11))), mapOf(id(10) to PlaneRect(0.0, 0.0, 200.0, 100.0), id(11) to PlaneRect(100.0, 50.0, 200.0, 100.0)))
        kotlin.test.assertNotNull(overlapping)
    }

    @Test
    fun movingAnItemReroutesAndStraightAndCurvedRoutesEndOnTheSides() {
        val below = rects + (id(11) to PlaneRect(0.0, 400.0, 200.0, 100.0))
        val elbow = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11))), below)!!
        assertEquals(ConnectorSide.Bottom, elbow.startSide)
        assertEquals(listOf(PlanePoint(100.0, 100.0), PlanePoint(100.0, 400.0)), elbow.points)
        val straight = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)), ConnectorRoute.Straight), rects)!!
        assertEquals(2, straight.points.size)
        val curved = CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.Free(900.0, 50.0), ConnectorRoute.Curved), rects)!!
        assertEquals(PlanePoint(200.0, 50.0), curved.start)
        assertEquals(PlanePoint(900.0, 50.0), curved.end)
        assertTrue(curved.points.size > 10)
        // An end on an item without a rectangle (deleted): not drawn.
        assertNull(CanvasRouting.route(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(99))), rects))
    }

    @Test
    fun deletingAnItemDeletesItsArrowsAndDuplicatingTwoItemsCopiesTheArrowBetween() {
        val blocks = listOf(
            block(10, "Idea A", card(0.0, 0.0)),
            block(11, "Idea B", card(400.0, 200.0)),
            block(12, "feeds", arrow(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)))),
            block(13, "", arrow(ConnectorEnd.OnItem(id(11)), ConnectorEnd.Free(900.0, 0.0))),
        )
        val scene = CanvasScene(blocks)
        val deleted = CanvasPlanners.delete(scene, listOf(id(10))).map { (it as Change.BlockDelete).blockId }
        assertEquals(listOf(id(10), id(12)), deleted)
        var next = 100
        val (changes, copies) = CanvasPlanners.duplicate(page, blocks, scene, listOf(id(10), id(11))) { id(next++) }
        assertEquals(4, copies.size, "two cards, the arrow between them and the loose arrow from one of them")
        val copiedArrow = changes.filterIsInstance<Change.CanvasSet>().mapNotNull { change -> change.value?.let { CanvasJson.decode(CanvasPlacement.serializer(), it) } as? CanvasPlacement.Item }
            .first { it.kind == ItemKind.Connector }
        assertEquals(CanvasConnector(ConnectorEnd.OnItem(id(100)), ConnectorEnd.OnItem(id(101))), copiedArrow.connector)
    }

    @Test
    fun alignAndDistributeKeepItemsInTheirFrames() {
        val blocks = listOf(
            block(20, "Frame", CanvasPlacement.Item(ItemKind.Frame, CanvasAt(null, 1000.0, 0.0), CanvasSize(600.0, 400.0), FractionalIndex("a0"))),
            block(21, "in frame", card(50.0, 40.0, frame = 20)),
            block(22, "free", card(0.0, 300.0)),
            block(23, "third", card(300.0, 500.0)),
        )
        val scene = CanvasScene(blocks)
        val layout = scene.layout()
        val aligned = CanvasPlanners.align(scene, layout, listOf(id(21), id(22)), CanvasPlanners.Alignment.Left)
        // The bounds' left is the free card's 0: the framed card moves to plane x 0, i.e. -1000 in its frame.
        assertEquals(listOf(CanvasPlanners.atChange(id(21), CanvasAt(id(20), -1000.0, 40.0))), aligned)
        val distributed = CanvasPlanners.distribute(scene, layout, listOf(id(21), id(22), id(23)), horizontally = false)
        // Tops 40, 300, 500 with heights 100: the middle one moves to 270 (equal gaps of 130).
        assertEquals(listOf(CanvasPlanners.atChange(id(22), CanvasAt(null, 0.0, 270.0))), distributed)
        assertEquals(listOf(id(21), id(22)), CanvasPlanners.group(listOf(id(21), id(22)), "g1").map { (it as Change.CanvasSet).blockId })
    }

    @Test
    fun theFallbackEndsWithConnections() {
        val blocks = listOf(
            block(10, "# Idea A", card(0.0, 0.0)),
            block(11, "Idea B", card(400.0, 0.0)),
            block(12, "feeds", arrow(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)))),
            block(13, "", arrow(ConnectorEnd.OnItem(id(11)), ConnectorEnd.OnItem(id(10)), heads = ConnectorHeads.Both)),
        )
        val texts = CanvasFallback.blocksInReadingOrder(blocks).map { it.text }
        assertEquals(listOf("# Idea A", "Idea B", "## Connections", "- Idea A → Idea B: feeds", "- Idea B ↔ Idea A"), texts)
    }

    @Test
    fun arrowEndsMustBeOnTheSamePageAndStyleFieldsApply() = runTest {
        val fixtures = OperationFixtures()
        val state = InMemoryStateView()
        val other = PageId(uuid(2))
        state.applyOrFail(
            fixtures.operation(
                Change.PageCreate(page, null, FractionalIndex("a0"), "Board", layout = PageLayout.Canvas),
                Change.PageCreate(other, null, FractionalIndex("a1"), "Notes"),
                Change.BlockCreate(id(10), page, FractionalIndex("a0"), "A"),
                Change.BlockCreate(id(11), page, FractionalIndex("a1"), "B"),
                Change.BlockCreate(id(12), page, FractionalIndex("a2"), ""),
                Change.BlockCreate(id(13), other, FractionalIndex("a0"), "elsewhere"),
            ),
        )
        val placed = CanvasPlanners.placementChange(id(12), arrow(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11))))
        state.applyOrFail(fixtures.operation(placed))
        state.applyOrFail(fixtures.operation(CanvasPlanners.headsChange(id(12), ConnectorHeads.Both), CanvasPlanners.dashChange(id(12), true), CanvasPlanners.routeChange(id(12), ConnectorRoute.Curved)))
        val stored = assertIs<CanvasPlacement.Item>(CanvasJson.parse(state.block(id(12))!!.canvas)).connector
        assertEquals(CanvasConnector(ConnectorEnd.OnItem(id(10)), ConnectorEnd.OnItem(id(11)), ConnectorRoute.Curved, ConnectorHeads.Both, dash = true), stored)
        suspend fun rejection(change: Change) {
            assertEquals(RejectionReason.Malformed, assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(change), ApplyContext.Local)).reason)
        }
        rejection(CanvasPlanners.endChange(id(12), start = false, ConnectorEnd.OnItem(id(13))))
        rejection(CanvasPlanners.endChange(id(12), start = true, ConnectorEnd.OnItem(id(12))))
        rejection(Change.CanvasSet(id(12), CanvasField.ConnectorDash, kotlinx.serialization.json.JsonPrimitive("yes")))
        assertNotNull(state.block(id(12)))
    }
}
