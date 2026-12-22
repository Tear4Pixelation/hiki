package io.hiki.app.databases

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import io.hiki.app.select.reorderContainer
import io.hiki.app.select.reorderHandle
import io.hiki.app.select.reorderable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.focusRing
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.ViewConfig
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyValue
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Test tag prefix of a board column ("database-board-column-<choice label>"). */
const val BOARD_COLUMN_TAG = "database-board-column"

/**
 * The board (ui-databases.md "Board"): one column per choice of the grouping select plus "No value" (for a required
 * select only while it has cards; the engine decides, proposal 62); dragging a card to
 * another column sets the value (one undo step, a snackbar with Undo). Pages show when they implement the grouping
 * property's type.
 */
@Composable
internal fun DatabaseBoard(state: DatabaseBlockState, view: ViewConfig, gridLimit: Dp?, fixed: Boolean, phone: Boolean) {
    val colors = MaterialTheme.colorScheme
    val result = state.result
    // The engine's board (proposed 62): its select property, one group per current choice plus "No value".
    // The engine's board (OPS 18: its columns select from the board options; a board from before 18 groups by it).
    val groupField = result.boardProperty?.let { propertyId -> state.catalogue.selects.firstOrNull { it.definition?.id == propertyId } }
        ?: (state.queryOf(view).group as? GroupKey.Field)?.field?.takeIf { view.board == null }?.let(state.catalogue::field)?.takeIf { it.kind == FieldKind.Select }
    if (result.boardNeedsSelect || groupField == null) {
        if (result.status == io.hiki.core.query.ViewStatus.Loading && !result.boardNeedsSelect && groupField != null) return
        Box(
            Modifier.fillMaxWidth().background(colors.surfaceContainerHigh, RoundedCornerShape(DatabaseMetrics.ScrollerCorner)).padding(vertical = 28.dp, horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("Choose a select property for the columns: Edit view → Columns.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        return
    }
    // ui-select.md "Board": the view's own column order, or the choices'; dragging a header reorders (BoardColumnOrder.kt).
    val columns = boardColumnsInOrder(result.groups.orEmpty(), view).map { group -> BoardColumn(group.choiceId, if (group.noValue) "No value" else group.label, group.rows) }
    val columnReorder = rememberBoardColumnReorder(state, view, groupField, columns.mapNotNull { it.choiceId })
    // No drag, and no drag affordance, without the right to make the change (see boardColumnDragAllowed).
    val dragAllowed = boardColumnDragAllowed(LocalBoardEditRights.current, view, groupField, state.hostPageId)
    val shownColumns = columnReorder.order.mapNotNull { id -> columns.firstOrNull { it.choiceId == id } } + columns.filter { it.choiceId == null || it.choiceId !in columnReorder.order }
    // Card properties: the shown properties except the columns' and the swimlanes' (ui-databases.md "Board").
    val laneRef = (state.queryOf(view).group as? GroupKey.Field)?.field?.takeIf { result.lanes.isNotEmpty() }
    val cardSize = view.board?.cardSize ?: io.hiki.core.databases.CardSize.Medium
    val shown = if (cardSize == io.hiki.core.databases.CardSize.Small) {
        emptyList()
    } else {
        view.shownColumns().mapNotNull { state.catalogue.field(it.field) }.filter { it.ref != groupField.ref && it.ref != laneRef }
    }
    val large = cardSize == io.hiki.core.databases.CardSize.Large
    val columnWidth = boardColumnWidth(cardSize, phone)
    if (result.lanes.isNotEmpty()) {
        BoardLanes(state, view, shownColumns, groupField, shown, large, columnWidth, gridLimit, fixed, phone)
        return
    }
    val columnBounds = remember { mutableStateMapOf<ChoiceId?, Rect>() }
    var drag by remember { mutableStateOf<CardDrag?>(null) }
    var boardCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val horizontal = state.horizontalScroll(state.activeSlotId)
    val target = drag?.let { current -> columnBounds.entries.firstOrNull { it.value.contains(current.pointer) }?.key to true }

    // D7.3 `planBoardMove`: a move, a refusal ("status can’t be empty") or nothing (its own column).
    fun drop(card: DatabaseRow, from: ChoiceId?, to: ChoiceId?) {
        if (from == to) return
        state.moveCard(
            card,
            to,
            onRefused = { message -> scope.launch { snackbars?.show(message, null) } },
            onSubmitted = { deferred, label -> offerUndo(state, deferred, "“${card.title.ifEmpty { "Untitled" }}”: ${groupField.name} → $label", snackbars, scope) },
        )
    }

    Box(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { boardCoordinates = it }
            .onSizeChanged { state.gridHeightPx = it.height.toFloat() },
    ) {
        Column {
        BoardOrderBar(state, view)
        Row(
            Modifier
                .fillMaxWidth()
                // Before the scroll: a header drag (reorderHandle) is followed here and isn't taken for a scroll.
                .reorderContainer(columnReorder)
                .horizontalScroll(horizontal),
            horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.BoardColumnGap),
            verticalAlignment = Alignment.Top,
        ) {
            for (column in shownColumns) key(column.choiceId) {
                // Keyed: a column's own state follows it when a header drag reorders the columns live.
                val highlighted = drag != null && target?.first == column.choiceId && columnBounds[column.choiceId]?.contains(drag!!.pointer) == true
                BoardColumnView(
                    state = state,
                    view = view,
                    column = column,
                    groupField = groupField,
                    shown = shown,
                    large = large,
                    width = columnWidth,
                    limit = gridLimit,
                    fixed = fixed,
                    highlighted = highlighted,
                    draggingKey = drag?.row?.key,
                    onBounds = { columnBounds[column.choiceId] = it },
                    onDragStart = { row, pointer, grab -> drag = CardDrag(row, column.choiceId, pointer, grab) },
                    onDragMove = { pointer -> drag = drag?.copy(pointer = pointer) },
                    onDragEnd = {
                        val current = drag
                        drag = null
                        if (current != null) {
                            val to = columnBounds.entries.firstOrNull { it.value.contains(current.pointer) }
                            if (to != null) drop(current.row, current.from, to.key)
                        }
                    },
                    choice = column.choiceId?.let { id -> groupField.choices.firstOrNull { it.id == id } },
                    modifier = column.choiceId?.takeIf { dragAllowed }?.let { id ->
                        Modifier.reorderable(columnReorder, id, handleOnly = true, liftShape = RoundedCornerShape(DatabaseMetrics.BoardColumnCorner))
                    } ?: Modifier,
                    headerModifier = column.choiceId?.takeIf { dragAllowed }?.let { id -> Modifier.reorderHandle(columnReorder, id) } ?: Modifier,
                )
            }
        }
        }
        // Overlaid on the block's bottom padding (4 dp thumb 2-6 dp below the columns): no space of its own.
        GridScrollbar(horizontal, vertical = false, bottomInset = (-BoardScrollbarBelow))
        val current = drag
        val board = boardCoordinates
        if (current != null && board != null && board.isAttached) {
            // The ghost: level 3, 12 dp corners, rotated 1.5°, 96 % opacity.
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
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            ) {
                CardContent(state, current.row, shown, large)
            }
        }
    }
}

private val BoardScrollbarBelow = DatabaseMetrics.BlockPaddingBottom - 2.dp

internal data class BoardColumn(val choiceId: ChoiceId?, val label: String, val rows: List<DatabaseRow>)

/** A card being dragged from column [from] (and lane [lane], with swimlanes). */
internal data class CardDrag(val row: DatabaseRow, val from: ChoiceId?, val pointer: Offset, val grab: Offset, val lane: Int = 0)

/** A board column's width by card size (Small 232, Medium 272, Large 336 dp); phones cap each at 240 dp. */
internal fun boardColumnWidth(size: io.hiki.core.databases.CardSize, phone: Boolean): Dp {
    val width = when (size) {
        io.hiki.core.databases.CardSize.Small -> DatabaseMetrics.BoardColumnWidthSmall
        io.hiki.core.databases.CardSize.Medium -> DatabaseMetrics.BoardColumnWidth
        io.hiki.core.databases.CardSize.Large -> DatabaseMetrics.BoardColumnWidthLarge
    }
    return if (phone) minOf(width, DatabaseMetrics.BoardColumnWidthPhone) else width
}

@Composable
private fun BoardColumnView(
    state: DatabaseBlockState,
    view: ViewConfig,
    column: BoardColumn,
    groupField: CatalogueField,
    shown: List<CatalogueField>,
    large: Boolean,
    width: Dp,
    limit: Dp?,
    fixed: Boolean,
    highlighted: Boolean,
    draggingKey: String?,
    onBounds: (Rect) -> Unit,
    onDragStart: (DatabaseRow, Offset, Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    /** The column's choice (null for "No value"): its header is the choice's chip (ui-select.md "Board"). */
    choice: io.hiki.core.model.SelectChoice? = null,
    modifier: Modifier = Modifier,
    headerModifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(DatabaseMetrics.BoardColumnCorner)
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val columnScroll = rememberScrollState()
    Column(
        modifier
            .testTag("$BOARD_COLUMN_TAG-${column.label}")
            .width(width)
            .then(
                when {
                    limit == null -> Modifier
                    fixed -> Modifier.height(limit)
                    else -> Modifier.heightIn(max = limit)
                },
            )
            .onGloballyPositioned { onBounds(it.boundsInRoot()) }
            .background(colors.surfaceContainerHigh, shape)
            .then(if (highlighted) Modifier.background(colors.primary.copy(alpha = 0.10f), shape).border(2.dp, colors.primary, shape) else Modifier)
            .padding(DatabaseMetrics.BoardColumnPadding),
    ) {
        // Header: the choice (14 sp medium) + its count; "No value" in onSurfaceVariant.
        Row(
            Modifier.fillMaxWidth().height(DatabaseMetrics.BoardHeaderHeight).then(headerModifier).padding(start = DatabaseMetrics.BoardHeaderStart, end = DatabaseMetrics.BoardHeaderEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (choice != null) {
                io.hiki.app.select.ValueChip(choice, large = true, modifier = Modifier.weight(1f, fill = false))
            } else {
                Text(
                    column.label,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = if (column.choiceId == null) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 1,
                )
            }
            Text(column.rows.size.toString(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        Column(
            // "All rows" (no limit): the column grows with its cards; a weight or a vertical scroll can't be measured
            // without a height limit (the weight collapses the cards, the scroll throws).
            if (limit == null) Modifier else Modifier.weight(1f, fill = fixed).verticalScroll(columnScroll),
            verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.CardGap),
        ) {
            if (column.rows.isEmpty()) {
                Text(
                    "Drop cards here",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = colors.outline,
                    modifier = Modifier.padding(vertical = DatabaseMetrics.CardPaddingVertical, horizontal = DatabaseMetrics.CardPaddingHorizontal),
                )
            }
            column.rows.forEachIndexed { index, row ->
                val top = if (index == 0) DatabaseMetrics.CardEndCorner else DatabaseMetrics.CardCorner
                val bottom = if (index == column.rows.lastIndex) DatabaseMetrics.CardEndCorner else DatabaseMetrics.CardCorner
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
        }
        // Per-column "+ New": a page with this column's value.
        PropertiesTextButton(
            "+ New",
            onClick = {
                // D7.3: the board's type, the column's value as a preset (`Empty` for "No value").
                val typeId = state.result.newTypes.firstOrNull() ?: groupField.typeId ?: return@PropertiesTextButton
                val property = state.result.boardProperty ?: groupField.definition?.id ?: return@PropertiesTextButton
                val value = column.choiceId?.let { PropertyValue.Select(it) } ?: PropertyValue.Empty
                scope.launch { createNew(state, typeId, mapOf(FieldRef.Property(typeId, listOf(property)) to value), snackbars) }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            height = 36.dp,
        )
    }
    @Suppress("UNUSED_VARIABLE") val unused = view
}

/** A card: `surfaceContainerHighest`, 4 dp corners (12 dp at the column's ends), 10 / 12 dp padding, hover 8 %. */
@Composable
internal fun Card(
    state: DatabaseBlockState,
    row: DatabaseRow,
    shown: List<CatalogueField>,
    shape: RoundedCornerShape,
    large: Boolean,
    dragging: Boolean,
    onDragStart: (DatabaseRow, Offset, Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val density = LocalDensity.current
    Box(
        Modifier
            .testTag("database-card-${row.key}")
            .fillMaxWidth()
            .onGloballyPositioned { coordinates = it }
            .graphicsLayer { alpha = if (dragging) 0.35f else 1f }
            .background(colors.surfaceContainerHighest, shape)
            .then(if (hovered) Modifier.background(colors.onSurface.copy(alpha = 0.08f), shape) else Modifier)
            .hoverable(interactionSource)
            .focusRing(interactionSource, shape)
            .pointerInput(row.key) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val threshold = with(density) { 6.dp.toPx() }
                    var dragStarted = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val origin = coordinates?.takeIf { it.isAttached }?.boundsInRoot()?.topLeft ?: Offset.Zero
                        val pointer = origin + change.position
                        if (!change.pressed) break
                        if (!dragStarted && (change.position - down.position).getDistance() > threshold) {
                            dragStarted = true
                            onDragStart(row, pointer, down.position)
                        }
                        if (dragStarted) {
                            change.consume()
                            onDragMove(pointer)
                        }
                    }
                    if (dragStarted) onDragEnd()
                }
            }
            .clickable(interactionSource, indication = null, role = Role.Button) { state.host.openPage(row.pageId) },
    ) {
        CardContent(state, row, shown, large)
    }
}

/** A card's title (14 / 20 sp medium, 18 dp icon, "!" when incomplete) and its fields (13 / 18 sp, 26 dp inset). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardContent(state: DatabaseBlockState, row: DatabaseRow, shown: List<CatalogueField>, large: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val iconKey = state.registry?.let { registry -> row.typeIds.firstOrNull()?.let { registry.type(it)?.icon } }
    Column(Modifier.padding(vertical = DatabaseMetrics.CardPaddingVertical, horizontal = DatabaseMetrics.CardPaddingHorizontal)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(typeIconOf(iconKey), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(DatabaseMetrics.CardIcon))
            Text(
                row.title.ifEmpty { "Untitled" },
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = if (row.title.isEmpty()) colors.outline else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (!row.complete) IncompleteBadge(row.missing)
        }
        val fields = shown.mapNotNull { field -> cardFieldText(state, row, field)?.let { field to it } }
        if (fields.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            // Large cards: one property per line (ui-databases.md "Card size").
            FlowRow(
                Modifier.padding(start = DatabaseMetrics.CardPropertiesInset),
                horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.CardPropertiesColumnGap),
                verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.CardPropertiesRowGap),
                maxItemsInEachRow = if (large) 1 else Int.MAX_VALUE,
            ) {
                val style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
                for ((field, text) in fields) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(field.name, style = style, color = colors.onSurfaceVariant)
                        // ui-select.md "Board": a select's values as 24 dp chips.
                        val chosen = row.cells[field.ref].orEmpty().mapNotNull { item ->
                            (item.value as? PropertyValue.Select)?.choiceId?.let { id -> field.choices.firstOrNull { it.id == id } }
                        }
                        if (chosen.isNotEmpty()) {
                            for (choice in chosen) io.hiki.app.select.ValueChip(choice)
                        } else {
                            Text(text.first, style = style, color = if (text.second) colors.error else colors.onSurface)
                        }
                    }
                }
            }
        }
        // A card kept after an edit that no longer matches (D7.2): the chip under the fields.
        if (!row.matches) MismatchChip(state, row, Modifier.padding(start = DatabaseMetrics.CardPropertiesInset, top = 6.dp))
    }
}

/** A field's text on a card and whether it is missing; null for an empty value (left out, proposed 14). */
private fun cardFieldText(state: DatabaseBlockState, row: DatabaseRow, field: CatalogueField): Pair<String, Boolean>? {
    if (field.ref == FieldRef.Tags) return row.tags.takeIf { it.isNotEmpty() }?.joinToString(" ") { "#$it" }?.let { it to false }
    val items = row.cells[field.ref] ?: return null
    if (field.computed) {
        // D5: the value, or "Formula error" (shown in `error`, like Missing).
        val texts = items.map { item ->
            when (val cell = item.cell?.state) {
                is io.hiki.core.query.CellState.Error -> null
                is io.hiki.core.query.CellState.Computed -> io.hiki.app.properties.computedValueText(cell.value)
                else -> "–"
            }
        }
        if (texts.isEmpty()) return null
        return texts.joinToString(" · ") { it ?: io.hiki.app.properties.FORMULA_ERROR } to texts.all { it == null }
    }
    val texts = items.mapNotNull { item ->
        val value = item.value
        when {
            item.missing || (value == null && !field.mayBeEmpty) -> "Missing"
            value == null || value == PropertyValue.Empty -> null
            value == PropertyValue.ListValue -> item.listTexts.joinToString(", ").ifEmpty { null }
            else -> displayValue(value, field.definition?.valueType)
        }?.let { text -> if (item.label != null && item.label != "page") "${item.label}.${field.name} $text" else text }
    }
    if (texts.isEmpty()) return null
    return texts.joinToString(" · ") to (texts.all { it == "Missing" })
}

/** Shows [message] with Undo; Undo undoes the operation only while it is the page's newest step. */
internal fun offerUndo(
    state: DatabaseBlockState,
    deferred: kotlinx.coroutines.Deferred<io.hiki.storage.SubmitResult>,
    message: String,
    snackbars: io.hiki.app.ui.snackbar.HikiSnackbars?,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    scope.launch {
        val result = deferred.await() as? io.hiki.storage.SubmitResult.Committed ?: return@launch
        if (snackbars?.show(message, "Undo") == true) {
            snackbars.runHistoryStep { state.host.undoIfNewest(result.operation.operationId) }
        }
    }
}
