package io.hiki.app.databases

import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertiesTextButton
import io.hiki.app.properties.SmallIconButton
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.SortKey
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.model.PropertyValue
import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.ComputedResult
import io.hiki.core.databases.FooterResult
import io.hiki.core.databases.FooterValue
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.presetsFor
import io.hiki.core.lang.LangValue
import io.hiki.core.query.ViewStatus
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Test tags. */
const val DATABASE_TABLE_TAG = "database-table"
const val DATABASE_HEADER_TAG = "database-header"
const val DATABASE_FOOTER_TAG = "database-footer"
const val DATABASE_RESIZE_HANDLE_TAG = "database-resize-handle"

/** A shown column: Title first, then the view's columns that the catalogue knows. */
internal data class TableColumn(val field: CatalogueField, val width: Dp)

/**
 * The table (ui-databases.md "Table"): a segmented list laid out as a grid. The header row is the grid's first segment
 * on the higher container; the footer its last. The rows scroll inside the block ([gridLimit]; header and footer stay
 * put); everything scrolls horizontally together, with the Title column sticky at the start.
 */
@Composable
internal fun DatabaseTable(state: DatabaseBlockState, view: ViewConfig, gridLimit: Dp?, fixed: Boolean) {
    val catalogue = state.catalogue
    val columns = buildList {
        add(TableColumn(Catalogue.TitleField, view.titleWidth.dp))
        for (column in view.shownColumns()) catalogue.field(column.field)?.let { add(TableColumn(it, column.width.dp)) }
    }
    val horizontal = state.horizontalScroll(state.activeSlotId)
    val vertical = rememberScrollState()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().testTag(DATABASE_TABLE_TAG)) {
        val viewport = maxWidth
        val sum = columns.fold(0.dp) { total, column -> total + column.width }
        val trailing = maxOf(viewport - sum, 48.dp)
        val total = sum + trailing
        val scrolled = horizontal.value > 0
        Box(Modifier.clip(RoundedCornerShape(DatabaseMetrics.ScrollerCorner))) {
            Column(
                Modifier
                    .then(
                        when {
                            gridLimit == null -> Modifier
                            fixed -> Modifier.height(gridLimit)
                            else -> Modifier.heightIn(max = gridLimit)
                        },
                    )
                    .onSizeChanged { state.gridHeightPx = it.height.toFloat() }
                    .horizontalScroll(horizontal)
                    .width(total),
            ) {
                HeaderRow(state, view, columns, trailing, horizontal.value, scrolled)
                Box(
                    Modifier
                        .weight(1f, fill = fixed)
                        .verticalScroll(vertical),
                ) {
                    TableBody(state, view, columns, trailing, viewport, horizontal.value, scrolled)
                }
                if (view.footer) {
                    Spacer(Modifier.height(DatabaseMetrics.SegmentGap))
                    FooterRow(state, view, columns, trailing, rows = state.result.rows, footer = state.result.footer, groupKey = null, last = true, offset = horizontal.value, scrolled = scrolled)
                }
            }
            GridScrollbar(vertical, vertical = true, startInset = DatabaseMetrics.HeaderMinHeight + 8.dp)
            GridScrollbar(horizontal, vertical = false)
        }
    }
    @Suppress("UNUSED_VARIABLE") val unused = density
}

// region Header row

/** The header row: min 40 dp, sticky, `surfaceContainerHighest`, 16 dp top / 4 dp bottom corners. */
@Composable
private fun HeaderRow(state: DatabaseBlockState, view: ViewConfig, columns: List<TableColumn>, trailing: Dp, offset: Int, scrolled: Boolean) {
    val colors = MaterialTheme.colorScheme
    val headerColor = colors.surfaceContainerHighest
    val headerShape = RoundedCornerShape(topStart = DatabaseMetrics.HeaderTopCorner, topEnd = DatabaseMetrics.HeaderTopCorner, bottomStart = DatabaseMetrics.SegmentInnerCorner, bottomEnd = DatabaseMetrics.SegmentInnerCorner)
    val headerHover = remember { MutableInteractionSource() }
    val headerHovered by headerHover.collectIsHoveredAsState()
    var reorder by remember { mutableStateOf<ColumnDrag?>(null) }
    val density = LocalDensity.current
    Box(Modifier.testTag(DATABASE_HEADER_TAG).hoverable(headerHover)) {
        Row(
            Modifier
                .heightIn(min = DatabaseMetrics.HeaderMinHeight)
                .height(IntrinsicSize.Min)
                .background(headerColor, headerShape),
        ) {
            columns.forEachIndexed { index, column ->
                val isTitle = index == 0
                Box(
                    Modifier
                        .width(column.width)
                        .fillMaxHeight()
                        .then(if (isTitle) Modifier.sticky(offset, headerColor, RoundedCornerShape(topStart = DatabaseMetrics.HeaderTopCorner, bottomStart = DatabaseMetrics.SegmentInnerCorner), scrolled) else Modifier)
                        .graphicsLayer { alpha = if (reorder?.from == index && reorder?.moved == true) 0.35f else 1f },
                ) {
                    HeaderCell(
                        state = state,
                        view = view,
                        column = column,
                        onDragStart = if (isTitle) null else { { reorder = ColumnDrag(index, 0f, false) } },
                        onDrag = { delta ->
                            val current = reorder ?: return@HeaderCell
                            reorder = current.copy(dx = current.dx + delta, moved = true)
                        },
                        onDragEnd = {
                            val drag = reorder
                            reorder = null
                            if (drag != null && drag.moved) {
                                val target = dropIndex(columns, drag, density.density)
                                moveColumn(state, drag.from, target)
                            }
                        },
                    )
                    // Resize: a 12 dp handle centred on the cell's end edge.
                    ResizeHandle(
                        width = column.width,
                        headerHovered = headerHovered,
                        modifier = Modifier.align(Alignment.CenterEnd).offset(x = DatabaseMetrics.ResizeHandle / 2).zIndex(3f),
                        // The drag edits a draft; releasing writes the width once (one undo step).
                        onStart = { state.beginDraft() },
                        onEnd = { state.endLiveEdit("Resize column ${column.field.name}") },
                        onResize = { widthDp ->
                            resizeColumn(state, column.field.ref, widthDp.clampTo(DatabaseDefaults.MinWidth..DatabaseDefaults.MaxWidth))
                        },
                    )
                }
            }
            // The trailing cell: "Properties shown" (+ Add property while only Title shows).
            Box(Modifier.width(trailing).fillMaxHeight().padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                if (view.shownColumns().isEmpty()) {
                    PropertiesTextButton("+ Add property", onClick = { state.openSettings(SettingsSection.Properties) }, height = 32.dp)
                } else {
                    DatabaseTooltip("Properties shown") {
                        SmallIconButton(DatabaseSymbols.Add, "Properties shown", { state.openSettings(SettingsSection.Properties) }, size = DatabaseMetrics.TrailingButton, iconSize = 20.dp, tint = colors.onSurfaceVariant)
                    }
                }
            }
        }
        val drag = reorder
        if (drag != null && drag.moved) {
            // The drop line (3 dp `primary`, 4 dp inset) between columns, and the ghost of the dragged cell.
            val target = dropIndex(columns, drag, density.density)
            val lineX = columns.take(target).fold(0.dp) { total, column -> total + column.width }
            Box(
                Modifier
                    .offset(x = lineX - DatabaseMetrics.DropLine / 2)
                    .padding(vertical = DatabaseMetrics.DropLineInset)
                    .width(DatabaseMetrics.DropLine)
                    .height(DatabaseMetrics.HeaderMinHeight - DatabaseMetrics.DropLineInset * 2)
                    .background(colors.primary, RoundedCornerShape(2.dp)),
            )
            val start = columns.take(drag.from).fold(0.dp) { total, column -> total + column.width }
            Box(
                Modifier
                    .offset { IntOffset((start.toPx() + drag.dx).roundToInt(), 0) }
                    .width(columns[drag.from].width)
                    .height(DatabaseMetrics.HeaderMinHeight)
                    .graphicsLayer { alpha = 0.95f; shadowElevation = 6.dp.toPx(); shape = RoundedCornerShape(DatabaseMetrics.HeaderCellCorner); clip = true }
                    .background(headerColor),
            ) {
                HeaderCellContent(state, columns[drag.from].field, view, hovered = false)
            }
        }
    }
}

private data class ColumnDrag(val from: Int, val dx: Float, val moved: Boolean)

/** Where the dragged column would land (never before Title). */
private fun dropIndex(columns: List<TableColumn>, drag: ColumnDrag, density: Float): Int {
    val start = columns.take(drag.from).sumOf { it.width.value.toDouble() }.toFloat() * density
    val centre = start + drag.dx + columns[drag.from].width.value * density / 2f
    var x = 0f
    var target = columns.size
    for ((index, column) in columns.withIndex()) {
        val width = column.width.value * density
        if (centre < x + width / 2f) {
            target = index
            break
        }
        x += width
    }
    return target.coerceAtLeast(1)
}

private fun moveColumn(state: DatabaseBlockState, from: Int, target: Int) {
    // Indexes count Title (0); the view's columns start at 1. One position is written (D1 per-field last writer wins).
    val name = state.activeView.shownColumns().getOrNull(from - 1)?.field?.let(state.catalogue::field)?.name ?: "column"
    state.updateView(label = "Move column $name") { view ->
        val moving = view.shownColumns().getOrNull(from - 1) ?: return@updateView view
        view.withColumnMoved(moving.field, if (target > from) target - 2 else target - 1)
    }
}

private fun resizeColumn(state: DatabaseBlockState, field: FieldRef, widthDp: Int) {
    state.updateView { view -> view.withColumnWidth(field, widthDp) }
}

@Composable
private fun HeaderCell(
    state: DatabaseBlockState,
    view: ViewConfig,
    column: TableColumn,
    onDragStart: (() -> Unit)?,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(DatabaseMetrics.HeaderCellCorner)
    val field = column.field
    val density = LocalDensity.current
    Box(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button) { state.overlay = DatabaseOverlay.HeaderMenu(field.ref) }
            .then(
                if (onDragStart == null) {
                    Modifier
                } else {
                    Modifier.pointerInput(field.ref) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val threshold = DatabaseMetrics.ReorderThreshold.toPx()
                            var dragging = false
                            var last = down.position.x
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                if (!dragging && kotlin.math.abs(change.position.x - down.position.x) > threshold) {
                                    dragging = true
                                    onDragStart()
                                    onDrag(change.position.x - down.position.x)
                                    last = change.position.x
                                } else if (dragging) {
                                    onDrag(change.position.x - last)
                                    last = change.position.x
                                }
                                if (dragging) change.consume()
                            }
                            if (dragging) onDragEnd()
                        }
                    }
                },
            ),
    ) {
        HeaderCellContent(state, field, view, hovered)
        HeaderMenu(state, view, field)
    }
    @Suppress("UNUSED_VARIABLE") val unused = density
}

/** A header cell's content: 18 dp kind icon, the name (ellipsized), a type label when ambiguous, `fx`, the sort arrow. */
@Composable
private fun HeaderCellContent(state: DatabaseBlockState, field: CatalogueField, view: ViewConfig, hovered: Boolean) {
    val colors = MaterialTheme.colorScheme
    val sort = state.queryOf(view).sorts.firstOrNull { it.field == field.ref }
    val numeric = field.kind == FieldKind.Number
    Row(
        Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = DatabaseMetrics.CellPaddingHorizontal, vertical = DatabaseMetrics.CellPaddingVertical),
        horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.HeaderGap, if (numeric) Alignment.End else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(fieldIcon(field), null, tint = colors.onSurface, modifier = Modifier.size(DatabaseMetrics.HeaderIcon))
        Text(
            if (field.ref == FieldRef.Title) "Title" else field.name,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = DatabaseMetrics.HeaderFontSize, letterSpacing = DatabaseMetrics.HeaderTracking, fontWeight = FontWeight.Medium),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (field.ambiguous && field.typeName != null) TypeLabel(field.typeName, container = colors.surfaceContainerHigh)
        if (field.computed) FxMarker()
        if (sort != null) Icon(if (sort.descending) DatabaseSymbols.ArrowDownward else DatabaseSymbols.ArrowUpward, if (sort.descending) "sorted descending" else "sorted ascending", tint = colors.primary, modifier = Modifier.size(DatabaseMetrics.SortIcon))
    }
    @Suppress("UNUSED_VARIABLE") val unused = hovered
}

/**
 * The 12 dp resize handle: a 4 dp `outline` pill, 35 % while the header row is hovered, 100 % on its own hover or drag.
 * [onResize] gets the column's new width in dp (unclamped): the [width] at the press plus the pointer's travel since.
 */
@Composable
private fun ResizeHandle(
    width: Dp,
    headerHovered: Boolean,
    modifier: Modifier,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onResize: (Int) -> Unit,
) {
    // The gesture below runs for the handle's lifetime (`pointerInput(Unit)` keeps its first block), so it reads the
    // width and the callbacks of the latest composition, not the ones it started with.
    val currentWidth by rememberUpdatedState(width)
    val currentOnStart by rememberUpdatedState(onStart)
    val currentOnEnd by rememberUpdatedState(onEnd)
    val currentOnResize by rememberUpdatedState(onResize)
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val alpha = when {
        hovered || dragging -> 1f
        headerHovered -> 0.35f
        else -> 0f
    }
    val outline = MaterialTheme.colorScheme.outline
    Box(
        modifier
            .width(DatabaseMetrics.ResizeHandle)
            .fillMaxHeight()
            .hoverable(interactionSource)
            .pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Crosshair)
            .testTag(DATABASE_RESIZE_HANDLE_TAG)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    dragging = true
                    currentOnStart()
                    val startWidth = currentWidth.toPx()
                    // The pointer's travel since the press. The handle sits on the column's end edge and moves with
                    // the width it sets, so positions taken across frames are in different coordinates; a change's
                    // `position - previousPosition` are both in the current ones, i.e. the travel on screen.
                    var travel = 0f
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                            val step = change.position.x - change.previousPosition.x
                            if (step == 0f) continue
                            travel += step
                            currentOnResize(((startWidth + travel) / density).roundToInt())
                        }
                    } finally {
                        dragging = false
                        currentOnEnd()
                    }
                }
            }
            .padding(vertical = DatabaseMetrics.ResizePillInset),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(DatabaseMetrics.ResizePill).fillMaxHeight().graphicsLayer { this.alpha = alpha }.background(outline, RoundedCornerShape(2.dp)))
    }
}


/** The header menu (ui-databases.md "Header menu"). Each action is one step. */
@Composable
private fun HeaderMenu(state: DatabaseBlockState, view: ViewConfig, field: CatalogueField) {
    val open = state.overlay == DatabaseOverlay.HeaderMenu(field.ref)
    AnchoredMenu(expanded = open, onDismiss = { state.overlay = null }) {
        if (field.computed) {
            group { item("Show formula", onClick = { state.overlay = DatabaseOverlay.Formula(field.ref, null) }, leadingIcon = menuIcon(DatabaseSymbols.Function), trailingText = "read-only") }
        }
        group {
            for (descending in listOf(false, true)) {
                item(
                    if (descending) "Sort descending" else "Sort ascending",
                    onClick = {
                        state.overlay = null
                        state.updateQuery { it.copy(sorts = listOf(SortKey(field.ref, descending)) + it.sorts.filter { sort -> sort.field != field.ref }) }
                    },
                    leadingIcon = menuIcon(if (descending) DatabaseSymbols.ArrowDownward else DatabaseSymbols.ArrowUpward),
                )
            }
            if (!state.queryOf(view).isTextOnly && field.holderName == null) {
                item("Filter by this…", onClick = {
                    val index = state.shownConditions().size
                    state.beginDraft()
                    state.addCondition(newCondition(field, state))
                    state.overlay = DatabaseOverlay.FilterPopover(index, field.ref)
                }, leadingIcon = menuIcon(DatabaseSymbols.FilterList))
            }
        }
        if (view.kind == ViewKind.Table) {
            group(label = "Footer") {
                val current = view.footerCell(field.ref)
                for (preset in FooterPreset.forKind(field.kind)) {
                    item(preset.menuLabel, onClick = {
                        state.overlay = null
                        state.updateView { it.withFooterCell(field.ref, footerCellOf(preset)) }
                    }, selected = current !is FooterCell.Custom && FooterPreset.of(current) == preset && view.footer)
                }
            }
        }
        if (field.ref != FieldRef.Title) {
            group {
                item("Hide property", onClick = {
                    state.overlay = null
                    state.updateView { it.withoutColumns(listOf(field.ref)) }
                }, leadingIcon = menuIcon(DatabaseSymbols.VisibilityOff))
            }
        }
    }
    val popover = state.overlay as? DatabaseOverlay.FilterPopover
    if (popover != null && popover.underHeader == field.ref) FilterPopover(state, popover.index)
    val formula = state.overlay as? DatabaseOverlay.Formula
    if (formula != null && formula.field == field.ref && formula.pageId == null) FormulaPopover(state, field, null)
}

// endregion

// region Body

/**
 * The rows, as one segment (or one per group): 2 dp gaps; the first row's top corners 4 dp under the header row, the
 * last row's bottom corners 16 dp (4 dp where the footer follows).
 */
@Composable
private fun TableBody(state: DatabaseBlockState, view: ViewConfig, columns: List<TableColumn>, trailing: Dp, viewport: Dp, offset: Int, scrolled: Boolean) {
    val result = state.result
    val rows = result.rows
    val colors = MaterialTheme.colorScheme
    if (rows.isEmpty()) {
        Box(
            Modifier
                .padding(top = DatabaseMetrics.SegmentGap)
                .width(viewport)
                .graphicsLayer { translationX = offset.toFloat() }
                .background(colors.surfaceContainerHigh, RoundedCornerShape(DatabaseMetrics.SegmentEndCorner))
                .padding(vertical = DatabaseMetrics.EmptyPaddingVertical, horizontal = DatabaseMetrics.EmptyPaddingHorizontal),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                emptyText(state, view, result),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
        return
    }
    val groups = result.groups
    Column {
        if (groups == null) {
            Spacer(Modifier.height(DatabaseMetrics.SegmentGap))
            RowsSegment(state, view, columns, trailing, rows, topCorner = DatabaseMetrics.SegmentInnerCorner, bottomCorner = if (view.footer) DatabaseMetrics.SegmentInnerCorner else DatabaseMetrics.SegmentEndCorner, offset = offset, scrolled = scrolled)
        } else {
            groups.forEachIndexed { index, group ->
                val first = index == 0
                val last = index == groups.lastIndex
                Spacer(Modifier.height(if (first) DatabaseMetrics.SegmentGap else DatabaseMetrics.GroupGap))
                GroupHeader(state, view, group, viewport, topCorner = if (first) DatabaseMetrics.SegmentInnerCorner else DatabaseMetrics.SegmentEndCorner, offset = offset)
                val groupFooter = view.footer && view.groupFooter
                val joinsFooter = last && view.footer
                Spacer(Modifier.height(DatabaseMetrics.SegmentGap))
                RowsSegment(
                    state, view, columns, trailing, group.rows,
                    topCorner = DatabaseMetrics.SegmentInnerCorner,
                    bottomCorner = if (groupFooter || joinsFooter) DatabaseMetrics.SegmentInnerCorner else DatabaseMetrics.SegmentEndCorner,
                    offset = offset,
                    scrolled = scrolled,
                )
                if (groupFooter) {
                    Spacer(Modifier.height(DatabaseMetrics.SegmentGap))
                    FooterRow(state, view, columns, trailing, rows = group.rows, footer = group.footer, groupKey = group.key, last = !joinsFooter, offset = offset, scrolled = scrolled)
                }
            }
        }
    }
}

/** The empty body's text: no source yet, the query's error, or nothing matches. */
private fun emptyText(state: DatabaseBlockState, view: ViewConfig, result: DatabaseResult): String = when (val status = result.status) {
    ViewStatus.NoSource -> "Choose the source types in the settings."
    is ViewStatus.QueryError -> "This view’s query has an error: ${status.diagnostic.message}"
    is ViewStatus.Failed -> "This view’s query has an error: ${status.message}"
    ViewStatus.Loading -> if (state.queryOf(view).sources.isEmpty()) "Choose the source types in the settings." else ""
    ViewStatus.Ready -> "No pages match this view."
}

/** The icon of a group's header: "No value" `block`, a page group its type's icon, else the grouping field's kind. */
private fun groupIcon(state: DatabaseBlockState, view: ViewConfig, group: RowGroup): androidx.compose.ui.graphics.vector.ImageVector = when {
    group.noValue -> DatabaseSymbols.Block
    group.page != null -> typeIconOf(group.iconKey)
    else -> when (val key = state.queryOf(view).group) {
        GroupKey.Tags -> fieldIcon(FieldKind.Tags)
        is GroupKey.Field -> fieldIcon(state.catalogue.field(key.field)?.kind ?: if (key.field == FieldRef.Tags) FieldKind.Tags else FieldKind.Other)
        else -> fieldIcon(FieldKind.Other)
    }
}

/**
 * A group's header segment (D6.3 groups): min 48 dp, `surfaceContainerHighest`, content sticky at the start (icon ·
 * name · count); a page group's name is a button opening the page.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupHeader(state: DatabaseBlockState, view: ViewConfig, group: RowGroup, viewport: Dp, topCorner: Dp, offset: Int) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomStart = DatabaseMetrics.SegmentInnerCorner, bottomEnd = DatabaseMetrics.SegmentInnerCorner)
    Box(Modifier.fillMaxWidth().heightIn(min = DatabaseMetrics.GroupHeaderMinHeight).background(colors.surfaceContainerHighest, shape), contentAlignment = Alignment.CenterStart) {
        FlowRow(
            Modifier
                .width(viewport)
                .graphicsLayer { translationX = offset.toFloat() }
                .padding(start = DatabaseMetrics.GroupHeaderPaddingStart, end = DatabaseMetrics.GroupHeaderPaddingEnd, top = DatabaseMetrics.GroupHeaderPaddingTop, bottom = DatabaseMetrics.GroupHeaderPaddingBottom),
            horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.GroupHeaderGap),
            verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.GroupHeaderRowGap),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(groupIcon(state, view, group), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(DatabaseMetrics.GroupIcon))
            val nameStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
            val page = group.page
            if (page != null) {
                val nameShape = RoundedCornerShape(8.dp)
                val nameSource = remember { MutableInteractionSource() }
                Text(
                    group.label,
                    style = nameStyle,
                    color = colors.onSurface,
                    modifier = Modifier
                        .hoverLayer(nameSource, nameShape)
                        .focusRing(nameSource, nameShape)
                        .clickable(nameSource, indication = null, role = Role.Button) { state.host.openPage(page) }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            } else {
                Text(group.label, style = nameStyle, color = colors.onSurface)
            }
            Text(group.rows.size.toString(), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium), color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun RowsSegment(
    state: DatabaseBlockState,
    view: ViewConfig,
    columns: List<TableColumn>,
    trailing: Dp,
    rows: List<DatabaseRow>,
    topCorner: Dp,
    bottomCorner: Dp,
    offset: Int,
    scrolled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.SegmentGap)) {
        rows.forEachIndexed { index, row ->
            val top = if (index == 0) topCorner else DatabaseMetrics.RowCorner
            val bottom = if (index == rows.lastIndex) bottomCorner else DatabaseMetrics.RowCorner
            if (view.rowMode == RowMode.PerInstance && row.instances.isNotEmpty()) {
                PageWithInstances(state, view, columns, trailing, row, top, bottom, offset, scrolled)
            } else {
                TableRow(state, columns, trailing, row, top, bottom, offset, scrolled)
            }
        }
    }
}

/**
 * One row (min 44 dp, `surfaceContainerHigh`, 4 dp corners; hover `onSurface` 6 % over the row colour). The Title
 * cell is sticky and takes the row's surface and start corners.
 */
@Composable
private fun TableRow(
    state: DatabaseBlockState,
    columns: List<TableColumn>,
    trailing: Dp,
    row: DatabaseRow,
    top: Dp,
    bottom: Dp,
    offset: Int,
    scrolled: Boolean,
    instance: Boolean = false,
    rowColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    minHeight: Dp = DatabaseMetrics.RowMinHeight,
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val surface = if (hovered) colors.onSurface.copy(alpha = 0.06f).compositeOver(rowColor) else rowColor
    val shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
    val flashAlpha = rememberFlash(state, row.key)
    Row(
        Modifier
            .testTag("database-row-${row.key}")
            .heightIn(min = minHeight)
            .height(IntrinsicSize.Min)
            .background(surface, shape)
            .hoverable(interactionSource)
            .drawWithContent {
                drawContent()
                if (flashAlpha > 0f) {
                    val stroke = DatabaseMetrics.FlashRing.toPx()
                    drawRoundRectOutline(colors.primary.copy(alpha = flashAlpha), stroke, shape)
                }
            },
    ) {
        columns.forEachIndexed { index, column ->
            if (index == 0) {
                TitleCell(state, row, column.width, surface, RoundedCornerShape(topStart = top, bottomStart = bottom), offset, scrolled, hovered, instance)
            } else {
                Box(
                    Modifier.width(column.width).fillMaxHeight().padding(horizontal = 4.dp, vertical = DatabaseMetrics.CellPaddingVertical),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    when (column.field.ref) {
                        FieldRef.Tags -> TagsCell(state, row)
                        else -> ValueCell(state, row, column.field)
                    }
                }
            }
        }
        Spacer(Modifier.width(trailing))
    }
    LaunchedEffect(state.editTitleOf, row.pageId) {
        if (!instance && state.editTitleOf == row.pageId) state.cellEditor = CellEditor(row.key, FieldRef.Title, 0)
    }
}

/** A 2 dp `primary` inset ring fading over 1.4 s after an edit or + New. */
@Composable
private fun rememberFlash(state: DatabaseBlockState, key: String): Float {
    val start = state.flashes[key] ?: return 0f
    val alpha = remember(start) { Animatable(1f) }
    LaunchedEffect(start) {
        alpha.animateTo(0f, tween(DatabaseMetrics.FlashMillis, easing = LinearEasing))
        if (state.flashes[key] == start) state.flashes.remove(key)
    }
    return alpha.value
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRoundRectOutline(color: Color, stroke: Float, shape: Shape) {
    val outline = shape.createOutline(Size(size.width - stroke, size.height - stroke), layoutDirection, this)
    translate(stroke / 2f, stroke / 2f) { drawOutline(outline, color, style = Stroke(stroke)) }
}

private inline fun androidx.compose.ui.graphics.drawscope.DrawScope.translate(left: Float, top: Float, block: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit) =
    drawContext.transform.let { transform ->
        transform.translate(left, top)
        block()
        transform.translate(-left, -top)
    }

/**
 * The sticky Title cell: 8 dp start padding, 8 dp gaps, the page's type icon (20 dp), the title button, the "!" badge
 * when incomplete, and the open-page button on hover or focus.
 */
@Composable
private fun TitleCell(
    state: DatabaseBlockState,
    row: DatabaseRow,
    width: Dp,
    surface: Color,
    shape: Shape,
    offset: Int,
    scrolled: Boolean,
    rowHovered: Boolean,
    instance: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val iconKey = state.registry?.let { registry -> (row.instanceTypeId ?: row.typeIds.firstOrNull())?.let { registry.type(it)?.icon } }
    Row(
        Modifier
            .width(width)
            .fillMaxHeight()
            .sticky(offset, surface, shape, scrolled)
            .padding(start = if (instance) DatabaseMetrics.InstanceTitleStart else DatabaseMetrics.TitleStartPadding, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.TitleGap),
    ) {
        if (instance) {
            Icon(DatabaseSymbols.SubdirectoryArrowRight, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(DatabaseMetrics.InstanceIcon))
            Text(row.instanceName.orEmpty(), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, maxLines = 1)
            val typeName = row.instanceTypeId?.let { state.registry?.type(it)?.name }
            if (typeName != null) TypeLabel(typeName)
            Spacer(Modifier.weight(1f))
        } else {
            Icon(typeIconOf(iconKey), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(DatabaseMetrics.TitleIcon))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DatabaseMetrics.TitleGap)) {
                    TitleValue(state, row, Modifier.weight(1f, fill = false))
                    if (!row.complete) IncompleteBadge(row.missing)
                }
                // A row kept visible after an edit that no longer matches (D7.2), until the view is left.
                if (!row.matches) MismatchChip(state, row, Modifier.padding(start = DatabaseMetrics.ValuePadding, bottom = 4.dp))
            }
            val openSource = remember { MutableInteractionSource() }
            val openFocused by openSource.collectIsHoveredAsState()
            Box(Modifier.graphicsLayer { alpha = if (rowHovered || openFocused) 1f else 0f }) {
                DatabaseTooltip("Open page") {
                    SmallIconButton(DatabaseSymbols.OpenInFull, "Open page", { state.host.openPage(row.pageId) }, size = DatabaseMetrics.TrailingButton, iconSize = 20.dp, tint = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * "One row per instance" (*default: "Nested in the page"*): the page's row, then its instance rows inside the page's
 * segment (`surfaceContainerHighest`, min 40 dp, 2 dp apart, 4 dp inset, the last one 12 dp at the bottom).
 */
@Composable
private fun PageWithInstances(
    state: DatabaseBlockState,
    view: ViewConfig,
    columns: List<TableColumn>,
    trailing: Dp,
    row: DatabaseRow,
    top: Dp,
    bottom: Dp,
    offset: Int,
    scrolled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
    Column(Modifier.background(colors.surfaceContainerHigh, shape).padding(bottom = DatabaseMetrics.InstanceInset)) {
        TableRow(state, columns, trailing, row, top, DatabaseMetrics.RowCorner, offset, scrolled)
        Column(Modifier.padding(horizontal = DatabaseMetrics.InstanceInset), verticalArrangement = Arrangement.spacedBy(DatabaseMetrics.SegmentGap)) {
            row.instances.forEachIndexed { index, instanceRow ->
                val instanceBottom = if (index == row.instances.lastIndex) DatabaseMetrics.InstanceLastCorner else DatabaseMetrics.RowCorner
                TableRow(
                    state,
                    columns.mapIndexed { columnIndex, column -> if (columnIndex == 0) column.copy(width = column.width - DatabaseMetrics.InstanceInset) else column },
                    trailing - DatabaseMetrics.InstanceInset,
                    instanceRow,
                    DatabaseMetrics.RowCorner,
                    instanceBottom,
                    offset,
                    scrolled,
                    instance = true,
                    rowColor = colors.surfaceContainerHighest,
                    minHeight = DatabaseMetrics.InstanceRowMinHeight,
                )
            }
        }
    }
    @Suppress("UNUSED_VARIABLE") val unused = view
}

/**
 * Keeps a cell at the scroller's start while the grid scrolls horizontally ([offset] px), on [surface] with [shape],
 * and casts the 6 dp shadow on its end edge once scrolled.
 */
internal fun Modifier.sticky(offset: Int, surface: Color, shape: Shape, scrolled: Boolean): Modifier = this
    .zIndex(2f)
    .graphicsLayer { translationX = offset.toFloat() }
    .drawWithContent {
        if (scrolled) {
            val shadow = DatabaseMetrics.StickyShadow.toPx()
            drawRect(
                Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.35f * 0.5f), Color.Transparent), startX = size.width, endX = size.width + shadow),
                topLeft = Offset(size.width, 0f),
                size = Size(shadow, size.height),
            )
        }
        drawContent()
    }
    .background(surface, shape)

// endregion

// region Footer

/**
 * The footer (ui-databases.md "Footer"): the grid's last segment on the higher container (min 40 dp, 4 dp corners,
 * 16 dp at the bottom when [last]); a group's footer is `onSurface` 3 % over it.
 */
@Composable
internal fun FooterRow(
    state: DatabaseBlockState,
    view: ViewConfig,
    columns: List<TableColumn>,
    trailing: Dp,
    rows: List<DatabaseRow>,
    footer: FooterResult?,
    groupKey: String?,
    last: Boolean,
    offset: Int,
    scrolled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val base = colors.surfaceContainerHighest
    val color = if (groupKey != null) colors.onSurface.copy(alpha = 0.03f).compositeOver(base) else base
    val bottom = if (last) DatabaseMetrics.SegmentEndCorner else DatabaseMetrics.SegmentInnerCorner
    val shape = RoundedCornerShape(topStart = DatabaseMetrics.SegmentInnerCorner, topEnd = DatabaseMetrics.SegmentInnerCorner, bottomStart = bottom, bottomEnd = bottom)
    Row(
        Modifier
            .testTag(if (groupKey == null) DATABASE_FOOTER_TAG else "$DATABASE_FOOTER_TAG-$groupKey")
            .heightIn(min = DatabaseMetrics.FooterMinHeight)
            .height(IntrinsicSize.Min)
            .background(color, shape),
    ) {
        columns.forEachIndexed { index, column ->
            Box(
                Modifier
                    .width(column.width)
                    .fillMaxHeight()
                    .then(if (index == 0) Modifier.sticky(offset, color, RoundedCornerShape(bottomStart = bottom, topStart = DatabaseMetrics.SegmentInnerCorner), scrolled) else Modifier),
            ) {
                FooterCellView(state, view, column.field, rows, footer?.cells?.get(column.field.ref.fieldKey), groupKey)
            }
        }
        Spacer(Modifier.width(trailing))
    }
}

/** Test tag of a footer cell's value ("database-footer-value-<field key>", "…-<group key>" in a group footer). */
const val FOOTER_VALUE_TAG = "database-footer-value"

/** A footer cell: the engine's [value] (D6), "Calculate" on hover when none, its menu and the Custom… popover. */
@Composable
private fun FooterCellView(state: DatabaseBlockState, view: ViewConfig, field: CatalogueField, rows: List<DatabaseRow>, value: FooterValue?, groupKey: String?) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(DatabaseMetrics.HeaderCellCorner)
    val cell = view.footerCell(field.ref)
    val custom = cell as? FooterCell.Custom
    val numeric = field.kind == FieldKind.Number
    val labelStyle = MaterialTheme.typography.bodySmall.copy(fontSize = DatabaseMetrics.FooterFontSize)
    val valueStyle = SpanStyle(fontSize = DatabaseMetrics.FooterValueFontSize, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
    Box(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .pointerInput(field.ref, groupKey) {
                // Right-click always opens the menu. Touch input (Android) has no buttons, so this never fires there:
                // a tap opens the menu through the click below.
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            event.changes.forEach { it.consume() }
                            state.overlay = DatabaseOverlay.FooterMenu(field.ref, groupKey)
                        }
                    }
                }
            }
            .clickable(interactionSource, indication = null, role = Role.Button) {
                state.overlay = if (custom != null && groupKey == null) DatabaseOverlay.CustomFooter(field.ref) else DatabaseOverlay.FooterMenu(field.ref, groupKey)
            }
            .padding(horizontal = DatabaseMetrics.CellPaddingHorizontal, vertical = DatabaseMetrics.CellPaddingVertical),
        contentAlignment = if (numeric) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        val tag = "$FOOTER_VALUE_TAG-${field.ref.fieldKey}" + (groupKey?.let { "-$it" } ?: "")
        // Title without a configured cell counts the rows ("10 pages"); every other value is the engine's (D6.4).
        val shown = value ?: if (field.ref == FieldRef.Title && cell == null) FooterValue.Single(AggregateKind.Count, LangValue.Number(rows.count { it.matches }.toDouble())) else null
        when (shown) {
            is FooterValue.Custom -> Row(Modifier.testTag(tag), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FxMarker()
                when (val result = shown.result) {
                    is ComputedResult.Error -> DatabaseTooltip(result.message) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(DatabaseSymbols.Error, null, tint = colors.error, modifier = Modifier.size(16.dp))
                            Text("Formula error", style = labelStyle, color = colors.error, maxLines = 1)
                        }
                    }
                    else -> FooterLine(
                        label = AnnotatedString(if (shown.label.isNotEmpty()) shown.label + " " else ""),
                        value = footerText((result as? ComputedResult.Value)?.value ?: LangValue.Empty, null, decimals = true),
                        valueStyle = valueStyle,
                        style = labelStyle,
                        color = colors.onSurfaceVariant,
                        end = numeric,
                    )
                }
            }
            is FooterValue.Single -> if (field.ref == FieldRef.Title && shown.kind == AggregateKind.Count) {
                Text(singleText(shown, field, rows, valueStyle, colors.outline), Modifier.testTag(tag), style = labelStyle, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                FooterLine(
                    label = AnnotatedString((FooterPreset.entries.firstOrNull { it.kind == shown.kind }?.label ?: "") + " "),
                    value = footerText(shown.value, shown.kind, hasDecimals(field, rows)),
                    valueStyle = valueStyle,
                    style = labelStyle,
                    color = colors.onSurfaceVariant,
                    end = numeric,
                    modifier = Modifier.testTag(tag),
                )
            }
            is FooterValue.Split -> Column(Modifier.testTag(tag), horizontalAlignment = if (numeric) Alignment.End else Alignment.Start) {
                // One line per choice with rows, then "no ‹property›": "written ⌀ 2.17" (D6.2 Split by).
                val decimals = hasDecimals(field, rows)
                for (part in shown.parts) {
                    FooterLine(
                        label = buildAnnotatedString {
                            append(part.label)
                            FooterPreset.entries.firstOrNull { it.kind == shown.kind }?.sign?.let { sign -> withStyle(SpanStyle(color = colors.outline)) { append(" $sign") } }
                            append(" ")
                        },
                        value = footerText(part.value, shown.kind, decimals),
                        valueStyle = valueStyle,
                        style = labelStyle.copy(lineHeight = 18.sp),
                        color = colors.onSurfaceVariant,
                        end = numeric,
                    )
                }
            }
            FooterValue.None, null -> if (custom != null) {
                // A custom cell before its first evaluation.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { FxMarker() }
            } else if (hovered) {
                Text("Calculate", style = labelStyle, color = colors.onSurfaceVariant)
            }
        }
        if (state.overlay == DatabaseOverlay.FooterMenu(field.ref, groupKey)) FooterMenu(state, view, field)
        if (state.overlay == DatabaseOverlay.CustomFooter(field.ref) && groupKey == null) CustomFooterPopover(state, view, field)
    }
}

/**
 * One footer line, "Average **2.25**" / "written ⌀ **2.17**" (ui-databases.md "Footer"). In a narrow column the value
 * is never cut: the [label] before it shortens first (ellipsis), and whenever anything is cut the whole line is the
 * tooltip (**proposed**, ui-databases.md note 31). The value is cut (ellipsis) only when it alone is wider than the cell.
 */
@Composable
private fun FooterLine(
    label: AnnotatedString,
    value: String,
    valueStyle: SpanStyle,
    style: androidx.compose.ui.text.TextStyle,
    color: Color,
    end: Boolean,
    modifier: Modifier = Modifier,
) {
    var labelCut by remember { mutableStateOf(false) }
    var valueCut by remember { mutableStateOf(false) }
    val line: @Composable () -> Unit = {
        // One text for tests and screen readers: "Average 2.25".
        Row(
            modifier.clearAndSetSemantics { text = AnnotatedString(label.text + value) },
            horizontalArrangement = if (end) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The gap is a spacer, not the label's trailing space (a line's trailing space isn't measured).
            val shownLabel = label.subSequence(0, label.text.trimEnd().length)
            if (shownLabel.isNotEmpty()) {
                Text(
                    shownLabel,
                    Modifier.weight(1f, fill = false),
                    style = style,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { layout -> labelCut = layout.hasVisualOverflow },
                )
                androidx.compose.foundation.layout.Spacer(Modifier.width(4.dp))
            }
            Text(
                AnnotatedString(value, spanStyle = valueStyle),
                style = style,
                color = color,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> valueCut = layout.hasVisualOverflow },
            )
        }
    }
    if (labelCut || valueCut) DatabaseTooltip(label.text + value) { line() } else line()
}

/** A preset's line: "**10** pages" for Title's Count, else "Average **2.25**" (ui-databases.md "Footer"). */
private fun singleText(value: FooterValue.Single, field: CatalogueField, rows: List<DatabaseRow>, valueStyle: SpanStyle, @Suppress("UNUSED_PARAMETER") signColor: Color) = buildAnnotatedString {
    if (field.ref == FieldRef.Title && value.kind == AggregateKind.Count) {
        val count = (value.value as? LangValue.Number)?.value?.toInt() ?: 0
        withStyle(valueStyle) { append(count.toString()) }
        append(if (count == 1) " page" else " pages")
        return@buildAnnotatedString
    }
    append(FooterPreset.entries.firstOrNull { it.kind == value.kind }?.label ?: "")
    append(" ")
    withStyle(valueStyle) { append(footerText(value.value, value.kind, hasDecimals(field, rows))) }
}

/** The column shows decimals: some number value in it isn't whole (Average then keeps 2 decimals, else rounds). */
private fun hasDecimals(field: CatalogueField, rows: List<DatabaseRow>): Boolean =
    field.kind == FieldKind.Number && rows.any { row ->
        (sequenceOf(row) + row.instances.asSequence()).any { shown ->
            shown.cells[field.ref].orEmpty().any { item -> (item.value as? PropertyValue.Number)?.number?.contains('.') == true }
        }
    }

/**
 * A footer value as text (proposed formats, ui-databases.md "Footer"): counts whole; Average with 2 decimals when the
 * column shows decimals, else rounded; Sum / Min / Max as the values are; dates "20 Nov 2026"; nothing: "–".
 */
internal fun footerText(value: LangValue, kind: AggregateKind?, decimals: Boolean): String = when {
    value == LangValue.Empty -> "–"
    value is LangValue.Number && (kind == AggregateKind.Count || kind == AggregateKind.CountEmpty) -> value.value.toLong().toString()
    value is LangValue.Number && kind == AggregateKind.Average -> if (decimals) io.hiki.core.lang.formatNumber(value.value, 2).let(::twoDecimals) else kotlin.math.round(value.value).toLong().toString()
    value is LangValue.Number -> io.hiki.core.lang.formatNumber(value.value, 2)
    else -> langText(value)
}

/** "2.1" → "2.10", "2" → "2.00". */
private fun twoDecimals(text: String): String {
    val dot = text.indexOf('.')
    return if (dot < 0) "$text.00" else text + "0".repeat((2 - (text.length - dot - 1)).coerceAtLeast(0))
}

/** The footer cell's menu (ui-databases.md "Footer cell menu"). */
@Composable
private fun FooterMenu(state: DatabaseBlockState, view: ViewConfig, field: CatalogueField) {
    var splitOpen by remember { mutableStateOf(false) }
    val cell = view.footerCell(field.ref)
    val custom = cell is FooterCell.Custom
    val current = FooterPreset.of(cell)
    val splitBy = (cell as? FooterCell.Preset)?.splitBy
    fun set(newCell: FooterCell?) {
        state.overlay = null
        state.updateView { it.withFooterCell(field.ref, newCell) }
    }
    AnchoredMenu(expanded = true, onDismiss = { state.overlay = null }, minWidth = DatabaseMetrics.FooterMenuMinWidth) {
        group(label = "Calculate") {
            // D6.4 `presetsFor`; "None" is the UI's.
            val presets = state.registry?.let { registry -> presetsFor(field.ref, registry).mapNotNull { kind -> FooterPreset.entries.firstOrNull { it.kind == kind } } + FooterPreset.None }
                ?: FooterPreset.forKind(field.kind)
            for (preset in presets) {
                item(preset.menuLabel, onClick = { set(footerCellOf(preset, splitBy)) }, selected = !custom && current == preset)
            }
        }
        val selects = state.catalogue.selects
        if (!custom && current != FooterPreset.None && selects.isNotEmpty() && field.ref != FieldRef.Title) {
            group {
                submenu(
                    "Split by",
                    expanded = splitOpen,
                    onExpandedChange = { splitOpen = it },
                    leadingIcon = menuIcon(DatabaseSymbols.CallSplit),
                    trailingText = splitBy?.let { ref -> state.catalogue.field(ref)?.name },
                ) {
                    group(label = "One line per value of") {
                        for (select in selects) {
                            item(select.name, onClick = { set(footerCellOf(current, select.ref)) }, trailingText = select.choices.joinToString(" · ") { it.label }, selected = splitBy == select.ref)
                        }
                        item("Don’t split", onClick = { set(footerCellOf(current, null)) })
                    }
                }
            }
        }
        group {
            item(if (custom) "Edit custom…" else "Custom…", onClick = { state.overlay = DatabaseOverlay.CustomFooter(field.ref) }, leadingIcon = menuIcon(DatabaseSymbols.Function), selected = custom)
            if (custom) item("Remove custom", onClick = { set(null) })
        }
    }
}

// endregion
