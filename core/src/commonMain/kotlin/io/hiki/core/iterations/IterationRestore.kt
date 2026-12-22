package io.hiki.core.iterations

import io.hiki.core.canvas.CanvasField
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.blockOrder
import io.hiki.core.operations.Change
import io.hiki.core.operations.TreeReader
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.WordDiff
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Plans a restore as ordinary changes (docs/iterations.md §9): `page.rename`, `block.restore` / `block.create` /
 * `block.editText` / `block.move` / `block.delete`, `canvas.set`, `page.addType` / `page.removeType`, `value.set` /
 * `value.delete`. Pure apart from reading the current state. The caller applies them as ONE undo group ("Restore
 * iteration"), after the automatic "Before restoring" iteration, splitting into several operations when there are
 * more than [io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION] changes.
 *
 * Text is written whole (`block.editText`); the server applies it as a diff through the author's replica, so
 * unchanged characters keep their ids and others' concurrent typing survives (§7.6). Computed values are never written.
 */
object IterationRestore {
    data class Plan(val changes: List<Change>, val rowsSkipped: Int = 0) {
        val isEmpty: Boolean get() = changes.isEmpty()
    }

    /** The whole page: title, blocks (text, kind, order, canvas), types and stored values. Rows are separate. */
    suspend fun plan(snapshot: Snapshot, reader: TreeReader, newBlockId: () -> BlockId = { BlockId.generate() }): Plan {
        val pageId = snapshot.pageId
        val page = reader.page(pageId) ?: return Plan(emptyList())
        val changes = ArrayList<Change>()
        if (page.title != snapshot.title) changes += Change.PageRename(pageId, snapshot.title)
        changes += blockChanges(snapshot, reader, newBlockId)
        changes += typeChanges(snapshot, reader)
        changes += valueChanges(snapshot, reader, onlyPath = null)
        return Plan(changes)
    }

    /** One block back: its old text and kind, at its old place if it was removed (one undo step). */
    suspend fun planBlock(snapshot: Snapshot, blockId: BlockId, reader: TreeReader, newBlockId: () -> BlockId = { BlockId.generate() }): Plan {
        val index = snapshot.blocks.indexOfFirst { it.id == blockId }
        if (index < 0) {
            // Added since: restoring "this block" of the snapshot means it shouldn't be there.
            val current = reader.block(blockId)
            return if (current != null && !current.deleted && current.pageId == snapshot.pageId) Plan(listOf(Change.BlockDelete(blockId))) else Plan(emptyList())
        }
        val target = snapshot.blocks[index]
        val current = reader.block(blockId)
        val liveOnPage = reader.blocksOfPage(snapshot.pageId).filter { !it.deleted }.sortedWith(blockOrder)
        val changes = ArrayList<Change>()
        val onPage = current != null && current.pageId == snapshot.pageId && !current.deleted
        if (onPage) {
            if (current!!.text != target.text) changes += Change.BlockEditText(blockId, target.text, current.textVersion)
            if (current.canvas != target.canvas) changes += canvasSet(blockId, target.canvas)
            return Plan(changes)
        }
        // Put it after the nearest earlier snapshot block that is still on the page, before the next one.
        val liveIds = liveOnPage.mapTo(HashSet()) { it.id }
        val previous = snapshot.blocks.subList(0, index).lastOrNull { it.id in liveIds }?.id
        val previousIndex = liveOnPage.indexOfFirst { it.id == previous }
        val before = if (previousIndex >= 0) liveOnPage[previousIndex].position else null
        val after = liveOnPage.getOrNull(previousIndex + 1)?.position
        val position = FractionalIndex.between(before, after)
        changes += revive(target.id, target.text, target.canvas, current, snapshot.pageId, position, newBlockId)
        return Plan(changes)
    }

    /** One property value of the page; computed ones can't be restored (empty plan). */
    suspend fun planProperty(snapshot: Snapshot, path: String, reader: TreeReader): Plan = Plan(valueChanges(snapshot, reader, onlyPath = path))

    /**
     * Values of one row page back to [row] ("Restore values", §8.5): stored cells only. [pathOf] maps a column to the
     * value's path on the row page (null: not restorable, e.g. title handled separately, computed, unknown field).
     */
    suspend fun planRowValues(
        row: SnapshotRow,
        columns: List<SnapshotColumn>,
        reader: TreeReader,
        pathOf: suspend (SnapshotColumn) -> ValuePath?,
    ): Plan {
        val page = reader.page(row.pageId) ?: return Plan(emptyList())
        val changes = ArrayList<Change>()
        if (page.title != row.title) changes += Change.PageRename(row.pageId, row.title)
        for (column in columns) {
            if (column.computed) continue
            val cell = row.cells[column.key]
            val path = pathOf(column) ?: continue
            val current = reader.value(row.pageId, path)
            val value = SnapshotCapture.decodeValue(cell?.raw)
            when {
                value == null && current != null && !current.deleted -> changes += Change.ValueDelete(row.pageId, path)
                value != null && (current == null || current.deleted || current.value != value) ->
                    changes += Change.ValueSet(row.pageId, path, value, current?.position, current?.version ?: 0)
            }
        }
        return Plan(changes)
    }

    /**
     * "Copy to new page" (§9): page.create + the snapshot's blocks under new ids + its title; types and own values
     * where they still apply. Database rows are not copied (the block is; its query shows today's rows).
     */
    suspend fun planCopy(
        snapshot: Snapshot,
        reader: TreeReader,
        newPageId: PageId,
        parentId: PageId?,
        position: FractionalIndex,
        title: String,
        newBlockId: () -> BlockId = { BlockId.generate() },
    ): Plan {
        val changes = ArrayList<Change>()
        changes += Change.PageCreate(newPageId, parentId, position, title, layout = snapshot.layout.takeIf { it != io.hiki.core.canvas.PageLayout.Document })
        val positions = FractionalIndex.nBetween(null, null, snapshot.blocks.size)
        val idMap = HashMap<BlockId, BlockId>()
        snapshot.blocks.forEach { idMap[it.id] = newBlockId() }
        for ((index, block) in snapshot.blocks.withIndex()) {
            val id = idMap.getValue(block.id)
            changes += Change.BlockCreate(id, newPageId, positions[index], block.text)
            if (block.canvas != null) changes += canvasSet(id, remapCanvas(block.canvas, idMap))
        }
        for (type in snapshot.types) {
            val definition = reader.type(TypeId(type.typeId))
            if (definition != null && !definition.deleted) changes += Change.PageAddType(newPageId, definition.id)
        }
        for (property in snapshot.properties) {
            if (property.computed) continue
            val value = SnapshotCapture.decodeValue(property.raw) ?: continue
            changes += Change.ValueSet(newPageId, ValuePath.fromStorageKey(property.path), value, property.position?.let(::FractionalIndex))
        }
        return Plan(changes)
    }

    // ------------------------------------------------------------------------------------------------ blocks

    private suspend fun blockChanges(snapshot: Snapshot, reader: TreeReader, newBlockId: () -> BlockId): List<Change> {
        val pageId = snapshot.pageId
        val live = reader.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder)
        val wanted = snapshot.blocks.mapTo(HashSet()) { it.id }
        val currentById = HashMap<BlockId, Block?>()
        for (block in snapshot.blocks) currentById[block.id] = live.firstOrNull { it.id == block.id } ?: reader.block(block.id)

        // Blocks that keep their position: the longest run of snapshot blocks already on the page in the right order.
        val onPageInOrder = live.filter { it.id in wanted }.map { it.id }
        val keep = WordDiff.diff(onPageInOrder, snapshot.blocks.map { it.id }.filter { it in onPageInOrder.toSet() })
            .filter { it.op == WordDiff.Op.Same }.mapTo(HashSet()) { it.token }
        val positions = HashMap<BlockId, FractionalIndex>()
        live.forEach { if (it.id in keep) positions[it.id] = it.position }
        // Fill the gaps between kept blocks with fresh positions, in snapshot order.
        var index = 0
        val order = snapshot.blocks
        while (index < order.size) {
            if (order[index].id in keep) { index++; continue }
            val start = index
            while (index < order.size && order[index].id !in keep) index++
            val before = (start - 1).takeIf { it >= 0 }?.let { positions[order[it].id] }
            val after = order.getOrNull(index)?.let { positions[it.id] }
            val fresh = FractionalIndex.nBetween(before, after, index - start)
            for (offset in 0 until index - start) positions[order[start + offset].id] = fresh[offset]
        }

        val changes = ArrayList<Change>()
        for (block in order) {
            val current = currentById[block.id]
            val position = positions.getValue(block.id)
            val onPage = current != null && !current.deleted && current.pageId == pageId
            if (onPage) {
                if (current!!.text != block.text) changes += Change.BlockEditText(block.id, block.text, current.textVersion)
                if (block.id !in keep) changes += Change.BlockMove(block.id, pageId, position)
                if (current.canvas != block.canvas) changes += canvasSet(block.id, block.canvas)
            } else {
                changes += revive(block.id, block.text, block.canvas, current, pageId, position, newBlockId)
            }
        }
        for (block in live) {
            if (block.id !in wanted) changes += Change.BlockDelete(block.id)
        }
        return changes
    }

    /** A snapshot block that isn't on the page: out of the trash (keeps its id), moved back, or created again. */
    private fun revive(
        blockId: BlockId,
        text: String,
        canvas: String?,
        current: Block?,
        pageId: PageId,
        position: FractionalIndex,
        newBlockId: () -> BlockId,
    ): List<Change> {
        val changes = ArrayList<Change>()
        when {
            current == null -> {
                // Purged: a new block with the same id would clash with nothing, but ids are never reused; take a new one.
                val id = newBlockId()
                changes += Change.BlockCreate(id, pageId, position, text)
                if (canvas != null) changes += canvasSet(id, canvas)
                return changes
            }
            current.deleted -> {
                changes += Change.BlockRestore(blockId)
                if (current.pageId != pageId || current.position != position) changes += Change.BlockMove(blockId, pageId, position)
            }
            else -> changes += Change.BlockMove(blockId, pageId, position)
        }
        if (current.text != text) changes += Change.BlockEditText(blockId, text, current.textVersion)
        if (current.canvas != canvas) changes += canvasSet(blockId, canvas)
        return changes
    }

    private fun canvasSet(blockId: BlockId, canvas: String?): Change =
        Change.CanvasSet(blockId, CanvasField.Placement, canvas?.let { Json.parseToJsonElement(it) as JsonElement })

    /** A copied canvas member points at its head by id: follow the copy's new ids. */
    private fun remapCanvas(canvas: String, idMap: Map<BlockId, BlockId>): String {
        var result = canvas
        for ((old, new) in idMap) if (result.contains(old.value)) result = result.replace(old.value, new.value)
        return result
    }

    // ------------------------------------------------------------------------------------------------ types, values

    private suspend fun typeChanges(snapshot: Snapshot, reader: TreeReader): List<Change> {
        val pageId = snapshot.pageId
        val current = reader.membershipsOfPage(pageId).filter { !it.deleted }.mapTo(HashSet()) { it.typeId.value }
        val wanted = snapshot.types.mapTo(LinkedHashSet()) { it.typeId }
        val changes = ArrayList<Change>()
        for (typeId in wanted - current) {
            val type = reader.type(TypeId(typeId))
            if (type != null && !type.deleted) changes += Change.PageAddType(pageId, type.id)
        }
        for (typeId in current - wanted) changes += Change.PageRemoveType(pageId, TypeId(typeId))
        return changes
    }

    private suspend fun valueChanges(snapshot: Snapshot, reader: TreeReader, onlyPath: String?): List<Change> {
        val pageId = snapshot.pageId
        val currentRows = reader.valuesOfPage(pageId)
        val currentByKey = currentRows.associateBy { it.path.storageKey }
        val changes = ArrayList<Change>()
        val stored = snapshot.properties.filter { !it.computed && (onlyPath == null || it.path == onlyPath) }
        for (property in stored.sortedBy { ValuePath.fromStorageKey(it.path).depth }) {
            val value = SnapshotCapture.decodeValue(property.raw) ?: continue
            val current = currentByKey[property.path]
            if (current != null && !current.deleted && current.value == value) continue
            changes += Change.ValueSet(
                pageId,
                ValuePath.fromStorageKey(property.path),
                value,
                property.position?.let(::FractionalIndex) ?: current?.position,
                current?.version ?: 0,
            )
        }
        val wantedPaths = snapshot.properties.mapTo(HashSet()) { it.path }
        val extra = currentRows.filter { !it.deleted && it.path.storageKey !in wantedPaths && (onlyPath == null || it.path.storageKey == onlyPath) }
        for (row in extra.sortedByDescending { it.path.depth }) {
            // A child of a value that goes away anyway goes with it.
            if (extra.any { other -> other !== row && other.path.isPrefixOf(row.path) }) continue
            changes += Change.ValueDelete(pageId, row.path)
        }
        return changes
    }
}
