package io.hiki.core.iterations

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/**
 * Iterations moving with their page to another workspace (docs/iterations.md §14). A move keeps page and block ids, a
 * copy gives new ones: the snapshot is rewritten to the target's ids ([remap]) so restore and compare work there.
 * Rows of pages that didn't come along keep their ids (they read as removed, or as hidden, in the target).
 */
object IterationMove {
    fun remap(snapshot: Snapshot, pageIds: Map<PageId, PageId>, blockIds: Map<BlockId, BlockId>): Snapshot {
        if (pageIds.all { it.key == it.value } && blockIds.all { it.key == it.value }) return snapshot
        fun page(id: PageId): PageId = pageIds[id] ?: id
        fun block(id: BlockId): BlockId = blockIds[id] ?: id
        return snapshot.copy(
            pageId = page(snapshot.pageId),
            blocks = snapshot.blocks.map { it.copy(id = block(it.id), canvas = it.canvas?.let { canvas -> remapIds(canvas, blockIds) }) },
            subpages = snapshot.subpages.map { it.copy(pageId = page(it.pageId)) },
            databases = snapshot.databases.map { database ->
                database.copy(blockId = block(database.blockId), rows = database.rows.map { it.copy(pageId = page(it.pageId)) })
            },
        )
    }

    /** Block ids named inside a placement's JSON (groups, connectors), replaced as whole quoted strings. */
    private fun remapIds(json: String, blockIds: Map<BlockId, BlockId>): String {
        var result = json
        for ((from, to) in blockIds) if (from != to) result = result.replace("\"${from.value}\"", "\"${to.value}\"")
        return result
    }
}
