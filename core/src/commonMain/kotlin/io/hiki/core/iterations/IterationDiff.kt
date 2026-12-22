package io.hiki.core.iterations

import io.hiki.core.canvas.CanvasJson
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.BlockId
import io.hiki.core.text.WordDiff

/**
 * The diff of two page snapshots (docs/iterations.md §6): pure, the same on device and server.
 *
 * - Blocks are matched by id. Unmatched ones are added / removed; matched ones may have changed text (word diff), kind,
 *   canvas placement, and be **moved**: their order relative to the other kept blocks changed (an LCS over the kept
 *   ids; blocks outside it moved).
 * - Properties by path; database rows by row page id; database setup as readable lines.
 */
object IterationDiff {
    fun diff(old: Snapshot, new: Snapshot): PageDiff {
        val title = if (old.title != new.title) TextDiff(spans(old.title, new.title)) else null
        val blocks = blocks(old.blocks, new.blocks)
        val properties = properties(old.properties, new.properties)
        val oldTypes = old.types.associateBy { it.typeId }
        val newTypes = new.types.associateBy { it.typeId }
        val oldSubpages = old.subpages.associateBy { it.pageId }
        val newSubpages = new.subpages.associateBy { it.pageId }
        val databases = databases(old, new)
        val summary = DiffSummary(
            blocksChanged = blocks.count { it is BlockDiff.Changed && (it.text != null || it.oldKind != null || it.canvas.isNotEmpty()) },
            blocksAdded = blocks.count { it is BlockDiff.Added },
            blocksRemoved = blocks.count { it is BlockDiff.Removed },
            blocksMoved = blocks.count { it is BlockDiff.Changed && it.moved && it.text == null && it.oldKind == null && it.canvas.isEmpty() },
            properties = properties.size + (newTypes.keys - oldTypes.keys).size + (oldTypes.keys - newTypes.keys).size,
            rows = databases.sumOf { it.rows.size + it.setup.size },
            titleChanged = title != null,
        )
        return PageDiff(
            title = title,
            blocks = blocks,
            properties = properties,
            typesAdded = new.types.filter { it.typeId !in oldTypes },
            typesRemoved = old.types.filter { it.typeId !in newTypes },
            subpagesAdded = new.subpages.filter { it.pageId !in oldSubpages },
            subpagesRemoved = old.subpages.filter { it.pageId !in newSubpages },
            databases = databases,
            summary = summary,
        )
    }

    fun spans(old: String, new: String): List<WordSpan> = WordDiff.words(old, new).map { span ->
        WordSpan(
            span.text,
            when (span.op) {
                WordDiff.Op.Same -> WordSpan.Kind.Same
                WordDiff.Op.Deleted -> WordSpan.Kind.Deleted
                WordDiff.Op.Inserted -> WordSpan.Kind.Inserted
            },
        )
    }

    // ------------------------------------------------------------------------------------------------ blocks

    private fun blocks(old: List<SnapshotBlock>, new: List<SnapshotBlock>): List<BlockDiff> {
        val oldById = old.associateBy { it.id }
        val newIds = new.mapTo(HashSet()) { it.id }
        val keptOld = old.filter { it.id in newIds }.map { it.id }
        val keptNew = new.filter { it.id in oldById }.map { it.id }
        val inOrder = WordDiff.diff(keptOld, keptNew).filter { it.op == WordDiff.Op.Same }.mapTo(HashSet()) { it.token }

        val result = ArrayList<BlockDiff>(old.size + new.size)
        // Removed blocks go right after the block they followed in the old state, if that one is still shown.
        val removedAfter = LinkedHashMap<BlockId?, MutableList<BlockDiff.Removed>>()
        var previous: BlockId? = null
        for (block in old) {
            if (block.id !in newIds) removedAfter.getOrPut(previous) { mutableListOf() } += BlockDiff.Removed(block, previous)
            previous = block.id
        }
        val placed = HashSet<BlockId?>()
        fun emitRemovedAfter(anchor: BlockId?) {
            val removed = removedAfter[anchor] ?: return
            if (!placed.add(anchor)) return
            for (entry in removed) {
                result += entry
                emitRemovedAfter(entry.block.id)
            }
        }
        emitRemovedAfter(null)
        for (block in new) {
            val before = oldById[block.id]
            result += if (before == null) BlockDiff.Added(block) else changedOrSame(before, block, moved = block.id !in inOrder)
            emitRemovedAfter(block.id)
        }
        // Removed blocks whose anchor isn't shown (their predecessor is not in the new state and not removed-and-placed).
        for ((anchor, removed) in removedAfter) {
            if (anchor in placed) continue
            placed += anchor
            result += removed
        }
        return result
    }

    private fun changedOrSame(old: SnapshotBlock, new: SnapshotBlock, moved: Boolean): BlockDiff {
        val text = if (old.text != new.text) TextDiff(spans(old.text, new.text)) else null
        val oldKind = BlockSyntax.of(old.text).kind
        val newKind = BlockSyntax.of(new.text).kind
        val canvas = canvasChanges(old.canvas, new.canvas)
        if (text == null && !moved && canvas.isEmpty()) return BlockDiff.Unchanged(new)
        return BlockDiff.Changed(
            old = old,
            new = new,
            text = text,
            oldKind = if (oldKind != newKind) oldKind.name else null,
            newKind = if (oldKind != newKind) newKind.name else null,
            moved = moved,
            canvas = canvas,
        )
    }

    private fun canvasChanges(old: String?, new: String?): Set<CanvasChange> {
        if (old == new) return emptySet()
        val before = CanvasJson.parse(old) as? CanvasPlacement.Item
        val after = CanvasJson.parse(new) as? CanvasPlacement.Item
        if (before == null || after == null) return setOf(CanvasChange.Moved)
        val changes = HashSet<CanvasChange>()
        if (before.at != after.at || before.z != after.z) changes += CanvasChange.Moved
        if (before.size != after.size) changes += CanvasChange.Resized
        if (before.copy(at = after.at, size = after.size, z = after.z) != after) changes += CanvasChange.Restyled
        return changes
    }

    // ------------------------------------------------------------------------------------------------ properties

    private fun properties(old: List<SnapshotProperty>, new: List<SnapshotProperty>): List<PropertyDiff> {
        val oldByPath = old.associateBy { it.path }
        val newByPath = new.associateBy { it.path }
        val result = ArrayList<PropertyDiff>()
        for (property in new) {
            val before = oldByPath[property.path]
            if (before == null) {
                result += PropertyDiff(property.path, property.name, null, property)
            } else if (before.raw != property.raw || before.display != property.display) {
                result += PropertyDiff(property.path, property.name, before, property)
            }
        }
        for (property in old) {
            if (property.path !in newByPath) result += PropertyDiff(property.path, property.name, property, null)
        }
        return result
    }

    // ------------------------------------------------------------------------------------------------ databases

    private fun databases(old: Snapshot, new: Snapshot): List<DatabaseDiff> {
        val oldTables = old.databases.associateBy { it.blockId }
        val newTables = new.databases.associateBy { it.blockId }
        val oldTexts = old.blocks.associateBy({ it.id }, { it.text })
        val newTexts = new.blocks.associateBy({ it.id }, { it.text })
        val blockIds = LinkedHashSet<BlockId>()
        new.blocks.forEach { if (it.id in newTables || parseDatabaseBlock(it.text) != null) blockIds += it.id }
        old.blocks.forEach { if (it.id in oldTables || parseDatabaseBlock(it.text) != null) blockIds += it.id }
        val result = ArrayList<DatabaseDiff>()
        for (blockId in blockIds) {
            val setup = setup(oldTexts[blockId]?.let(::parseDatabaseBlock), newTexts[blockId]?.let(::parseDatabaseBlock))
            val rows = rows(oldTables[blockId], newTables[blockId])
            if (setup.isNotEmpty() || rows.isNotEmpty()) result += DatabaseDiff(blockId, setup, rows)
        }
        return result
    }

    private fun rows(old: SnapshotDatabase?, new: SnapshotDatabase?): List<RowDiff> {
        if (old == null && new == null) return emptyList()
        val oldRows = old?.rows.orEmpty().associateBy { it.pageId }
        val newRows = new?.rows.orEmpty().associateBy { it.pageId }
        val columns = LinkedHashMap<String, SnapshotColumn>()
        new?.columns?.forEach { columns[it.key] = it }
        old?.columns?.forEach { columns.getOrPut(it.key) { it } }
        val result = ArrayList<RowDiff>()
        for (row in new?.rows.orEmpty()) {
            val before = oldRows[row.pageId]
            if (before == null) {
                result += RowDiff.Added(row)
                continue
            }
            val cells = ArrayList<CellDiff>()
            if (before.title != row.title) {
                cells += CellDiff(TITLE_COLUMN, SnapshotCell(null, before.title), SnapshotCell(null, row.title))
            }
            for ((key, column) in columns) {
                val oldCell = before.cells[key]
                val newCell = row.cells[key]
                if (oldCell?.raw != newCell?.raw || oldCell?.display != newCell?.display) cells += CellDiff(column, oldCell, newCell)
            }
            if (cells.isNotEmpty()) result += RowDiff.Changed(before, row, cells)
        }
        for (row in old?.rows.orEmpty()) {
            if (row.pageId !in newRows) result += RowDiff.Removed(row)
        }
        return result
    }

    /** The pseudo column a row's title change is reported under. */
    val TITLE_COLUMN: SnapshotColumn = SnapshotColumn(key = "title", name = "Title", kind = "title")

    /** A database block's setup changes as readable lines (§8.1), never JSON. */
    fun setup(old: DatabaseConfig?, new: DatabaseConfig?): List<String> {
        if (old == new) return emptyList()
        if (old == null) return listOf("Database added")
        if (new == null) return listOf("Database removed")
        val lines = ArrayList<String>()
        if (old.height != new.height) lines += "Height changed"
        val oldViews = old.views.filterValues { !it.deleted }
        val newViews = new.views.filterValues { !it.deleted }
        for ((slotId, slot) in newViews) {
            val before = oldViews[slotId]
            val name = viewName(slot)
            if (before == null) {
                lines += "View “$name” added"
                continue
            }
            val beforeName = viewName(before)
            if (beforeName != name) lines += "View “$beforeName” renamed to “$name”"
            if (before.position != slot.position) lines += "View “$name” moved"
            val oldView = (before as? ViewSlot.Local)?.view
            val newView = (slot as? ViewSlot.Local)?.view
            if (before is ViewSlot.Saved || slot is ViewSlot.Saved) {
                if (before != slot.copyPosition(before.position)) lines += "View “$name”: saved view changed"
                continue
            }
            if (oldView != null && newView != null) lines += viewChanges(name, oldView, newView)
        }
        for ((slotId, slot) in oldViews) {
            if (slotId !in newViews) lines += "View “${viewName(slot)}” removed"
        }
        return lines
    }

    private fun ViewSlot.copyPosition(position: io.hiki.core.ordering.FractionalIndex): ViewSlot = when (this) {
        is ViewSlot.Local -> copy(position = position)
        is ViewSlot.Saved -> copy(position = position)
    }

    private fun viewName(slot: ViewSlot): String = when (slot) {
        is ViewSlot.Local -> slot.view.name
        is ViewSlot.Saved -> "Saved view"
    }

    private fun viewChanges(name: String, old: ViewConfig, new: ViewConfig): List<String> {
        val lines = ArrayList<String>()
        if (old.kind != new.kind) lines += "View “$name”: ${old.kind.name.lowercase()} → ${new.kind.name.lowercase()}"
        if (old.query.text != new.query.text) {
            lines += "View “$name”: query changed: `${old.query.text.ifBlank { "(all)" }}` → `${new.query.text.ifBlank { "(all)" }}`"
        }
        for (key in new.columns.keys - old.columns.keys) lines += "View “$name”: column “$key” added"
        for (key in old.columns.keys - new.columns.keys) lines += "View “$name”: column “$key” removed"
        val keptColumns = new.columns.keys.intersect(old.columns.keys)
        if (keptColumns.any { old.columns[it]?.position != new.columns[it]?.position }) lines += "View “$name”: columns reordered"
        if (keptColumns.any { old.columns[it]?.width != new.columns[it]?.width }) lines += "View “$name”: column widths changed"
        if (old.rowMode != new.rowMode) lines += "View “$name”: rows ${if (new.rowMode.name == "PerInstance") "per instance" else "per page"}"
        if (old.footer != new.footer || old.groupFooter != new.groupFooter || old.footerCells != new.footerCells) lines += "View “$name”: footer changed"
        if (old.groupHeader != new.groupHeader) lines += "View “$name”: group headers changed"
        if (old.board != new.board || old.boardColumnOrder != new.boardColumnOrder) lines += "View “$name”: board options changed"
        if (old.showIncomplete != new.showIncomplete) lines += "View “$name”: incomplete rows ${if (new.showIncomplete) "shown" else "hidden"}"
        return lines
    }
}
