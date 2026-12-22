package io.hiki.core.canvas

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.applyOrFail
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** docs/canvas.md §2.2, §2.3, §2.6, §7.1: items from blocks, the unplaced lane, reading order, planners, the fallback. */
private fun uuidOf(number: Int): String = uuid(number.toLong())

class CanvasSceneTest {
    private val page = PageId(uuidOf(1))
    private var nextPosition = 0

    private fun block(id: Int, text: String, placement: CanvasPlacement?, deleted: Boolean = false) =
        Block(BlockId(uuidOf(id)), page, FractionalIndex("a" + (nextPosition++).toString(36)), text, deleted = deleted, canvas = placement?.let(CanvasJson::encode))

    private fun item(x: Double, y: Double, kind: ItemKind = ItemKind.Text, frame: Int? = null, w: Double? = null, h: Double? = null, z: String = "a0") =
        CanvasPlacement.Item(kind, CanvasAt(frame?.let { BlockId(uuidOf(it)) }, x, y), w?.let { CanvasSize(it, h) }, FractionalIndex(z))

    @Test
    fun itemsAreRunsOfBlocksAndTypesComeFromTheText() {
        val blocks = listOf(
            block(10, "Idea", item(0.0, 0.0)),
            block(11, "second line", CanvasPlacement.Member(BlockId(uuidOf(10)))),
            block(12, "[Plan](hiki:page/${uuidOf(50)})", item(400.0, 0.0)),
            block(13, "![a](hiki:file/${uuidOf(51)})", item(800.0, 0.0)),
            block(14, "Frame", item(0.0, 600.0, ItemKind.Frame, w = 500.0, h = 300.0)),
            // A member of a missing head stands alone; so does an unplaced block.
            block(15, "orphan", CanvasPlacement.Member(BlockId(uuidOf(99)))),
            block(16, "loose", null),
        )
        val scene = CanvasScene(blocks)
        assertEquals(listOf(10, 12, 13, 14, 15, 16).map { BlockId(uuidOf(it)) }, scene.items.map { it.id })
        assertEquals(listOf(BlockId(uuidOf(10)), BlockId(uuidOf(11))), scene.item(BlockId(uuidOf(10)))!!.blocks.map { it.id })
        assertEquals(
            listOf(CanvasItemType.Text, CanvasItemType.PageCard, CanvasItemType.Image, CanvasItemType.Frame, CanvasItemType.Text, CanvasItemType.Text),
            scene.items.map { it.type },
        )
        assertEquals(BlockId(uuidOf(10)), scene.itemOf(BlockId(uuidOf(11)))!!.id)
    }

    @Test
    fun childrenAreFrameRelativeAndADeletedFrameKeepsItsOrigin() {
        val blocks = listOf(
            block(20, "Frame", item(1000.0, 500.0, ItemKind.Frame, w = 600.0, h = 400.0), deleted = true),
            block(21, "child", item(16.0, 48.0, frame = 20, w = 200.0, h = 100.0)),
        )
        val rects = CanvasScene(blocks).layout()
        assertEquals(PlaneRect(1016.0, 548.0, 200.0, 100.0), rects[BlockId(uuidOf(21))], "drawn where it was seen (§2.5)")
    }

    @Test
    fun unplacedBlocksStackRightOfTheContent() {
        val blocks = listOf(
            block(30, "placed", item(0.0, 100.0, w = 300.0, h = 200.0)),
            block(31, "a", null),
            block(32, "b", null),
        )
        val rects = CanvasScene(blocks).layout { _, _ -> 50.0 }
        assertEquals(PlaneRect(420.0, 100.0, 320.0, 50.0), rects[BlockId(uuidOf(31))])
        assertEquals(PlaneRect(420.0, 190.0, 320.0, 50.0), rects[BlockId(uuidOf(32))])
    }

    @Test
    fun readingOrderIsFramesWithTheirItemsThenFreeItemsInRows() {
        val blocks = listOf(
            block(40, "free right", item(900.0, 10.0, w = 200.0, h = 100.0)),
            block(41, "# Second frame", item(0.0, 1000.0, ItemKind.Frame, w = 600.0, h = 400.0)),
            block(42, "First frame", item(0.0, 0.0, ItemKind.Frame, w = 600.0, h = 400.0)),
            block(43, "in first, right", item(300.0, 50.0, frame = 42, w = 200.0, h = 100.0)),
            block(44, "in first, left (a bit lower)", item(20.0, 70.0, frame = 42, w = 200.0, h = 100.0)),
            block(45, "free left", item(700.0, 30.0, w = 150.0, h = 100.0)),
            block(46, "in second", item(10.0, 10.0, frame = 41, w = 200.0, h = 100.0)),
            block(47, "unplaced", null),
        )
        val order = CanvasScene(blocks).readingOrder().map { it.head.text }
        assertEquals(
            listOf("First frame", "in first, left (a bit lower)", "in first, right", "# Second frame", "in second", "free left", "free right", "unplaced"),
            order,
        )
        val fallback = CanvasFallback.blocksInReadingOrder(blocks).map { it.text }
        assertEquals("## First frame", fallback.first())
        assertTrue("## Second frame" in fallback)
    }

    @Test
    fun plannersCreateMoveRestackDuplicateAndDelete() = runTest {
        val fixtures = OperationFixtures()
        val state = InMemoryStateView()
        state.applyOrFail(fixtures.operation(Change.PageCreate(page, null, FractionalIndex("a0"), "Board", layout = PageLayout.Canvas)))
        suspend fun scene() = CanvasScene(state.blocksOfPage(page))
        val first = BlockId(uuidOf(60))
        val second = BlockId(uuidOf(61))
        state.applyOrFail(fixtures.operation(CanvasPlanners.create(page, first, state.blocksOfPage(page), scene(), ItemKind.Text, "One", CanvasAt(null, 0.0, 0.0))))
        state.applyOrFail(fixtures.operation(CanvasPlanners.create(page, second, state.blocksOfPage(page), scene(), ItemKind.Text, "Two", CanvasAt(null, 40.0, 40.0))))
        assertEquals(listOf(first, second), scene().stacking.map { it.id }, "a new item goes on top")
        state.applyOrFail(fixtures.operation(CanvasPlanners.restack(scene(), listOf(first), front = true)))
        assertEquals(listOf(second, first), scene().stacking.map { it.id })
        state.applyOrFail(fixtures.operation(CanvasPlanners.step(scene(), first, forward = false)))
        assertEquals(listOf(first, second), scene().stacking.map { it.id })
        var next = 70
        val (copies, copyIds) = CanvasPlanners.duplicate(page, state.blocksOfPage(page), scene(), listOf(second)) { BlockId(uuidOf(next++)) }
        state.applyOrFail(fixtures.operation(copies))
        val copy = scene().item(copyIds.single())!!
        assertEquals("Two", copy.head.text)
        assertEquals(CanvasAt(null, 64.0, 64.0), copy.placement!!.at)
        assertEquals(copy.id, scene().stacking.last().id)
        state.applyOrFail(fixtures.operation(CanvasPlanners.delete(scene(), listOf(first, copy.id))))
        assertEquals(listOf(second), scene().items.map { it.id })
    }
}
