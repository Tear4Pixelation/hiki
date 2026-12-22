package io.hiki.app.databases

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.SmallIconButton
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.LaneTarget
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.boardNewPresets
import io.hiki.core.model.ChoiceId
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Test tag prefix of a swimlane header ("database-board-lane-<label>"). */
const val BOARD_LANE_TAG = "database-board-lane"

/**
 * A board with swimlanes (ui-databases.md "Board: columns and swimlanes", decided V6): the column header row once at
 * the top (centred choice chip + the count across every lane), then per lane its header (an expand toggle, the
 * group's chip or name, its count), which stays at the board's start edge while the columns scroll sideways, and one
 * cell per column. The block's height applies to the whole board: the header row stays, the lanes scroll.
 */
@Composable
internal fun BoardLanes(
    state: DatabaseBlockState,
    view: ViewConfig,
    columns: List<BoardColumn>,
    groupField: CatalogueField,
    shown: List<CatalogueField>,
    large: Boolean,
    columnWidth: Dp,
    gridLimit: Dp?,
    fixed: Boolean,
    phone: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val result = state.result
    val lanes = result.lanes
    val horizontal = state.horizontalScroll(state.activeSlotId)
    val laneScroll = rememberScrollState()
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    // The engine's cells are in its column order; the board shows its own order ([columns]).
    val engineIndex = result.groups.orEmpty().withIndex().associate { (index, group) -> group.choiceId to index }
    val laneGroup = (state.queryOf(view).group as? GroupKey.Field)?.field?.let(state.catalogue::field)
    val laneField = result.laneField
    val columnsField: FieldRef = result.board?.columns ?: FieldRef.Property(groupField.typeId ?: return, listOfNotNull(groupField.definition?.id))
    val cellBounds = remember { mutableStateMapOf<Pair<Int, ChoiceId?>, Rect>() }
    var drag by remember { mutableStateOf<CardDrag?>(null) }
    var boardCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val target = drag?.let { current -> cellBounds.entries.firstOrNull { it.value.contains(current.pointer) }?.key }
    val slotKey = state.activeSlotId.value

    fun drop(card: DatabaseRow, fromLane: Int, from: ChoiceId?, toLane: Int, to: ChoiceId?) {
        if (fromLane == toLane && from == to) return
        val title = card.title.ifEmpty { "Untitled" }
        if (fromLane != toLane) {
            if (laneField == null) {
                scope.launch { snackbars?.show("Cards can’t move between these swimlanes", null) }
                return
            }
            val lane = lanes[toLane]
            state.moveCard(
                card, to,
                onRefused = { message -> scope.launch { snackbars?.show(message, null) } },
                onSubmitted = { deferred, label -> offerUndo(state, deferred, "“$title”: → $label", snackbars, scope) },
                lane = LaneTarget(laneField, lane.value),
                laneLabel = lane.label,
            )
        } else {
            state.moveCard(
                card, to,
                onRefused = { message -> scope.launch { snackbars?.show(message, null) } },
                onSubmitted = { deferred, label -> offerUndo(state, deferred, "“$title”: ${groupField.name} → $label", snackbars, scope) },
            )
        }
    }

    Box(Modifier.fillMaxWidth().onGloballyPositioned { boardCoordinates = it }) {
        Column(Modifier.fillMaxWidth()) {
            // The column header row: once, at the top.
            Row(Modifier.fillMaxWidth().horizontalScroll(horizontal), horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.BoardColumnGap)) {
                for (column in columns) {
                    val choice = column.choiceId?.let { id -> groupField.choices.firstOrNull { it.id == id } }
                    Row(
                        Modifier
                            .testTag("$BOARD_COLUMN_TAG-${column.label}")
                            .width(columnWidth)
                            .height(DatabaseMetrics.BoardHeaderHeight)
                            .background(colors.surfaceContainerHigh, RoundedCornerShape(topStart = DatabaseMetrics.BoardColumnCorner, topEnd = DatabaseMetrics.BoardColumnCorner, bottomStart = DatabaseMetrics.LaneCellCorner, bottomEnd = DatabaseMetrics.LaneCellCorner))
                            .padding(start = DatabaseMetrics.BoardHeaderStart, end = DatabaseMetrics.BoardHeaderEnd),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        if (choice != null) {
                            io.hiki.app.select.ValueChip(choice, large = true, modifier = Modifier.weight(1f, fill = false))
                        } else {
                            Text(column.label, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = colors.onSurfaceVariant, maxLines = 1)
                        }
                        Text(column.rows.size.toString(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                }
            }
            Column(
                when {
                    gridLimit == null -> Modifier
                    fixed -> Modifier.height(gridLimit).verticalScroll(laneScroll)
                    else -> Modifier.heightIn(max = gridLimit).verticalScroll(laneScroll)
                },
            ) {
                lanes.forEachIndexed { laneIndex, lane ->
                    val key = "$slotKey/${lane.key}"
                    val collapsed = state.collapsedLanes[key] == true
                    val last = laneIndex == lanes.lastIndex
                    LaneHeader(state, lane, laneGroup, collapsed) { state.collapsedLanes[key] = !collapsed }
                    val bottomCorner = if (last) DatabaseMetrics.BoardColumnCorner else DatabaseMetrics.LaneCellCorner
                    if (collapsed) {
                        // A collapsed lane keeps each cell's count, under its column, scrolling with the columns.
                        Row(
                            Modifier.fillMaxWidth().padding(top = DatabaseMetrics.LaneCellGap).horizontalScroll(horizontal),
                            horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.BoardColumnGap),
                        ) {
                            for (column in columns) {
                                val count = engineIndex[column.choiceId]?.let { lane.cells.getOrNull(it) }.orEmpty().size
                                Box(
                                    Modifier
                                        .width(columnWidth)
                                        .background(colors.surfaceContainerHigh, laneCellShape(bottomCorner))
                                        .padding(DatabaseMetrics.BoardColumnPadding),
                                ) {
                                    LaneCellCount(lane.label, column.label, count)
                                }
                            }
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth().padding(top = DatabaseMetrics.LaneCellGap).horizontalScroll(horizontal),
                            horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.BoardColumnGap),
                        ) {
                            for (column in columns) {
                                val cell = engineIndex[column.choiceId]?.let { lane.cells.getOrNull(it) }.orEmpty()
                                val current = drag
                                // Another lane lights up only when a card can take its value.
                                val highlighted = current != null && target == (laneIndex to column.choiceId) && (current.lane == laneIndex || laneField != null)
                                LaneCell(
                                    state = state,
                                    rows = cell,
                                    laneLabel = lane.label,
                                    columnLabel = column.label,
                                    shown = shown,
                                    large = large,
                                    width = columnWidth,
                                    bottomCorner = bottomCorner,
                                    highlighted = highlighted,
                                    draggingKey = drag?.row?.key,
                                    touch = phone,
                                    onBounds = { cellBounds[laneIndex to column.choiceId] = it },
                                    onDragStart = { row, pointer, grab -> drag = CardDrag(row, column.choiceId, pointer, grab, laneIndex) },
                                    onDragMove = { pointer -> drag = drag?.copy(pointer = pointer) },
                                    onDragEnd = {
                                        val ended = drag
                                        drag = null
                                        if (ended != null) {
                                            val to = cellBounds.entries.firstOrNull { it.value.contains(ended.pointer) }?.key
                                            if (to != null) drop(ended.row, ended.lane, ended.from, to.first, to.second)
                                        }
                                    },
                                    onNew = {
                                        // + New presets the column's value and the lane's (when cards can take it).
                                        val typeId = state.result.newTypes.firstOrNull() ?: groupField.typeId
                                        val registry = state.registry
                                        if (typeId != null && registry != null) {
                                            val presets = boardNewPresets(columnsField, column.choiceId, laneField?.let { LaneTarget(it, lane.value) }, registry)
                                            scope.launch { createNew(state, typeId, presets, snackbars) }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        GridScrollbar(horizontal, vertical = false, bottomInset = -(DatabaseMetrics.BlockPaddingBottom - 2.dp))
        val current = drag
        val board = boardCoordinates
        if (current != null && board != null && board.isAttached) {
            val origin = board.boundsInRoot().topLeft
            Box(
                Modifier
                    .zIndex(10f)
                    .offset { IntOffset((current.pointer.x - origin.x - current.grab.x).roundToInt(), (current.pointer.y - origin.y - current.grab.y).roundToInt()) }
                    .width(columnWidth - DatabaseMetrics.BoardColumnPadding * 2)
                    .graphicsLayer {
                        rotationZ = 1.5f
                        alpha = 0.96f
                        shadowElevation = 6.dp.toPx()
                        shape = RoundedCornerShape(12.dp)
                        clip = true
                    }
                    .background(colors.surfaceContainerHighest),
            ) {
                CardContent(state, current.row, shown, large)
            }
        }
    }
}

/**
 * A lane's header: min 40 dp, 8 dp above, at the board's start edge: a 32 dp expand toggle (`expand_more`, −90° when
 * collapsed, fast spatial), the group's chip (select colours) or its name (14 sp semibold; a page group opens the
 * page), and the count (12 sp medium `onSurfaceVariant`).
 */
@Composable
private fun LaneHeader(state: DatabaseBlockState, lane: BoardLane, laneGroup: CatalogueField?, collapsed: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val turn by animateFloatAsState(if (collapsed) -90f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    Row(
        Modifier.testTag("$BOARD_LANE_TAG-${lane.label}").padding(top = DatabaseMetrics.LaneHeaderAbove).heightIn(min = DatabaseMetrics.LaneHeaderMinHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DatabaseTooltip(if (collapsed) "Expand" else "Collapse") {
            SmallIconButton(
                DatabaseSymbols.ExpandMore,
                if (collapsed) "Expand" else "Collapse",
                onToggle,
                size = DatabaseMetrics.LaneToggle,
                iconSize = 20.dp,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.rotate(turn),
            )
        }
        val choice = lane.choiceId?.let { id -> laneGroup?.choices?.firstOrNull { it.id == id } }
        if (choice != null) {
            io.hiki.app.select.ValueChip(choice, large = true)
        } else {
            val page = lane.page
            Text(
                lane.label,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = if (lane.noValue) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (page != null) Modifier.clickable { state.host.openPage(page) } else Modifier,
            )
        }
        Text(lane.count.toString(), style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = colors.onSurfaceVariant)
    }
}

/** Test tag prefix of a lane cell's count ("database-board-lane-count-<lane>-<column>"). */
const val BOARD_LANE_COUNT_TAG = "database-board-lane-count"

/** A lane cell's shape: 4 dp corners, the last lane's bottom corners [bottomCorner] (16 dp). */
private fun laneCellShape(bottomCorner: Dp) =
    RoundedCornerShape(topStart = DatabaseMetrics.LaneCellCorner, topEnd = DatabaseMetrics.LaneCellCorner, bottomStart = bottomCorner, bottomEnd = bottomCorner)

/**
 * A lane cell's card count (user decision 2026-11-25): a 20 dp line at the cell's top, the number 12 sp medium
 * `onSurfaceVariant` (as the lane header's count), 12 dp in so it starts where the cards' content does; "0" in
 * `outline`. The same line in an expanded cell and in a collapsed lane, so the two share their x.
 */
@Composable
private fun LaneCellCount(laneLabel: String, columnLabel: String, count: Int) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .testTag("$BOARD_LANE_COUNT_TAG-$laneLabel-$columnLabel")
            .height(DatabaseMetrics.LaneCountHeight)
            .padding(start = DatabaseMetrics.CardPaddingHorizontal)
            .semantics { contentDescription = "$laneLabel · $columnLabel: $count ${if (count == 1) "card" else "cards"}" },
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            count.toString(),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = if (count == 0) colors.outline else colors.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * One lane's cell of a column: `surfaceContainerHigh`, 4 dp corners (the last lane's bottom 16 dp), 4 dp padding; its
 * count line at the top ([LaneCellCount]), then its cards as in a column (12 dp at the cell's first top and last bottom); "Drop cards here" when empty; **+ New** on
 * hover (always on touch).
 */
@Composable
private fun LaneCell(
    state: DatabaseBlockState,
    rows: List<DatabaseRow>,
    laneLabel: String,
    columnLabel: String,
    shown: List<CatalogueField>,
    large: Boolean,
    width: Dp,
    bottomCorner: Dp,
    highlighted: Boolean,
    draggingKey: String?,
    touch: Boolean,
    onBounds: (Rect) -> Unit,
    onDragStart: (DatabaseRow, androidx.compose.ui.geometry.Offset, androidx.compose.ui.geometry.Offset) -> Unit,
    onDragMove: (androidx.compose.ui.geometry.Offset) -> Unit,
    onDragEnd: () -> Unit,
    onNew: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = laneCellShape(bottomCorner)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Column(
        Modifier
            .width(width)
            .onGloballyPositioned { onBounds(it.boundsInRoot()) }
            .hoverable(hover)
            .background(colors.surfaceContainerHigh, shape)
            .then(if (highlighted) Modifier.background(colors.primary.copy(alpha = 0.10f), shape).border(2.dp, colors.primary, shape) else Modifier)
            .padding(DatabaseMetrics.BoardColumnPadding),
        verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.CardGap),
    ) {
        LaneCellCount(laneLabel, columnLabel, rows.size)
        if (rows.isEmpty()) {
            Text(
                "Drop cards here",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = colors.outline,
                modifier = Modifier.padding(vertical = DatabaseMetrics.CardPaddingVertical, horizontal = DatabaseMetrics.CardPaddingHorizontal),
            )
        }
        rows.forEachIndexed { index, row ->
            val top = if (index == 0) DatabaseMetrics.CardEndCorner else DatabaseMetrics.CardCorner
            val bottom = if (index == rows.lastIndex) DatabaseMetrics.CardEndCorner else DatabaseMetrics.CardCorner
            Card(
                state, row, shown,
                RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
                large = large,
                dragging = draggingKey == row.key,
                onDragStart = onDragStart,
                onDragMove = onDragMove,
                onDragEnd = onDragEnd,
            )
        }
        // Kept in the layout while hidden, so a cell doesn't jump when the pointer enters it.
        Box(Modifier.graphicsLayer { alpha = if (hovered || touch) 1f else 0f }) {
            PropertiesTextButton("+ New", onClick = onNew, modifier = Modifier.fillMaxWidth(), height = 36.dp)
        }
    }
}
