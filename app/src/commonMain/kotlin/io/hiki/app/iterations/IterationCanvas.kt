package io.hiki.app.iterations

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.canvas.CanvasHost
import io.hiki.app.canvas.CanvasScreen
import io.hiki.app.canvas.CanvasState
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditing
import io.hiki.app.shell.ShellShortcut
import io.hiki.core.canvas.CanvasItemType
import io.hiki.core.canvas.CanvasScene
import io.hiki.core.canvas.PlaneRect
import io.hiki.core.iterations.BlockDiff
import io.hiki.core.iterations.CanvasChange
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.SnapshotBlock
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.math.roundToInt

/** How a card differs between the two sides of a comparison on a canvas (docs/ui-iterations.md §5.1). */
enum class CardChange { Added, Changed, Removed, Moved }

/**
 * One card's mark: its [change], the label above it ("Changed · Resized"), and for a moved card [oldRect], where it was
 * (drawn as a dashed outline joined to the card).
 */
data class CardMark(val change: CardChange, val label: String, val oldRect: PlaneRect? = null)

/** A canvas comparison as one plane: the newer side's cards and the removed ones, each changed one marked. */
data class CanvasComparison(val blocks: List<Block>, val marks: Map<BlockId, CardMark>)

/** The snapshot's blocks as the editor's [Block]s, in their order (positions generated; placements kept). */
internal fun snapshotBlocks(pageId: PageId, blocks: List<SnapshotBlock>): List<Block> {
    var previous: FractionalIndex? = null
    return blocks.map { block ->
        val position = FractionalIndex.between(previous, null)
        previous = position
        Block(block.id, pageId, position, block.text, canvas = block.canvas)
    }
}

/**
 * [diff] (older → newer) as one plane: unchanged, added and changed cards as they are on the newer side, removed ones
 * where they were. A card whose only change is its place is [CardChange.Moved], with its old place.
 */
fun canvasComparison(pageId: PageId, diff: PageDiff): CanvasComparison {
    val shown = ArrayList<SnapshotBlock>()
    val older = ArrayList<SnapshotBlock>()
    val marks = LinkedHashMap<BlockId, CardMark>()
    for (block in diff.blocks) {
        when (block) {
            is BlockDiff.Unchanged -> {
                shown.add(block.block)
                older.add(block.block)
            }
            is BlockDiff.Added -> {
                shown.add(block.block)
                marks[block.blockId] = CardMark(CardChange.Added, "Added")
            }
            is BlockDiff.Removed -> {
                shown.add(block.block)
                older.add(block.block)
                marks[block.blockId] = CardMark(CardChange.Removed, "Removed")
            }
            is BlockDiff.Changed -> {
                shown.add(block.new)
                older.add(block.old)
                val contentChanged = block.text != null || block.oldKind != null || block.newKind != null
                val moved = CanvasChange.Moved in block.canvas
                val extras = buildList {
                    if (moved) add("Moved")
                    if (CanvasChange.Resized in block.canvas) add("Resized")
                    if (CanvasChange.Restyled in block.canvas) add("Restyled")
                }
                val change = when {
                    contentChanged -> CardChange.Changed
                    moved -> CardChange.Moved
                    else -> CardChange.Changed
                }
                val label = if (contentChanged) (listOf("Changed") + extras).joinToString(" · ") else extras.ifEmpty { listOf("Changed") }.joinToString(" · ")
                marks[block.blockId] = CardMark(change, label)
            }
        }
    }
    // Old places of moved cards, from the older side's own layout.
    val movedIds = diff.blocks.filterIsInstance<BlockDiff.Changed>().filter { CanvasChange.Moved in it.canvas }.map { it.blockId }.toSet()
    if (movedIds.isNotEmpty()) {
        val oldRects = CanvasScene(snapshotBlocks(pageId, older)).layout()
        for (id in movedIds) {
            val mark = marks[id] ?: continue
            marks[id] = mark.copy(oldRect = oldRects[id])
        }
    }
    return CanvasComparison(snapshotBlocks(pageId, shown), marks)
}

/**
 * An old iteration of a canvas page on the canvas itself (docs/ui-iterations.md §4, §5.1): the app's canvas renderer
 * over a read-only editor of [blocks] (pan, zoom, select and copy; nothing changes). With [marks] it is a comparison:
 * each marked card has its outline and label, and [onRestore] (null: no restore) puts one card back.
 */
@Composable
internal fun IterationCanvas(
    editing: PageEditing,
    pageId: PageId,
    blocks: List<Block>,
    marks: Map<BlockId, CardMark>,
    onRestore: ((BlockId) -> Unit)?,
    touch: Boolean,
    pageTitle: (PageId) -> String?,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    linkablePages: List<LinkablePage>,
    modifier: Modifier = Modifier,
) {
    val editor = remember(blocks) { editing.openSnapshot(pageId, blocks) }
    DisposableEffect(editor) { onDispose { editing.closeSnapshot(editor) } }
    var canvasState by remember(editor) { mutableStateOf<CanvasState?>(null) }
    val host = remember(editor) {
        CanvasHost(
            editor = editor,
            store = editing.snapshotStore(editor) ?: editing.editorStore,
            comments = null,
            pageTitle = pageTitle,
            onOpenPage = onOpenPage,
            onHistoryShortcut = onHistoryShortcut,
            images = editing.images,
            onState = { state -> if (canvasState !== state) canvasState = state },
            linkablePages = linkablePages,
            // Opens on the changed cards (their old places too); an old view on the whole canvas.
            initialFocus = { state -> focusOf(state, marks) },
        )
    }
    Box(modifier.testTag(IterationsTestTags.ITERATION_CANVAS)) {
        CanvasScreen(host, Modifier.fillMaxSize())
        val state = canvasState
        if (state != null && marks.isNotEmpty()) CardMarks(state, marks, onRestore, touch)
    }
}

/** The changed cards' and their old places' bounds (null: no marks, the whole canvas). */
private fun focusOf(state: CanvasState, marks: Map<BlockId, CardMark>): PlaneRect? {
    if (marks.isEmpty()) return null
    val rects = marks.flatMap { (id, mark) ->
        val rect = state.rects[id] ?: state.scene.items.firstOrNull { item -> item.blocks.any { it.id == id } }?.let { state.rects[it.id] }
        listOfNotNull(rect, mark.oldRect?.let { old -> PlaneRect(old.x, old.y, rect?.width ?: old.width, rect?.height ?: old.height) })
    }
    if (rects.isEmpty()) return null
    val left = rects.minOf { it.x }
    val top = rects.minOf { it.y } - 48.0
    return PlaneRect(left, top, rects.maxOf { it.right } - left, rects.maxOf { it.bottom } - top)
}

private class MarkColors(val line: Color, val container: Color, val onContainer: Color)

@Composable
private fun colorsOf(change: CardChange): MarkColors {
    val colors = MaterialTheme.colorScheme
    return when (change) {
        CardChange.Added -> MarkColors(io.hiki.app.sharing.ShareTones.onOkContainer(), io.hiki.app.sharing.ShareTones.okContainer(), io.hiki.app.sharing.ShareTones.onOkContainer())
        CardChange.Changed -> MarkColors(colors.tertiary, colors.tertiaryContainer, colors.onTertiaryContainer)
        CardChange.Removed -> MarkColors(colors.error, colors.errorContainer, colors.onErrorContainer)
        CardChange.Moved -> MarkColors(colors.secondary, colors.secondaryContainer, colors.onSecondaryContainer)
    }
}

/**
 * The comparison's marks over the plane (they follow pan and zoom): a 2 dp outline round each changed card (removed
 * ones dashed and tinted), a moved card's old place dashed and joined to it, and above each card its label pill with
 * the restore action (hover-free: always shown, so nothing appears late).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardMarks(state: CanvasState, marks: Map<BlockId, CardMark>, onRestore: ((BlockId) -> Unit)?, touch: Boolean) {
    val camera = state.camera
    val scene = state.scene
    val rects = state.rects
    // Marks by item (a changed continuation block marks its card), connectors left out.
    val placed = marks.mapNotNull { (blockId, mark) ->
        val item = scene.item(blockId) ?: scene.items.firstOrNull { item -> item.blocks.any { it.id == blockId } } ?: return@mapNotNull null
        if (item.type == CanvasItemType.Connector) return@mapNotNull null
        val rect = rects[item.id] ?: return@mapNotNull null
        Triple(item.id, mark, rect)
    }.distinctBy { it.first }
    val palette = placed.associate { (id, mark, _) -> id to colorsOf(mark.change) }
    val density = LocalDensity.current
    Canvas(Modifier.fillMaxSize()) {
        val stroke = 2.dp.toPx()
        val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
        val inset = 4.dp.toPx()
        val corner = CornerRadius(14.dp.toPx())
        fun topLeft(rect: PlaneRect) = Offset(camera.screenX(rect.x) - inset, camera.screenY(rect.y) - inset)
        fun sizeOf(rect: PlaneRect) = Size((rect.width * camera.scale).toFloat() + inset * 2, (rect.height * camera.scale).toFloat() + inset * 2)
        for ((id, mark, rect) in placed) {
            val tone = palette.getValue(id)
            val old = mark.oldRect
            if (old != null) {
                // The old place: the card's size where it was, dashed, a dashed line to the card.
                val ghost = PlaneRect(old.x, old.y, rect.width, rect.height)
                drawRoundRect(tone.line, topLeft(ghost), sizeOf(ghost), corner, style = Stroke(stroke, pathEffect = dash))
                // Edge to edge (not centre to centre) and at half strength, so it never covers a card's text.
                val down = rect.centerY >= ghost.centerY
                drawLine(
                    tone.line.copy(alpha = 0.5f),
                    Offset(camera.screenX(ghost.centerX), camera.screenY(if (down) ghost.bottom else ghost.y)),
                    Offset(camera.screenX(rect.centerX), camera.screenY(if (down) rect.y else rect.bottom)),
                    strokeWidth = stroke / 2,
                    pathEffect = dash,
                )
            }
            if (mark.change == CardChange.Removed) {
                drawRoundRect(tone.container.copy(alpha = 0.45f), topLeft(rect), sizeOf(rect), corner)
                drawRoundRect(tone.line, topLeft(rect), sizeOf(rect), corner, style = Stroke(stroke, pathEffect = dash))
            } else {
                drawRoundRect(tone.line, topLeft(rect), sizeOf(rect), corner, style = Stroke(stroke))
            }
        }
    }
    val pillHeight = if (touch) 40.dp else 28.dp
    for ((id, mark, rect) in placed) {
        val tone = palette.getValue(id)
        Row(
            Modifier
                .offset {
                    IntOffset(
                        (camera.screenX(rect.x) - with(density) { 4.dp.toPx() }).roundToInt(),
                        (camera.screenY(rect.y) - with(density) { (pillHeight + 8.dp).toPx() }).roundToInt(),
                    )
                }
                .height(pillHeight)
                .clip(RoundedCornerShape(pillHeight / 2))
                .background(tone.container)
                .padding(start = 12.dp, end = if (onRestore != null) 0.dp else 12.dp)
                .testTag(IterationsTestTags.CARD_MARK),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(mark.label, style = MaterialTheme.typography.labelMedium, color = tone.onContainer, maxLines = 1)
            if (onRestore != null) {
                val label = if (mark.change == CardChange.Added) "Remove this card" else "Restore this card"
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                    tooltip = { PlainTooltip { Text(label) } },
                    state = rememberTooltipState(),
                ) {
                    IconButton(onClick = { onRestore(id) }, modifier = Modifier.size(pillHeight).testTag(IterationsTestTags.CARD_RESTORE)) {
                        Icon(IterationSymbols.Restore, contentDescription = label, tint = tone.onContainer, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}
