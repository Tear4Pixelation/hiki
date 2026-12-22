package io.hiki.app.canvas

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.editor.EditorStore
import io.hiki.app.editor.PageEditorState
import io.hiki.core.canvas.CanvasAt
import io.hiki.core.canvas.CanvasCounts
import io.hiki.core.canvas.CanvasJson
import io.hiki.core.canvas.CanvasRouting
import io.hiki.core.canvas.ConnectorEnd
import io.hiki.core.canvas.ConnectorHeads
import io.hiki.core.canvas.ConnectorRoute
import io.hiki.core.canvas.ConnectorRoutePath
import io.hiki.core.canvas.PlanePoint
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import io.hiki.core.canvas.CanvasDefaults
import io.hiki.core.canvas.CanvasItem
import io.hiki.core.canvas.CanvasItemType
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.CanvasPlanners
import io.hiki.core.canvas.CanvasScene
import io.hiki.core.canvas.CanvasSize
import io.hiki.core.canvas.ItemColor
import io.hiki.core.canvas.ItemKind
import io.hiki.core.canvas.PlaneRect
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** The bottom toolbar's tools (§6.4). Embed is shown disabled until C3. */
enum class CanvasTool(val label: String, val key: Char?) {
    Select("Select", 'V'),
    Hand("Hand", 'H'),
    Text("Text", 'T'),
    Frame("Frame", 'F'),
    Arrow("Arrow", 'A'),
    Embed("Embed blocks", 'E'),
    Page("Page card", 'P'),
    Image("Image", 'I'),
    ;

    /** Every tool works since C3 (embed cards). */
    val enabled: Boolean get() = true

    /** Tools that make an item where the plane is clicked. */
    val creates: Boolean get() = this == Text || this == Frame || this == Page || this == Image || this == Embed
}

/** A move in progress: the selection's offset in plane dp (snapped), with the guides it snapped to. */
data class CanvasMovePreview(val dx: Double, val dy: Double, val guides: List<io.hiki.app.canvas.SnapGuide>)

/** An arrow being drawn (Arrow tool, an item's side handle): from [from] to the pointer at ([x], [y]), over [target]. */
data class CanvasArrowDraft(val from: io.hiki.core.canvas.ConnectorEnd, val x: Double, val y: Double, val target: BlockId?)

/** An arrow's end being dragged to reattach it ([start]: its start), now at ([x], [y]) over [target]. */
data class CanvasEndDrag(val connectorId: BlockId, val start: Boolean, val x: Double, val y: Double, val target: BlockId?)

/** A resize in progress of [itemId] to [rect] (plane dp). */
data class CanvasResizePreview(val itemId: BlockId, val rect: PlaneRect, val guides: List<io.hiki.app.canvas.SnapGuide>)

/**
 * One open canvas (docs/canvas.md §2, §6): its items from the page's blocks in the local store, the selection, the tool,
 * previews of gestures in progress, and every gesture as one operation and one undo step of the page — written through
 * the page's editor ([editor], which also edits the cards' text, holds the page's undo history and its comments' blocks).
 */
@Stable
class CanvasState(
    val pageId: PageId,
    val editor: PageEditorState,
    private val store: EditorStore,
    private val scope: CoroutineScope,
) {
    val camera = CanvasCamera()

    /** The page's live blocks as the store holds them (placements included). */
    var blocks: List<Block> by mutableStateOf(emptyList())
        private set

    /** True once [blocks] were read the first time. */
    var loaded: Boolean by mutableStateOf(false)
        private set

    /** Deleted blocks of the page that had a placement: their last places (§2.5, arrows to deleted items). */
    var deletedPlaced: List<Block> by mutableStateOf(emptyList())
        private set

    val scene: CanvasScene by derivedStateOf { CanvasScene(blocks + deletedPlaced) }

    // region Sizing (review round 1, #6, approved mockups/canvas-sizing.html)

    /** How far each fixed card's content is scrolled, in plane dp (per device, never synced, like the viewport). */
    val cardScroll = mutableStateMapOf<BlockId, Double>()

    /** The full height of cards' content in plane dp (text as drawn, embeds as composed), for scrolling a fixed card. */
    val contentHeights = mutableStateMapOf<BlockId, Double>()

    /** The card under the pointer (a fixed card's scrollbar shows on hover). */
    var hoveredItemId: BlockId? by mutableStateOf(null)

    /** A fixed card being edited in the "open in full" dialog (its card on the plane is drawn, not edited). */
    var poppedOutItemId: BlockId? by mutableStateOf(null)

    /** Items that fit their content by default and may be given a fixed height: text, embed and page cards. */
    fun canFit(item: CanvasItem): Boolean =
        item.type == CanvasItemType.Text || item.type == CanvasItemType.Embed || item.type == CanvasItemType.PageCard

    fun isFixed(item: CanvasItem): Boolean = canFit(item) && item.placement?.size?.h != null

    /** How far [itemId]'s content reaches below its fixed height (0: it fits). */
    fun overflow(itemId: BlockId): Double {
        val item = scene.item(itemId) ?: return 0.0
        if (!isFixed(item)) return 0.0
        val content = contentHeights[itemId] ?: return 0.0
        val rect = rects[itemId] ?: return 0.0
        return (content - rect.height).coerceAtLeast(0.0)
    }

    /** [itemId]'s scroll, kept within its overflow. */
    fun scrollOf(itemId: BlockId): Double = (cardScroll[itemId] ?: 0.0).coerceIn(0.0, overflow(itemId))

    /** Scrolls a fixed card that overflows by [deltaDp]; false when it doesn't scroll (the wheel pans the plane then). */
    fun scrollCard(itemId: BlockId, deltaDp: Double): Boolean {
        val maximum = overflow(itemId)
        if (maximum <= 0.5) return false
        cardScroll[itemId] = (scrollOf(itemId) + deltaDp).coerceIn(0.0, maximum)
        return true
    }

    /** Whether the selection is one card that can fit: true when it is fixed, false when it fits, null otherwise. */
    val selectionFixed: Boolean?
        get() = selection.singleOrNull()?.let(scene::item)?.takeIf(::canFit)?.let(::isFixed)

    /** The toolbar's "Fit content | Fixed size" (and a double-click on the top or bottom handle: fit). */
    fun setFixed(itemId: BlockId, fixed: Boolean) {
        val item = scene.item(itemId)?.takeIf(::canFit) ?: return
        val rect = rects[itemId] ?: return
        val width = item.placement?.size?.w ?: rect.width
        if (fixed == isFixed(item)) return
        if (!fixed) cardScroll.remove(itemId)
        submit(listOf(CanvasPlanners.sizeChange(itemId, CanvasSize(width, if (fixed) rect.height else null))), if (fixed) "Fixed size" else "Fit content")
    }

    // endregion

    /** An elbow's middle segment being dragged: the arrow and its `mid` so far. */
    var bendDrag: Pair<BlockId, Double>? by mutableStateOf(null)

    /**
     * Content heights the renderer measured (plane dp) of items whose height is automatic, keyed by item and width; the
     * layout uses an estimate until then (spike §9: measured over frames).
     */
    val measuredHeights = mutableStateMapOf<BlockId, Double>()

    /** Every item's rectangle on the plane (unplaced ones in their lane), from placements and measured heights. */
    val rects: Map<BlockId, PlaneRect> by derivedStateOf {
        scene.layout { item, width -> measuredHeights[item.id] ?: CanvasScene.estimatedHeight(item, width) }
    }

    val index: CanvasSpatialIndex by derivedStateOf { CanvasSpatialIndex(rects) }

    /** The bounds of everything on the canvas, or null when it is empty. */
    val contentBounds: PlaneRect? by derivedStateOf { rects.values.reduceOrNull(PlaneRect::union) }

    var tool: CanvasTool by mutableStateOf(CanvasTool.Select)
    var selection: Set<BlockId> by mutableStateOf(emptySet())

    /** The item whose text is being edited (its blocks are the editor's fields), or null. */
    var editingItemId: BlockId? by mutableStateOf(null)

    var movePreview: CanvasMovePreview? by mutableStateOf(null)
    var resizePreview: CanvasResizePreview? by mutableStateOf(null)

    /** The marquee in plane dp while dragging on empty plane. */
    var marquee: PlaneRect? by mutableStateOf(null)

    /** Viewers (no Edit) select and comment but don't move or type (§3). */
    val readOnly: Boolean get() = editor.readOnly

    /** The frame a move would drop the moved items into (highlighted, mockup `.droptarget`), or null. */
    var dropFrameId: BlockId? by mutableStateOf(null)

    /** C2: an arrow being drawn, an arrow end being dragged (previews, plane dp). */
    var arrowDraft: CanvasArrowDraft? by mutableStateOf(null)
    var endDrag: CanvasEndDrag? by mutableStateOf(null)

    /** A friendly message for the person (the canvas is full, §2.7): the screen shows it as a snackbar. */
    var onNotice: (String) -> Unit = {}

    /** Follows the store: every commit on this page and every rebase that may concern it reads the blocks again. */
    suspend fun follow() {
        reload()
        merge(store.commitsOf(pageId), store.rebasesOf(pageId)).collect { reload() }
    }

    suspend fun reload() {
        blocks = store.loadBlocks(pageId).filter { !it.deleted }
        deletedPlaced = store.deletedCanvasBlocksOf(pageId)
        loaded = true
        // A finished gesture's preview stays until its write is read back (no flicker back to the old place).
        if (awaitingWrite) {
            awaitingWrite = false
            movePreview = null
            resizePreview = null
        }
        val pending = pendingSelection
        pendingSelection = emptySet()
        selection = selection.filterTo(HashSet()) { scene.item(it) != null || it in pending }
        if (editingItemId != null && scene.item(editingItemId!!) == null) editingItemId = null
    }

    fun item(id: BlockId): CanvasItem? = scene.item(id)

    /**
     * The rect of [itemId] with the gesture in progress applied (a moved item, a child of a moved frame, a resize); for
     * an arrow its label's place on the route (pins, the thread popover and editing sit there).
     */
    fun shownRect(itemId: BlockId): PlaneRect? {
        val rect = rects[itemId] ?: return connectorLabelRect(itemId)
        resizePreview?.takeIf { it.itemId == itemId }?.let { return it.rect }
        val move = movePreview ?: return rect
        val item = scene.item(itemId) ?: return rect
        val moved = itemId in selection || (item.frameId != null && item.frameId in selection)
        return if (moved) PlaneRect(rect.x + move.dx, rect.y + move.dy, rect.width, rect.height) else rect
    }

    /**
     * The topmost item at plane point ([x], [y]): arrows (within a few screen px of their route) above cards, cards
     * above frames, later z above earlier.
     */
    fun itemAt(x: Double, y: Double): CanvasItem? {
        // Arrows are drawn behind cards (above frames): a card under the pointer wins, then an arrow, then a frame.
        val box = boxAt(x, y)
        if (box != null && box.type != CanvasItemType.Frame) return box
        return connectorAt(x, y) ?: box
    }

    /** The topmost card or frame at plane point ([x], [y]) (arrows left out: where an arrow can end). */
    fun boxAt(x: Double, y: Double, exclude: Set<BlockId> = emptySet()): CanvasItem? {
        val candidates = index.query(PlaneRect(x - 1, y - 1, 2.0, 2.0))
        val stacking = scene.stacking + scene.items.filter { it.isUnplaced }
        return stacking.lastOrNull { it.id in candidates && it.id !in exclude && rects[it.id]?.contains(x, y) == true }
    }

    // region Arrows (C2, §6.3)

    /** Every arrow of the canvas. */
    val connectors: List<CanvasItem> by derivedStateOf { scene.items.filter { it.type == CanvasItemType.Connector && it.placement?.connector != null } }

    /**
     * [itemId]'s route on the plane with the gesture in progress applied (moved or resized end items, a dragged end, a
     * moved loose end); null when it is not an arrow or an end item is gone.
     */
    fun connectorPath(itemId: BlockId): ConnectorRoutePath? {
        val item = scene.item(itemId) ?: return null
        var ends = item.placement?.connector ?: return null
        val move = movePreview
        if (move != null && itemId in selection) {
            fun shifted(end: ConnectorEnd) = if (end is ConnectorEnd.Free) ConnectorEnd.Free(end.x + move.dx, end.y + move.dy) else end
            ends = ends.copy(from = shifted(ends.from), to = shifted(ends.to))
        }
        endDrag?.takeIf { it.connectorId == itemId }?.let { drag ->
            val end = dragEnd(drag.target, drag.x, drag.y)
            ends = if (drag.start) ends.copy(from = end) else ends.copy(to = end)
        }
        val endRects = HashMap<BlockId, PlaneRect>()
        for (end in listOf(ends.from, ends.to)) {
            val endItem = (end as? ConnectorEnd.OnItem)?.item ?: continue
            if (rects.containsKey(endItem)) shownRect(endItem)?.let { endRects[endItem] = it }
        }
        bendDrag?.takeIf { it.first == itemId }?.let { (_, mid) -> ends = ends.copy(mid = mid) }
        return CanvasRouting.route(ends, endRects, scene::lastKnownRect)
    }

    /**
     * Where an arrow end dropped at ([x], [y]) attaches: the connection point of the item under it ([target]) closest
     * to the pointer (review round 1, #12: 12 points, three a side), else a loose end there.
     */
    fun dragEnd(target: BlockId?, x: Double, y: Double): ConnectorEnd {
        val rect = target?.let { rects[it] }
        return when {
            target != null && rect != null -> CanvasRouting.closestConnection(rect, x, y).endOn(target)
            target != null -> ConnectorEnd.OnItem(target)
            else -> ConnectorEnd.Free(CanvasSnapping.toGrid(x), CanvasSnapping.toGrid(y))
        }
    }

    /**
     * The item an arrow from [startItem] would end on at ([x], [y]): the card or frame there, never the start itself
     * nor the frame it sits in (review round 1, #11: an arrow from a card in a frame doesn't end on that frame).
     */
    fun arrowTargetAt(x: Double, y: Double, startItem: BlockId?): BlockId? {
        val exclude = setOfNotNull(startItem, startItem?.let { scene.item(it)?.frameId })
        val box = boxAt(x, y, exclude)
        // A card under the pointer: its nearest point (anywhere on the card: no need to hit the dot).
        if (box != null && box.type != CanvasItemType.Frame) return box.id
        // Magnetic (user 2026-12-05): outside a card, the item with a connection point within the capture radius of
        // the pointer, the closest point winning (cards before a frame the pointer is merely inside).
        val radius = captureRadiusDp / camera.zoom.coerceAtLeast(0.01f)
        val area = PlaneRect(x - radius, y - radius, radius * 2, radius * 2)
        val nearest = index.query(area)
            .filter { it !in exclude && scene.item(it)?.type.let { type -> type != null && type != CanvasItemType.Connector } }
            .mapNotNull { id -> rects[id]?.let { rect -> id to CanvasRouting.closestConnection(rect, x, y).point } }
            .map { (id, point) -> id to kotlin.math.hypot(point.x - x, point.y - y) }
            .filter { (_, distance) -> distance <= radius }
            .minByOrNull { (_, distance) -> distance }
        return nearest?.first ?: box?.id
    }

    /** How near (screen dp) a connection point pulls an arrow end to it: generous, larger on touch (set by the screen). */
    var captureRadiusDp: Double = 40.0

    /** The pointer over the plane while the Arrow tool is on (#13: the connection points of the item under it show). */
    var arrowHover: PlanePoint? by mutableStateOf(null)

    /** The rectangle of an arrow's label on its route (an empty label: a small spot, for pins and the popover). */
    fun connectorLabelRect(itemId: BlockId): PlaneRect? {
        val item = scene.item(itemId)?.takeIf { it.type == CanvasItemType.Connector } ?: return null
        val path = connectorPath(itemId) ?: return null
        val middle = labelPoint(path)
        val label = item.head.text.trim()
        val width = when {
            editingItemId == itemId -> 200.0
            label.isEmpty() -> 24.0
            else -> minOf(CONNECTOR_LABEL_MAX_WIDTH, 24.0 + label.length * 7.5)
        }
        val height = if (label.isEmpty() && editingItemId != itemId) 24.0 else 32.0
        return PlaneRect(middle.x - width / 2, middle.y - height / 2, width, height)
    }

    /**
     * Where an arrow's label sits: arrows run behind cards (C3), so the label goes to the middle of the longest stretch
     * of the route that no card covers; the route's middle when it is clear (or covered all along).
     */
    private fun labelPoint(path: ConnectorRoutePath): PlanePoint {
        val area = path.bounds.let { PlaneRect(it.x - 1, it.y - 1, it.width + 2, it.height + 2) }
        val covers = index.query(area).mapNotNull { id ->
            scene.item(id)?.takeIf { it.type != CanvasItemType.Frame && it.type != CanvasItemType.Connector }?.let { shownRect(id) }
        }
        if (covers.isEmpty()) return path.middle
        val samples = ArrayList<PlanePoint>()
        for ((first, second) in path.points.zipWithNext()) {
            val length = kotlin.math.hypot(second.x - first.x, second.y - first.y)
            val steps = maxOf(1, (length / 4.0).toInt())
            for (step in 0 until steps) samples += PlanePoint(first.x + (second.x - first.x) * step / steps, first.y + (second.y - first.y) * step / steps)
        }
        samples += path.end
        var bestStart = -1
        var bestLength = 0
        var runStart = -1
        for ((index, point) in samples.withIndex()) {
            val covered = covers.any { it.contains(point.x, point.y) }
            if (!covered && runStart < 0) runStart = index
            if ((covered || index == samples.lastIndex) && runStart >= 0) {
                val runEnd = if (covered) index - 1 else index
                if (runEnd - runStart + 1 > bestLength) {
                    bestLength = runEnd - runStart + 1
                    bestStart = runStart
                }
                runStart = -1
            }
        }
        if (bestStart < 0 || bestLength == samples.size) return path.middle
        return samples[bestStart + bestLength / 2]
    }

    /** The arrow whose route passes within 6 screen px of ([x], [y]) (or whose label holds it), the topmost first. */
    fun connectorAt(x: Double, y: Double): CanvasItem? {
        val tolerance = 6.0 / camera.scale.coerceAtLeast(0.01f)
        return connectors.asReversed().firstOrNull { connector ->
            connectorLabelRect(connector.id)?.takeIf { connector.head.text.isNotBlank() }?.contains(x, y) == true ||
                (connectorPath(connector.id)?.distanceTo(x, y) ?: Double.MAX_VALUE) <= tolerance
        }
    }

    /** Draws a new arrow from [from] to [to] (one operation: its label block and placement), selected. */
    fun createArrow(from: ConnectorEnd, to: ConnectorEnd): BlockId? {
        if (readOnly) return null
        if (from is ConnectorEnd.OnItem && to is ConnectorEnd.OnItem && from.item == to.item) return null
        refusedByLimits(connectors = 1, blocks = 1)?.let {
            onNotice(it)
            return null
        }
        val blockId = BlockId.generate()
        val start = endPoint(from)
        val end = endPoint(to)
        val at = CanvasAt(null, CanvasSnapping.toGrid((start.x + end.x) / 2), CanvasSnapping.toGrid((start.y + end.y) / 2))
        submit(CanvasPlanners.connect(pageId, blockId, blocks, scene, from, to, at), "New arrow")
        selection = setOf(blockId)
        pendingSelection = setOf(blockId)
        tool = CanvasTool.Select
        return blockId
    }

    private fun endPoint(end: ConnectorEnd): PlanePoint = when (end) {
        is ConnectorEnd.Free -> PlanePoint(end.x, end.y)
        is ConnectorEnd.OnItem -> rects[end.item]?.let { PlanePoint(it.centerX, it.centerY) } ?: PlanePoint(0.0, 0.0)
    }

    /** Reattaches an arrow's end where it was dropped (§6.3: drag an end handle). */
    fun reattach(drag: CanvasEndDrag) {
        val item = scene.item(drag.connectorId) ?: return
        val ends = item.placement?.connector ?: return
        val end = dragEnd(drag.target?.takeIf { it != drag.connectorId }, drag.x, drag.y)
        val other = if (drag.start) ends.to else ends.from
        if (end is ConnectorEnd.OnItem && other is ConnectorEnd.OnItem && end.item == other.item) return
        submit(listOf(CanvasPlanners.endChange(drag.connectorId, drag.start, end)), "Reattach arrow")
    }

    private val selectedConnectors: List<BlockId> get() = selection.filter { scene.item(it)?.type == CanvasItemType.Connector }

    fun setRoute(route: ConnectorRoute) = submit(selectedConnectors.map { CanvasPlanners.routeChange(it, route) }, "Arrow route")
    fun setHeads(heads: ConnectorHeads) = submit(selectedConnectors.map { CanvasPlanners.headsChange(it, heads) }, "Arrowheads")
    /** Drops an elbow's middle segment at [mid] (C2 follow-up: the middle handle). */
    fun setMid(connectorId: BlockId, mid: Double) = submit(listOf(CanvasPlanners.midChange(connectorId, mid)), "Move arrow bend")

    fun setDash(dash: Boolean) = submit(selectedConnectors.map { CanvasPlanners.dashChange(it, dash) }, if (dash) "Dashed arrow" else "Solid arrow")

    // endregion

    // region Selection

    /** [itemId] and the items of its group (C2: items with the same group id select and move together). */
    fun withGroup(itemId: BlockId): Set<BlockId> {
        val group = scene.item(itemId)?.placement?.group ?: return setOf(itemId)
        return scene.items.filter { it.placement?.group == group }.mapTo(LinkedHashSet()) { it.id } + itemId
    }

    fun select(itemId: BlockId, extend: Boolean) {
        val picked = withGroup(itemId)
        selection = if (extend) {
            if (itemId in selection) selection - picked else selection + picked
        } else {
            picked
        }
        if (editingItemId != null && editingItemId !in selection) editingItemId = null
    }

    fun clearSelection() {
        selection = emptySet()
        editingItemId = null
    }

    /** The marquee's items: touching it, or with [fullyInside] (Alt) only those inside (§6.2). */
    fun selectInMarquee(area: PlaneRect, fullyInside: Boolean, extend: Boolean) {
        val inside = index.query(area).filter { id ->
            val rect = rects[id] ?: return@filter false
            if (fullyInside) area.contains(rect) else rect.intersects(area)
        }.filter { id ->
            // A frame is picked only when the marquee holds all of it (dragging inside a frame selects its cards).
            val item = scene.item(id)
            item?.type != CanvasItemType.Frame || area.contains(rects.getValue(id))
        }
        // Arrows whose route lies inside the marquee come along (C2); a group comes whole.
        val arrows = connectors.filter { connector -> connectorPath(connector.id)?.bounds?.let { area.contains(it) } == true }.map { it.id }
        val picked = (inside + arrows).flatMapTo(LinkedHashSet()) { withGroup(it) }
        selection = if (extend) selection + picked else picked
    }

    val selectionBounds: PlaneRect?
        get() = selection.mapNotNull { id -> if (rects.containsKey(id)) shownRect(id) else connectorPath(id)?.bounds }.reduceOrNull(PlaneRect::union)

    // endregion

    // region Writing (every gesture: one operation, one undo step)

    /** A gesture's write is queued: the next read of the blocks ends its preview. */
    private var awaitingWrite = false

    /** Items just created or duplicated: selected before their blocks are read back. */
    private var pendingSelection: Set<BlockId> = emptySet()

    private fun submit(changes: List<Change>, label: String): Deferred<SubmitResult>? {
        if (changes.isEmpty() || readOnly) return null
        awaitingWrite = true
        val deferred = editor.submitPropertyChanges(changes, label) ?: return null
        scope.launch {
            val result = deferred.await()
            // The page's editor (the cards' fields) learns of blocks the canvas created or deleted: a new card's
            // block must be there before its field can take the caret (review round 1: type into a new card at once).
            if (result is SubmitResult.Committed && changes.any { it is Change.BlockCreate || it is Change.BlockDelete }) editor.reloadFromStore()
            val rejected = result as? SubmitResult.Rejected ?: return@launch
            // The store refused it (a limit raced past, §2.7): the previews go, the person is told.
            awaitingWrite = false
            movePreview = null
            resizePreview = null
            pendingSelection = emptySet()
            onNotice(friendlyRefusal(rejected.rejection.detail))
        }
        return deferred
    }

    /** §2.7: a friendly message when adding [items], [blocks] and [connectors] would take the canvas over a limit. */
    fun refusedByLimits(items: Int = 0, blocks: Int = 0, connectors: Int = 0): String? {
        val now = CanvasCounts.of(this.blocks)
        return now.plus(blocks = blocks, items = items, connectors = connectors).exceededSince(now)?.let(::friendlyRefusal)
    }

    /** A new item of [tool] at plane point ([x], [y]) (its top-left), selected; text cards and frames open for typing. */
    fun create(tool: CanvasTool, x: Double, y: Double, text: String = "", size: CanvasSize? = null): BlockId? {
        if (readOnly) return null
        refusedByLimits(items = 1, blocks = 1)?.let {
            onNotice(it)
            return null
        }
        val blockId = BlockId.generate()
        val frame = if (tool == CanvasTool.Frame) null else frameAt(x, y, exclude = emptySet())
        val (originX, originY) = frame?.let { scene.frameOrigin(fakeChildOf(it)) } ?: (0.0 to 0.0)
        val at = CanvasAt(frame?.id, CanvasSnapping.toGrid(x - originX), CanvasSnapping.toGrid(y - originY))
        val kind = if (tool == CanvasTool.Frame) ItemKind.Frame else ItemKind.Text
        val frameSize = if (tool == CanvasTool.Frame) size ?: CanvasSize(CanvasDefaults.FRAME_WIDTH, CanvasDefaults.FRAME_HEIGHT) else size
        val changes = CanvasPlanners.create(pageId, blockId, blocks, scene, kind, text, at, frameSize)
        submit(changes, "New ${tool.label.lowercase()}")
        selection = setOf(blockId)
        pendingSelection = setOf(blockId)
        this.tool = CanvasTool.Select
        return blockId
    }

    /** A child placed at the frame's origin: [CanvasScene.frameOrigin] of an item in [frame]. */
    private fun fakeChildOf(frame: CanvasItem): CanvasItem = frame.copy(
        placement = CanvasPlacement.Item(ItemKind.Text, CanvasAt(frame.id, 0.0, 0.0), null, io.hiki.core.ordering.FractionalIndex("a0")),
    )

    /** The frame under plane point ([x], [y]) that an item may drop into (not one of [exclude]). */
    fun frameAt(x: Double, y: Double, exclude: Set<BlockId>): CanvasItem? =
        scene.stacking.lastOrNull { item -> item.type == CanvasItemType.Frame && item.id !in exclude && rects[item.id]?.contains(x, y) == true }

    /**
     * Drops the selection moved by ([dx], [dy]): each moved item writes its whole `at` (§2.5), into the frame under its
     * centre (frames don't nest) or onto the plane. Unplaced blocks get their first placement.
     */
    fun commitMove(dx: Double, dy: Double) {
        if (readOnly || (dx == 0.0 && dy == 0.0)) {
            movePreview = null
            return
        }
        val changes = ArrayList<Change>()
        for (itemId in selection) {
            val item = scene.item(itemId) ?: continue
            if (item.type == CanvasItemType.Connector) {
                // A selected arrow's loose ends move with the selection; its ends on items follow them anyway.
                val ends = item.placement?.connector ?: continue
                for ((start, end) in listOf(true to ends.from, false to ends.to)) {
                    if (end is ConnectorEnd.Free) changes += CanvasPlanners.endChange(itemId, start, ConnectorEnd.Free(end.x + dx, end.y + dy))
                }
                continue
            }
            // A child of a moved frame moves with it (its `at` is frame-relative).
            if (item.frameId != null && item.frameId in selection) continue
            val rect = rects[itemId] ?: continue
            val newX = rect.x + dx
            val newY = rect.y + dy
            val frame = if (item.type == CanvasItemType.Frame) null else frameAt(newX + rect.width / 2, newY + rect.height / 2, exclude = selection)
            val (originX, originY) = frame?.let { scene.frameOrigin(fakeChildOf(it)) } ?: (0.0 to 0.0)
            val at = CanvasAt(frame?.id, newX - originX, newY - originY)
            changes += if (item.isUnplaced) CanvasPlanners.place(scene, itemId, at) else CanvasPlanners.atChange(itemId, at)
        }
        if (submit(changes, if (selection.size == 1) "Move" else "Move ${selection.size} items") == null) movePreview = null
    }

    /** Drops a resize: [setsHeight] (the top or bottom handle) fixes the height of a card that fitted its content. */
    fun commitResize(itemId: BlockId, rect: PlaneRect, setsHeight: Boolean = false) {
        val item = scene.item(itemId) ?: return
        if (readOnly) {
            resizePreview = null
            return
        }
        val (originX, originY) = scene.frameOrigin(item)
        val changes = ArrayList<Change>()
        if (item.isUnplaced) {
            changes += CanvasPlanners.place(scene, itemId, CanvasAt(null, rect.x, rect.y))
        } else {
            val placement = item.placement!!
            val at = CanvasAt(placement.at.frame, rect.x - originX, rect.y - originY)
            if (at != placement.at) changes += CanvasPlanners.atChange(itemId, at)
        }
        // A card that fits its content keeps fitting when only its width changes (left/right handles); the top and
        // bottom handles give it a fixed height (§2.3: h null = fits the content).
        val keepAutoHeight = canFit(item) && item.placement?.size?.h == null && !setsHeight
        changes += CanvasPlanners.sizeChange(itemId, CanvasSize(rect.width, if (keepAutoHeight) null else rect.height))
        if (submit(changes, "Resize") == null) resizePreview = null
    }

    fun nudge(dx: Double, dy: Double) {
        if (selection.isEmpty()) return
        commitMove(dx, dy)
    }

    fun recolor(color: ItemColor?) = submit(CanvasPlanners.recolor(selection.filter { scene.item(it)?.isUnplaced == false }, color), "Colour")

    fun bringToFront() = submit(CanvasPlanners.restack(scene, selection, front = true), "Bring to front")
    fun sendToBack() = submit(CanvasPlanners.restack(scene, selection, front = false), "Send to back")
    fun forward() = selection.singleOrNull()?.let { submit(CanvasPlanners.step(scene, it, forward = true), "Bring forward") }
    fun backward() = selection.singleOrNull()?.let { submit(CanvasPlanners.step(scene, it, forward = false), "Send backward") }

    /** Deletes the selection (all its blocks, one undo step); [onDeleted] gets the operation for the snackbar's Undo. */
    fun deleteSelection(onDeleted: (io.hiki.core.model.OperationId?, Int) -> Unit) {
        val count = selection.size
        // A frame's children stay (they land on the plane at the frame's last place, §2.5).
        val deferred = submit(CanvasPlanners.delete(scene, selection), if (count == 1) "Delete" else "Delete $count items") ?: return
        selection = emptySet()
        editingItemId = null
        scope.launch {
            val result = deferred.await()
            onDeleted((result as? io.hiki.storage.SubmitResult.Committed)?.operation?.operationId, count)
        }
    }

    fun duplicateSelection() {
        if (readOnly) return
        val (changes, copies) = CanvasPlanners.duplicate(pageId, blocks, scene, selection)
        val copiedArrows = changes.count { change ->
            change is Change.CanvasSet && change.value?.let { CanvasJson.decode(CanvasPlacement.serializer(), it) }?.let { it is CanvasPlacement.Item && it.kind == ItemKind.Connector } == true
        }
        refusedByLimits(items = copies.size - copiedArrows, blocks = changes.count { it is Change.BlockCreate }, connectors = copiedArrows)?.let {
            onNotice(it)
            return
        }
        submit(changes, "Duplicate")
        selection = copies.toSet()
        pendingSelection = copies.toSet()
    }

    // region Groups and align (C2)

    /** Ctrl+G: the selected items (arrows apart) become one group. */
    fun groupSelection() {
        val members = selection.filter { id -> scene.item(id)?.let { !it.isUnplaced && it.type != CanvasItemType.Connector } == true }
        if (members.size < 2) return
        submit(CanvasPlanners.group(members, BlockId.generate().value), "Group")
    }

    /** Ctrl+Shift+G. */
    fun ungroupSelection() = submit(CanvasPlanners.ungroup(scene, selection), "Ungroup")

    /** Whether the selection is one whole group (Ungroup is offered rather than Group). */
    val selectionIsGroup: Boolean
        get() {
            val groups = selection.mapNotNull(scene::item).filter { it.type != CanvasItemType.Connector }.map { it.placement?.group }
            return groups.isNotEmpty() && groups.all { it != null && it == groups.first() }
        }

    fun align(alignment: CanvasPlanners.Alignment) = submit(CanvasPlanners.align(scene, rects, selection, alignment), "Align")

    fun distribute(horizontally: Boolean) = submit(CanvasPlanners.distribute(scene, rects, selection, horizontally), "Distribute")

    // endregion

    /** Text cards made of blocks the edit created inside the edited card: members of its head (§2.2). */
    fun memberChanges(headId: BlockId, created: List<BlockId>): List<Change> =
        created.map { CanvasPlanners.placementChange(it, CanvasPlacement.Member(headId)) }

    // endregion

    companion object {
        /** The widest an arrow's label pill gets (dp). */
        const val CONNECTOR_LABEL_MAX_WIDTH: Double = 240.0

        /**
         * The corner that centres a new [tool] item on plane point ([centreX], [centreY]): its [size] where known, else
         * its default size (Text 320 × one line, Page card 280 × 88, Embed 400 × 160, Frame 640 × 400).
         */
        fun topLeftCentredOn(tool: CanvasTool, centreX: Double, centreY: Double, size: CanvasSize?): Pair<Double, Double> {
            val width = size?.w ?: when (tool) {
                CanvasTool.Frame -> CanvasDefaults.FRAME_WIDTH
                CanvasTool.Page -> CanvasDefaults.PAGE_CARD_WIDTH
                CanvasTool.Embed -> CanvasDefaults.EMBED_WIDTH
                CanvasTool.Image -> CanvasDefaults.IMAGE_WIDTH
                else -> CanvasDefaults.TEXT_WIDTH
            }
            val height = size?.h ?: when (tool) {
                CanvasTool.Frame -> CanvasDefaults.FRAME_HEIGHT
                CanvasTool.Page -> 88.0
                CanvasTool.Embed -> 160.0
                CanvasTool.Image -> width * 0.66
                else -> 56.0
            }
            return centreX - width / 2 to centreY - height / 2
        }
    }
}

/** A store refusal as the person reads it: the canvas limits (§2.7) get a friendly sentence, others a short one. */
internal fun friendlyRefusal(detail: String): String = when {
    "canvas holds" in detail && "blocks" in detail -> "This canvas is full: it holds at most 20,000 blocks. Delete some to add more."
    "canvas holds" in detail && "items" in detail -> "This canvas is full: it holds at most 5,000 items. Delete some to add more."
    "canvas holds" in detail && "arrows" in detail -> "This canvas has the most arrows it can hold (2,000). Delete some to add more."
    else -> "That change couldn't be saved"
}
