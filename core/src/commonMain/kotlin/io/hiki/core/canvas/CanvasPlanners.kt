package io.hiki.core.canvas

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.json.JsonPrimitive

/**
 * The changes of canvas gestures (docs/canvas.md §2.4, §2.8): every gesture is one operation and one undo step. Pure,
 * so the UI and MCP plan the same way.
 */
object CanvasPlanners {
    fun placementChange(blockId: BlockId, placement: CanvasPlacement?): Change.CanvasSet =
        Change.CanvasSet(blockId, CanvasField.Placement, CanvasJson.placementValue(placement))

    fun atChange(blockId: BlockId, at: CanvasAt): Change.CanvasSet =
        Change.CanvasSet(blockId, CanvasField.At, CanvasJson.element(CanvasAt.serializer(), at))

    fun sizeChange(blockId: BlockId, size: CanvasSize?): Change.CanvasSet =
        Change.CanvasSet(blockId, CanvasField.Size, size?.let { CanvasJson.element(CanvasSize.serializer(), it) })

    fun zChange(blockId: BlockId, z: FractionalIndex): Change.CanvasSet = Change.CanvasSet(blockId, CanvasField.Z, JsonPrimitive(z.key))

    fun colorChange(blockId: BlockId, color: ItemColor?): Change.CanvasSet =
        Change.CanvasSet(blockId, CanvasField.Color, color?.let { CanvasJson.element(ItemColor.serializer(), it) })

    /** A block position after every block of the page (creation order, §2.3). */
    fun positionAfterAll(blocks: List<Block>): FractionalIndex =
        FractionalIndex.between(blocks.maxWithOrNull(blockOrder)?.position, null)

    /**
     * A new item: its head block (with [text]) and its placement, in one operation. [z] null: on top of [scene].
     */
    fun create(
        pageId: PageId,
        blockId: BlockId,
        blocks: List<Block>,
        scene: CanvasScene,
        kind: ItemKind,
        text: String,
        at: CanvasAt,
        size: CanvasSize? = null,
        color: ItemColor? = null,
    ): List<Change> {
        val placement = CanvasPlacement.Item(kind, at, size, FractionalIndex.between(scene.topZ, null), color = color)
        return listOf(Change.BlockCreate(blockId, pageId, positionAfterAll(blocks), text), placementChange(blockId, placement))
    }

    /** One `at` per moved item (a drag of many is one operation, §2.8). */
    fun move(moves: Map<BlockId, CanvasAt>): List<Change> = moves.map { (blockId, at) -> atChange(blockId, at) }

    fun recolor(itemIds: Collection<BlockId>, color: ItemColor?): List<Change> = itemIds.map { colorChange(it, color) }

    /** Bring to front (`front`) or send to back: new z indices above the top (or below the bottom), keeping their order. */
    fun restack(scene: CanvasScene, itemIds: Collection<BlockId>, front: Boolean): List<Change> {
        val ordered = scene.stacking.filter { it.id in itemIds }
        if (ordered.isEmpty()) return emptyList()
        val others = scene.stacking.filter { it.id !in itemIds }.mapNotNull { it.z }
        val positions = if (front) {
            FractionalIndex.nBetween(others.maxOrNull(), null, ordered.size)
        } else {
            FractionalIndex.nBetween(null, others.minOrNull(), ordered.size)
        }
        return ordered.zip(positions).map { (item, z) -> zChange(item.id, z) }
    }

    /** One step forward (`forward`) or backward: past the next overlapping-or-not neighbour in stacking order. */
    fun step(scene: CanvasScene, itemId: BlockId, forward: Boolean): List<Change> {
        val stack = scene.stacking.filter { it.type != CanvasItemType.Frame || scene.item(itemId)?.type == CanvasItemType.Frame }
        val index = stack.indexOfFirst { it.id == itemId }
        if (index < 0) return emptyList()
        val z = if (forward) {
            if (index == stack.lastIndex) return emptyList()
            FractionalIndex.between(stack[index + 1].z, stack.getOrNull(index + 2)?.z)
        } else {
            if (index == 0) return emptyList()
            FractionalIndex.between(stack.getOrNull(index - 2)?.z, stack[index - 1].z)
        }
        return listOf(zChange(itemId, z))
    }

    /**
     * Deleting items deletes all their blocks, and the arrows attached to them in the same operation (one undo step
     * restores both, §2.4).
     */
    fun delete(scene: CanvasScene, itemIds: Collection<BlockId>): List<Change> {
        val items = itemIds.mapNotNull(scene::item)
        val attached = scene.connectorsOf(items.map { it.id }).filter { it.id !in itemIds }
        return (items + attached).flatMap { item -> item.blocks.map { Change.BlockDelete(it.id) } }
    }

    // region Arrows (C2, §6.3)

    fun endChange(blockId: BlockId, start: Boolean, end: ConnectorEnd): Change.CanvasSet =
        Change.CanvasSet(blockId, if (start) CanvasField.ConnectorFrom else CanvasField.ConnectorTo, CanvasJson.element(ConnectorEnd.serializer(), end))

    fun routeChange(blockId: BlockId, route: ConnectorRoute): Change.CanvasSet =
        Change.CanvasSet(blockId, CanvasField.ConnectorRoute, CanvasJson.element(ConnectorRoute.serializer(), route))

    fun headsChange(blockId: BlockId, heads: ConnectorHeads): Change.CanvasSet =
        Change.CanvasSet(blockId, CanvasField.ConnectorHeads, CanvasJson.element(ConnectorHeads.serializer(), heads))

    fun dashChange(blockId: BlockId, dash: Boolean): Change.CanvasSet = Change.CanvasSet(blockId, CanvasField.ConnectorDash, JsonPrimitive(dash))

    /** Moves an elbow's middle segment ([ElbowBend.midAt]); geometry, so its undo skips silently like a move. */
    fun midChange(blockId: BlockId, mid: Double): Change.CanvasSet = Change.CanvasSet(blockId, CanvasField.ConnectorMid, JsonPrimitive(mid))

    /**
     * A new arrow from [from] to [to]: its label block ([label], empty = no label) and its placement, in one operation.
     * Its `at` is where it was drawn (the middle of its ends; informational, an arrow is drawn from its ends). Elbow by
     * default (decided 7).
     */
    fun connect(
        pageId: PageId,
        blockId: BlockId,
        blocks: List<Block>,
        scene: CanvasScene,
        from: ConnectorEnd,
        to: ConnectorEnd,
        at: CanvasAt,
        route: ConnectorRoute = ConnectorRoute.Elbow,
        label: String = "",
    ): List<Change> {
        val placement = CanvasPlacement.Item(
            kind = ItemKind.Connector,
            at = at,
            size = null,
            z = FractionalIndex.between(scene.topZ, null),
            connector = CanvasConnector(from, to, route),
        )
        return listOf(Change.BlockCreate(blockId, pageId, positionAfterAll(blocks), label), placementChange(blockId, placement))
    }

    // endregion

    // region Groups and align (C2)

    /** Items with the same group id move and select together; grouping gives the items one new id (Ctrl+G). */
    fun group(itemIds: Collection<BlockId>, groupId: String): List<Change> =
        itemIds.map { Change.CanvasSet(it, CanvasField.Group, JsonPrimitive(groupId)) }

    /** Ctrl+Shift+G: the items leave their groups. */
    fun ungroup(scene: CanvasScene, itemIds: Collection<BlockId>): List<Change> =
        itemIds.filter { scene.item(it)?.placement?.group != null }.map { Change.CanvasSet(it, CanvasField.Group, null) }

    enum class Alignment { Left, CenterHorizontally, Right, Top, CenterVertically, Bottom }

    /**
     * Aligns the items' edges or centres to the selection's bounds (one `at` per moved item, one operation, §2.8);
     * each item stays in its frame (coordinates relative to it). [rects]: the items' rectangles on the plane.
     */
    fun align(scene: CanvasScene, rects: Map<BlockId, PlaneRect>, itemIds: Collection<BlockId>, alignment: Alignment): List<Change> {
        val placed = movable(scene, rects, itemIds)
        if (placed.size < 2) return emptyList()
        val bounds = placed.map { it.second }.reduce(PlaneRect::union)
        return placed.mapNotNull { (item, rect) ->
            val target = when (alignment) {
                Alignment.Left -> PlanePoint(bounds.x, rect.y)
                Alignment.CenterHorizontally -> PlanePoint(bounds.centerX - rect.width / 2, rect.y)
                Alignment.Right -> PlanePoint(bounds.right - rect.width, rect.y)
                Alignment.Top -> PlanePoint(rect.x, bounds.y)
                Alignment.CenterVertically -> PlanePoint(rect.x, bounds.centerY - rect.height / 2)
                Alignment.Bottom -> PlanePoint(rect.x, bounds.bottom - rect.height)
            }
            movedTo(scene, item, rect, target)
        }
    }

    /**
     * Distributes three or more items with equal gaps between them, horizontally or vertically, keeping the first and
     * the last in place (ordered by their left or top edge).
     */
    fun distribute(scene: CanvasScene, rects: Map<BlockId, PlaneRect>, itemIds: Collection<BlockId>, horizontally: Boolean): List<Change> {
        val placed = movable(scene, rects, itemIds).sortedWith(
            compareBy<Pair<CanvasItem, PlaneRect>>({ if (horizontally) it.second.x else it.second.y }, { it.first.id.value }),
        )
        if (placed.size < 3) return emptyList()
        val first = placed.first().second
        val last = placed.last().second
        val span = if (horizontally) last.right - first.x else last.bottom - first.y
        val occupied = placed.sumOf { if (horizontally) it.second.width else it.second.height }
        val gap = (span - occupied) / (placed.size - 1)
        var cursor = if (horizontally) first.x else first.y
        val changes = ArrayList<Change>()
        for ((item, rect) in placed) {
            val target = if (horizontally) PlanePoint(cursor, rect.y) else PlanePoint(rect.x, cursor)
            movedTo(scene, item, rect, target)?.let(changes::add)
            cursor += (if (horizontally) rect.width else rect.height) + gap
        }
        return changes
    }

    /** The placed, non-arrow items among [itemIds] with their rectangles; a frame's children selected with it are left out. */
    private fun movable(scene: CanvasScene, rects: Map<BlockId, PlaneRect>, itemIds: Collection<BlockId>): List<Pair<CanvasItem, PlaneRect>> =
        itemIds.mapNotNull(scene::item)
            .filter { !it.isUnplaced && it.type != CanvasItemType.Connector && (it.frameId == null || it.frameId !in itemIds) }
            .mapNotNull { item -> rects[item.id]?.let { item to it } }

    /** The `at` change putting [item] (now at [rect]) at plane point [target], in its own frame; null when it doesn't move. */
    private fun movedTo(scene: CanvasScene, item: CanvasItem, rect: PlaneRect, target: PlanePoint): Change? {
        if (target.x == rect.x && target.y == rect.y) return null
        val placement = item.placement ?: return null
        val (originX, originY) = scene.frameOrigin(item)
        return atChange(item.id, CanvasAt(placement.at.frame, target.x - originX, target.y - originY))
    }

    // endregion

    /**
     * Duplicates items with new block ids, [offset] dp right and down, placements remapped (a duplicated frame takes
     * its own children along only if they are duplicated too). [newId] makes ids (tests pass a deterministic one).
     */
    fun duplicate(
        pageId: PageId,
        blocks: List<Block>,
        scene: CanvasScene,
        itemIds: Collection<BlockId>,
        offset: Double = 24.0,
        newId: () -> BlockId = BlockId::generate,
    ): Pair<List<Change>, List<BlockId>> {
        val chosen = itemIds.mapNotNull(scene::item).filter { !it.isUnplaced }
        val chosenIds = chosen.mapTo(HashSet()) { it.id }
        // C2: arrows whose item ends are all duplicated come along (their ends remapped to the copies; a loose end shifts).
        val between = scene.connectorsOf(chosenIds).filter { connector ->
            connector.id !in chosenIds && connector.placement?.connector?.let { ends ->
                listOf(ends.from, ends.to).all { end -> end !is ConnectorEnd.OnItem || end.item in chosenIds }
            } == true
        }
        val items = chosen + between
        val copied = HashMap<BlockId, BlockId>()
        for (item in items) for (block in item.blocks) copied[block.id] = newId()
        var position = positionAfterAll(blocks)
        var z = scene.topZ
        val changes = ArrayList<Change>()
        val copiedItemIds = items.mapTo(HashSet()) { it.id }
        val ordered = scene.stacking.filter { it.id in copiedItemIds } + items.filter { it.type == CanvasItemType.Connector }
        for (item in ordered) {
            for (block in item.blocks) {
                val copyId = copied.getValue(block.id)
                changes += Change.BlockCreate(copyId, pageId, position, block.text)
                position = FractionalIndex.between(position, null)
                val stored = block.canvas ?: continue
                val remapped = CanvasJson.parse(remapPlacement(stored, copied)) ?: continue
                val placed = if (remapped is CanvasPlacement.Item) {
                    z = FractionalIndex.between(z, null)
                    // A copy inside a copied frame keeps its relative place; everything else shifts by the offset.
                    val shift = if (remapped.at.frame != null && remapped.at.frame in copied.values) 0.0 else offset
                    val frame = remapped.at.frame ?: item.frameId?.takeIf { it !in copied }
                    fun shifted(end: ConnectorEnd): ConnectorEnd = if (end is ConnectorEnd.Free) ConnectorEnd.Free(end.x + offset, end.y + offset) else end
                    remapped.copy(
                        at = CanvasAt(frame, remapped.at.x + shift, remapped.at.y + shift),
                        z = z!!,
                        connector = remapped.connector?.let { it.copy(from = shifted(it.from), to = shifted(it.to)) },
                    )
                } else {
                    remapped
                }
                changes += placementChange(copyId, placed)
            }
        }
        return changes to items.map { copied.getValue(it.id) }
    }

    /**
     * Placing an unplaced block (the lane, §2.6): the first move writes its whole placement.
     */
    fun place(scene: CanvasScene, blockId: BlockId, at: CanvasAt): Change =
        placementChange(blockId, CanvasPlacement.Item(ItemKind.Text, at, null, FractionalIndex.between(scene.topZ, null)))
}
