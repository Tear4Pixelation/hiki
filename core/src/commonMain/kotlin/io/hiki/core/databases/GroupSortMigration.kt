package io.hiki.core.databases

import io.hiki.core.lang.holdsOldGroupSort
import io.hiki.core.lang.rewriteOldGroupSorts
import io.hiki.core.model.SavedView
import io.hiki.core.operations.Change

/**
 * The server's OPS 20 conversion of row sorts and row wheres written after `.group(…)` (decided 2026-11-25,
 * databases.md proposal 7, D2.1 and D2.8): every local view of [blocks] (tombstoned ones too) and every saved view (deleted ones too) whose query
 * [rewriteOldGroupSorts] rewrites gets a `database.set` / `savedView.set` of `View(Query)` with
 * `….sort(…).group(…)`, so it keeps meaning "rows sorted within groups". Pure and syntactic (no registry): idempotent,
 * since a rewritten query, or a real group sort, is planned no more. The caller applies the changes right away in the
 * same transaction, like [planBoardAdoptions], and before it (the board conversion checks queries in the new meaning).
 */
fun planGroupSortRewrites(blocks: List<DatabaseBlockSource>, savedViews: List<SavedView>): List<Change> {
    val changes = ArrayList<Change>()
    for (block in blocks) {
        val config = parseDatabaseBlock(block.text) ?: continue
        for ((slotId, slot) in config.views.entries.sortedBy { it.key.value }) {
            val view = (slot as? ViewSlot.Local)?.view ?: continue
            val rewritten = rewriteOldGroupSorts(view.query.text) ?: continue
            changes += Change.DatabaseSet(block.blockId, DatabaseField.View(slotId, ViewField.Query), fieldValue(StoredCode.serializer(), view.query.copy(text = rewritten)))
        }
    }
    for (savedView in savedViews.sortedBy { it.id.value }) {
        val view = savedView.view ?: continue
        val rewritten = rewriteOldGroupSorts(view.query.text) ?: continue
        changes += Change.SavedViewSet(savedView.id, ViewField.Query, fieldValue(StoredCode.serializer(), view.query.copy(text = rewritten)))
    }
    return changes
}

/** Whether a block's [text] has a local view whose query [planGroupSortRewrites] would rewrite (cheap when it has none). */
fun holdsOldGroupSortView(text: String): Boolean {
    if (!isDatabaseBlockText(text)) return false
    val config = parseDatabaseBlock(text) ?: return false
    return config.views.values.any { slot -> slot is ViewSlot.Local && holdsOldGroupSort(slot.view.query.text) }
}

/** Whether a saved view's [config] has a query [planGroupSortRewrites] would rewrite. */
fun isOldGroupSortConfig(config: String): Boolean = parseSavedViewConfig(config)?.let { holdsOldGroupSort(it.query.text) } == true
