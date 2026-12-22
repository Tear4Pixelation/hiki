package io.hiki.core.iterations

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.liveSlots
import io.hiki.core.databases.savedViewState
import io.hiki.core.lang.LangValue
import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import io.hiki.core.operations.TreeReader
import io.hiki.core.query.CellState
import io.hiki.core.query.RowResult
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.core.query.ViewStatus

/**
 * The frozen row tables of a snapshot (docs/iterations.md §8.2), over any view engine: each database block's live
 * views are evaluated once with [evaluate] and their rows merged (every row any view shows, so every view can be
 * drawn), capped at the budget. Cells keep the display text and, for stored values of a top-level or shared property,
 * the raw value (what "Restore values" writes back); computed cells are marked and never restored.
 *
 * The server evaluates as the iteration's author (the MCP engine's closed world); a device evaluates with its own
 * engine over what it holds, for the Now row ("changes since the latest iteration", §4).
 */
class ViewFrozenRows(
    private val reader: TreeReader,
    private val evaluate: suspend (ViewRequest) -> ViewResult?,
    private val valuesVisible: suspend (PageId) -> Boolean = { true },
    private val titleOf: suspend (PageId) -> String,
) : SnapshotCapture.FrozenRowSource {
    override suspend fun rows(block: Block, config: DatabaseConfig, budget: Int): SnapshotDatabase? {
        val columns = LinkedHashMap<String, SnapshotColumn>()
        val rows = LinkedHashMap<PageId, SnapshotRow>()
        var total = 0
        for ((_, slot) in liveSlots(config)) {
            val viewConfig = when (slot) {
                is ViewSlot.Local -> slot.view
                is ViewSlot.Saved -> (savedViewState(reader.savedView(slot.savedViewId)) as? SavedViewState.Live)?.view ?: continue
            }
            val result = runCatching { evaluate(ViewRequest(block.id, block.pageId, viewConfig)) }.getOrNull() ?: continue
            if (result.status is ViewStatus.QueryError || result.status is ViewStatus.Failed) continue
            for (column in result.columns) {
                if (column.label.removed || column.kind == io.hiki.core.databases.FieldKind.Title || column.key in columns) continue
                columns[column.key] = SnapshotColumn(column.key, column.label.name, column.kind.name.lowercase(), computed = isComputed(column.field))
            }
            val resultRows = if (result.grouped) result.groups.flatMap { it.rows } else result.rows
            for (row in resultRows) {
                if (row.pageId in rows) {
                    rows[row.pageId] = merged(rows.getValue(row.pageId), row)
                    continue
                }
                total++
                if (rows.size >= budget) continue
                rows[row.pageId] = SnapshotRow(row.pageId, row.title, cells(row))
            }
        }
        return SnapshotDatabase(block.id, columns.values.toList(), rows.values.toList(), rowsNotCaptured = (total - rows.size).coerceAtLeast(0))
    }

    private suspend fun isComputed(field: FieldRef?): Boolean {
        val property = (field as? FieldRef.Property)?.path?.lastOrNull() ?: return false
        return reader.property(property)?.isComputed == true
    }

    private suspend fun merged(existing: SnapshotRow, row: RowResult): SnapshotRow {
        val extra = cells(row).filterKeys { it !in existing.cells }
        return if (extra.isEmpty()) existing else existing.copy(cells = existing.cells + extra)
    }

    private suspend fun cells(row: RowResult): Map<String, SnapshotCell> {
        val visible = valuesVisible(row.pageId)
        val result = LinkedHashMap<String, SnapshotCell>()
        for ((key, cell) in row.cells) {
            if (!visible && key != "tags") continue
            val computed = cell.values.any { it.state is CellState.Computed }
            val parts = ArrayList<String>()
            for (value in cell.values) {
                parts += when (val state = value.state) {
                    is CellState.Present -> text(state.value)
                    is CellState.Computed -> text(state.value)
                    CellState.Empty -> ""
                    CellState.Missing -> "(missing)"
                    is CellState.Invalid -> "(invalid value)"
                    is CellState.Error -> "(formula error)"
                }
            }
            val raw = if (computed) null else storedRaw(row.pageId, key)
            result[key] = SnapshotCell(raw, parts.joinToString("; "), computed)
        }
        return result
    }

    /** The stored value behind a column of a top-level or shared property, as `PropertyValue` JSON (restorable). */
    private suspend fun storedRaw(pageId: PageId, key: String): String? {
        val path = SnapshotCapture.columnPath(key, reader) ?: return null
        val row = reader.value(pageId, path)?.takeIf { !it.deleted } ?: return null
        return SnapshotCapture.encodeValue(row.value)
    }

    private suspend fun text(value: LangValue): String = when (value) {
        LangValue.Empty -> ""
        is LangValue.Number -> value.value.toString().removeSuffix(".0")
        is LangValue.Text -> value.value
        is LangValue.Checkbox -> if (value.value) "Yes" else "No"
        is LangValue.Date -> value.value
        is LangValue.DateTime -> value.value
        is LangValue.Choice -> value.label
        is LangValue.ListValue -> value.values.map { text(it) }.joinToString(", ")
        is LangValue.Items -> value.items.map { titleOf(it.pageId) }.joinToString(", ")
        is LangValue.Item -> titleOf(value.ref.pageId)
    }
}
