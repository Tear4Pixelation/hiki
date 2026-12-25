package io.hiki.app.editor

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.runtime.DisposableEffect
import io.hiki.core.editing.TextWithSelection
import io.hiki.core.editing.InlineFormat
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import io.hiki.app.editor.spelling.SpellMarks
import io.hiki.app.editor.spelling.rememberSpellMarks
import androidx.compose.ui.text.TextRange as FieldRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.platform.readClipboardText
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.ui.menu.ContextMenuGroups
import io.hiki.app.ui.menu.ContextMenuItem
import io.hiki.app.ui.menu.consumeSecondaryPresses
import io.hiki.app.ui.menu.contextMenuIcon
import io.hiki.app.ui.menu.shortcutLabel
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.Table
import io.hiki.core.markdown.TableCellLists
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.markdown.TableSyntaxError
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The table block (docs/ui-tables.md, approved 2026-11-20): one block whose text is a GFM table, shown as an
 * M3 Expressive segmented grid where every cell is its own surface, edited cell by cell. The Markdown is shown only
 * on request (the source view). Every edit goes through [PageEditorState]: typing in a cell is a debounced
 * `block.editText` ([PageEditorState.typeInTable]), anything structural one undo step ([PageEditorState.replaceTable]).
 *
 * Everything around the cells (backgrounds, the row and column handles, the add bars, the drop line) is drawn by the
 * grid itself and hit-tested from [TableGeometry]; only the cells are composables. That keeps the handles out of the
 * focus order and lets one gesture handler decide between editing, selecting, dragging and menus.
 */

/** Sizes of the table (docs/ui-tables.md "Look"). */
internal object TableMetrics {
    val CellMinWidth = 96.dp
    val CellMaxWidth = 320.dp
    val CellMinHeight = 44.dp
    val CellPaddingHorizontal = 16.dp
    val CellPaddingVertical = 12.dp
    val Gap = 2.dp
    val InnerCorner = 4.dp
    val OuterCorner = 12.dp
    val EditingOutline = 2.dp
    val HandleLong = 28.dp
    val HandleShort = 16.dp
    val HandleCorner = 8.dp
    val HandleIcon = 16.dp
    val AddBar = 20.dp
    val AddBarGap = 4.dp
    val AddIcon = 18.dp
    val DropLine = 3.dp

    /** Room around the grid inside the scroller: the handles stick out 8 dp, the add bars sit 4 dp off the edge. */
    val InsetStart = 12.dp
    val InsetTop = 12.dp
    val InsetEnd = AddBarGap + AddBar + 4.dp
    val InsetBottom = AddBarGap + AddBar + 4.dp

    /** Where the block handle sits: level with the middle of the header row. */
    fun blockHandleTop(handleSize: Dp): Dp = InsetTop + (CellMinHeight - handleSize) / 2
}

internal data class CellRef(val row: Int, val column: Int)

/** Selected cells: the rectangle between [anchor] and [focus]. */
internal data class CellRange(val anchor: CellRef, val focus: CellRef) {
    val rows: IntRange get() = minOf(anchor.row, focus.row)..maxOf(anchor.row, focus.row)
    val columns: IntRange get() = minOf(anchor.column, focus.column)..maxOf(anchor.column, focus.column)
    val isSingle: Boolean get() = anchor == focus

    operator fun contains(cell: CellRef): Boolean = cell.row in rows && cell.column in columns
}

/** What a pointer is over (in the grid's coordinates). */
internal sealed interface TablePart {
    data class Cell(val cell: CellRef) : TablePart
    data class RowHandle(val row: Int) : TablePart
    data class ColumnHandle(val column: Int) : TablePart
    data object AddRow : TablePart
    data object AddColumn : TablePart
}

/** A row or column being dragged by its handle; [slot]: the index it would be dropped before (rows: ≥ 1). */
internal data class TableDrag(val isRow: Boolean, val index: Int, val slot: Int?)

/** Where everything is, in pixels in the grid layout's coordinates (set by each layout pass). */
internal class TableGeometry(
    val columnStarts: FloatArray,
    val columnWidths: FloatArray,
    val rowStarts: FloatArray,
    val rowHeights: FloatArray,
    private val density: Float,
) {
    private fun dp(value: Dp): Float = value.value * density
    val left: Float get() = columnStarts.first()
    val top: Float get() = rowStarts.first()
    val right: Float get() = columnStarts.last() + columnWidths.last()
    val bottom: Float get() = rowStarts.last() + rowHeights.last()

    fun cellRect(cell: CellRef): Rect =
        Rect(columnStarts[cell.column], rowStarts[cell.row], columnStarts[cell.column] + columnWidths[cell.column], rowStarts[cell.row] + rowHeights[cell.row])

    fun columnHandleRect(column: Int): Rect {
        val centre = columnStarts[column] + columnWidths[column] / 2
        val halfWidth = dp(TableMetrics.HandleLong) / 2
        val height = dp(TableMetrics.HandleShort)
        return Rect(centre - halfWidth, top - height / 2, centre + halfWidth, top + height / 2)
    }

    fun rowHandleRect(row: Int): Rect {
        val centre = rowStarts[row] + rowHeights[row] / 2
        val halfHeight = dp(TableMetrics.HandleLong) / 2
        val width = dp(TableMetrics.HandleShort)
        return Rect(left - width / 2, centre - halfHeight, left + width / 2, centre + halfHeight)
    }

    val addRowRect: Rect get() = Rect(left, bottom + dp(TableMetrics.AddBarGap), right, bottom + dp(TableMetrics.AddBarGap) + dp(TableMetrics.AddBar))
    val addColumnRect: Rect get() = Rect(right + dp(TableMetrics.AddBarGap), top, right + dp(TableMetrics.AddBarGap) + dp(TableMetrics.AddBar), bottom)

    /** The cell under [position], the nearest one when it is in a gap. */
    fun cellAt(position: Offset): CellRef? {
        if (position.x < left || position.x > right || position.y < top || position.y > bottom) return null
        val column = columnStarts.indices.lastOrNull { columnStarts[it] <= position.x } ?: 0
        val row = rowStarts.indices.lastOrNull { rowStarts[it] <= position.y } ?: 0
        return CellRef(row, column)
    }

    /** The part under [position], given the handles shown for [hovered] (none for the header row). */
    fun partAt(position: Offset, hovered: CellRef?, showAddBars: Boolean): TablePart? {
        val slop = dp(4.dp)
        if (hovered != null) {
            if (columnHandleRect(hovered.column).inflate(slop).contains(position)) return TablePart.ColumnHandle(hovered.column)
            if (hovered.row > 0 && rowHandleRect(hovered.row).inflate(slop).contains(position)) return TablePart.RowHandle(hovered.row)
        }
        if (showAddBars) {
            if (addRowRect.contains(position)) return TablePart.AddRow
            if (addColumnRect.contains(position)) return TablePart.AddColumn
        }
        return cellAt(position)?.let { TablePart.Cell(it) }
    }

    /** The drop slot for a dragged row at [y] (1..rowCount) or column at [x] (0..columnCount). */
    fun slotAt(isRow: Boolean, position: Offset): Int {
        return if (isRow) {
            val index = rowStarts.indices.firstOrNull { position.y < rowStarts[it] + rowHeights[it] / 2 } ?: rowStarts.size
            index.coerceAtLeast(1)
        } else {
            columnStarts.indices.firstOrNull { position.x < columnStarts[it] + columnWidths[it] / 2 } ?: columnStarts.size
        }
    }
}

/** The editing state of one table block (kept by [TableBlockStates] across recompositions). */
@Stable
internal class TableBlockState(val blockId: BlockId) {
    /** The cell being edited (its raw Markdown in [field]). */
    var editing: CellRef? by mutableStateOf(null)

    /** Selected cells (Esc, Shift+click, a drag); never together with [editing]. */
    var selection: CellRange? by mutableStateOf(null)

    /** The Markdown source is shown instead of the grid (per device, not stored). */
    var sourceView: Boolean by mutableStateOf(false)

    /** The cell under the pointer: its row and column show their handles. */
    var hovered: CellRef? by mutableStateOf(null)

    /** Whether the pointer is over the table (the add bars show). */
    var pointerInside: Boolean by mutableStateOf(false)

    /** The handle or add bar under the pointer (drawn in `primary` / highlighted). */
    var hoveredPart: TablePart? by mutableStateOf(null)

    /** A row or column handle whose menu is open (it stays shown and highlighted). */
    var menuPart: TablePart? by mutableStateOf(null)

    var drag: TableDrag? by mutableStateOf(null)

    /** Touch was used last: the add bars always show and there are no handles (long press opens the menu). */
    var touch: Boolean by mutableStateOf(false)

    val field = TextFieldState()
    val sourceField = TextFieldState()
    var fieldLayout: (() -> TextLayoutResult?)? = null
    val fieldFocus = FocusRequester()
    val gridFocus = FocusRequester()
    var fieldFocused = false
    var gridFocused = false
    var geometry: TableGeometry? = null
    var coordinates: LayoutCoordinates? = null

    /** The block handle's menu (Add block above, source, copy, delete), set by the composable for [PageEditor]. */
    var blockMenuGroups: (() -> ContextMenuGroups)? = null

    /** The last cell text this state wrote for [editing] (so a block text it wrote itself does not reset the field). */
    var lastWrittenCell: String? = null

    /** The edited cell's text as the editor's overlays see it ([TableCellText.entry]). */
    var fieldEntry: EditorGeometry.Entry? = null

    /** RTC R4: where the cell field is (others' carets in the cell being edited are drawn on its layout). */
    var fieldCoordinates: LayoutCoordinates? = null

    /** RTC R4: each shown cell line's text layout, by cell and line index (others' carets are drawn on them). */
    private val cellLines = HashMap<Pair<CellRef, Int>, CellLineGeometry>()

    fun cellLine(cell: CellRef, line: Int): CellLineGeometry = cellLines.getOrPut(cell to line) { CellLineGeometry() }

    fun cellLineOrNull(cell: CellRef, line: Int): CellLineGeometry? = cellLines[cell to line]
}

/**
 * One shown line of a cell, for drawing others' carets (RTC R4): its text node, layout, and the map from the line's raw
 * Markdown to the shown text ([display] null: shown as written). Plain fields, set while composed.
 */
internal class CellLineGeometry {
    var coordinates: LayoutCoordinates? = null
    var layout: TextLayoutResult? = null
    var display: io.hiki.core.markdown.DisplayText? = null
    var map: OffsetMap? = null

    /** Where raw [offset] of the line is in [layout] (clamped). */
    fun layoutOffsetOf(offset: Int, layout: TextLayoutResult): Int {
        val source = display?.rawToDisplay(offset) ?: offset
        return (map?.toOutput(source) ?: source).coerceIn(0, layout.layoutInput.text.length)
    }

    /** The raw offset in the line at [layoutOffset] of its layout. */
    fun rawOffsetOf(layoutOffset: Int): Int {
        val source = map?.toSource(layoutOffset) ?: layoutOffset
        return display?.displayToRaw(source) ?: source
    }
}

/**
 * The cell being edited as the editor's inline formatting sees it ([PageEditorState.editingCell], ui-tables.md "Markdown
 * in cells"): its [field] (raw Markdown) and [entry] (its layout, for the formatting bar's place); [write] replaces its
 * text and selection as one table edit, [focus] gives the field its focus back.
 */
internal class TableCellText(
    val blockId: BlockId,
    val field: TextFieldState,
    val entry: EditorGeometry.Entry,
    val write: (TextWithSelection) -> Unit,
    val focus: () -> Unit,
    /** The cell's name for find and spelling; null once it is no longer edited. */
    val key: () -> io.hiki.core.find.FindUnitKey.TableCell?,
)

/** The page's table states, one per table block. */
internal class TableBlockStates {
    private val states = mutableStateMapOf<BlockId, TableBlockState>()
    fun state(blockId: BlockId): TableBlockState = states.getOrPut(blockId) { TableBlockState(blockId) }

    /** The table states that exist (RTC R4: the one editing a cell holds the user's caret). */
    fun all(): List<TableBlockState> = states.values.toList()

    /** The state of [blockId] if it exists. */
    fun find(blockId: BlockId): TableBlockState? = states[blockId]
    fun remove(blockId: BlockId) {
        states.remove(blockId)
    }
}

/**
 * The table block. [openMenu] opens the editor's context menu with these groups at [at] in [anchor]'s coordinates;
 * [onHistoryKey] runs undo / redo shortcuts (null: not one).
 */
@Composable
internal fun TableBlock(
    editor: PageEditorState,
    blockId: BlockId,
    text: String,
    state: TableBlockState,
    styles: MarkdownStyles,
    pageTitle: (PageId) -> String?,
    openMenu: (groups: () -> ContextMenuGroups, anchor: LayoutCoordinates, at: Offset) -> Unit,
    onHistoryKey: (KeyEvent) -> Boolean?,
    onOpenPage: (PageId) -> Unit,
) {
    val table = remember(text) { TableMarkdown.parse(text) } ?: return
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val snackbars = LocalHikiSnackbars.current
    val currentTable: () -> Table? = { editor.blocks.firstOrNull { it.id == blockId }?.text?.let(TableMarkdown::parse) }

    fun replace(change: (Table) -> Table): Deferred<SubmitResult>? {
        val before = currentTable() ?: return null
        val after = change(before)
        if (after == before) return null
        return editor.replaceTable(blockId, TableMarkdown.render(after))
    }

    /** "Remove from this page" of a chip in a cell; the cell may be the one being edited by now. */
    fun removeCellFile(cell: CellRef, start: Int, fileId: io.hiki.core.files.FileId) {
        if (state.editing == cell) {
            val removed = withoutFileChip(state.field.text.toString(), start, fileId) ?: return
            state.field.edit {
                replace(0, length, removed)
                selection = FieldRange(start.coerceAtMost(removed.length))
            }
            return
        }
        replace { table -> withoutFileChip(table.cell(cell.row, cell.column), start, fileId)?.let { table.withCell(cell.row, cell.column, it) } ?: table }
    }

    /** A click on the file chip at [start] of [cell]'s text: its details under [anchor] (window pixels). */
    fun openCellFile(cell: CellRef, link: io.hiki.core.markdown.FileLinkInfo, start: Int, anchor: IntRect) {
        editor.files?.details = io.hiki.app.files.FileDetails(
            link.fileId, link.name, editor.pageId, anchor, io.hiki.app.files.FileChipKey(cellPlace(blockId, cell), start),
            onRemove = if (editor.readOnly) null else ({ removeCellFile(cell, start, link.fileId) }),
        )
    }

    fun withUndoSnackbar(message: String, deferred: Deferred<SubmitResult>?) {
        if (deferred == null) return
        scope.launch {
            val result = deferred.await() as? SubmitResult.Committed ?: return@launch
            if (snackbars?.show(message, "Undo") == true) snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
        }
    }

    fun startEditing(cell: CellRef, caretAtEnd: Boolean = true, replaceWith: String? = null) {
        val model = currentTable() ?: return
        if (cell.row !in 0 until model.rowCount || cell.column !in 0 until model.columnCount) return
        editor.startTableEditing()
        if (state.editing != cell) editor.breakTableTyping()
        state.selection = null
        state.editing = cell
        val cellText = replaceWith ?: model.cell(cell.row, cell.column)
        state.lastWrittenCell = model.cell(cell.row, cell.column)
        state.field.edit {
            replace(0, length, cellText)
            selection = if (caretAtEnd || replaceWith != null) FieldRange(length) else FieldRange(0)
        }
    }

    fun select(range: CellRange?) {
        if (state.editing != null) editor.breakTableTyping()
        state.editing = null
        state.selection = range
        if (range != null) runCatching { state.gridFocus.requestFocus() }
    }

    fun stop() {
        if (state.editing != null || state.selection != null) editor.breakTableTyping()
        state.editing = null
        state.selection = null
    }

    /** Moves the caret to [cell]; past the last row a new row is added first (one undo step). */
    fun moveTo(cell: CellRef, caretAtEnd: Boolean) {
        val model = currentTable() ?: return
        if (cell.row >= model.rowCount) replace { it.insertingRow(it.rowCount) }
        startEditing(cell, caretAtEnd)
    }

    /** A formatting command's result in the cell being edited: one table edit, its own undo step. */
    fun writeCell(after: TextWithSelection) {
        val cell = state.editing ?: return
        val model = currentTable() ?: return
        if (cell.row >= model.rowCount || cell.column >= model.columnCount) return
        editor.breakTableTyping()
        state.field.edit {
            replace(0, length, after.text)
            selection = FieldRange(after.selectionStart, after.selectionEnd)
        }
        state.lastWrittenCell = TableMarkdown.unescapeCell(TableMarkdown.escapeCell(after.text))
        editor.typeInTable(blockId, TableMarkdown.render(model.withCell(cell.row, cell.column, after.text)))
        editor.breakTableTyping()
    }

    // While a cell is edited, the editor's formatting commands and bar act on it (ui-tables.md "Markdown in cells").
    val cellEntry = remember(state) { EditorGeometry.Entry(blockId).also { state.fieldEntry = it } }
    val cellText = remember(state, editor) {
        TableCellText(
            blockId, state.field, cellEntry,
            write = { after -> writeCell(after) },
            focus = { runCatching { state.fieldFocus.requestFocus() } },
            key = { state.editing?.let { io.hiki.core.find.FindUnitKey.TableCell(blockId, it.row, it.column) } },
        )
    }
    val editingCell = state.editing != null
    DisposableEffect(editingCell, cellText) {
        if (editingCell) editor.editingCell = cellText
        onDispose { if (editor.editingCell === cellText) editor.editingCell = null }
    }

    // A cell's typing: the whole table's Markdown with that cell changed.
    LaunchedEffect(state, state.editing) {
        val cell = state.editing ?: return@LaunchedEffect
        snapshotFlow { state.field.text.toString() }.collect { typed ->
            // Moving to another cell replaces the field's text before this collector is cancelled: not this cell's.
            if (state.editing != cell) return@collect
            val model = currentTable() ?: return@collect
            if (cell.row >= model.rowCount || cell.column >= model.columnCount) return@collect
            val stored = TableMarkdown.unescapeCell(TableMarkdown.escapeCell(typed))
            if (stored == model.cell(cell.row, cell.column)) return@collect
            state.lastWrittenCell = stored
            editor.typeInTable(blockId, TableMarkdown.render(model.withCell(cell.row, cell.column, typed)))
        }
    }
    // The block's text changed from elsewhere (undo, another device): the field follows, or editing stops.
    LaunchedEffect(text) {
        val cell = state.editing ?: return@LaunchedEffect
        if (cell.row >= table.rowCount || cell.column >= table.columnCount) {
            stop()
            return@LaunchedEffect
        }
        val stored = table.cell(cell.row, cell.column)
        val shown = TableMarkdown.unescapeCell(TableMarkdown.escapeCell(state.field.text.toString()))
        if (stored != shown && stored != state.lastWrittenCell) state.field.setTextAndPlaceCursorAtEnd(stored)
        state.selection?.let { range -> if (range.rows.last >= table.rowCount || range.columns.last >= table.columnCount) state.selection = null }
    }
    // Another block became active: the table stops editing.
    LaunchedEffect(editor.activeBlockId) { if (editor.activeBlockId != null) stop() }
    // The keyboard entered the table, or `/table` just made it.
    val focusRequest = editor.tableFocusRequest
    LaunchedEffect(focusRequest) {
        if (focusRequest?.blockId != blockId) return@LaunchedEffect
        editor.takeTableFocusRequest(blockId)
        val at = focusRequest.at
        if (at != null) {
            startEditing(CellRef(at.row, at.column))
            state.field.edit { selection = FieldRange(at.offset.coerceIn(0, length)) }
            return@LaunchedEffect
        }
        startEditing(CellRef(if (focusRequest.fromEnd) table.rowCount - 1 else 0, 0), caretAtEnd = focusRequest.fromEnd)
    }
    LaunchedEffect(state.editing) { if (state.editing != null) runCatching { state.fieldFocus.requestFocus() } }

    /** Focus left both the field and the grid (not to a menu, which takes none): editing and selection end. */
    fun onFocusMoved() {
        scope.launch {
            delay(100)
            if (!state.fieldFocused && !state.gridFocused && state.menuPart == null) stop()
        }
    }

    // region Menus

    fun copyCells(range: CellRange) {
        val model = currentTable() ?: return
        val copied = if (range.isSingle) model.cell(range.anchor.row, range.anchor.column) else model.rangeAsTsv(range.anchor.row, range.anchor.column, range.focus.row, range.focus.column)
        scope.launch { writeClipboardText(clipboard, copied) }
    }

    fun clearCells(range: CellRange) {
        replace { it.clearingRange(range.anchor.row, range.anchor.column, range.focus.row, range.focus.column) }
    }

    fun pasteCells(at: CellRef) {
        scope.launch {
            val pasted = readClipboardText(clipboard) ?: return@launch
            val grid = Table.gridFromTsv(pasted)
                ?: TableMarkdown.parse(pasted.trim())?.let { pastedTable -> pastedTable.rows.drop(if (at.row == 0) 0 else 1) }
                ?: listOf(listOf(pasted.trimEnd('\n')))
            replace { it.pasting(at.row, at.column, grid) }
        }
    }

    fun showSource() {
        stop()
        state.sourceField.setTextAndPlaceCursorAtEnd(TableMarkdown.render(currentTable() ?: return))
        state.sourceView = true
    }

    fun copyAsMarkdown() {
        val model = currentTable() ?: return
        scope.launch { writeClipboardText(clipboard, TableMarkdown.render(model)) }
    }

    fun item(text: String, icon: ImageVector, enabled: Boolean = true, danger: Boolean = false, trailing: String? = null, selected: Boolean = false, onClick: () -> Unit) =
        ContextMenuItem(text, enabled, onClick, contextMenuIcon(icon), trailing, selected = selected, danger = danger)

    fun insertRow(index: Int, column: Int) {
        replace { it.insertingRow(index) }
        startEditing(CellRef(index.coerceAtLeast(1), column))
    }

    fun insertColumn(index: Int) {
        replace { it.insertingColumn(index) }
        startEditing(CellRef(0, index))
    }

    fun deleteRow(row: Int) {
        stop()
        withUndoSnackbar("Deleted row", replace { it.deletingRow(row) })
    }

    fun deleteColumn(column: Int) {
        stop()
        withUndoSnackbar("Deleted column", replace { it.deletingColumn(column) })
    }

    fun deleteTableItem() = item("Delete table", EditorSymbols.Delete, danger = true) {
        stop()
        withUndoSnackbar("Deleted table", editor.removeTableBlock(blockId))
    }

    fun tableGroup() = listOf(
        item("View Markdown source", EditorSymbols.Code, onClick = ::showSource),
        item("Copy as Markdown", EditorSymbols.ContentCopy, onClick = ::copyAsMarkdown),
    )

    fun cellMenu(cell: CellRef): ContextMenuGroups {
        val model = currentTable() ?: return emptyList()
        val range = state.selection?.takeIf { cell in it } ?: CellRange(cell, cell)
        val clipboardGroup = buildList {
            add(item("Cut", EditorSymbols.ContentCut, trailing = shortcutLabel("X")) { copyCells(range); clearCells(range) })
            add(item("Copy", EditorSymbols.ContentCopy, trailing = shortcutLabel("C")) { copyCells(range) })
            add(item("Paste", EditorSymbols.ContentPaste, trailing = shortcutLabel("V")) { pasteCells(range.anchor) })
            if (!range.isSingle) add(item("Clear cells", FontSymbols.CleaningServices, trailing = "Backspace") { clearCells(range) })
        }
        val insertGroup = listOf(
            item("Insert row above", DatabaseSymbols.ArrowUpward, enabled = cell.row > 0) { insertRow(cell.row, cell.column) },
            item("Insert row below", DatabaseSymbols.ArrowDownward) { insertRow(cell.row + 1, cell.column) },
            item("Insert column left", FontSymbols.ArrowBack) { insertColumn(cell.column) },
            item("Insert column right", FontSymbols.ArrowForward) { insertColumn(cell.column + 1) },
        )
        val deleteGroup = listOf(
            item("Delete row", EditorSymbols.Delete, enabled = cell.row > 0 && model.rowCount > 2, danger = true) { deleteRow(cell.row) },
            item("Delete column", EditorSymbols.Delete, enabled = model.columnCount > 1, danger = true) { deleteColumn(cell.column) },
        )
        // Every block's right-click menu can delete the block: the table, last, on its own.
        return listOf(clipboardGroup, insertGroup, deleteGroup, tableGroup(), listOf(deleteTableItem()))
    }

    fun rowMenu(row: Int): ContextMenuGroups {
        val model = currentTable() ?: return emptyList()
        return listOf(
            listOf(
                item("Insert row above", DatabaseSymbols.ArrowUpward, enabled = row > 0) { insertRow(row, 0) },
                item("Insert row below", DatabaseSymbols.ArrowDownward) { insertRow(row + 1, 0) },
            ),
            listOf(
                item("Duplicate row", EditorSymbols.ContentCopy, enabled = row > 0) { replace { it.duplicatingRow(row) } },
                item("Clear row", FontSymbols.CleaningServices) { replace { it.clearingRow(row) } },
                item("Delete row", EditorSymbols.Delete, enabled = row > 0 && model.rowCount > 2, danger = true) { deleteRow(row) },
            ),
        )
    }

    fun columnMenu(column: Int): ContextMenuGroups {
        val model = currentTable() ?: return emptyList()
        val current = model.alignments.getOrNull(column) ?: return emptyList()
        fun align(label: String, icon: ImageVector, alignment: ColumnAlignment) =
            item(label, icon, selected = current == alignment) { replace { it.aligning(column, alignment) } }
        val alignIcon = when (current) {
            ColumnAlignment.Start -> FontSymbols.FormatAlignLeft
            ColumnAlignment.Center -> FontSymbols.FormatAlignCenter
            ColumnAlignment.End -> FontSymbols.FormatAlignRight
        }
        val alignItem = ContextMenuItem(
            text = "Align",
            enabled = true,
            onClick = {},
            leadingIcon = contextMenuIcon(alignIcon),
            trailingText = when (current) {
                ColumnAlignment.Start -> "Left"
                ColumnAlignment.Center -> "Centre"
                ColumnAlignment.End -> "Right"
            },
            submenu = listOf(
                align("Left", FontSymbols.FormatAlignLeft, ColumnAlignment.Start),
                align("Centre", FontSymbols.FormatAlignCenter, ColumnAlignment.Center),
                align("Right", FontSymbols.FormatAlignRight, ColumnAlignment.End),
            ),
        )
        return listOf(
            listOf(
                item("Insert column left", FontSymbols.ArrowBack) { insertColumn(column) },
                item("Insert column right", FontSymbols.ArrowForward) { insertColumn(column + 1) },
            ),
            listOf(
                alignItem,
                item("Sort A → Z", DatabaseSymbols.ArrowUpward) { replace { it.sortedBy(column, descending = false) } },
                item("Sort Z → A", DatabaseSymbols.ArrowDownward) { replace { it.sortedBy(column, descending = true) } },
            ),
            listOf(
                item("Clear column", FontSymbols.CleaningServices) { replace { it.clearingColumn(column) } },
                item("Delete column", EditorSymbols.Delete, enabled = model.columnCount > 1, danger = true) { deleteColumn(column) },
            ),
        )
    }

    SideEffect {
        state.blockMenuGroups = {
            listOf(
                listOf(
                    item("Add block above", MaterialSymbols.Add) { editor.insertBlockAbove(blockId) },
                ),
                tableGroup(),
                listOf(deleteTableItem()),
            )
        }
    }

    fun openMenuAt(part: TablePart, at: Offset) {
        val anchor = state.coordinates?.takeIf { it.isAttached } ?: return
        val groups: () -> ContextMenuGroups = when (part) {
            is TablePart.Cell -> {
                {
                    cellMenu(part.cell)
                }
            }
            is TablePart.RowHandle -> {
                {
                    rowMenu(part.row)
                }
            }
            is TablePart.ColumnHandle -> {
                {
                    columnMenu(part.column)
                }
            }
            else -> return
        }
        if (part !is TablePart.Cell) state.menuPart = part
        openMenu(groups, anchor, at)
    }

    // endregion

    if (state.sourceView) {
        TableSource(editor, blockId, state)
        return
    }

    // region Keys

    fun handleFieldKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        onHistoryKey(event)?.let { return it }
        val cell = state.editing ?: return false
        val model = currentTable() ?: return false
        val fieldText = state.field.text.toString()
        val selection = state.field.selection
        val primary = event.isPrimaryModifierPressed
        fun applyEdit(edited: TableCellLists.Edited) {
            state.field.edit {
                replace(0, length, edited.text)
                this.selection = FieldRange(edited.caret)
            }
        }
        fun moveCaret(offset: Int): Boolean {
            state.field.edit { this.selection = FieldRange(offset) }
            return true
        }
        // Inline formatting as in a text block (PageEditor's field keys); Ctrl/⌘+Shift+X before Ctrl/⌘+X (cut).
        if (primary && !event.isAltPressed) {
            val format = when {
                event.isShiftPressed && event.key == Key.X -> InlineFormat.Strikethrough
                event.isShiftPressed -> null
                event.key == Key.B -> InlineFormat.Bold
                event.key == Key.I -> InlineFormat.Italic
                event.key == Key.E -> InlineFormat.Code
                else -> null
            }
            if (format != null) {
                editor.toggleFormat(format)
                return true
            }
            if (!event.isShiftPressed && event.key == Key.K) return editor.linkShortcut()
            // Copy and cut take the raw Markdown (`$…$` included), not the shown text with its math placeholders.
            if (!event.isShiftPressed && (event.key == Key.C || (event.key == Key.X && !editor.readOnly))) {
                val raw = editor.selectionMarkdown() ?: return false
                scope.launch { writeClipboardText(clipboard, raw) }
                if (event.key == Key.X) editor.deleteSelection()
                return true
            }
        }
        return when (event.key) {
            Key.Tab -> {
                val listEdit = if (selection.collapsed) TableCellLists.indent(fieldText, selection.start, outdent = event.isShiftPressed) else null
                if (listEdit != null) {
                    applyEdit(listEdit)
                } else {
                    val index = cell.row * model.columnCount + cell.column + if (event.isShiftPressed) -1 else 1
                    if (index >= 0) moveTo(CellRef(index / model.columnCount, index % model.columnCount), caretAtEnd = true)
                }
                true
            }
            Key.Enter, Key.NumPadEnter -> when {
                primary -> {
                    stop()
                    editor.leaveTable(blockId, up = false)
                    true
                }
                event.isShiftPressed -> {
                    state.field.insertLineBreak()
                    true
                }
                else -> {
                    val listEdit = if (selection.collapsed) TableCellLists.enter(fieldText, selection.start) else null
                    if (listEdit != null) applyEdit(listEdit) else moveTo(CellRef(cell.row + 1, cell.column), caretAtEnd = true)
                    true
                }
            }
            Key.Escape -> {
                select(CellRange(cell, cell))
                true
            }
            Key.DirectionUp, Key.DirectionDown -> {
                val up = event.key == Key.DirectionUp
                if (event.isShiftPressed) return false
                val layout = state.fieldLayout?.invoke()
                val line = layout?.getLineForOffset(cellEntry.layoutOffsetOf(selection.start.coerceAtMost(fieldText.length), layout)) ?: 0
                val atEdge = layout == null || if (up) line == 0 else line == layout.lineCount - 1
                if (!atEdge) return false
                val target = cell.row + if (up) -1 else 1
                if (target in 0 until model.rowCount) {
                    startEditing(CellRef(target, cell.column), caretAtEnd = up)
                } else {
                    stop()
                    editor.leaveTable(blockId, up)
                }
                true
            }
            Key.DirectionLeft -> {
                // Into rendered inline math, over a chip (as in a text block), else at the start into the cell before.
                if (!event.isShiftPressed && !primary && !event.isAltPressed && selection.collapsed) {
                    InlineMath.stepInto(fieldText, selection.start, left = true)?.let { return moveCaret(it) }
                    EditorLinks.atomicRanges(fieldText).firstOrNull { it.end == selection.start }?.let { return moveCaret(it.start) }
                }
                if (event.isShiftPressed || !selection.collapsed || selection.start != 0 || cell.column == 0) return false
                startEditing(CellRef(cell.row, cell.column - 1), caretAtEnd = true)
                true
            }
            Key.DirectionRight -> {
                if (!event.isShiftPressed && !primary && !event.isAltPressed && selection.collapsed) {
                    InlineMath.stepInto(fieldText, selection.start, left = false)?.let { return moveCaret(it) }
                    EditorLinks.atomicRanges(fieldText).firstOrNull { it.start == selection.start }?.let { return moveCaret(it.end) }
                }
                if (event.isShiftPressed || !selection.collapsed || selection.start != fieldText.length || cell.column == model.columnCount - 1) return false
                startEditing(CellRef(cell.row, cell.column + 1), caretAtEnd = false)
                true
            }
            else -> false
        }
    }

    fun handleGridKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        onHistoryKey(event)?.let { return it }
        val range = state.selection ?: return false
        val model = currentTable() ?: return false
        val primary = event.isPrimaryModifierPressed
        fun moved(rowStep: Int, columnStep: Int): CellRef = CellRef(
            (range.focus.row + rowStep).coerceIn(0, model.rowCount - 1),
            (range.focus.column + columnStep).coerceIn(0, model.columnCount - 1),
        )
        val step = when (event.key) {
            Key.DirectionUp -> -1 to 0
            Key.DirectionDown -> 1 to 0
            Key.DirectionLeft -> 0 to -1
            Key.DirectionRight -> 0 to 1
            else -> null
        }
        if (step != null) {
            val target = moved(step.first, step.second)
            state.selection = if (event.isShiftPressed) CellRange(range.anchor, target) else CellRange(target, target)
            return true
        }
        return when {
            primary && event.key == Key.C -> {
                copyCells(range)
                true
            }
            primary && event.key == Key.X -> {
                copyCells(range)
                clearCells(range)
                true
            }
            primary && event.key == Key.V -> {
                pasteCells(CellRef(range.rows.first, range.columns.first))
                true
            }
            primary && event.key == Key.A -> {
                state.selection = CellRange(CellRef(0, 0), CellRef(model.rowCount - 1, model.columnCount - 1))
                true
            }
            event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                startEditing(range.focus)
                true
            }
            event.key == Key.Tab -> {
                state.selection = moved(0, if (event.isShiftPressed) -1 else 1).let { CellRange(it, it) }
                true
            }
            event.key == Key.Escape -> {
                state.selection = null
                editor.leaveTable(blockId, up = false)
                true
            }
            event.key == Key.Backspace || event.key == Key.Delete -> {
                clearCells(range)
                true
            }
            !primary && event.utf16CodePoint >= ' '.code && event.utf16CodePoint != 0x7f -> {
                // Typing replaces the focused cell's text, as in a spreadsheet.
                startEditing(range.focus, replaceWith = event.utf16CodePoint.toChar().toString())
                true
            }
            else -> false
        }
    }

    // endregion

    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val cellStyle = MaterialTheme.typography.bodyMedium.copy(color = styles.textColor)
    val headerStyle = cellStyle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
    val dragPainter = rememberVectorPainter(DatabaseSymbols.DragIndicator)
    val addPainter = rememberVectorPainter(MaterialSymbols.Add)
    val morphSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val morph = remember(state) { Animatable(1f) }
    val active = state.editing ?: state.selection?.takeIf { it.isSingle }?.anchor
    LaunchedEffect(active) {
        if (active == null) return@LaunchedEffect
        morph.snapTo(0f)
        morph.animateTo(1f, morphSpec)
    }
    val scrollState = rememberScrollState()
    // The find bar's current match in one of this table's cells is scrolled into view sideways (ui-find-replace.md §4).
    val findState = editor.findBar?.find
    val currentFindMatch = findState?.current?.takeIf { match -> (match.key as? io.hiki.core.find.FindUnitKey.TableCell)?.blockId == blockId }
    val currentFindRaw = currentFindMatch?.let { match -> findState.rawRangeOf(match) }
    LaunchedEffect(currentFindMatch, currentFindRaw) {
        val cellKey = currentFindMatch?.key as? io.hiki.core.find.FindUnitKey.TableCell ?: return@LaunchedEffect
        val raw = currentFindRaw ?: return@LaunchedEffect
        // The vertical reveal and any unfolding come first: wait for the cell's line to be laid out.
        androidx.compose.runtime.withFrameNanos { }
        val cellText = table.rows.getOrNull(cellKey.row)?.getOrNull(cellKey.column) ?: return@LaunchedEffect
        val start = raw.start.coerceIn(0, cellText.length)
        val lineIndex = cellText.substring(0, start).count { it == '\n' }
        val lineStart = cellText.lastIndexOf('\n', start - 1) + 1
        val geometry = state.cellLineOrNull(CellRef(cellKey.row, cellKey.column), lineIndex) ?: return@LaunchedEffect
        val content = state.coordinates ?: return@LaunchedEffect
        val lineCoordinates = geometry.coordinates?.takeIf { it.isAttached } ?: return@LaunchedEffect
        val layout = geometry.layout ?: return@LaunchedEffect
        val from = layout.getBoundingBox(geometry.layoutOffsetOf(start - lineStart, layout).coerceAtMost(maxOf(0, layout.layoutInput.text.length - 1)))
        val toOffset = geometry.layoutOffsetOf((raw.end.coerceIn(start, cellText.length) - lineStart), layout)
        val to = layout.getCursorRect(toOffset)
        val left = content.localPositionOf(lineCoordinates, Offset(minOf(from.left, to.left), 0f)).x
        val right = content.localPositionOf(lineCoordinates, Offset(maxOf(from.right, to.right), 0f)).x
        val viewport = scrollState.viewportSize
        if (viewport <= 0) return@LaunchedEffect
        val margin = with(density) { 32.dp.toPx() }
        val visibleStart = scrollState.value
        val target = when {
            left - margin < visibleStart -> (left - margin).toInt()
            right + margin > visibleStart + viewport -> (right + margin - viewport).toInt()
            else -> return@LaunchedEffect
        }
        // An instant jump, as the vertical reveal (animate as little as possible).
        scrollState.scrollTo(target.coerceIn(0, scrollState.maxValue))
    }
    val chipIcons = rememberChipIcons()
    val cellInline = CellInline(rememberInlineMath(styles.textColor, enabled = io.hiki.core.markdown.InlineParser.MATH_MARKER in text), editor.formulaValues, chipIcons, onOpenPage)

    // The cell being edited shows its Markdown as the active text block does (ui-tables.md "Markdown in cells"):
    // the same output transformation, rendered math over its placeholders, chips, links, code backgrounds, math caret.
    val editStyle = if (state.editing?.row == 0) headerStyle else cellStyle
    val editedText = state.field.text.toString()
    val editedSelection = state.field.selection
    val cellMath = rememberInlineMath(styles.textColor, enabled = io.hiki.core.markdown.InlineParser.MATH_MARKER in editedText)
    val dateView = rememberDateView(blockId.value)
    val dateColors = rememberDateChipColors()
    val dateIcons = rememberDateChipIcons()
    val fileLooks = rememberFileChipLooks(text)
    val linkIcons = rememberLinkIcons()
    val favicons = io.hiki.app.links.LocalFaviconImages.current
    val mentionSelf = LocalMentionSelf.current
    val editedChipped = if (state.editing == null) {
        ChippedText.None
    } else {
        ChippedText.forField(
            editedText,
            hiddenPrefix = 0,
            values = editor.formulaValues,
            selectionStart = editedSelection.start,
            selectionEnd = editedSelection.end,
            linkTitle = editor::linkTitle,
            dateView = dateView,
            fileView = fileLooks::viewOf,
        ) { source -> cellMath.sizeOf(source, editStyle) }
    }
    cellEntry.display = null
    cellEntry.shown = editedChipped
    cellEntry.rawText = editedText
    val editedCodeRanges = remember(editedText, editedChipped.map) { inlineCodeRanges(editedText, editedChipped) }
    val breakingSpace = remember(editedText, editedSelection) {
        if (state.editing == null) null else io.hiki.core.markdown.InlineParser.breakingWhitespace(editedText, editedSelection.start.takeIf { editedSelection.collapsed })
    }
    // The find bar's matches in the cell being edited (docs/ui-find-replace.md §4); read inside the transformation so it
    // re-runs when the current match changes.
    val findColors = findHighlightColors()
    fun cellFindHighlights(): List<BlockFindHighlight> {
        val edited = state.editing ?: return emptyList()
        return editor.findBar.highlightsIn(io.hiki.core.find.FindUnitKey.TableCell(blockId, edited.row, edited.column))
    }
    val cellOutput = rememberStableOutputTransformation(state) {
        val currentMatch = cellFindHighlights().firstOrNull { it.current }
        showActiveMarkdown(
            styles,
            selection = state.field.selection,
            inlineMath = cellMath,
            formulaValues = editor.formulaValues,
            linkTitle = editor::linkTitle,
            dateView = dateView,
            dateColors = dateColors,
            fileLooks = fileLooks,
            mentionSelf = mentionSelf,
            textStyle = { editStyle },
            currentMatch = currentMatch?.let { it.raw to findColors.onCurrent },
        )
    }
    val editedFindHighlights = cellFindHighlights()
    val editedSpellMarks = state.editing?.let { rememberSpellMarks(editor, io.hiki.core.find.FindUnitKey.TableCell(blockId, it.row, it.column)) }
    // With rendered inline math the field's caret (as tall as its line) is hidden and a text-sized one drawn instead.
    val mathCaret = editedChipped.maths.isNotEmpty()
    var cellFieldFocused by remember(state) { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val plainCaret = rememberPlainCaret(editStyle)
    cellEntry.plainCaret = if (mathCaret) plainCaret else null
    val caretOn = caretBlink(mathCaret && cellFieldFocused && windowFocused, editedText, editedSelection)
    var hoveredMath by remember(state) { mutableStateOf<PlacedMath?>(null) }
    // The edited field's layout, taken when the field draws (see its drawBehind): for the formulas over it.
    var cellLayout by remember(state) { mutableStateOf<TextLayoutResult?>(null) }

    Box(
        Modifier
            .fillMaxWidth()
            // The scroller reaches into the gutter so the row handles are not clipped; the cells stay on the text edge.
            .layout { measurable, constraints ->
                val extra = TableMetrics.InsetStart.roundToPx()
                val placeable = measurable.measure(constraints.copy(maxWidth = constraints.maxWidth + extra, minWidth = constraints.minWidth + extra))
                layout(placeable.width - extra, placeable.height) { placeable.place(-extra, 0) }
            },
    ) {
        Layout(
            content = {
                for (row in 0 until table.rowCount) {
                    for (column in 0 until table.columnCount) {
                        val cell = CellRef(row, column)
                        val style = if (row == 0) headerStyle else cellStyle
                        val align = when (table.alignments[column]) {
                            ColumnAlignment.Start -> TextAlign.Start
                            ColumnAlignment.Center -> TextAlign.Center
                            ColumnAlignment.End -> TextAlign.End
                        }
                        Box(Modifier.padding(horizontal = TableMetrics.CellPaddingHorizontal, vertical = TableMetrics.CellPaddingVertical)) {
                            if (state.editing == cell) Box(Modifier.fillMaxWidth().mathHover(cellEntry) { hoveredMath = it }) {
                                FindFormulaUnderlay({ cellLayout }, findLayoutRanges(editedFindHighlights, editedChipped.maths, formulas = true) { it }, findColors, Modifier.matchParentSize())
                                // The rendered inline formulas, under the field (it is transparent and takes the pointer).
                                InlineMathOverlay({ cellLayout }, editedChipped, cellMath, editStyle, styles.textColor, hoveredMath, Modifier.matchParentSize())
                                BasicTextField(
                                    state = state.field,
                                    readOnly = editor.readOnly,
                                    textStyle = style.copy(textAlign = align),
                                    cursorBrush = SolidColor(if (mathCaret) Color.Transparent else colors.primary),
                                    lineLimits = TextFieldLineLimits.MultiLine(),
                                    outputTransformation = cellOutput,
                                    // Not read here: inside onTextLayout the grid's two measures (intrinsic, then fixed width) never
                                    // settle. The layout is taken when the field draws (drawBehind).
                                    onTextLayout = { getResult -> state.fieldLayout = getResult },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onGloballyPositioned {
                                            state.fieldCoordinates = it
                                            cellEntry.text = it
                                        }
                                        .focusRequester(state.fieldFocus)
                                        .onFocusChanged { focus ->
                                            state.fieldFocused = focus.isFocused
                                            cellFieldFocused = focus.isFocused
                                            if (focus.isFocused) editor.onTableFocused() else onFocusMoved()
                                        }
                                        .onPreviewKeyEvent(::handleFieldKey)
                                        .fileClicks(cellEntry, density.density) { file ->
                                            openCellFile(cell, file.link, file.rawStart, fileAnchor(cellEntry.text, cellEntry.layout, file, density.density))
                                        }
                                        .mathClicks(cellEntry) { math -> state.field.edit { selection = FieldRange(math.raw.end - 1) } }
                                        .drawBehind {
                                            val layout = Snapshot.withoutReadObservation { state.fieldLayout?.invoke() } ?: return@drawBehind
                                            if (cellEntry.layout !== layout) {
                                                cellEntry.layout = layout
                                                cellLayout = layout
                                            }
                                            if (layout.layoutInput.text.length == cellEntry.shown.map.outputLength) {
                                                drawInlineCodeBackgrounds(layout, editedCodeRanges, styles.codeBackground)
                                                if (breakingSpace != null) drawWhitespaceDots(layout, breakingSpace, cellEntry.shown.map::toOutput, styles.whitespaceDotColor)
                                            }
                                            if (editedFindHighlights.isNotEmpty()) {
                                                drawFindHighlights(layout, findLayoutRanges(editedFindHighlights, cellEntry.shown.maths) { raw -> cellEntry.layoutOffsetOf(raw, layout) }, findColors)
                                            }
                                            editedSpellMarks?.draw(this, layout, cellEntry.shown.maths) { raw -> cellEntry.layoutOffsetOf(raw, layout) }
                                            drawChips(layout, cellEntry.shown, styles.chipColors, chipIcons.page, chipIcons.broken)
                                            drawDateChips(layout, cellEntry.shown, dateColors, dateIcons)
                                            drawFileChips(layout, cellEntry.shown, fileLooks, cellPlace(blockId, cell))
                                            drawLinks(layout, cellEntry.shown, styles.linkColors, linkIcons, favicons)
                                        }
                                        .drawWithContent {
                                            drawContent()
                                            val caret = state.field.selection
                                            val layout = cellEntry.layout
                                            if (mathCaret && cellFieldFocused && windowFocused && caretOn.value && caret.collapsed && layout != null) {
                                                drawMathCaret(layout, cellEntry.layoutOffsetOf(caret.start, layout), plainCaret, colors.primary)
                                            }
                                        },
                                )
                                CellMathPreview(editedText, editedSelection, cellEntry, editStyle, styles)
                            } else {
                                val cellFind = editor.findBar.highlightsIn(io.hiki.core.find.FindUnitKey.TableCell(blockId, row, column))
                                TableCellContent(table.cell(row, column), style, align, styles, pageTitle, cellInline, { line -> state.cellLine(cell, line) }, CellFind(cellFind, findColors),
                                    CellFiles(fileLooks, cellPlace(blockId, cell)) { link, start, anchor -> openCellFile(cell, link, start, anchor) },
                                    rememberSpellMarks(editor, io.hiki.core.find.FindUnitKey.TableCell(blockId, row, column)),
                                ) { line ->
                                    replace { it.withCell(row, column, TableCellLists.toggleCheckbox(it.cell(row, column), line)) }
                                }
                            }
                        }
                    }
                }
            },
            modifier = Modifier
                .horizontalScroll(scrollState)
                .onGloballyPositioned { state.coordinates = it }
                .focusRequester(state.gridFocus)
                .onFocusChanged { focus ->
                    state.gridFocused = focus.isFocused
                    if (focus.isFocused) editor.onTableFocused() else onFocusMoved()
                }
                .onPreviewKeyEvent { event -> state.selection != null && state.editing == null && handleGridKey(event) }
                .focusable()
                .pointerHoverIcon(if (state.hoveredPart is TablePart.Cell || state.hoveredPart == null) PointerIcon.Text else PointerIcon.Hand)
                .pointerInput(state) {
                    // Hover: the hovered cell's row and column show their handles.
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull() ?: continue
                            if (event.type == PointerEventType.Press) state.touch = change.type == PointerType.Touch
                            if (state.drag != null) continue
                            when (event.type) {
                                PointerEventType.Exit -> {
                                    state.pointerInside = false
                                    if (state.menuPart == null) state.hovered = null
                                    state.hoveredPart = null
                                }
                                PointerEventType.Move, PointerEventType.Enter -> {
                                    if (change.type == PointerType.Touch) continue
                                    val geometry = state.geometry ?: continue
                                    state.pointerInside = true
                                    val part = geometry.partAt(change.position, state.hovered, showAddBars = true)
                                    state.hoveredPart = part
                                    if (part is TablePart.Cell && state.menuPart == null) state.hovered = part.cell
                                }
                            }
                        }
                    }
                }
                .pointerInput(state) {
                    // Right-click (awaitFirstDown below sees only the primary button): the cell's or handle's menu.
                    consumeSecondaryPresses { position ->
                        val geometry = state.geometry ?: return@consumeSecondaryPresses
                        val part = geometry.partAt(position, state.hovered, showAddBars = false) ?: return@consumeSecondaryPresses
                        if (part is TablePart.Cell && state.selection?.contains(part.cell) != true && state.editing != part.cell) startEditing(part.cell)
                        openMenuAt(part, position)
                    }
                }
                .pointerInput(state) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // A press a cell's content took (Ctrl/Cmd+click on a link, a checkbox, the field) is not the table's.
                        if (down.isConsumed) return@awaitEachGesture
                        val geometry = state.geometry ?: return@awaitEachGesture
                        val showAddBars = state.pointerInside || down.type == PointerType.Touch
                        val part = geometry.partAt(down.position, state.hovered.takeIf { down.type != PointerType.Touch }, showAddBars)
                            ?: return@awaitEachGesture
                        when (part) {
                            is TablePart.RowHandle, is TablePart.ColumnHandle -> {
                                down.consume()
                                val isRow = part is TablePart.RowHandle
                                val index = if (part is TablePart.RowHandle) part.row else (part as TablePart.ColumnHandle).column
                                var dragging = false
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    change.consume()
                                    if (!change.pressed) break
                                    if (!dragging && (change.position - down.position).getDistance() > viewConfiguration.touchSlop) dragging = true
                                    if (dragging) state.drag = TableDrag(isRow, index, geometry.slotAt(isRow, change.position))
                                }
                                val drag = state.drag
                                state.drag = null
                                if (!dragging) {
                                    val rect = if (isRow) geometry.rowHandleRect(index) else geometry.columnHandleRect(index)
                                    openMenuAt(part, Offset(rect.left, rect.bottom + 4.dp.toPx()))
                                } else if (drag?.slot != null) {
                                    val target = if (drag.slot > index) drag.slot - 1 else drag.slot
                                    stop()
                                    if (isRow) replace { it.movingRow(index, target) } else replace { it.movingColumn(index, target) }
                                }
                            }
                            TablePart.AddRow, TablePart.AddColumn -> {
                                down.consume()
                                val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                                up.consume()
                                val model = currentTable() ?: return@awaitEachGesture
                                if (part == TablePart.AddRow) insertRow(model.rowCount, 0) else insertColumn(model.columnCount)
                            }
                            is TablePart.Cell -> {
                                if (part.cell == state.editing) return@awaitEachGesture
                                if (down.type == PointerType.Touch) {
                                    // A tap edits, a long press opens the cell's menu; moving scrolls.
                                    val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() }
                                    if (up != null) {
                                        up.consume()
                                        startEditing(part.cell)
                                    } else if (currentEvent.changes.any { it.pressed && (it.position - down.position).getDistance() < viewConfiguration.touchSlop }) {
                                        startEditing(part.cell)
                                        openMenuAt(part, down.position)
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            event.changes.forEach { it.consume() }
                                            if (event.changes.none { it.pressed }) break
                                        }
                                    }
                                    return@awaitEachGesture
                                }
                                down.consume()
                                if (currentEvent.keyboardModifiers.isShiftPressed) {
                                    val anchor = state.editing ?: state.selection?.anchor ?: part.cell
                                    select(CellRange(anchor, part.cell))
                                    return@awaitEachGesture
                                }
                                // A drag across cells selects them; a click edits.
                                var range: CellRange? = null
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    change.consume()
                                    if (!change.pressed) break
                                    val over = geometry.cellAt(change.position) ?: continue
                                    if (over != part.cell || range != null) {
                                        range = CellRange(part.cell, over)
                                        select(range)
                                    }
                                }
                                if (range == null) startEditing(part.cell)
                            }
                        }
                    }
                }
                .drawBehind { drawCells(table, state, colors, morph.value) }
                .drawWithContent {
                    drawContent()
                    drawOverlays(table, state, colors, dragPainter, addPainter)
                },
        ) { measurables, constraints ->
            val columns = table.columnCount
            val rows = table.rowCount
            val minWidth = TableMetrics.CellMinWidth.roundToPx()
            val maxWidth = TableMetrics.CellMaxWidth.roundToPx()
            val gap = TableMetrics.Gap.roundToPx()
            val widths = IntArray(columns) { column ->
                (0 until rows).maxOf { row -> measurables[row * columns + column].maxIntrinsicWidth(Constraints.Infinity) }.coerceIn(minWidth, maxWidth)
            }
            val placeables = measurables.mapIndexed { index, measurable -> measurable.measure(Constraints.fixedWidth(widths[index % columns])) }
            val minHeight = TableMetrics.CellMinHeight.roundToPx()
            val heights = IntArray(rows) { row -> maxOf(minHeight, (0 until columns).maxOf { column -> placeables[row * columns + column].height }) }
            val startInset = TableMetrics.InsetStart.roundToPx()
            val topInset = TableMetrics.InsetTop.roundToPx()
            val columnStarts = IntArray(columns)
            var x = startInset
            for (column in 0 until columns) {
                columnStarts[column] = x
                x += widths[column] + gap
            }
            val rowStarts = IntArray(rows)
            var y = topInset
            for (row in 0 until rows) {
                rowStarts[row] = y
                y += heights[row] + gap
            }
            state.geometry = TableGeometry(
                columnStarts.map { it.toFloat() }.toFloatArray(),
                widths.map { it.toFloat() }.toFloatArray(),
                rowStarts.map { it.toFloat() }.toFloatArray(),
                heights.map { it.toFloat() }.toFloatArray(),
                density.density,
            )
            val width = x - gap + TableMetrics.InsetEnd.roundToPx()
            val height = y - gap + TableMetrics.InsetBottom.roundToPx()
            layout(maxOf(width, constraints.minWidth), height) {
                placeables.forEachIndexed { index, placeable ->
                    placeable.place(columnStarts[index % columns], rowStarts[index / columns])
                }
            }
        }
    }
}

/** A cell's content when it is not being edited: inline Markdown per line; list lines as lists (ui-tables.md). */
@Composable
private fun TableCellContent(
    text: String,
    style: TextStyle,
    align: TextAlign,
    styles: MarkdownStyles,
    pageTitle: (PageId) -> String?,
    cellInline: CellInline,
    lineGeometry: (line: Int) -> CellLineGeometry,
    find: CellFind,
    files: CellFiles,
    spellMarks: SpellMarks?,
    onToggleCheckbox: (line: Int) -> Unit,
) {
    if (text.isEmpty()) {
        val empty = lineGeometry(0)
        empty.layout = null
        Spacer(Modifier.height(with(LocalDensity.current) { style.lineHeight.toDp() }).onGloballyPositioned { empty.coordinates = it })
        return
    }
    val lineHeight = with(LocalDensity.current) { style.lineHeight.toDp() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        var lineStart = 0
        text.split('\n').forEachIndexed { index, line ->
            val lineFind = find.forLine(lineStart, line.length)
            val lineFiles = CellLineFiles(files, lineStart)
            val lineMarks = spellMarks?.let { CellLineMarks(it, lineStart, lineStart + line.length) }
            lineStart += line.length + 1
            val parsed = remember(line) { InlineParser.parse(line) }
            val syntax = parsed.syntax
            val geometry = lineGeometry(index)
            if (!syntax.kind.isListItem && syntax.kind != BlockKind.Paragraph) {
                // Other block syntax ("# x") means nothing in a cell: the line shows as written.
                geometry.display = null
                geometry.map = null
                val plainRanges = lineFind.highlights.map { it.raw to it.current }
                Text(
                    if (plainRanges.isEmpty()) AnnotatedString(line) else AnnotatedString(line).withCurrentMatch(plainRanges, find.colors),
                    style = style.copy(textAlign = align),
                    onTextLayout = { geometry.layout = it },
                    modifier = Modifier.fillMaxWidth()
                        .onGloballyPositioned { geometry.coordinates = it }
                        .then(if (plainRanges.isEmpty()) Modifier else Modifier.drawBehind { geometry.layout?.let { drawFindHighlights(it, plainRanges, find.colors) } })
                        .then(if (lineMarks == null) Modifier else Modifier.drawBehind { geometry.layout?.let { layout -> lineMarks.draw(this, layout, emptyList()) { it } } }),
                )
                return@forEachIndexed
            }
            val lineStyle = if (syntax.checked) style.copy(color = styles.mutedTextColor) else style
            if (!syntax.kind.isListItem) {
                CellLineText(line, parsed, lineStyle.copy(textAlign = align), styles, pageTitle, cellInline, Modifier.fillMaxWidth(), geometry, lineFind, lineFiles, lineMarks)
                return@forEachIndexed
            }
            Row {
                Spacer(Modifier.width(CellListIndent * syntax.indentLevel))
                Box(Modifier.widthIn(min = CellListGutter).height(lineHeight)) {
                    when (syntax.kind) {
                        BlockKind.BulletItem -> Text("•", style = style, modifier = Modifier.align(Alignment.CenterStart))
                        BlockKind.NumberedItem -> Text("${syntax.writtenNumber}.", style = style, modifier = Modifier.align(Alignment.CenterStart).padding(end = 4.dp))
                        else -> CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                            Checkbox(
                                checked = syntax.checked,
                                onCheckedChange = { onToggleCheckbox(index) },
                                modifier = Modifier.align(Alignment.CenterStart).padding(end = 4.dp).size(18.dp),
                            )
                        }
                    }
                }
                CellLineText(line, parsed, lineStyle, styles, pageTitle, cellInline, Modifier.weight(1f, fill = false), geometry, lineFind, lineFiles, lineMarks)
            }
        }
    }
}

/** Names cell [cell] of the table [blockId] for the open chip ([io.hiki.app.files.FileChipKey]). */
private fun cellPlace(blockId: BlockId, cell: CellRef): String = "${blockId.value}:${cell.row}:${cell.column}"

/** The file chips of a cell (docs/ui-files.md): how they look, the cell's name, and [open] with the chip's start in the cell's text. */
internal class CellFiles(
    val looks: FileChipLooks,
    val place: String,
    val open: (link: io.hiki.core.markdown.FileLinkInfo, start: Int, anchor: IntRect) -> Unit,
)

/** [files] for the line of the cell that starts at [lineStart]. */
private class CellLineFiles(val files: CellFiles, val lineStart: Int)

/** The cell's spelling marks for its line from [lineStart] to [lineEnd]. */
private class CellLineMarks(private val marks: SpellMarks, private val lineStart: Int, private val lineEnd: Int) {
    fun draw(scope: DrawScope, layout: TextLayoutResult, maths: List<PlacedMath>, toLayout: (Int) -> Int) =
        marks.draw(scope, layout, maths, lineStart, lineEnd, toLayout)
}

/** What a cell's text needs to render like a text block: rendered inline math, formula chips, opening links. */
internal class CellInline(
    val math: InlineMathMetrics,
    val formulaValues: InlineFormulaValues?,
    val chipIcons: ChipIcons,
    /** Ctrl/Cmd+click on a link to an existing page. */
    val onOpenPage: (PageId) -> Unit,
)

/**
 * One line of a cell, rendered as an inactive text block renders its text (docs/editor.md): formatting, page links,
 * inline math drawn over its placeholders (ui-math.md), `{= }` formulas as chips. Ctrl/Cmd+click on a link opens the
 * page (a plain click edits the cell); Ctrl/Cmd over a link shows the hand.
 */
@Composable
private fun CellLineText(
    line: String,
    parsed: io.hiki.core.markdown.ParsedBlock,
    style: TextStyle,
    styles: MarkdownStyles,
    pageTitle: (PageId) -> String?,
    cellInline: CellInline,
    modifier: Modifier,
    geometry: CellLineGeometry? = null,
    find: CellFind = CellFind.None,
    lineFiles: CellLineFiles? = null,
    lineMarks: CellLineMarks? = null,
) {
    val fileLooks = lineFiles?.files?.looks
    val display = DisplayProjection.project(parsed, pageTitle)
    val chipped = ChippedText.forDisplay(line, display, cellInline.formulaValues, fileView = fileLooks?.let { it::viewOf }) { source -> cellInline.math.sizeOf(source, style) }
    if (geometry != null) {
        geometry.display = display
        geometry.map = chipped.map
    }
    val findRanges = if (find.highlights.isEmpty()) emptyList() else findLayoutRanges(find.highlights, chipped.maths) { raw -> chipped.map.toOutput(display.rawToDisplay(raw)) }
    val annotated = styles.displayText(display, highlight = null, checked = parsed.syntax.checked, chipped = chipped, fileColors = fileLooks?.colors) { math ->
        cellInline.math.placeholderStyle(math, style)
    }.let { text -> if (findRanges.isEmpty()) text else text.withCurrentMatch(findRanges, find.colors) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var hoverIcon by remember { mutableStateOf(PointerIcon.Text) }

    /** The existing page a link under [position] (in the text's coordinates) points to. */
    fun linkAt(position: Offset): PageId? {
        val textLayout = layout ?: return null
        if (textLayout.layoutInput.text.length != chipped.map.outputLength) return null
        val raw = display.displayToRaw(chipped.map.toSource(textLayout.getOffsetForPosition(position)))
        return parsed.spans.firstOrNull { span ->
            span.style == io.hiki.core.markdown.InlineStyle.PageLink && raw >= span.raw.start && raw <= span.raw.end
        }?.linkTarget?.takeIf { pageTitle(it) != null }
    }

    val linkModifier = if (parsed.spans.none { it.style == io.hiki.core.markdown.InlineStyle.PageLink }) {
        Modifier
    } else {
        Modifier
            .pointerHoverIcon(hoverIcon)
            .pointerInput(line) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull() ?: continue
                        val primary = event.keyboardModifiers.isCtrlPressed || event.keyboardModifiers.isMetaPressed
                        when (event.type) {
                            PointerEventType.Move, PointerEventType.Enter ->
                                hoverIcon = if (primary && linkAt(change.position) != null) PointerIcon.Hand else PointerIcon.Text
                            PointerEventType.Press -> {
                                val target = if (primary && event.buttons.isPrimaryPressed) linkAt(change.position) else null
                                if (target != null) {
                                    // The table's own gesture handler sees the press consumed and leaves it.
                                    event.changes.forEach { it.consume() }
                                    cellInline.onOpenPage(target)
                                }
                            }
                        }
                    }
                }
            }
    }
    var textCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var hoveredFile by remember(chipped) { mutableStateOf<PlacedFile?>(null) }
    val filesModifier = if (chipped.files.isEmpty() || lineFiles == null) {
        Modifier
    } else {
        val density = LocalDensity.current.density
        Modifier
            .pointerHoverIcon(if (hoveredFile != null) PointerIcon.Hand else PointerIcon.Text)
            .pointerInput(chipped) {
                awaitPointerEventScope {
                    var pressed: PlacedFile? = null
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull() ?: continue
                        val textLayout = layout ?: continue
                        val file = chipped.fileAt(textLayout, change.position, density, fileChipReach(change.type))
                        when (event.type) {
                            PointerEventType.Exit -> hoveredFile = null
                            PointerEventType.Press -> if (file != null && (change.type != PointerType.Mouse || event.buttons.isPrimaryPressed)) {
                                // The table's own gesture handler sees the press consumed and leaves it.
                                event.changes.forEach { it.consume() }
                                pressed = file
                            }
                            PointerEventType.Release -> {
                                val opened = pressed
                                pressed = null
                                if (opened != null) {
                                    change.consume()
                                    lineFiles.files.open(opened.link, lineFiles.lineStart + opened.rawStart, fileAnchor(textCoordinates, textLayout, opened, density))
                                }
                            }
                            else -> if (change.type == PointerType.Mouse) hoveredFile = file
                        }
                    }
                }
            }
    }
    val chipsModifier = if (chipped.chips.isEmpty() && chipped.files.isEmpty() && findRanges.isEmpty() && lineMarks == null) {
        Modifier
    } else {
        Modifier.drawBehind {
            layout?.let { textLayout ->
                if (textLayout.layoutInput.text.length == chipped.map.outputLength) drawFindHighlights(textLayout, findRanges, find.colors)
                if (textLayout.layoutInput.text.length == chipped.map.outputLength) {
                    lineMarks?.draw(this, textLayout, chipped.maths) { raw -> chipped.map.toOutput(display.rawToDisplay(raw)) }
                }
                drawChips(textLayout, chipped, styles.chipColors, cellInline.chipIcons.page, cellInline.chipIcons.broken, null)
                if (fileLooks != null) drawFileChips(textLayout, chipped, fileLooks, lineFiles.files.place, hoveredFile, lineFiles.lineStart)
            }
        }
    }
    Box(modifier) {
        FindFormulaUnderlay({ layout }, findLayoutRanges(find.highlights, chipped.maths, formulas = true) { it }, find.colors, Modifier.matchParentSize())
        InlineMathOverlay({ layout }, chipped, cellInline.math, style, style.color, hovered = null, modifier = Modifier.matchParentSize())
        Text(
            annotated,
            style = style,
            onTextLayout = {
                layout = it
                geometry?.layout = it
            },
            modifier = Modifier.fillMaxWidth().then(chipsModifier).then(linkModifier).then(filesModifier).onGloballyPositioned {
                geometry?.coordinates = it
                textCoordinates = it
            },
        )
    }
}

/**
 * The preview bubble while the caret is in inline math of the cell being edited (ui-math.md, ui-tables.md "Markdown in
 * cells"): the text block's card, 8 dp above the LaTeX and centred on it, in a popup (the table's scroller would clip
 * it); kept inside the window. Not focusable: the field keeps the keys.
 */
@Composable
private fun CellMathPreview(text: String, selection: androidx.compose.ui.text.TextRange, entry: EditorGeometry.Entry, textStyle: TextStyle, styles: MarkdownStyles) {
    val span = InlineMath.openSpan(text, selection.start, selection.end) ?: return
    val source = text.substring(span.start + 1, span.end - 1)
    if (source.isBlank()) return
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    val provider = remember(entry, span, gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val layout = entry.layout
                val bounds = if (layout == null) {
                    Rect(0f, 0f, anchorBounds.width.toFloat(), 0f)
                } else {
                    val end = entry.layoutOffsetOf(span.end, layout)
                    layout.getPathForRange(entry.layoutOffsetOf(span.start, layout).coerceAtMost(end), end).getBounds()
                }
                val centred = anchorBounds.left + bounds.center.x.roundToInt() - popupContentSize.width / 2
                val x = centred.coerceAtMost(windowSize.width - popupContentSize.width).coerceAtLeast(0)
                return IntOffset(x, anchorBounds.top + bounds.top.roundToInt() - gap - popupContentSize.height)
            }
        }
    }
    Popup(popupPositionProvider = provider, properties = PopupProperties(focusable = false)) {
        MathPreviewCard(source, textStyle, styles)
    }
}

private val CellListIndent = 16.dp
private val CellListGutter = 20.dp

/** The source view (only on request): the canonical Markdown in the code-block box, parsed live. */
@Composable
private fun TableSource(editor: PageEditorState, blockId: BlockId, state: TableBlockState) {
    val colors = MaterialTheme.colorScheme
    val styles = rememberMarkdownStyles()
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val sourceText = state.sourceField.text.toString()
    val error = remember(sourceText) {
        try {
            TableMarkdown.parseOrThrow(sourceText)
            null
        } catch (syntaxError: TableSyntaxError) {
            syntaxError.message
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    fun showTable() {
        val parsed = TableMarkdown.parse(state.sourceField.text.toString())
        if (parsed == null) {
            scope.launch { snackbars?.show("Not a table: kept the last valid version", null) }
        } else {
            editor.replaceTable(blockId, TableMarkdown.render(parsed))
        }
        state.sourceView = false
    }

    Column(Modifier.fillMaxWidth().padding(top = TableMetrics.InsetTop - 4.dp, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(EditorSymbols.Code, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text("Markdown source", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            FilledTonalButton(onClick = ::showTable, modifier = Modifier.heightIn(min = 32.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 10.dp, end = 14.dp)) {
                Icon(FontSymbols.Table, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Show table")
            }
        }
        BasicTextField(
            state = state.sourceField,
            readOnly = editor.readOnly,
            textStyle = styles.textStyleFor(BlockKind.CodeBlock),
            cursorBrush = SolidColor(colors.primary),
            modifier = Modifier
                .fillMaxWidth()
                .background(styles.codeBackground, RoundedCornerShape(8.dp))
                .horizontalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    when {
                        event.type != KeyEventType.KeyDown -> false
                        event.key == Key.Escape -> {
                            showTable()
                            true
                        }
                        // A line break, written here: the editor's own Enter handling above must not take it.
                        event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                            state.sourceField.insertLineBreak()
                            true
                        }
                        else -> false
                    }
                },
        )
        if (error != null) {
            Row(Modifier.padding(start = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(DatabaseSymbols.Error, contentDescription = null, tint = colors.error, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(error, style = MaterialTheme.typography.bodySmall, color = colors.error, maxLines = 1)
            }
        }
    }
}

// region Drawing

private fun DrawScope.drawCells(table: Table, state: TableBlockState, colors: androidx.compose.material3.ColorScheme, morph: Float) {
    val geometry = state.geometry ?: return
    val inner = TableMetrics.InnerCorner.toPx()
    val outer = TableMetrics.OuterCorner.toPx()
    val activeCorner = inner + (outer - inner) * morph
    val lastRow = table.rowCount - 1
    val lastColumn = table.columnCount - 1
    val path = Path()
    for (row in 0..lastRow) {
        for (column in 0..lastColumn) {
            val cell = CellRef(row, column)
            if (cell.row >= geometry.rowStarts.size || cell.column >= geometry.columnStarts.size) continue
            val rect = geometry.cellRect(cell)
            val editing = state.editing == cell
            val selected = state.selection?.contains(cell) == true
            val dragged = state.drag?.let { drag -> if (drag.isRow) drag.index == row else drag.index == column } == true
            fun corner(outerCorner: Boolean): CornerRadius {
                val radius = when {
                    editing || (selected && state.selection?.isSingle == true) -> activeCorner
                    selected -> outer
                    outerCorner -> outer
                    else -> inner
                }
                return CornerRadius(radius)
            }
            val fill = when {
                selected -> colors.secondaryContainer
                editing -> colors.surfaceContainerLowest
                row == 0 -> colors.surfaceContainerHighest
                else -> colors.surfaceContainer
            }
            path.reset()
            path.addRoundRect(
                RoundRect(
                    rect,
                    topLeft = corner(row == 0 && column == 0),
                    topRight = corner(row == 0 && column == lastColumn),
                    bottomRight = corner(row == lastRow && column == lastColumn),
                    bottomLeft = corner(row == lastRow && column == 0),
                ),
            )
            val alpha = if (dragged) 0.4f else 1f
            drawPath(path, fill, alpha = alpha)
            if (!editing && !selected && state.hovered == cell && state.hoveredPart is TablePart.Cell && !state.touch) {
                drawPath(path, colors.onSurface.copy(alpha = 0.08f))
            }
            if (editing) {
                val stroke = TableMetrics.EditingOutline.toPx()
                val insetRect = rect.deflate(stroke / 2)
                val radius = CornerRadius((activeCorner - stroke / 2).coerceAtLeast(0f))
                drawRoundRect(colors.primary, insetRect.topLeft, insetRect.size, radius, style = Stroke(stroke))
            }
        }
    }
}

private fun DrawScope.drawOverlays(
    table: Table,
    state: TableBlockState,
    colors: androidx.compose.material3.ColorScheme,
    dragPainter: VectorPainter,
    addPainter: VectorPainter,
) {
    val geometry = state.geometry ?: return
    val drag = state.drag
    if (drag?.slot != null) {
        val thickness = TableMetrics.DropLine.toPx()
        val gap = TableMetrics.Gap.toPx()
        if (drag.isRow) {
            val y = if (drag.slot < table.rowCount) geometry.rowStarts[drag.slot] - gap / 2 else geometry.bottom + gap / 2
            drawRoundRect(colors.primary, Offset(geometry.left, y - thickness / 2), Size(geometry.right - geometry.left, thickness), CornerRadius(thickness / 2))
        } else {
            val x = if (drag.slot < table.columnCount) geometry.columnStarts[drag.slot] - gap / 2 else geometry.right + gap / 2
            drawRoundRect(colors.primary, Offset(x - thickness / 2, geometry.top), Size(thickness, geometry.bottom - geometry.top), CornerRadius(thickness / 2))
        }
        return
    }
    if (!state.touch && (state.pointerInside || state.menuPart != null)) {
        val hovered = state.hovered
        if (hovered != null && hovered.row < table.rowCount && hovered.column < table.columnCount) {
            fun handle(rect: Rect, part: TablePart, rotated: Boolean) {
                val highlighted = state.hoveredPart == part || state.menuPart == part
                drawRoundRect(
                    if (highlighted) colors.primary else colors.surfaceContainerHighest,
                    rect.topLeft,
                    rect.size,
                    CornerRadius(TableMetrics.HandleCorner.toPx()),
                )
                val iconSize = TableMetrics.HandleIcon.toPx()
                translate(rect.center.x - iconSize / 2, rect.center.y - iconSize / 2) {
                    rotate(if (rotated) 90f else 0f, Offset(iconSize / 2, iconSize / 2)) {
                        with(dragPainter) {
                            draw(Size(iconSize, iconSize), colorFilter = ColorFilter.tint(if (highlighted) colors.onPrimary else colors.onSurfaceVariant))
                        }
                    }
                }
            }
            handle(geometry.columnHandleRect(hovered.column), TablePart.ColumnHandle(hovered.column), rotated = true)
            if (hovered.row > 0) handle(geometry.rowHandleRect(hovered.row), TablePart.RowHandle(hovered.row), rotated = false)
        }
    }
    if (state.pointerInside || state.touch) {
        fun bar(rect: Rect, part: TablePart) {
            val highlighted = state.hoveredPart == part
            drawRoundRect(
                if (highlighted) colors.surfaceContainerHigh else colors.surfaceContainerLow,
                rect.topLeft,
                rect.size,
                CornerRadius(TableMetrics.HandleCorner.toPx()),
            )
            val iconSize = TableMetrics.AddIcon.toPx()
            translate(rect.center.x - iconSize / 2, rect.center.y - iconSize / 2) {
                with(addPainter) {
                    draw(Size(iconSize, iconSize), colorFilter = ColorFilter.tint(if (highlighted) colors.onSurface else colors.onSurfaceVariant))
                }
            }
        }
        bar(geometry.addRowRect, TablePart.AddRow)
        bar(geometry.addColumnRect, TablePart.AddColumn)
    }
}

// endregion

/** Replaces the selection with a line break, the caret after it. */
private fun TextFieldState.insertLineBreak() {
    edit {
        val start = selection.min
        replace(start, selection.max, "\n")
        selection = FieldRange(start + 1)
    }
}


/** The find bar's matches in one cell (raw ranges in the cell's Markdown) and their colours (ui-find-replace.md §4). */
internal class CellFind(val highlights: List<BlockFindHighlight>, val colors: FindHighlightColors) {
    /** The matches of the line starting at [lineStart] (its length [lineLength]), relative to the line. */
    fun forLine(lineStart: Int, lineLength: Int): CellFind {
        if (highlights.isEmpty()) return this
        val lineEnd = lineStart + lineLength
        val inLine = highlights.filter { it.raw.start >= lineStart && it.raw.start <= lineEnd }.map { highlight ->
            BlockFindHighlight(io.hiki.core.markdown.TextRange(highlight.raw.start - lineStart, minOf(highlight.raw.end, lineEnd) - lineStart), highlight.current)
        }
        return CellFind(inLine, colors)
    }

    companion object {
        val None = CellFind(emptyList(), FindHighlightColors(androidx.compose.ui.graphics.Color.Unspecified, androidx.compose.ui.graphics.Color.Unspecified, androidx.compose.ui.graphics.Color.Unspecified))
    }
}
