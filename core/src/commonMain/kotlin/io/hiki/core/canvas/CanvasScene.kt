package io.hiki.core.canvas

import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.blockOrder
import io.hiki.core.ordering.FractionalIndex

/** What an item draws (docs/canvas.md §2.2): the placement's kind, refined by its head block's text. */
enum class CanvasItemType { Text, Frame, PageCard, Image, Embed, Connector }

/** A rectangle on the plane, in dp at 100 %. */
data class PlaneRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    val right: Double get() = x + width
    val bottom: Double get() = y + height
    val centerX: Double get() = x + width / 2
    val centerY: Double get() = y + height / 2

    fun intersects(other: PlaneRect): Boolean = x < other.right && other.x < right && y < other.bottom && other.y < bottom
    fun contains(other: PlaneRect): Boolean = other.x >= x && other.y >= y && other.right <= right && other.bottom <= bottom
    fun contains(pointX: Double, pointY: Double): Boolean = pointX >= x && pointX <= right && pointY >= y && pointY <= bottom
    fun union(other: PlaneRect): PlaneRect {
        val left = minOf(x, other.x)
        val top = minOf(y, other.y)
        return PlaneRect(left, top, maxOf(right, other.right) - left, maxOf(bottom, other.bottom) - top)
    }
}

/**
 * One item of a canvas: its head block and its later blocks (members, in block order), its placement (null: the block
 * has none and shows in the "Unplaced" lane, §2.6) and what it draws.
 */
data class CanvasItem(
    val head: Block,
    val blocks: List<Block>,
    val placement: CanvasPlacement.Item?,
    val type: CanvasItemType,
) {
    val id: BlockId get() = head.id
    val isUnplaced: Boolean get() = placement == null
    val frameId: BlockId? get() = placement?.at?.frame
    val z: FractionalIndex? get() = placement?.z
    val color: ItemColor? get() = placement?.color
}

/** Default sizes when a placement has none (`size` null = automatic, §2.3). */
object CanvasDefaults {
    const val TEXT_WIDTH: Double = 320.0
    const val PAGE_CARD_WIDTH: Double = 280.0
    const val IMAGE_WIDTH: Double = 320.0

    /** An embed card (C3): wide enough for a few paragraphs of its source. */
    const val EMBED_WIDTH: Double = 400.0
    const val FRAME_WIDTH: Double = 640.0
    const val FRAME_HEIGHT: Double = 400.0
    const val UNPLACED_GAP: Double = 40.0
    const val UNPLACED_MARGIN: Double = 120.0

    /** The plane's grid (§6.2). */
    const val GRID: Double = 8.0
}

/** The item type of a head block (§2.2: "what a block is comes from its text"). */
fun canvasItemType(head: Block, placement: CanvasPlacement.Item?): CanvasItemType = when {
    placement?.kind == ItemKind.Frame -> CanvasItemType.Frame
    placement?.kind == ItemKind.Connector -> CanvasItemType.Connector
    EmbedConfigCodec.isEmbedText(head.text) -> CanvasItemType.Embed
    BlockSyntax.of(head.text).kind == BlockKind.Image -> CanvasItemType.Image
    isPageCardText(head.text) -> CanvasItemType.PageCard
    else -> CanvasItemType.Text
}

private val PAGE_CARD = Regex("""^\[((?:\\.|[^\[\]\\])*)]\(hiki:page/([0-9a-fA-F-]{36})(?: "custom")?\)$""")

/** Text that is exactly one page link `[Title](hiki:page/…)`: a page card (§2.2). */
fun isPageCardText(text: String): Boolean = PAGE_CARD.matches(text.trim())

/** The page a page card links to. */
fun pageCardTarget(text: String): io.hiki.core.model.PageId? = PAGE_CARD.matchEntire(text.trim())?.groupValues?.get(2)?.let { io.hiki.core.model.PageId(it) }

/** The label a page card's link carries. */
fun pageCardLabel(text: String): String? = PAGE_CARD.matchEntire(text.trim())?.groupValues?.get(1)?.replace(Regex("""\\(.)"""), "$1")

/**
 * The items of a canvas page, built from its blocks (pure: every replica the same). [blocks] are the page's blocks,
 * deleted ones included: a deleted frame's row still gives its children their origin (§2.5).
 */
class CanvasScene(blocks: List<Block>) {
    private val allById: Map<BlockId, Block> = blocks.associateBy { it.id }
    private val live: List<Block> = blocks.filter { !it.deleted }.sortedWith(blockOrder)

    /** Every item: placed ones and the unplaced lane's, heads in block order. */
    val items: List<CanvasItem>
    private val byId: Map<BlockId, CanvasItem>

    /** The item a block belongs to (its head's id). */
    private val itemOfBlock: Map<BlockId, BlockId>

    init {
        val placements = live.associate { it.id to CanvasJson.parse(it.canvas) }
        val heads = live.filter { placements[it.id] !is CanvasPlacement.Member || headOf(placements, it) == null }
        val headIds = heads.mapTo(HashSet()) { it.id }
        val members = HashMap<BlockId, MutableList<Block>>()
        for (block in live) {
            val member = placements[block.id] as? CanvasPlacement.Member ?: continue
            val head = headOf(placements, block) ?: continue
            if (head in headIds) members.getOrPut(head) { ArrayList() } += block
        }
        items = heads.map { head ->
            val placement = placements[head.id] as? CanvasPlacement.Item
            CanvasItem(head, listOf(head) + members[head.id].orEmpty(), placement, canvasItemType(head, placement))
        }
        byId = items.associateBy { it.id }
        itemOfBlock = buildMap { for (item in items) for (block in item.blocks) put(block.id, item.id) }
    }

    /** A member's head when it is a live placed item head of this page; null otherwise (then the block stands alone). */
    private fun headOf(placements: Map<BlockId, CanvasPlacement?>, block: Block): BlockId? {
        val member = placements[block.id] as? CanvasPlacement.Member ?: return null
        val head = placements[member.head] as? CanvasPlacement.Item ?: return null
        return member.head.takeIf { head.kind == ItemKind.Text && allById[it]?.deleted == false }
    }

    fun item(id: BlockId): CanvasItem? = byId[id]

    /** The item a block (head or member) belongs to. */
    fun itemOf(blockId: BlockId): CanvasItem? = itemOfBlock[blockId]?.let(byId::get)

    val frames: List<CanvasItem> get() = items.filter { it.type == CanvasItemType.Frame }

    /** Items drawn in stacking order: frames first (behind), then by z, ties by id (§2.5). */
    val stacking: List<CanvasItem> by lazy {
        items.filter { !it.isUnplaced && it.type != CanvasItemType.Connector }.sortedWith(
            compareBy<CanvasItem> { if (it.type == CanvasItemType.Frame) 0 else 1 }.thenBy { it.z }.thenBy { it.id.value },
        )
    }

    /** The highest z of any item, for "bring to front" and new items. */
    val topZ: FractionalIndex? get() = items.mapNotNull { it.z }.maxOrNull()
    val bottomZ: FractionalIndex? get() = items.mapNotNull { it.z }.minOrNull()

    /**
     * Where [item]'s frame puts its origin: the frame's own position (a live frame, or the last known one of a deleted
     * frame), else the plane's origin.
     */
    fun frameOrigin(item: CanvasItem): Pair<Double, Double> {
        val frameId = item.frameId ?: return 0.0 to 0.0
        val frameBlock = allById[frameId] ?: return 0.0 to 0.0
        val framePlacement = CanvasJson.parse(frameBlock.canvas) as? CanvasPlacement.Item ?: return 0.0 to 0.0
        // A frame never nests (§2.3), so its own `at` is plane coordinates.
        return framePlacement.at.x to framePlacement.at.y
    }

    /**
     * A deleted item's last place on the plane (§2.5: an arrow to it is drawn dashed there, with "Reattach"), from its
     * row (kept in the trash); null when [blockId] is live, unknown or was never placed.
     */
    fun lastKnownRect(blockId: BlockId): PlaneRect? {
        val block = allById[blockId]?.takeIf { it.deleted } ?: return null
        val placement = CanvasJson.parse(block.canvas) as? CanvasPlacement.Item ?: return null
        if (placement.kind == ItemKind.Connector) return null
        val item = CanvasItem(block, listOf(block), placement, canvasItemType(block, placement))
        val width = placement.size?.w ?: defaultWidth(item)
        val height = placement.size?.h ?: if (item.type == CanvasItemType.Frame) CanvasDefaults.FRAME_HEIGHT else estimatedHeight(item, width)
        val (originX, originY) = frameOrigin(item)
        return PlaneRect(originX + placement.at.x, originY + placement.at.y, width, height)
    }

    fun defaultWidth(item: CanvasItem): Double = when (item.type) {
        CanvasItemType.Frame -> CanvasDefaults.FRAME_WIDTH
        CanvasItemType.PageCard -> CanvasDefaults.PAGE_CARD_WIDTH
        CanvasItemType.Image -> CanvasDefaults.IMAGE_WIDTH
        CanvasItemType.Embed -> CanvasDefaults.EMBED_WIDTH
        else -> CanvasDefaults.TEXT_WIDTH
    }

    fun width(item: CanvasItem): Double = item.placement?.size?.w ?: defaultWidth(item)

    /**
     * Rectangles of every item on the plane (unplaced ones in their lane, §2.6). [heightOf] gives the content height of
     * an item whose placement leaves its height automatic, at width [width] (the UI measures, others estimate).
     */
    fun layout(heightOf: (CanvasItem, Double) -> Double = ::estimatedHeight): Map<BlockId, PlaneRect> {
        val rects = LinkedHashMap<BlockId, PlaneRect>()
        for (item in items) {
            val placement = item.placement ?: continue
            if (item.type == CanvasItemType.Connector) continue
            val width = width(item)
            val height = placement.size?.h ?: if (item.type == CanvasItemType.Frame) CanvasDefaults.FRAME_HEIGHT else heightOf(item, width)
            val (originX, originY) = frameOrigin(item)
            rects[item.id] = PlaneRect(originX + placement.at.x, originY + placement.at.y, width, height)
        }
        val unplaced = items.filter { it.isUnplaced }
        if (unplaced.isNotEmpty()) {
            val bounds = rects.values.reduceOrNull(PlaneRect::union)
            val laneX = if (bounds == null) 0.0 else bounds.right + CanvasDefaults.UNPLACED_MARGIN
            var laneY = bounds?.y ?: 0.0
            for (item in unplaced) {
                val width = width(item)
                val height = heightOf(item, width)
                rects[item.id] = PlaneRect(laneX, laneY, width, height)
                laneY += height + CanvasDefaults.UNPLACED_GAP
            }
        }
        return rects
    }

    /** Where the "Unplaced" lane's label sits (above its first card), or null without unplaced blocks. */
    fun unplacedLaneTop(rects: Map<BlockId, PlaneRect>): PlaneRect? = items.firstOrNull { it.isUnplaced }?.let { rects[it.id] }

    /**
     * Reading order (§2.3, computed, never stored): frames by position (rows top to bottom, then left to right; rows =
     * vertical overlap > 50 %), each followed by its items the same way, then the free items, then the unplaced lane in
     * block order. Connectors are left out.
     */
    fun readingOrder(rects: Map<BlockId, PlaneRect> = layout()): List<CanvasItem> {
        val placed = items.filter { !it.isUnplaced && it.type != CanvasItemType.Connector }
        val frameIds = placed.filter { it.type == CanvasItemType.Frame }.mapTo(HashSet()) { it.id }
        val frames = rowsOrder(placed.filter { it.id in frameIds }, rects)
        val result = ArrayList<CanvasItem>()
        for (frame in frames) {
            result += frame
            result += rowsOrder(placed.filter { it.frameId == frame.id }, rects)
        }
        result += rowsOrder(placed.filter { it.id !in frameIds && (it.frameId == null || it.frameId !in frameIds) }, rects)
        result += items.filter { it.isUnplaced }
        return result
    }

    private fun rowsOrder(candidates: List<CanvasItem>, rects: Map<BlockId, PlaneRect>): List<CanvasItem> {
        val withRects = candidates.mapNotNull { item -> rects[item.id]?.let { item to it } }.sortedWith(compareBy({ it.second.y }, { it.second.x }))
        val rows = ArrayList<MutableList<Pair<CanvasItem, PlaneRect>>>()
        for (entry in withRects) {
            val row = rows.lastOrNull()
            if (row != null && row.any { overlapsVertically(it.second, entry.second) }) row += entry else rows += mutableListOf(entry)
        }
        return rows.flatMap { row -> row.sortedWith(compareBy({ it.second.x }, { it.first.id.value })).map { it.first } }
    }

    private fun overlapsVertically(first: PlaneRect, second: PlaneRect): Boolean {
        val overlap = minOf(first.bottom, second.bottom) - maxOf(first.y, second.y)
        return overlap > 0.5 * minOf(first.height, second.height)
    }

    companion object {
        /** A rough content height without measuring: about 24 dp a line of 40 characters, plus padding. */
        fun estimatedHeight(item: CanvasItem, width: Double): Double {
            val charactersPerLine = maxOf(8, ((width - 32) / 8).toInt())
            val lines = item.blocks.sumOf { block -> block.text.split('\n').sumOf { line -> maxOf(1, (line.length + charactersPerLine - 1) / charactersPerLine) } }
            return when (item.type) {
                CanvasItemType.Image -> width * 0.66
                CanvasItemType.PageCard -> 88.0
                // The live content is measured by the app; until then a header and a few lines.
                CanvasItemType.Embed -> 160.0
                else -> 32.0 + 24.0 * lines
            }
        }
    }
}
